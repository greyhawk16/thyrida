package mailbox.app

import android.content.Intent
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mailbox.protocol.ByteReader
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.libsignal.protocol.kdf.HKDF
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * 잠금을 풀 때마다 같은 값이 쓰이는 것(솔트, 열쇠 저장소에 넘기는 해시, 돌아오는 HMAC)을 미리 계산해 알려 준다.
 * 이 계산도 메모리에 값을 남기므로, 부른 쪽은 폰을 껐다 켠 다음에 잰다. 계산 순서는 `Lock.stretch`와 같아야 한다.
 * version 3에서 열 때마다 바뀌는 값은 여기서 알 수 없다. 측정용 앱이 가려서 적은 `cache/blind`에서 읽는다. 앱에는 그 코드가 없다.
 */
@RunWith(AndroidJUnit4::class)
class LockValuesTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as MailboxApp

    @Test
    fun tell() {
        val typed = InstrumentationRegistry.getArguments().getString("typed")
        assumeTrue("손으로만 돌린다", typed != null)
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        runBlocking { withTimeout(3.minutes) { until { app.messenger.stage.value is Stage.Locked } } }
        val keys = KeystoreKeys()
        val r = ByteReader(keys.unwrap(File(app.noBackupFilesDir, "lock").readBytes()))
        val version = r.u8()
        assertTrue("version $version", version == 2 || version == 3)
        r.u8()
        r.blob()
        val salt = r.blob()
        // 숫자는 5를 민 것을 받는다.
        val password = typed!!.map { if (it in '0'..'9') '0' + (it - '0' + 5) % 10 else 'a' + (it - 'a' + 13) % 26 }.joinToString("").toByteArray()
        val a = Argon2.argon2id(password, salt)
        fun derive(key: ByteArray, purpose: String) = HKDF.deriveSecrets(key, "mailbox-$purpose-v1".toByteArray(), 32)
        val sent = derive(a, "keystore")
        val back = if (version == 2) {
            keys.hmac(sent)
        } else {
            // 마지막 줄의 마지막 값이 k·P의 x좌표다. 값마다 0xa5로 가려져 있다.
            val last = File(app.cacheDir, "blind").readLines().last().split(" ").last()
            last.chunked(2).map { (it.toInt(16) xor 0xa5).toByte() }.toByteArray()
        }
        val b = derive(a + back, "device")
        val said = listOf("salt-key" to salt, "argon-key" to a, "store-in-key" to sent, "store-out-key" to back, "device-key" to b, "verifier-key" to derive(b, "verifier"))
        instrumentation.sendStatus(0, Bundle().apply {
            for ((name, value) in said) putString(name, value.joinToString("") { "%02x".format(it) })
            putString("version", "$version")
            putString("stage", "values")
        })
    }
}
