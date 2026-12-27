package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import java.util.concurrent.TimeUnit

internal class Peer(
    val id: Long,
    val myMailbox: Id,
    val myKey: ByteArray,
    val mailbox: Id?,
    val key: ByteArray?,
    val name: String,
    val verified: Boolean,
    val burn: Boolean,
    val burnRev: Long,
    /** 상대가 아직 확인하지 않은 설정 변경의 고유 번호. */
    val settingId: Id?,
    val settingSentAt: Long?,
    /** 상대가 burn-after-read를 껐고, 사용자가 아직 확인하지 않았다. */
    val burnStopped: Boolean,
    /** 사진을 7일만 남기는 설정. 둘이 따로 켜고, 하나라도 켜져 있으면 두 사람의 사진에 모두 적용한다. */
    val photoWeek: Boolean,
    val photoRev: Long,
    val photoWeekByPeer: Boolean,
    val photoPeerRev: Long,
)

internal enum class InviteState { OFFERED, JOINED, WAITING, GREETED, DONE }

internal class InviteRow(
    val id: Long,
    val state: InviteState,
    val secret: ByteArray,
    val created: Long,
    /** 문구로 받은 초대면 없다. */
    val fingerprint: ByteArray?,
    val phrase: ByteArray?,
    val contact: Long?,
    val helloHash: ByteArray?,
    val name: String,
)

internal class Outgoing(val id: Long, val mailbox: Id, val body: ByteArray)

/** 폰 DB의 표와 읽고 쓰는 함수. 대화 내용은 어떤 표에도 넣지 않는다. */
internal class LocalStore(val db: Db, val vaultKey: Secret) {
    val identity: IdentityKeyPair
    val registrationId: Int

    init {
        db.tx {
            SCHEMA.forEach { db.run(it) }
            addColumn("invite", "phrase", "BLOB")
            addColumn("contact", "burn_stopped", "INTEGER NOT NULL DEFAULT 0")
            for (name in listOf("photo_week", "photo_rev", "photo_peer", "photo_peer_rev")) addColumn("contact", name, "INTEGER NOT NULL DEFAULT 0")
            if (meta("identity") == null) {
                setMeta("identity", IdentityKeyPair.generate().serialize())
                setMeta("registration", (1 + random.nextInt(16380)).toString().toByteArray())
            }
        }
        identity = IdentityKeyPair(meta("identity"))
        registrationId = String(meta("registration")!!).toInt()
    }

    /** 예전 버전이 만든 표에 열을 더한다. */
    private fun addColumn(table: String, name: String, type: String) {
        if (db.query("SELECT 1 FROM pragma_table_info('$table') WHERE name = '$name'") { }.isEmpty()) {
            db.run("ALTER TABLE $table ADD COLUMN $name $type")
        }
    }

    fun meta(key: String): ByteArray? = db.query("SELECT v FROM meta WHERE k = ?", key) { it.blob(0) }.firstOrNull()

    fun setMeta(key: String, value: ByteArray?) =
        if (value == null) db.run("DELETE FROM meta WHERE k = ?", key) else db.run("INSERT OR REPLACE INTO meta VALUES(?, ?)", key, value)

    // 연락처

    fun peers(): List<Peer> = selectPeers("")
    fun peer(id: Long): Peer? = selectPeers("WHERE id = ?", id).firstOrNull()

    private fun selectPeers(where: String, vararg args: Any?) = db.query(
        """SELECT id, my_mailbox, my_key, mailbox, key, name, verified, burn, burn_rev, setting_id, setting_sent_at, burn_stopped,
             photo_week, photo_rev, photo_peer, photo_peer_rev
           FROM contact $where ORDER BY id""",
        *args,
    ) {
        Peer(
            it.long(0), Id(it.blob(1)), it.blob(2),
            if (it.isNull(3)) null else Id(it.blob(3)), if (it.isNull(4)) null else it.blob(4),
            it.text(5), it.long(6) != 0L, it.long(7) != 0L, it.long(8),
            if (it.isNull(9)) null else Id(it.blob(9)), if (it.isNull(10)) null else it.long(10), it.long(11) != 0L, 
            it.long(12) != 0L, it.long(13), it.long(14) != 0L, it.long(15),
        )
    }

    fun addPeer(name: String): Peer {
        val id = db.insert(
            "INSERT INTO contact(name, my_mailbox, my_key) VALUES(?, ?, ?)",
            name, randomBytes(32), randomBytes(32),
        )
        return peer(id)!!
    }

    fun setPeerAddress(id: Long, mailbox: Id, key: ByteArray) =
        db.run("UPDATE contact SET mailbox = ?, key = ? WHERE id = ?", mailbox.bytes, key, id)

    fun peerIdentity(id: Long): IdentityKey? =
        db.query("SELECT identity FROM contact WHERE id = ? AND identity IS NOT NULL", id) { IdentityKey(it.blob(0)) }.firstOrNull()

    /** 신원 키를 아는 상대의 번호와 그 키. */
    fun identities(): Map<Long, IdentityKey> =
        db.query("SELECT id, identity FROM contact WHERE identity IS NOT NULL") { it.long(0) to IdentityKey(it.blob(1)) }.toMap()

    fun setVerified(id: Long) = db.run("UPDATE contact SET verified = 1 WHERE id = ?", id)

    /** 새 설정. [settingId]가 있으면 상대에게 알려야 한다. [stopped]면 사용자가 확인할 때까지 보내지 않는다. */
    fun setBurn(id: Long, on: Boolean, rev: Long, settingId: Id?, stopped: Boolean = false) = db.run(
        "UPDATE contact SET burn = ?, burn_rev = ?, setting_id = ?, setting_sent_at = NULL, burn_stopped = ? WHERE id = ?",
        if (on) 1L else 0L, rev, settingId?.bytes, if (stopped) 1L else 0L, id,
    )

    fun burnStopSeen(id: Long) = db.run("UPDATE contact SET burn_stopped = 0 WHERE id = ?", id)

    /** 상대에게 [settingId]로 알린다. */
    fun setPhotoWeek(id: Long, on: Boolean, settingId: Id) = db.run(
        "UPDATE contact SET photo_week = ?, photo_rev = photo_rev + 1, setting_id = ?, setting_sent_at = NULL WHERE id = ?",
        if (on) 1L else 0L, settingId.bytes, id,
    )

    fun setPhotoWeekByPeer(id: Long, on: Boolean, rev: Long) =
        db.run("UPDATE contact SET photo_peer = ?, photo_peer_rev = ? WHERE id = ?", if (on) 1L else 0L, rev, id)

    fun settingSent(id: Long, now: Long) = db.run("UPDATE contact SET setting_sent_at = ? WHERE id = ?", now, id)
    fun settingConfirmed(id: Long) = db.run("UPDATE contact SET setting_id = NULL, setting_sent_at = NULL WHERE id = ?", id)

    fun removePeer(id: Long) {
        db.run("DELETE FROM contact WHERE id = ?", id)
        db.run("DELETE FROM session WHERE contact = ?", id)
        db.run("DELETE FROM received WHERE contact = ?", id)
        db.run("DELETE FROM vaulted WHERE contact = ?", id)
        setMeta("intake-$id", null)
        setMeta("photos-$id", null)
    }

    /** 오늘 이 상대에게서 받아 보관함에 쓴 바이트. */
    fun intake(contact: Long, now: Long): Long = today("intake-$contact", now)
    fun addIntake(contact: Long, bytes: Int, now: Long) = addToday("intake-$contact", bytes, now)

    /** 오늘 이 상대에게서 받아 내 사진 자리에 둔 칸. */
    fun photoIntake(contact: Long, now: Long): Long = today("photos-$contact", now)
    fun addPhotoIntake(contact: Long, slots: Int, now: Long) = addToday("photos-$contact", slots, now)

    private fun today(key: String, now: Long): Long =
        meta(key)?.let(::ByteReader)?.let { r -> if (r.i64() == day(now)) r.i64() else 0 } ?: 0

    private fun addToday(key: String, n: Int, now: Long) = setMeta(key, ByteWriter().i64(day(now)).i64(today(key, now) + n).done())

    // 받은 번호

    fun isReceived(contact: Long, id: Id) =
        db.query("SELECT 1 FROM received WHERE contact = ? AND id = ?", contact, id.bytes) { }.isNotEmpty()

    /** 보관함에는 썼지만 세션은 아직 저장하지 못한 메시지인지. */
    fun isVaulted(contact: Long, id: Id) =
        db.query("SELECT 1 FROM vaulted WHERE contact = ? AND id = ?", contact, id.bytes) { }.isNotEmpty()

    fun markVaulted(contact: Long, id: Id) = db.run("INSERT OR IGNORE INTO vaulted VALUES(?, ?)", contact, id.bytes)

    fun markReceived(contact: Long, id: Id, now: Long) {
        db.run("INSERT OR IGNORE INTO received VALUES(?, ?, ?)", contact, id.bytes, day(now))
        db.run("DELETE FROM vaulted WHERE contact = ? AND id = ?", contact, id.bytes)
    }

    fun pruneReceived(now: Long) = db.run("DELETE FROM received WHERE day < ?", day(now) - RECEIVED_DAYS)

    // 초대

    fun invites(): List<InviteRow> = db.query(
        "SELECT id, state, secret, created, fingerprint, contact, hello_hash, name, phrase FROM invite ORDER BY created, id",
    ) {
        InviteRow(
            it.long(0), InviteState.valueOf(it.text(1)), it.blob(2), it.long(3),
            it.blob(4).takeIf { f -> f.isNotEmpty() }, if (it.isNull(8)) null else it.blob(8),
            if (it.isNull(5)) null else it.long(5), if (it.isNull(6)) null else it.blob(6), it.text(7),
        )
    }

    fun setInvite(id: Long, state: InviteState, contact: Long) =
        db.run("UPDATE invite SET state = ?, contact = ? WHERE id = ?", state.name, contact, id)

    /** 인사를 받았다. 1회용 키를 함께 지운다. */
    fun joinInvite(id: Long, contact: Long, helloHash: ByteArray) = db.run(
        "UPDATE invite SET state = ?, contact = ?, hello_hash = ?, prekey = NULL, signed = NULL, kyber = NULL WHERE id = ?",
        InviteState.JOINED.name, contact, helloHash, id,
    )

    /** 상대의 초대를 다 썼다. 다시 비추면 알아볼 만큼만 남기고, 누구의 초대였는지는 지운다. */
    fun finishInvite(id: Long, secretHash: ByteArray) {
        db.run(
            "UPDATE invite SET state = ?, secret = ?, fingerprint = ?, contact = NULL, name = '' WHERE id = ?",
            InviteState.DONE.name, secretHash, ByteArray(0), id,
        )
        db.run("DELETE FROM outgoing WHERE invite = ?", id)
    }

    fun removeInvite(id: Long) {
        db.run("DELETE FROM invite WHERE id = ?", id)
        db.run("DELETE FROM outgoing WHERE invite = ?", id)
    }

    fun queue(invite: Long, mailbox: Id, body: ByteArray) =
        db.run("INSERT INTO outgoing(invite, mailbox, body) VALUES(?, ?, ?)", invite, mailbox.bytes, body)

    fun outgoing(): List<Outgoing> =
        db.query("SELECT id, mailbox, body FROM outgoing ORDER BY id") { Outgoing(it.long(0), Id(it.blob(1)), it.blob(2)) }

    fun sent(outgoing: Long) = db.run("DELETE FROM outgoing WHERE id = ?", outgoing)

    companion object {
        const val RECEIVED_DAYS = 14L
        fun day(ms: Long) = TimeUnit.MILLISECONDS.toDays(ms)

        private val SCHEMA = listOf(
            "CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY, v BLOB NOT NULL)",
            """CREATE TABLE IF NOT EXISTS contact(
                 id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL,
                 my_mailbox BLOB NOT NULL, my_key BLOB NOT NULL, mailbox BLOB, key BLOB, identity BLOB,
                 verified INTEGER NOT NULL DEFAULT 0, burn INTEGER NOT NULL DEFAULT 0, burn_rev INTEGER NOT NULL DEFAULT 0,
                 setting_id BLOB, setting_sent_at INTEGER)""",
            "CREATE TABLE IF NOT EXISTS session(contact INTEGER PRIMARY KEY, record BLOB NOT NULL)",
            "CREATE TABLE IF NOT EXISTS received(contact INTEGER, id BLOB, day INTEGER NOT NULL, PRIMARY KEY(contact, id))",
            "CREATE TABLE IF NOT EXISTS vaulted(contact INTEGER, id BLOB, PRIMARY KEY(contact, id))",
            "CREATE TABLE IF NOT EXISTS slot(n INTEGER PRIMARY KEY, tag BLOB NOT NULL)",
            """CREATE TABLE IF NOT EXISTS invite(
                 id INTEGER PRIMARY KEY, state TEXT NOT NULL, secret BLOB NOT NULL, created INTEGER NOT NULL,
                 fingerprint BLOB NOT NULL, contact INTEGER, hello_hash BLOB, name TEXT NOT NULL,
                 prekey BLOB, signed BLOB, kyber BLOB)""",
            """CREATE TABLE IF NOT EXISTS outgoing(
                 id INTEGER PRIMARY KEY AUTOINCREMENT, invite INTEGER NOT NULL, mailbox BLOB NOT NULL, body BLOB NOT NULL)""",
        )
    }
}
