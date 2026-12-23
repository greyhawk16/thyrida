package mailbox.harness

import mailbox.core.DeviceSigner
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/** Android Keystore의 P-256 서명 키를 흉내 낸다. */
class DeviceKey(private val pair: KeyPair) : DeviceSigner {
    val publicKey: ByteArray get() = pair.public.encoded

    override fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(pair.private)
        update(data)
        sign()
    }

    fun save(path: Path) {
        Files.write(path.resolveSibling("${path.fileName}.pub"), pair.public.encoded)
        Files.write(path, pair.private.encoded)
    }

    companion object {
        fun generate() = DeviceKey(KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair())

        fun load(path: Path): DeviceKey {
            val f = KeyFactory.getInstance("EC")
            return DeviceKey(
                KeyPair(
                    f.generatePublic(X509EncodedKeySpec(Files.readAllBytes(path.resolveSibling("${path.fileName}.pub")))),
                    f.generatePrivate(PKCS8EncodedKeySpec(Files.readAllBytes(path))),
                ),
            )
        }
    }
}
