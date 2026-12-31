package mailbox.app

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mailbox.core.AccessRefused
import mailbox.core.AtomicStateFile
import mailbox.core.Access
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.KeysGone
import mailbox.core.KtorLink
import mailbox.core.LinkListener
import mailbox.core.Lock
import mailbox.core.PasswordChange
import mailbox.core.UnlockResult
import mailbox.protocol.Id
import mailbox.protocol.ServerInvite
import mailbox.protocol.hex
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement

/**
 * 실제 폰에서 하는 시험. `app/android/phone-test.sh`로 돌린다.
 * 이 앱이 만든 키와 파일만 만들고 지운다. 폰의 다른 데이터에는 접근하지 않는다.
 */
@RunWith(AndroidJUnit4::class)
class PhoneTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val dir = File(instrumentation.targetContext.noBackupFilesDir, "trial").apply { deleteRecursively(); mkdirs() }
    private val phones = mutableListOf<TrialPhone>()

    private object Quiet : LinkListener {
        override fun onNewMail(mailbox: Id) = Unit
        override fun onClosed() = Unit
    }

    private inner class TrialPhone(name: String) {
        val keys = KeystoreKeys("trial-$name")
        val db = File(dir, "$name.db")
        val state = File(dir, "$name.lock")
        val lock = Lock(keys, AtomicStateFile(state), Argon2, { CipherDb.delete(db) }) { KtorLink.dial(it, Quiet) }

        init {
            keys.destroy()
            phones += this
        }

        suspend fun join() = lock.join(ServerInvite.decode(nextInvite()), PASSWORD.toCharArray())

        suspend fun unlock(): Access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
    }

    @After
    fun cleanUp() {
        phones.forEach { it.keys.destroy() }
        dir.deleteRecursively()
    }

    private fun report(line: String) =
        instrumentation.sendStatus(Activity.RESULT_FIRST_USER, Bundle().apply { putString("result", line) })

    private fun nextInvite(): String =
        synchronized(invites) { invites.removeAt(0) }

    private inline fun time(times: Int, body: () -> Unit): String {
        val ms = List(times) {
            val start = System.nanoTime()
            body()
            (System.nanoTime() - start) / 1e6
        }.sorted()
        return "중앙값 %.0f ms, 최소 %.0f, 최대 %.0f (%d번)".format(ms[times / 2], ms.first(), ms.last(), times)
    }

    @Test
    fun argon2MatchesReference() {
        // BouncyCastle 1.87로 계산한 값이다.
        val expected = "8abcb17e101127b1aef6ec3c5bbf75f716e00fb89082454b9b8e1a575fc852dd"
        assertEquals(expected, Argon2.argon2id("비밀번호 password".toByteArray(), "0123456789abcdef".toByteArray()).hex())
    }

    @Test
    fun databaseIsEncryptedAndDurable() {
        val file = File(dir, "db")
        val key = ByteArray(32) { it.toByte() }
        val secret = "평문으로 남으면 안 되는 글"
        CipherDb(file, key).use { db ->
            assertEquals("wal", db.pragma("journal_mode"))
            assertEquals("2", db.pragma("synchronous"))
            assertEquals("1", db.pragma("secure_delete"))
            db.run("CREATE TABLE t(id INTEGER PRIMARY KEY, b BLOB, s TEXT)")
            assertEquals(1L, db.insert("INSERT INTO t(b, s) VALUES(?, ?)", byteArrayOf(0, 1, -1), secret))
            assertThrows(IllegalStateException::class.java) {
                db.tx {
                    db.run("DELETE FROM t")
                    error("되돌리기")
                }
            }
            val found = db.query("SELECT s, b, NULL FROM t WHERE b = ?", byteArrayOf(0, 1, -1)) { Triple(it.text(0), it.blob(1), it.isNull(2)) }
            assertEquals(secret, found.single().first)
            assertArrayEquals(byteArrayOf(0, 1, -1), found.single().second)
            assertTrue(found.single().third)
            // 닫기 전에는 WAL에도 있다.
            dir.listFiles()!!.forEach { assertFalse(it.name, it.readBytes().toString(Charsets.ISO_8859_1).contains(secret.toByteArray().toString(Charsets.ISO_8859_1))) }
        }
        assertThrows(Exception::class.java) { CipherDb(file, ByteArray(32)).close() }
        CipherDb(file, key).use { assertEquals(1, it.query("SELECT id FROM t") { r -> r.long(0) }.size) }
    }

    private fun levelName(level: Int?) = when (level) {
        KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox"
        KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE"
        KeyProperties.SECURITY_LEVEL_SOFTWARE -> "소프트웨어"
        else -> "알 수 없음 ($level)"
    }

    /**
     * 잠금의 새 계산(version 3)을 이 폰이 할 수 있는지 본다. 못 해도 실패가 아니다. 그 폰은 예전 계산(version 2)으로 가입한다.
     * 확인하는 것: 키 합의용 키가 칩 안에 만들어지는지, 한 번에 걸리는 시간, 난수를 곱하는 소프트웨어 계산이 키 저장소 밖(앱 안)에서 도는지,
     * 그리고 폰이 답한 대로 가입하고 열리는지.
     */
    @Test
    fun blindedUnlock() = runBlocking {
        report("기기: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, 보안 패치 ${Build.VERSION.SECURITY_PATCH}")
        val strongBox = instrumentation.targetContext.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        report("폰이 알리는 별도 칩(StrongBox): " + if (strongBox) "있음" else "없음")
        val keys = KeystoreKeys("trial-agree", strongBox)
        keys.destroy()
        // securityLevels는 다른 키 셋도 읽는다. 없으면 KeysGone이다.
        keys.create()
        val able = keys.createAgreement()
        report("키 합의용 키: " + if (able) "칩 안에 만들어짐 (${levelName(keys.securityLevels()["agree"])})" else "만들지 못했거나 칩 밖에 있음. 이 폰은 예전 계산으로 가입한다")

        val soft = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val provider = KeyAgreement.getInstance("ECDH").apply { init(soft.private) }.provider.name
        report("소프트웨어 키 합의를 하는 곳: $provider")
        assertFalse(provider == "AndroidKeyStore")

        if (able) {
            fun fixed(n: BigInteger) = n.toByteArray().let { raw -> ByteArray(32).also { out -> for (i in 0 until minOf(32, raw.size)) out[31 - i] = raw[raw.size - 1 - i] } }
            val w = (soft.public as ECPublicKey).w
            val point = fixed(w.affineX) + fixed(w.affineY)
            val first = keys.agree(point)
            assertEquals(32, first.size)
            assertArrayEquals(first, keys.agree(point))
            report("칩의 키 합의 한 번: " + time(20) { keys.agree(point) })
        }
        keys.destroy()

        val phone = TrialPhone("blind")
        phone.join()
        report("가입한 계산 방법: version ${phone.lock.version()}" + (phone.keys.securityLevels()["agree"]?.let { " (키 합의용 키: ${levelName(it)})" } ?: ""))
        assertEquals(if (able) 3 else 2, phone.lock.version())
        phone.unlock()
        report("이 방법으로 잠금 풀기 전체: " + time(5) { phone.unlock() })
        // 두 번 계산한 것이 한 번이라도 다르면 unlock이 던져서 시험이 실패한다.
        report("이어서 30번 더 열기: " + time(30) { phone.unlock() })
    }

    @Test
    fun unlockTime() = runBlocking {
        val phone = TrialPhone("time")
        phone.join()
        val levels = phone.keys.securityLevels().mapValues { (_, level) ->
            when (level) {
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> "StrongBox"
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "TEE"
                KeyProperties.SECURITY_LEVEL_SOFTWARE -> "소프트웨어"
                else -> "알 수 없음 ($level)"
            }
        }
        report("기기: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, 보안 패치 ${Build.VERSION.SECURITY_PATCH}")
        report("키 위치: $levels")
        val data = ByteArray(32)
        report("Argon2id: " + time(10) { Argon2.argon2id(data, data.copyOf(16)) })
        report("보안 칩 HMAC: " + time(20) { phone.keys.hmac(data) })
        report("보안 칩 서명: " + time(20) { phone.keys.sign(data) })
        val sealed = phone.keys.wrap(ByteArray(200))
        report("보안 칩 복호화: " + time(20) { phone.keys.unwrap(sealed) })
        report("잠금 해제 전체 (USB로 이은 서버): " + time(10) { phone.unlock().forget() })
        val access = phone.unlock()
        access.databaseKey.use { CipherDb(phone.db, it) }.use { Engine(it, access, object : EngineEvents {}) }
        report("폰 DB 열기와 엔진 시작: " + time(10) {
            access.databaseKey.use { CipherDb(phone.db, it) }.use { Engine(it, access, object : EngineEvents {}) }
        })
    }

    @Test
    fun passwordChange() = runBlocking {
        val phone = TrialPhone("change")
        phone.join()
        val access = phone.unlock()
        val key = access.databaseKey.use { it.copyOf() }
        val next = "새로 정한 비밀번호"
        access.databaseKey.use { CipherDb(phone.db, it) }.use { db ->
            val engine = Engine(db, access, object : EngineEvents {})
            engine.connect(KtorLink.dial(access.url, engine))
            assertEquals(PasswordChange.WRONG, engine.changePassword("틀린 비밀번호".toCharArray(), next.toCharArray()))
            assertEquals(PasswordChange.CHANGED, engine.changePassword(PASSWORD.toCharArray(), next.toCharArray()))
            engine.disconnect()
        }
        assertTrue(phone.lock.unlock(PASSWORD.toCharArray()) is UnlockResult.Wrong)
        val opened = phone.lock.unlock(next.toCharArray()) as UnlockResult.Unlocked
        assertArrayEquals(key, opened.access.databaseKey.use { it.copyOf() })
    }

    @Test
    fun twoPeopleTalk() = runBlocking {
        val people = listOf("가", "나").map { name ->
            val phone = TrialPhone(if (name == "가") "a" else "b")
            phone.join()
            val access = phone.unlock()
            phone to Engine(access.databaseKey.use { CipherDb(phone.db, it) }, access, object : EngineEvents {}).also { it.connect(KtorLink.dial(access.url, it)) }
        }
        val (a, b) = people.map { it.second }
        b.acceptInvite(a.createInvite("나"), "가")
        // 새 메일이 왔다는 알림은 응답과 따로 오므로, 정해진 횟수가 아니라 결과가 나올 때까지 맞춘다.
        suspend fun until(done: suspend () -> Boolean) = withTimeout(20_000) {
            while (!done()) {
                a.sync()
                b.sync()
                delay(20)
            }
        }
        until { listOf(a, b).all { it.contacts().singleOrNull()?.connected == true } }
        val text = "실제 폰에서 보낸 메시지"
        val answer = "답장"
        val (toB, toA) = listOf(a, b).map { it.contacts().single().id }
        a.openConversation(toB)
        b.openConversation(toA)
        a.send(toB, text)
        until { b.history(toA).size == 1 }
        b.send(toA, answer)
        until { a.history(toB).size == 2 }
        assertEquals(listOf(text, answer), a.history(toB).map { it.text })
        assertEquals(listOf(text, answer), b.history(toA).map { it.text })
        a.disconnect()
        b.disconnect()
    }

    @Test
    fun tenFailuresDestroyEverything() = runBlocking {
        val phone = TrialPhone("destroy")
        phone.join()
        val access = phone.unlock()
        access.databaseKey.use { CipherDb(phone.db, it) }.use { Engine(it, access, object : EngineEvents {}) }
        assertTrue(phone.db.exists() && phone.state.exists() && phone.keys.exists())
        val oldState = phone.state.readBytes()

        var wrong = 0
        var waited = 0
        while (true) {
            when (val r = phone.lock.unlock("틀린 비밀번호 $wrong".toCharArray())) {
                is UnlockResult.Wrong -> {
                    wrong++
                    assertEquals(10 - wrong, r.remaining)
                    waited += r.waitSeconds
                    delay(r.waitSeconds * 1000L / SPEED + 50)
                }
                is UnlockResult.Wait -> delay(r.seconds * 1000L / SPEED + 50)
                UnlockResult.Destroyed -> break
                else -> error("$r")
            }
        }
        assertEquals(9, wrong)
        report("10번째에 파기됨. 실제 서버라면 기다리는 시간은 모두 ${waited / 60}분")

        assertEquals("남은 파일", emptyList<String>(), dir.list()!!.toList())
        assertFalse(phone.keys.exists())
        assertEquals(Lock.State.NEW, phone.lock.state())
        // 누가 파일을 미리 복사해 두었다가 되돌려 놓아도 키가 없어 열 수 없다.
        phone.state.writeBytes(oldState)
        assertThrows(KeysGone::class.java) { phone.lock.state() }
        Unit
    }

    /** 이미 쓴 초대로는 가입할 수 없고, 거절되면 폰에 키를 남기지 않는다. */
    @Test
    fun usedInviteIsRefused() = runBlocking {
        val invite = ServerInvite.decode(nextInvite())
        TrialPhone("first").lock.join(invite, PASSWORD.toCharArray())
        val second = TrialPhone("second")
        assertThrows(AccessRefused::class.java) { runBlocking { second.lock.join(invite, PASSWORD.toCharArray()) } }
        assertFalse(second.keys.exists())
    }

    private companion object {
        const val PASSWORD = "시험용 비밀번호 1234"

        /** `TrialServer`의 값과 같아야 한다. */
        const val SPEED = 200
        val invites: MutableList<String> by lazy {
            InstrumentationRegistry.getArguments().getString("invites")!!.split(",").toMutableList()
        }
    }
}
