package mailbox.harness

import mailbox.core.AtomicStateFile
import mailbox.core.DeviceKeys
import mailbox.core.KeysGone
import mailbox.core.Link
import mailbox.core.LinkListener
import mailbox.core.Lock
import mailbox.core.PasswordHash
import mailbox.core.StateFile
import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Android Keystore를 흉내 낸다. 키가 그냥 파일에 있으므로 시험에만 쓴다.
 * [agreement]가 false면 키 합의를 칩 안에서 하지 못하는 폰을 흉내 낸다.
 */
class SoftKeys(private val path: Path, private val agreement: Boolean = true) : DeviceKeys {
    private val agreeing: Path get() = path.resolveSibling("${path.fileName}.agree")

    private class Keys(val private: ByteArray, val public: ByteArray, val mac: ByteArray, val wrap: ByteArray)

    private val keys: Keys
        get() = ByteReader(Files.readAllBytes(path)).run { Keys(blob(), blob(), blob(), blob()) }

    override fun exists() = Files.exists(path)

    override fun create() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val r = SecureRandom()
        val w = ByteWriter().blob(pair.private.encoded).blob(pair.public.encoded)
        repeat(2) { w.blob(ByteArray(32).also(r::nextBytes)) }
        Files.write(path, w.done())
    }

    override fun destroy() {
        Files.deleteIfExists(path)
        Files.deleteIfExists(agreeing)
    }

    override fun createAgreement(): Boolean {
        if (!agreement) return false
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        Files.write(agreeing, pair.private.encoded)
        return true
    }

    override fun destroyAgreement() {
        Files.deleteIfExists(agreeing)
    }

    override fun agree(point: ByteArray): ByteArray {
        if (!Files.exists(agreeing)) throw KeysGone()
        val factory = KeyFactory.getInstance("EC")
        val private = factory.generatePrivate(PKCS8EncodedKeySpec(Files.readAllBytes(agreeing))) as ECPrivateKey
        val peer = ECPoint(BigInteger(1, point.copyOfRange(0, 32)), BigInteger(1, point.copyOfRange(32, 64)))
        return KeyAgreement.getInstance("ECDH").run {
            init(private)
            doPhase(factory.generatePublic(ECPublicKeySpec(peer, private.params)), true)
            generateSecret()
        }
    }

    override val publicKey: ByteArray get() = keys.public

    override fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(keys.private)))
        update(data)
        sign()
    }

    override fun hmac(data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(keys.mac, "HmacSHA256")) }.doFinal(data)

    override fun wrap(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.wrap, "AES")) }
        return c.iv + c.doFinal(plain)
    }

    override fun unwrap(sealed: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.wrap, "AES"), GCMParameterSpec(128, sealed, 0, 12))
        doFinal(sealed, 12, sealed.size - 12)
    }
}

/** 시험에서 쓰는 비밀번호. */
const val PASSWORD = "올바른 비밀번호"

object NoListener : LinkListener {
    override fun onNewMail(mailbox: Id) = Unit
    override fun onClosed() = Unit
}

/** 시험을 빨리 돌리려고 Argon2id 대신 SHA-256을 쓴 잠금. */
fun testLock(
    dir: Path,
    name: String,
    keys: DeviceKeys = SoftKeys(dir.resolve("$name.keys")),
    file: StateFile = AtomicStateFile(dir.resolve("$name.lock").toFile()),
    dial: suspend (String) -> Link,
) = Lock(
    keys = keys,
    file = file,
    hash = PasswordHash { password, salt -> MessageDigest.getInstance("SHA-256").digest(salt + password) },
    deleteDatabase = { listOf("", "-wal", "-shm").forEach { Files.deleteIfExists(dir.resolve("$name.db$it")) } },
    dial = dial,
)
