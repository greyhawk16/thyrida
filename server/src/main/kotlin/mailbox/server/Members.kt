package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.authPayload
import mailbox.protocol.hex
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.sql.Connection

/**
 * 가입자의 무작위 번호와 기기 공개키, 그리고 보관함 파일.
 * 초대, 비밀번호 확인, 서버 조각은 1b에서 붙인다.
 */
class Members(private val dir: Path, private val hook: (VaultStep) -> Unit) : AutoCloseable {
    private val vaultDir = Files.createDirectories(dir.resolve("vaults"))
    private val db: Connection = openSqlite(dir.resolve("members.db"))
    private val open = HashMap<Id, VaultFile>()

    init {
        db.run("CREATE TABLE IF NOT EXISTS member(id BLOB PRIMARY KEY, device_key BLOB NOT NULL UNIQUE) WITHOUT ROWID")
    }

    /** 같은 공개키로 다시 부르면 같은 번호를 준다. 응답이 끊겨 다시 요청해도 안전하다. */
    @Synchronized
    fun add(deviceKey: ByteArray): Id {
        parseKey(deviceKey)
        db.query("SELECT id FROM member WHERE device_key = ?", deviceKey) { Id(it.getBytes(1)) }.firstOrNull()?.let { return it }
        val id = Id(randomBytes(Limits.MEMBER_ID))
        VaultFile.create(vaultDir, id.hex())
        db.run("INSERT INTO member VALUES(?, ?)", id.bytes, deviceKey)
        return id
    }

    @Synchronized
    fun list(): List<Id> = db.query("SELECT id FROM member") { Id(it.getBytes(1)) }

    @Synchronized
    fun verify(member: Id, challenge: ByteArray, signature: ByteArray): Boolean {
        val key = db.query("SELECT device_key FROM member WHERE id = ?", member.bytes) { it.getBytes(1) }.firstOrNull() ?: return false
        return runCatching {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(parseKey(key))
                update(authPayload(challenge, member))
                verify(signature)
            }
        }.getOrDefault(false)
    }

    @Synchronized
    fun vault(member: Id): VaultFile = open.getOrPut(member) { VaultFile.open(vaultDir, member.hex(), hook) }

    /** 보관함을 먼저 덮어쓴다. 도중에 끊기면 가입자가 남아 있으므로 다시 실행하면 된다. */
    @Synchronized
    fun remove(member: Id) {
        open.remove(member)?.close()
        VaultFile.destroy(vaultDir, member.hex())
        db.run("DELETE FROM member WHERE id = ?", member.bytes)
    }

    @Synchronized
    override fun close() {
        open.values.forEach { it.close() }
        db.close()
    }

    private fun Id.hex() = bytes.hex()

    private fun parseKey(der: ByteArray): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
}
