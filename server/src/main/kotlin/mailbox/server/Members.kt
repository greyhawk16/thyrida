package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Response
import mailbox.protocol.hex
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.sql.Connection
import java.util.concurrent.TimeUnit
import kotlin.io.path.name

internal fun verifySignature(deviceKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean = runCatching {
    Signature.getInstance("SHA256withECDSA").run {
        initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(deviceKey)))
        update(data)
        verify(signature)
    }
}.getOrDefault(false)

private const val INVITE_TABLE = "CREATE TABLE IF NOT EXISTS invite(hash BLOB PRIMARY KEY, expires INTEGER NOT NULL) WITHOUT ROWID"

private fun Connection.addInvite(now: Long, secret: ByteArray = randomBytes(Limits.INVITE_SECRET)): ByteArray {
    run("INSERT INTO invite VALUES(?, ?)", sha256(secret), now + TimeUnit.DAYS.toMillis(1))
    return secret
}

/**
 * 서버가 돌고 있을 때 다른 프로세스에서 초대를 만든다.
 * [Members]를 열면 가입 중인 파일을 끊긴 것으로 보고 지울 수 있어, DB만 연다.
 */
fun createInvite(dir: Path, now: Long, secret: ByteArray = randomBytes(Limits.INVITE_SECRET)): ByteArray {
    Files.createDirectories(dir)
    return openSqlite(dir.resolve("members.db")).use {
        it.run(INVITE_TABLE)
        it.addInvite(now, secret)
    }
}

/** 서버가 돌고 있을 때 다른 프로세스에서 가입자 번호를 읽는다. */
fun listMembers(dir: Path): List<Id> {
    if (!Files.exists(dir.resolve("members.db"))) return emptyList()
    return openSqlite(dir.resolve("members.db")).use { db -> db.query("SELECT id FROM member") { Id(it.getBytes(1)) } }
}

/**
 * 가입자. DB에는 무작위 번호와 기기 공개키, 쓰지 않은 초대만 둔다.
 * 지웠을 때 남으면 안 되는 서버 조각과 보관함은 가입자마다 별도 파일에 있다.
 */
class Members(
    dir: Path,
    private val hook: (VaultStep) -> Unit,
    private val destroyHook: (DestroyStep) -> Unit = {},
) : AutoCloseable {
    private val vaultDir = Files.createDirectories(dir.resolve("vaults"))
    private val lockDir = Files.createDirectories(dir.resolve("locks"))
    private val db: Connection = openSqlite(dir.resolve("members.db"))
    private val open = HashMap<Id, VaultFile>()
    private val waits = Waits()

    init {
        db.run("CREATE TABLE IF NOT EXISTS member(id BLOB PRIMARY KEY, device_key BLOB NOT NULL UNIQUE) WITHOUT ROWID")
        db.run(INVITE_TABLE)
        finishInterrupted()
    }

    private fun lock(id: Id) = LockFile(lockDir.resolve("${id.bytes.hex()}.lock"))

    /** 파기나 가입 도중에 꺼졌으면 마저 정리한다. */
    private fun finishInterrupted() {
        for (id in list()) {
            val lock = lock(id)
            if (!lock.exists() || lock.isDestroyed()) remove(id)
        }
        val known = list().map { it.bytes.hex() }.toSet()
        for (d in listOf(lockDir, vaultDir)) {
            Files.list(d).use { it.toList() }.filter { it.name.substringBefore('.') !in known }.forEach(::destroyFile)
        }
    }

    @Synchronized
    fun invite(now: Long): ByteArray = db.addInvite(now)

    /** 아직 쓰지 않은 초대의 해시. */
    @Synchronized
    fun openInvites(now: Long): List<ByteArray> = db.query("SELECT hash FROM invite WHERE expires > ?", now) { it.getBytes(1) }

    @Synchronized
    fun expireInvites(now: Long) {
        db.run("DELETE FROM invite WHERE expires <= ?", now)
    }

    /**
     * 가입자 번호와 서버 조각을 준다. 초대가 맞지 않으면 null.
     *
     * 초대를 쓴 뒤 응답이 끊기면 같은 기기 키로 다시 온다. 아직 잠금을 푼 적이 없으면 잃을 것이
     * 없으므로 확인용 값을 새로 받는다. 한 번이라도 풀었으면 이 길로는 바꿀 수 없다.
     */
    @Synchronized
    fun join(invite: ByteArray, deviceKey: ByteArray, verifier: ByteArray, now: Long): Pair<Id, ByteArray>? {
        val known = db.query("SELECT id FROM member WHERE device_key = ?", deviceKey) { Id(it.getBytes(1)) }.firstOrNull()
        if (known != null) {
            val lock = lock(known)
            if (lock.counter().activated) return null
            val share = randomBytes(Limits.SHARE)
            lock.replace(share, sha256(verifier))
            return known to share
        } else {
            val valid = db.query("SELECT 1 FROM invite WHERE hash = ? AND expires > ?", sha256(invite), now) { }.isNotEmpty()
            if (!valid || list().size >= Limits.MAX_MEMBERS) return null
        }
        val id = Id(randomBytes(Limits.MEMBER_ID))
        val share = randomBytes(Limits.SHARE)
        VaultFile.create(vaultDir, id.bytes.hex())
        lock(id).create(share, sha256(verifier))
        db.autoCommit = false
        try {
            db.run("INSERT INTO member VALUES(?, ?)", id.bytes, deviceKey)
            db.run("DELETE FROM invite WHERE hash = ?", sha256(invite))
            db.commit()
        } finally {
            db.autoCommit = true
        }
        return id to share
    }

    @Synchronized
    fun contains(member: Id): Boolean = db.query("SELECT 1 FROM member WHERE id = ?", member.bytes) { }.isNotEmpty()

    /** 내보낸 가입자의 번호가 WAL 파일에 남지 않도록 비운다. */
    @Synchronized
    fun truncateWal() {
        db.query("PRAGMA wal_checkpoint(TRUNCATE)") { }
    }

    @Synchronized
    fun list(): List<Id> = db.query("SELECT id FROM member") { Id(it.getBytes(1)) }

    @Synchronized
    fun verify(member: Id, payload: ByteArray, signature: ByteArray): Boolean {
        val key = db.query("SELECT device_key FROM member WHERE id = ?", member.bytes) { it.getBytes(1) }.firstOrNull() ?: return false
        return verifySignature(key, payload, signature)
    }

    /**
     * 비밀번호 확인. 틀린 횟수를 먼저 올려 디스크에 확정한 뒤에 비교한다.
     * 거꾸로 하면 비교 직후 전원을 끊어 횟수를 늘리지 않고 대입할 수 있다.
     */
    @Synchronized
    fun unlock(member: Id, attempt: Id, verifier: ByteArray, now: Long): Response {
        val lock = lock(member)
        val before = lock.counter()
        val correct = MessageDigest.isEqual(sha256(verifier), lock.verifierHash())
        // 번호만 비교하면 같은 번호에 다른 비밀번호를 실어 무한정 시도할 수 있다.
        val stamp = sha256(attempt.bytes, verifier)
        if (stamp.contentEquals(before.lastAttempt) && !correct) {
            return Response.WrongPassword(Limits.MAX_FAILURES - before.failures, waits.left(member, now))
        }
        waits.left(member, now).let { if (it > 0) return Response.TooSoon(it) }

        val failures = before.failures + 1
        lock.write(LockFile.Counter(failures, before.activated, destroyed = false, stamp))
        if (correct) {
            lock.write(LockFile.Counter(0, activated = true, destroyed = false, stamp))
            waits.clear(member)
            return Response.Unlocked(lock.share())
        }
        if (failures >= Limits.MAX_FAILURES) {
            remove(member)
            return Response.Destroyed
        }
        return Response.WrongPassword(Limits.MAX_FAILURES - failures, waits.failed(member, failures, now))
    }

    @Synchronized
    fun vault(member: Id): VaultFile = open.getOrPut(member) { VaultFile.open(vaultDir, member.bytes.hex(), hook) }

    /** 영구 파기. 서버 조각을 가장 먼저 없앤다. 도중에 꺼지면 다음에 켤 때 마저 지운다. */
    @Synchronized
    fun remove(member: Id) {
        val lock = lock(member)
        if (lock.exists()) {
            lock.write(LockFile.Counter(Limits.MAX_FAILURES, activated = true, destroyed = true, ByteArray(32)))
            destroyHook(DestroyStep.MARKED)
            lock.wipeShare()
            destroyHook(DestroyStep.SHARE_WIPED)
            lock.delete()
            destroyHook(DestroyStep.SHARE_DELETED)
        }
        open.remove(member)?.close()
        VaultFile.destroy(vaultDir, member.bytes.hex())
        destroyHook(DestroyStep.VAULT_DELETED)
        db.run("DELETE FROM member WHERE id = ?", member.bytes)
        waits.clear(member)
        destroyHook(DestroyStep.DONE)
    }

    @Synchronized
    override fun close() {
        open.values.forEach { it.close() }
        db.close()
    }
}
