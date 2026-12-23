package mailbox.server

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.util.concurrent.TimeUnit

/**
 * 서버가 처음 켤 때 스스로 만드는 인증서. 앱은 초대로 받은 지문과 같은지만 보므로 이름과 발급자는 쓰지 않는다.
 * 바꾸면 모든 앱이 접속하지 못하므로 다시 만들지 않는다.
 */
class Tls private constructor(val store: KeyStore) {
    val fingerprint: ByteArray = sha256(store.getCertificate(ALIAS).encoded)

    companion object {
        const val ALIAS = "server"

        /** 파일은 소유자만 읽는다. 저장 형식이 요구할 뿐 비밀이 아니다. */
        val PASSWORD get() = "mailbox".toCharArray()

        /** 여러 프로세스가 함께 불러도 먼저 만든 것을 쓴다. */
        fun open(dir: Path): Tls {
            val file = dir.resolve("tls.p12")
            if (!Files.exists(file)) create(dir, file)
            return Tls(Files.newInputStream(file).use { input -> KeyStore.getInstance("PKCS12").apply { load(input, PASSWORD) } })
        }

        private fun create(dir: Path, file: Path) {
            Files.createDirectories(dir)
            val made = Files.createTempDirectory(dir, "tls", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            val draft = made.resolve("tls.p12")
            // Java에는 인증서를 만드는 공개 API가 없어 함께 들어 있는 keytool을 쓴다.
            val run = ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias", ALIAS, "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=server", "-validity", "36500", "-storetype", "PKCS12",
                "-keystore", draft.toString(), "-storepass", String(PASSWORD),
            ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            check(run.waitFor(30, TimeUnit.SECONDS) && run.exitValue() == 0) { "keytool failed" }
            Files.setPosixFilePermissions(draft, PosixFilePermissions.fromString("rw-------"))
            try {
                if (!Files.exists(file)) Files.move(draft, file, ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(draft)
                Files.delete(made)
            }
            syncDir(dir)
        }
    }
}
