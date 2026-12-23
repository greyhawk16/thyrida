package mailbox.app

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec

/**
 * 이 폰을 앱 밖에서 들여다볼 수 있는 상태인지 본다. 실수와 가벼운 접근을 막는 용도다.
 * 루트 권한이 있으면 이 검사도 고칠 수 있으므로, 여기에 기대어 다른 보호를 빼면 안 된다.
 */
object DeviceCheck {
    /** 시험용 빌드는 adb로 시험하므로 보지 않는다. */
    private val off = BuildConfig.BUILD_TYPE == "trial"

    /** 컴퓨터가 화면의 글을 읽거나 대신 누를 수 있다. */
    fun debugging(context: Context) = !off && DEBUGGING.any { name ->
        runCatching { Settings.Global.getInt(context.contentResolver, name, 0) != 0 }.getOrDefault(false)
    }

    val DEBUGGING = listOf(Settings.Global.ADB_ENABLED, "adb_wifi_enabled")

    /** 오래 걸리므로 화면 스레드에서 부르지 않는다. 알 수 없으면 false. */
    fun rooted() = !off && (Build.TAGS.orEmpty().contains("test-keys") || SU.any { File(it).exists() } || bootloaderOpen())

    /** 보안 칩이 서명한 기록에서 부트로더가 풀렸는지, 시스템이 검증됐는지 읽는다. */
    private fun bootloaderOpen() = runCatching {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
                initialize(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256).setAttestationChallenge(ByteArray(16)).build(),
                )
                generateKeyPair()
            }
            isOpen((store.getCertificate(ALIAS) as X509Certificate).getExtensionValue(ATTESTATION))
        } finally {
            store.deleteEntry(ALIAS)
        }
    }.getOrDefault(false)

    /**
     * RootOfTrust는 [704] { SEQUENCE { 부트 키 32바이트, deviceLocked BOOLEAN, verifiedBootState ENUMERATED, … } }다.
     * 다른 키로 서명한 시스템을 잠근 채 쓰는 것(1)은 정상으로 본다.
     */
    internal fun isOpen(extension: ByteArray?): Boolean {
        val data = extension ?: return false
        val at = (0..data.size - ROOT.size - 44).firstOrNull { i -> ROOT.indices.all { data[i + it] == ROOT[it] } } ?: return false
        // 태그 3바이트, 길이 1, SEQUENCE와 길이 2, OCTET STRING과 길이 2, 키 32, BOOLEAN과 길이 2.
        val key = at + ROOT.size + 3
        if (data[key] != 4.toByte() || data[key + 1] != 32.toByte()) return false
        val locked = data[key + 36] != 0.toByte()
        val state = data[key + 39].toInt()
        return !locked || state >= 2
    }

    private const val ALIAS = "mailbox-check"
    private const val ATTESTATION = "1.3.6.1.4.1.11129.2.1.17"
    private val ROOT = byteArrayOf(0xBF.toByte(), 0x85.toByte(), 0x40)
    private val SU = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/system_ext/bin/su", "/vendor/bin/su", "/product/bin/su",
        "/data/adb/magisk", "/data/adb/ksu", "/data/local/bin/su", "/data/local/xbin/su", "/debug_ramdisk/su",
    )
}
