package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Response
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.sql.Connection
import java.util.concurrent.TimeUnit
import kotlin.random.asKotlinRandom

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
    return openShared(dir.resolve("members.db")).use {
        it.run(INVITE_TABLE)
        it.addInvite(now, secret)
    }
}

/** 서버가 돌고 있을 때 다른 프로세스에서 가입자 번호를 읽는다. */
fun listMembers(dir: Path): List<Id> {
    if (!Files.exists(dir.resolve("members.db"))) return emptyList()
    return openShared(dir.resolve("members.db")).use { db -> db.query("SELECT id FROM account") { Id(it.getBytes(1)) } }
}

/**
 * 가입자. DB에는 무작위 번호와 기기 공개키, 자리 번호, 쓰지 않은 초대만 둔다.
 * 지웠을 때 남으면 안 되는 서버 조각과 보관함은 [Seats]의 자기 자리에 있다.
 */
class Members(
    dir: Path,
    private val hook: (VaultStep) -> Unit,
    private val destroyHook: (DestroyStep) -> Unit = {},
    capacity: Int = Limits.MAX_MEMBERS,
    fill: Boolean = true,
) : AutoCloseable {
    private val path = dir.resolve("members.db")
    private val db: Connection = openSqlite(path)
    private val seats = Seats(dir.resolve("seats.bin"), capacity)
    private val album = Album(dir.resolve("photos.bin"), seats.count, fill)
    private val groups = GroupVaults(dir.resolve("groups.bin"), seats.count, fill)
    private val open = HashMap<Id, VaultFile>()
    private val openGroups = HashMap<Id, VaultFile>()
    private val waits = Waits()

    init {
        db.run("CREATE TABLE IF NOT EXISTS account(id BLOB PRIMARY KEY, device_key BLOB NOT NULL UNIQUE, seat INTEGER NOT NULL UNIQUE) WITHOUT ROWID")
        db.run(INVITE_TABLE)
        moveOldFiles(dir, db, seats)
        finishInterrupted()
    }

    private fun seat(id: Id) = db.query("SELECT seat FROM account WHERE id = ?", id.bytes) { it.getInt(1) }.single()
    private fun lock(id: Id) = seats.lock(seat(id))
    private fun freeSeats() = (0 until seats.count) - db.query("SELECT seat FROM account") { it.getInt(1) }.toSet()

    /** 파기나 가입 도중에 꺼졌으면 마저 정리한다. */
    private fun finishInterrupted() {
        for (id in list()) if (lock(id).isDestroyed()) remove(id)
        for (seat in freeSeats()) if (seats.lock(seat).isUsed()) {
            album.wipe(seat)
            groups.wipe(seat)
            seats.wipe(seat)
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
        val known = db.query("SELECT id FROM account WHERE device_key = ?", deviceKey) { Id(it.getBytes(1)) }.firstOrNull()
        if (known != null) {
            val lock = lock(known)
            if (lock.counter().activated) return null
            val share = randomBytes(Limits.SHARE)
            lock.replace(share, sha256(verifier))
            return known to share
        } else {
            val valid = db.query("SELECT 1 FROM invite WHERE hash = ? AND expires > ?", sha256(invite), now) { }.isNotEmpty()
            if (!valid) return null
        }
        val seat = freeSeats().ifEmpty { return null }.random(random.asKotlinRandom())
        val id = Id(randomBytes(Limits.MEMBER_ID))
        val share = randomBytes(Limits.SHARE)
        // 빈 자리의 두 보관함은 이미 무작위 값이라 따로 만들지 않는다.
        seats.lock(seat).create(share, sha256(verifier))
        db.transaction {
            db.run("INSERT INTO account VALUES(?, ?, ?)", id.bytes, deviceKey, seat)
            db.run("DELETE FROM invite WHERE hash = ?", sha256(invite))
        }
        return id to share
    }

    @Synchronized
    fun contains(member: Id): Boolean = db.query("SELECT 1 FROM account WHERE id = ?", member.bytes) { }.isNotEmpty()

    /** 내보낸 가입자의 번호와 쓴 초대가 저널에 남지 않게 한다. */
    @Synchronized
    fun scrub() = db.scrubJournal(path)

    @Synchronized
    fun list(): List<Id> = db.query("SELECT id FROM account") { Id(it.getBytes(1)) }

    @Synchronized
    fun verify(member: Id, payload: ByteArray, signature: ByteArray): Boolean {
        val key = db.query("SELECT device_key FROM account WHERE id = ?", member.bytes) { it.getBytes(1) }.firstOrNull() ?: return false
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

    /**
     * 잠금을 푼 연결에서만 부른다. 그 연결은 이미 [verifier]를 증명했으므로 틀린 횟수를 세지 않는다.
     * 다른 값으로 바뀐 뒤에 온 늦은 요청이면 false.
     */
    @Synchronized
    fun changePassword(member: Id, verifier: ByteArray, next: ByteArray, share: ByteArray): Boolean {
        val lock = lock(member)
        if (!MessageDigest.isEqual(sha256(verifier), lock.verifierHash())) return false
        lock.replace(share, sha256(next))
        return true
    }

    @Synchronized
    fun vault(member: Id): VaultFile = open.getOrPut(member) {
        val seat = seat(member)
        VaultFile(seats.vault(seat), seats.journal(seat), hook)
    }

    /** 그룹용 보관함. 1:1용과 표식과 사본이 따로다. */
    @Synchronized
    fun groupVault(member: Id): VaultFile = openGroups.getOrPut(member) {
        val seat = seat(member)
        VaultFile(groups.vault(seat), groups.journal(seat), hook, Limits.GROUP_SLOT_COUNT)
    }

    /** 조각이 하나라도 없으면 아무것도 쓰지 않고 false. */
    @Synchronized
    fun keepPhoto(member: Id, slots: List<Int>, key: ByteArray, chunk: (Int) -> ByteArray?): Boolean {
        val data = slots.indices.map { chunk(it) ?: return false }
        album.keep(seat(member), slots, key) { data[it] }
        return true
    }

    @Synchronized
    fun photo(member: Id, slot: Int): ByteArray = album.read(seat(member), slot)

    @Synchronized
    fun wipePhotos(member: Id, slots: List<Int>) = album.wipe(seat(member), slots)

    /** 영구 파기. 서버 조각을 가장 먼저 없앤다. 도중에 꺼지면 다음에 켤 때 마저 지운다. */
    @Synchronized
    fun remove(member: Id) {
        if (!contains(member)) return
        val seat = seat(member)
        val lock = seats.lock(seat)
        lock.write(LockFile.Counter(Limits.MAX_FAILURES, activated = true, destroyed = true, ByteArray(32)))
        destroyHook(DestroyStep.MARKED)
        lock.wipeShare()
        destroyHook(DestroyStep.SHARE_WIPED)
        open.remove(member)?.close()
        openGroups.remove(member)?.close()
        seats.vault(seat).wipe()
        seats.journal(seat).wipe()
        groups.wipe(seat)
        album.wipe(seat)
        destroyHook(DestroyStep.VAULT_WIPED)
        db.run("DELETE FROM account WHERE id = ?", member.bytes)
        waits.clear(member)
        destroyHook(DestroyStep.MEMBER_DELETED)
        lock.wipe()
        scrub()
        destroyHook(DestroyStep.DONE)
    }

    @Synchronized
    override fun close() {
        open.values.forEach { it.close() }
        openGroups.values.forEach { it.close() }
        db.close()
        album.close()
        groups.close()
        seats.close()
    }
}
