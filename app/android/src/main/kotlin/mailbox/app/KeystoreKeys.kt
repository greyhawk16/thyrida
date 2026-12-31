package mailbox.app

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import mailbox.core.DeviceKeys
import mailbox.core.KeysBusy
import mailbox.core.KeysGone
import java.math.BigInteger
import java.security.Key
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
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
 * 보안 칩 안에만 있는 키. 앱도 꺼낼 수 없다.
 * StrongBox(별도 칩)가 있으면 쓰고, 없으면 TEE(프로세서의 격리 영역)에 둔다.
 * [strongBox]는 폰이 별도 칩이 있다고 알리는지다. 없다고 하면 청하지 않는다. 있다고 해도 안 되면 TEE로 간다.
 */
class KeystoreKeys(prefix: String = "mailbox", private val strongBox: Boolean = true) : DeviceKeys {
    private val agreement = "$prefix-agree"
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
        if (!strongBox) return generate(spec(strongBox = false))
        try {
            generate(spec(strongBox = true))
        } catch (_: StrongBoxUnavailableException) {
            generate(spec(strongBox = false))
        }
    }

    override fun destroy() = listOf(agreement, mac, wrapping, signing).forEach(store::deleteEntry)

    /**
     * 키 합의용 키를 만들고, 그것이 실제로 칩 안에 있는지 본다.
     * 이 연산을 모르는 옛 칩에서는 키 저장소가 소프트웨어로 대신 해 줄 수 있다. 그러면 키가 칩 밖에 있어 쓰지 않는다.
     * 별도 칩이 이 연산을 못 해 어떤 오류든 내면 TEE로 다시 해 본다. 끝내 만들지 못하면 못 하는 폰으로 본다.
     * 보안 수준을 묻는 데 답이 없는 것은 못 하는 것으로 읽지 않고 [KeysBusy]로 던진다.
     */
    override fun createAgreement(): Boolean {
        fun generate(strongBox: Boolean) {
            val spec = KeyGenParameterSpec.Builder(agreement, KeyProperties.PURPOSE_AGREE_KEY)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1")).setIsStrongBoxBacked(strongBox).build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run { initialize(spec); generateKeyPair() }
        }
        try {
            patiently {
                if (strongBox && runCatching { generate(strongBox = true) }.isSuccess) return@patiently
                generate(strongBox = false)
            }
        } catch (_: Exception) {
            destroyAgreement()
            return false
        }
        val level = patiently { privateLevel(agreement) }
        if (level == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT || level == KeyProperties.SECURITY_LEVEL_STRONGBOX) return true
        destroyAgreement()
        return false
    }

    override fun destroyAgreement() = store.deleteEntry(agreement)

    override fun agree(point: ByteArray): ByteArray = patiently {
        val params = (store.getCertificate(agreement)?.publicKey as? ECPublicKey ?: throw KeysGone()).params
        val peer = ECPoint(BigInteger(1, point.copyOfRange(0, 32)), BigInteger(1, point.copyOfRange(32, 64)))
        KeyAgreement.getInstance("ECDH", PROVIDER).run {
            init(key(agreement))
            doPhase(KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC).generatePublic(ECPublicKeySpec(peer, params)), true)
            generateSecret()
        }
    }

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

    /** 키마다 실제로 어디에 있는지. [KeyProperties]의 `SECURITY_LEVEL_` 값이다. 키 합의용 키는 있을 때만 넣는다. */
    fun securityLevels(): Map<String, Int> = mapOf(
        "sign" to privateLevel(signing),
        "hmac" to secretLevel(mac),
        "wrap" to secretLevel(wrapping),
    ) + if (store.containsAlias(agreement)) mapOf("agree" to privateLevel(agreement)) else emptyMap()

    private fun privateLevel(alias: String): Int =
        KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).getKeySpec(key(alias), KeyInfo::class.java).securityLevel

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
