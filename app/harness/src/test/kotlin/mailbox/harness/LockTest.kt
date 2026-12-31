package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.AccessRefused
import mailbox.core.AtomicStateFile
import mailbox.core.DeviceKeys
import mailbox.core.Passwords
import mailbox.core.Link
import mailbox.core.LinkLost
import mailbox.core.Lock
import mailbox.core.PasswordChange
import mailbox.core.Secret
import mailbox.core.StateFile
import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.ServerInvite
import mailbox.protocol.joinPayload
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

private const val NEW = "새로 정한 비밀번호"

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
        val challenges = mutableListOf<ByteArray>()
        val proofs = mutableListOf<ByteArray>()
        val lock = testLock(world.dir, "q", keys) {
            val link = dial()
            object : Link by link {
                override suspend fun request(req: Request): Response {
                    challenges += link.challenge
                    // 잠금은 응답을 받은 뒤 증명을 덮는다. 덮기 전의 값을 적어 둔다.
                    when (req) {
                        is Request.Join -> proofs += req.verifier.copyOf()
                        is Request.Unlock -> proofs += req.verifier.copyOf()
                        else -> Unit
                    }
                    return link.request(req).also { sent += req }
                }
            }
        }
        lock.join()
        assertTrue(lock.unlock(PASSWORD.toCharArray()) is UnlockResult.Unlocked)
        val stretched = stretched(Files.readAllBytes(world.dir.resolve("q.lock")).let(real::unwrap).let(::saltOf))
        val verifier = proofs.last()
        assertFalse(verifier.all { it.toInt() == 0 })
        assertTrue(seen.size >= 8)
        for (secret in listOf(stretched, verifier, hkdf(real.hmac(stretched), "verifier"))) {
            assertFalse(seen.any { String(secret, ISO_8859_1) in String(it, ISO_8859_1) })
        }
        // 가입 서명에는 원문 전체의 해시만 간다. 증명의 해시도, 가입한 연결의 서버 난수도 저장소를 지나지 않는다.
        assertEquals(listOf("Join", "Auth", "Unlock"), sent.map { it::class.simpleName })
        assertArrayEquals(verifier, proofs.first())
        assertTrue(seen.any { it.contentEquals(joinPayload(challenges.first(), real.publicKey, verifier)) })
        assertEquals(32, joinPayload(challenges.first(), real.publicKey, verifier).size)
        for (hidden in listOf(challenges.first(), MessageDigest.getInstance("SHA-256").digest(verifier))) {
            assertFalse(seen.any { String(hidden, ISO_8859_1) in String(it, ISO_8859_1) })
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
    @DisplayName("숫자 비밀번호로 가입하고 연다. 전각 숫자로 친 것은 정규화하는 길로 가서, 정규화한 결과가 같을 때만 열린다")
    fun digitPassword() = runBlocking {
        val digits = "48291506"
        val wide = "４８２９１５０６"
        lock.join(invite(), digits.toCharArray())
        assertTrue(unlock(digits) is UnlockResult.Unlocked)
        assertTrue(unlock("48291507") is UnlockResult.Wrong)
        assertEquals(Passwords.normalize(wide) == digits, unlock(wide) is UnlockResult.Unlocked)
        // 전각 숫자로 정한 비밀번호도 같은 길로 열린다.
        val other = testLock(world.dir, "wide") { dial() }
        other.join(invite(), wide.toCharArray())
        assertTrue(other.unlock(wide.toCharArray()) is UnlockResult.Unlocked)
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

    private suspend fun Phone.change() = engine.changePassword(PASSWORD.toCharArray(), NEW.toCharArray())
    private fun Phone.lockFile() = String(SoftKeys(world.dir.resolve("$name.keys")).unwrap(Files.readAllBytes(world.dir.resolve("$name.lock"))), ISO_8859_1)

    @Test
    @DisplayName("비밀번호를 바꾸면 새것으로만 열리고, 열쇠는 그대로이며, 예전 서버 조각은 디스크에 없다")
    fun changesPassword() = runBlocking {
        val a = Phone(world, "a")
        a.connect()
        val before = a.lockFile()
        val share = (world.core.members.unlock(a.member, Id(ByteArray(16)), proof(a, PASSWORD), world.now) as Response.Unlocked).share
        assertTrue(String(share, ISO_8859_1) in seats())
        assertEquals(PasswordChange.WRONG, a.engine.changePassword("틀린 비밀번호".toCharArray(), NEW.toCharArray()))
        assertEquals(before, a.lockFile())
        assertEquals(PasswordChange.CHANGED, a.change())
        assertFalse(String(share, ISO_8859_1) in seats())
        assertEquals(before.length, a.lockFile().length)
        // 열린 채로 다시 연결하고, 이어서 또 바꿀 수 있다.
        a.connect()
        assertEquals(PasswordChange.CHANGED, a.engine.changePassword(NEW.toCharArray(), "세 번째로 정한 비밀번호".toCharArray()))
        a.connect()
        val old = a.access.databaseKey.use { it.copyOf() }
        assertTrue(a.lock.unlock(PASSWORD.toCharArray()) is UnlockResult.Wrong)
        assertTrue(a.lock.unlock(NEW.toCharArray()) is UnlockResult.Wrong)
        val opened = a.lock.unlock("세 번째로 정한 비밀번호".toCharArray()) as UnlockResult.Unlocked
        assertArrayEquals(old, opened.access.databaseKey.use { it.copyOf() })
    }

    @Test
    @DisplayName("비밀번호를 바꾸다 연결이 끊기면 다시 연결할 때 어느 쪽인지 정해지고, 틀린 횟수가 쌓이지 않는다")
    fun lostChangeSettles() = runBlocking {
        for ((name, fault) in listOf("a" to Fault.BEFORE, "b" to Fault.AFTER)) {
            val p = Phone(world, name)
            p.connect()
            val size = p.lockFile().length
            p.fault = { fault }
            assertThrows<LinkLost> { runBlocking { p.change() } }
            // 다시 연결하는 중에도 계속 끊긴다. Auth는 되고 비밀번호의 응답을 잃는다.
            repeat(15) {
                val f = ArrayDeque(listOf(Fault.NONE, Fault.AFTER))
                p.fault = { f.removeFirstOrNull() ?: Fault.NONE }
                assertThrows<LinkLost> { runBlocking { p.connect() } }
            }
            p.fault = { Fault.NONE }
            p.connect()
            assertEquals(listOf(fault == Fault.AFTER), p.settled)
            assertEquals(size, p.lockFile().length)
            val (works, not) = if (fault == Fault.AFTER) NEW to PASSWORD else PASSWORD to NEW
            assertEquals(9, (p.lock.unlock(not.toCharArray()) as UnlockResult.Wrong).remaining)
            assertTrue(p.lock.unlock(works.toCharArray()) is UnlockResult.Unlocked)
        }
    }

    @Test
    @DisplayName("비밀번호를 바꾸는 어느 단계에서 앱이 죽어도 예전 것이나 새것 하나로 열린다")
    fun killedWhileChanging() = runBlocking {
        // 저장 두 번(함께 저장, 예전 것 지우기)과 서버 요청의 앞뒤에서 죽인다.
        for (at in Kill.entries) {
            val name = "k$at"
            val real = AtomicStateFile(world.dir.resolve("$name.lock").toFile())
            var writes = 0
            var changing = false
            val file = object : StateFile by real {
                override fun write(data: ByteArray) {
                    if (changing) {
                        writes++
                        if (at == Kill.BEFORE_BOTH && writes == 1 || at == Kill.BEFORE_CLEANUP && writes == 2) throw Killed()
                    }
                    real.write(data)
                    if (changing && at == Kill.AFTER_BOTH && writes == 1) throw Killed()
                }
            }
            val phone = Phone(world, name, file)
            phone.connect()
            changing = true
            if (at == Kill.BEFORE_COMMIT) phone.fault = { Fault.BEFORE }
            if (at == Kill.AFTER_COMMIT) phone.fault = { Fault.AFTER }
            val result = runCatching { phone.change() }
            assertEquals(at == Kill.BEFORE_CLEANUP, result.isSuccess, "$at")
            changing = false
            world.restartServer()

            val lock = testLock(world.dir, name) { dial() }
            val (works, not) = if (at >= Kill.AFTER_COMMIT) NEW to PASSWORD else PASSWORD to NEW
            val wrong = lock.unlock(not.toCharArray()) as UnlockResult.Wrong
            assertEquals(at != Kill.BEFORE_BOTH, wrong.changing, "$at")
            val opened = lock.unlock(works.toCharArray()) as UnlockResult.Unlocked
            assertArrayEquals(phone.access.databaseKey.use { it.copyOf() }, opened.access.databaseKey.use { it.copyOf() })
            assertFalse((lock.unlock(not.toCharArray()) as UnlockResult.Wrong).changing)
            // 다시 바꾸기 시작해도 된다.
            assertTrue(lock.unlock(works.toCharArray()) is UnlockResult.Unlocked)
        }
    }

    private enum class Kill { BEFORE_BOTH, AFTER_BOTH, BEFORE_COMMIT, AFTER_COMMIT, BEFORE_CLEANUP }
    private class Killed : Error()

    @Test
    @DisplayName("열쇠를 버린 뒤에는 비밀번호를 바꾸지 않는다")
    fun noChangeAfterForget() = runBlocking {
        val a = Phone(world, "a")
        a.connect()
        a.access.forget()
        assertTrue(runCatching { a.change() }.getOrNull() != PasswordChange.CHANGED)
        assertTrue(a.lock.unlock(PASSWORD.toCharArray()) is UnlockResult.Unlocked)
    }

    @Test
    @DisplayName("지금과 같은 비밀번호로는 바꾸지 않는다")
    fun samePasswordRefused() = runBlocking {
        val a = Phone(world, "a")
        a.connect()
        val before = a.lockFile()
        a.fault = { Fault.BEFORE }
        assertThrows<IllegalArgumentException> { runBlocking { a.engine.changePassword(PASSWORD.toCharArray(), PASSWORD.toCharArray()) } }
        a.fault = { Fault.NONE }
        assertEquals(before, a.lockFile())
        a.connect()
        assertTrue(a.lock.unlock(PASSWORD.toCharArray()) is UnlockResult.Unlocked)
    }

    private fun seats() = String(Files.readAllBytes(world.dir.resolve("server/seats.bin")), ISO_8859_1)
    private fun proof(p: Phone, password: String): ByteArray {
        val keys = SoftKeys(world.dir.resolve("${p.name}.keys"))
        val a = MessageDigest.getInstance("SHA-256").digest(saltOf(keys.unwrap(Files.readAllBytes(world.dir.resolve("${p.name}.lock")))) + password.toByteArray())
        return hkdf(hkdf(a + keys.hmac(hkdf(a, "keystore")), "device"), "verifier")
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
