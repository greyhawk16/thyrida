package mailbox.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import mailbox.core.DeviceKeys
import mailbox.core.KeysBusy
import mailbox.core.KeysGone
import java.security.Key
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/**
 * 키 저장소는 다른 프로세스와 칩을 거치므로 잠시 답하지 않을 때가 있다. 몇 번 다시 해 보고, 키를 잃은 것과 구별해서 알린다.
 * @throws KeysGone 키가 없거나, 못 쓰게 됐거나, 키가 달라 풀리지 않으면
 * @throws KeysBusy 그 밖의 까닭으로 계속 안 되면
 */
internal fun <T> patiently(waits: LongArray = longArrayOf(200, 500, 1000, 2000), body: () -> T): T {
    var tries = 0
    while (true) {
        try {
            return body()
        } catch (e: KeysGone) {
            throw e
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw KeysGone(e)
        } catch (e: AEADBadTagException) {
            throw KeysGone(e)
        } catch (e: Exception) {
            if (tries == waits.size) throw KeysBusy(e)
            Thread.sleep(waits[tries++])
        }
    }
}

/**
 * 보안 칩 안에만 있는 키 세 개. 앱도 꺼낼 수 없다.
 * StrongBox(별도 칩)가 있으면 쓰고, 없으면 TEE(프로세서의 격리 영역)에 둔다.
 */
class KeystoreKeys(prefix: String = "mailbox") : DeviceKeys {
    private val signing = "$prefix-sign"
    private val mac = "$prefix-hmac"
    private val wrapping = "$prefix-wrap"
    private val store = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun exists() = store.containsAlias(wrapping)

    override fun create() = patiently {
        preferStrongBox(signing, KeyProperties.PURPOSE_SIGN, {
            setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            setDigests(KeyProperties.DIGEST_SHA256)
        }) { spec ->
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run { initialize(spec); generateKeyPair() }
        }
        preferStrongBox(mac, KeyProperties.PURPOSE_SIGN, { setKeySize(256) }) { spec ->
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, PROVIDER).run { init(spec); generateKey() }
        }
        preferStrongBox(wrapping, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT, {
            setKeySize(256)
            setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        }) { spec ->
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run { init(spec); generateKey() }
        }
    }

    private fun preferStrongBox(alias: String, purposes: Int, setUp: KeyGenParameterSpec.Builder.() -> Unit, generate: (KeyGenParameterSpec) -> Unit) {
        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(alias, purposes).apply(setUp).setIsStrongBoxBacked(strongBox).build()
        try {
            generate(spec(strongBox = true))
        } catch (_: StrongBoxUnavailableException) {
            generate(spec(strongBox = false))
        }
    }

    override fun destroy() = listOf(mac, wrapping, signing).forEach(store::deleteEntry)

    override val publicKey: ByteArray get() = patiently { store.getCertificate(signing).publicKey.encoded }

    override fun sign(data: ByteArray): ByteArray = patiently {
        Signature.getInstance("SHA256withECDSA").run {
            initSign(key(signing) as PrivateKey)
            update(data)
            sign()
        }
    }

    override fun hmac(data: ByteArray): ByteArray = patiently {
        Mac.getInstance("HmacSHA256").run {
            init(key(mac))
            doFinal(data)
        }
    }

    override fun wrap(plain: ByteArray): ByteArray = patiently {
        Cipher.getInstance(AES_GCM).run {
            init(Cipher.ENCRYPT_MODE, key(wrapping))
            iv + doFinal(plain)
        }
    }

    override fun unwrap(sealed: ByteArray): ByteArray = patiently {
        Cipher.getInstance(AES_GCM).run {
            init(Cipher.DECRYPT_MODE, key(wrapping), GCMParameterSpec(128, sealed, 0, IV_SIZE))
            doFinal(sealed, IV_SIZE, sealed.size - IV_SIZE)
        }
    }

    /** 키마다 실제로 어디에 있는지. [KeyProperties]의 `SECURITY_LEVEL_` 값이다. */
    fun securityLevels(): Map<String, Int> = mapOf(
        "sign" to KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).getKeySpec(key(signing), KeyInfo::class.java).securityLevel,
        "hmac" to secretLevel(mac),
        "wrap" to secretLevel(wrapping),
    )

    private fun secretLevel(alias: String): Int {
        val key = key(alias) as SecretKey
        return (SecretKeyFactory.getInstance(key.algorithm, PROVIDER).getKeySpec(key, KeyInfo::class.java) as KeyInfo).securityLevel
    }

    /** 키가 정말 없을 때만 null이 온다. 저장소가 답하지 않으면 예외가 난다. `containsAlias`는 둘을 구별하지 않는다. */
    private fun key(alias: String): Key = store.getKey(alias, null) ?: throw KeysGone()

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val AES_GCM = "AES/GCM/NoPadding"
        const val IV_SIZE = 12
    }
}
