package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.AccessRefused
import mailbox.core.DeviceKeys
import mailbox.core.Link
import mailbox.core.LinkLost
import mailbox.core.Lock
import mailbox.core.Secret
import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Request
import mailbox.protocol.ServerInvite
import mailbox.core.UnlockResult
import mailbox.harness.LoopbackLink.Fault
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.signal.libsignal.protocol.kdf.HKDF
import java.nio.file.Files
import java.security.MessageDigest
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.text.Charsets.ISO_8859_1

class LockTest {
    private val world = World(tempDir())

    /** 서버에 보낸 요청마다 순서대로 적용할 고장. 다 쓰면 고장이 없다. */
    private val faults = ArrayDeque<Fault>()
    private val lock = testLock(world.dir, "p") { dial() }

    private fun dial(): Link = LoopbackLink(world.core, NoListener) { faults.removeFirstOrNull() ?: Fault.NONE }
    private fun invite() = ServerInvite("test", world.core.invite())
    private suspend fun Lock.join() = join(invite(), PASSWORD.toCharArray())
    private suspend fun unlock(password: String = PASSWORD) = lock.unlock(password.toCharArray())

    @AfterEach
    fun close() = world.close()

    @Test
    @DisplayName("가입하고 잠금을 풀면 언제나 같은 열쇠가 나온다")
    fun sameKeysEveryTime() = runBlocking {
        lock.join()
        val a = unlock() as UnlockResult.Unlocked
        world.restartServer()
        val b = testLock(world.dir, "p") { dial() }.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked
        assertArrayEquals(a.access.databaseKey.use { it.copyOf() }, b.access.databaseKey.use { it.copyOf() })
    }

    @Test
    @DisplayName("들고 있는 열쇠는 쓸 때만 나타나고 받은 배열과 사본은 지워진다")
    fun secretStaysMasked() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val given = key.copyOf()
        val secret = Secret(given)
        assertArrayEquals(ByteArray(32), given)
        lateinit var copy: ByteArray
        secret.use {
            copy = it
            assertArrayEquals(key, it)
        }
        assertArrayEquals(ByteArray(32), copy)
        secret.use { assertArrayEquals(key, it) }
        secret.wipe()
        secret.use { assertFalse(key.contentEquals(it)) }
    }

    @Test
    @DisplayName("열쇠 저장소에는 비밀번호에서 나온 값도 서버에 내는 증명도 그대로 주지 않는다")
    fun keyStoreSeesNoSecrets() = runBlocking {
        val seen = mutableListOf<ByteArray>()
        val real = SoftKeys(world.dir.resolve("q.keys"))
        val keys = object : DeviceKeys by real {
            override fun sign(data: ByteArray) = real.sign(data).also { seen += data.copyOf() }
            override fun hmac(data: ByteArray) = real.hmac(data).also { seen += data.copyOf(); seen += it.copyOf() }
            override fun wrap(plain: ByteArray) = real.wrap(plain).also { seen += plain.copyOf() }
        }
        val sent = mutableListOf<Request>()
        val lock = testLock(world.dir, "q", keys) {
            val link = dial()
            object : Link by link {
                override suspend fun request(req: Request) = link.request(req).also { sent += req }
            }
        }
        lock.join()
        assertTrue(lock.unlock(PASSWORD.toCharArray()) is UnlockResult.Unlocked)
        val stretched = stretched(Files.readAllBytes(world.dir.resolve("q.lock")).let(real::unwrap).let(::saltOf))
        val verifier = sent.filterIsInstance<Request.Unlock>().single().verifier
        assertTrue(seen.size >= 8)
        for (secret in listOf(stretched, verifier, hkdf(real.hmac(stretched), "verifier"))) {
            assertFalse(seen.any { String(secret, ISO_8859_1) in String(it, ISO_8859_1) })
        }
        // 저장소가 돌려준 값만으로는 증명을 만들 수 없다.
        assertFalse(seen.any { it.size == 32 && hkdf(it, "verifier").contentEquals(verifier) })
    }

    @Test
    @DisplayName("예전 방법으로 만든 잠금 파일도 열린다")
    fun opensOldLockFile() = runBlocking {
        val keys = SoftKeys(world.dir.resolve("p.keys")).apply { create() }
        val salt = ByteArray(16) { it.toByte() }
        val b = keys.hmac(stretched(salt))
        val (member, share) = world.core.members.join(world.core.invite(), keys.publicKey, hkdf(b, "verifier"), world.now)!!
        val wrapped = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(hkdf(b + share, "final"), "AES"))
            updateAAD(member.bytes)
            iv + doFinal(ByteArray(32) { 7 })
        }
        val file = ByteWriter().u8(1).u8(Lock.State.READY.ordinal)
        for (part in listOf("test".toByteArray(), salt, ByteArray(0), member.bytes, wrapped)) file.blob(part)
        Files.write(world.dir.resolve("p.lock"), keys.wrap(file.done()))
        assertTrue(unlock() is UnlockResult.Unlocked)
        assertTrue(unlock("틀린 비밀번호") is UnlockResult.Wrong)
    }

    private fun stretched(salt: ByteArray) = MessageDigest.getInstance("SHA-256").digest(salt + PASSWORD.toByteArray())
    private fun hkdf(key: ByteArray, purpose: String) = HKDF.deriveSecrets(key, "mailbox-$purpose-v1".toByteArray(), 32)
    private fun saltOf(saved: ByteArray) = ByteReader(saved).run { u8(); u8(); blob(); blob() }

    @Test
    @DisplayName("자모가 풀린 한글도 같은 비밀번호다")
    fun normalizesHangul() = runBlocking {
        lock.join()
        assertTrue(unlock(Normalizer.normalize(PASSWORD, Normalizer.Form.NFD)) is UnlockResult.Unlocked)
    }

    @Test
    @DisplayName("10번 틀리면 폰의 키와 파일도 사라지고, 맞는 비밀번호로도 열 수 없다")
    fun tenFailuresWipePhone() = runBlocking {
        lock.join()
        unlock()
        JdbcDb(world.dir.resolve("p.db")).use { it.run("CREATE TABLE t(x)") }
        repeat(9) {
            assertEquals(9 - it, (unlock("틀린 비밀번호") as UnlockResult.Wrong).remaining)
            world.now += 3_600_000
        }
        assertEquals(UnlockResult.Destroyed, unlock("틀린 비밀번호"))
        assertEquals(Lock.State.NEW, lock.state())
        Files.list(world.dir).use { files -> assertEquals(listOf("server"), files.map { it.fileName.toString() }.toList()) }
        // 새 초대로 다시 시작할 수 있다.
        lock.join()
        assertTrue(unlock() is UnlockResult.Unlocked)
    }

    @Test
    @DisplayName("틀린 시도의 응답이 끊겨 다시 보내도 한 번만 센다")
    fun lostAnswerCountsOnce() = runBlocking {
        lock.join()
        // 접속마다 Auth, Unlock 순서다. Unlock의 응답만 두 번 잃는다.
        faults += listOf(Fault.NONE, Fault.AFTER, Fault.NONE, Fault.AFTER)
        assertEquals(9, (unlock("틀린 비밀번호") as UnlockResult.Wrong).remaining)
        assertEquals(8, (unlock("틀린 비밀번호") as UnlockResult.Wrong).remaining)
    }

    @Test
    @DisplayName("가입 응답이 끊기면 앱을 다시 켜고 다른 비밀번호로도 이어서 가입할 수 있다")
    fun resumesJoin() = runBlocking {
        for (f in listOf(Fault.BEFORE, Fault.AFTER)) {
            val name = "r$f"
            val l = testLock(world.dir, name) { dial() }
            faults += f
            assertThrows<LinkLost> { runBlocking { l.join() } }
            val again = testLock(world.dir, name) { dial() }
            assertEquals(Lock.State.JOINING, again.state())
            again.resumeJoin("다른 비밀번호를 넣음".toCharArray())
            assertTrue(again.unlock(PASSWORD.toCharArray()) is UnlockResult.Wrong)
            assertTrue(again.unlock("다른 비밀번호를 넣음".toCharArray()) is UnlockResult.Unlocked)
        }
        assertEquals(2, world.core.members.list().size)
    }

    @Test
    @DisplayName("잘못된 초대로는 가입할 수 없고 폰에 흔적이 남지 않는다")
    fun badInvite() {
        assertThrows<AccessRefused> { runBlocking { lock.join(ServerInvite("test", ByteArray(32)), PASSWORD.toCharArray()) } }
        assertEquals(Lock.State.NEW, lock.state())
        assertFalse(Files.exists(world.dir.resolve("p.keys")))
    }

    @Test
    @DisplayName("원격 파기되면 없는 계정이라고 알리되 폰의 데이터를 멋대로 지우지 않는다")
    fun remoteRemoval() = runBlocking {
        val a = Phone(world, "a")
        a.connect()
        world.core.remove(a.member)
        assertThrows<LinkLost> { runBlocking { a.engine.sync(); a.engine.loadOlder(); a.engine.createInvite("b"); a.engine.sync() } }
        assertThrows<AccessRefused> { runBlocking { a.connect() } }
        assertEquals(UnlockResult.Missing, a.lock.unlock(PASSWORD.toCharArray()))
        assertEquals(Lock.State.READY, a.lock.state())
    }
}
