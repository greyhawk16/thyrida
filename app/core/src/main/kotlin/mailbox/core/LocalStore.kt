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
    /** 방 안에서 한 참여자와 맺은 연결이면 그 참여자(room_member)의 번호. 연락처 목록에는 나오지 않는다. */
    val roomMember: Long? = null,
    /** 방의 연결에서 내가 보낸 글과 상대에게서 받은 글의 마지막 순번. */
    val roomSent: Long = 0,
    val roomGot: Long = 0,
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
    /** 방에서 쓰는 초대면 그 방. 화면의 초대 목록에 나오지 않고 7일 동안 유효하다. */
    val room: Long? = null,
    /** 방의 초대면 이 초대로 연결할 참여자. */
    val roomMember: Long? = null,
    /** 방의 참여자가 서명해 보낸 초대면 그가 서명한 때. 인사만 보낸 채로 있을 때 더 나중에 서명한 초대가 오면 그것으로 바꾼다. */
    val signedAt: Long? = null,
    /** 방의 초대에 온 인사에 보낸 답과 그것을 마지막으로 서버에 넣은 때. 상대에게서 무언가 받을 때까지 다시 넣는다. */
    val welcome: ByteArray? = null,
    val welcomeAt: Long? = null,
)

internal class Outgoing(val id: Long, val mailbox: Id, val body: ByteArray)

/**
 * 방 하나. [id]는 폰 안에서만 쓰는 번호이고 연락처 번호와 겹치지 않는다. 그룹용 보관함의 글에는 이 번호를 적는다.
 * [number]는 방 번호(첫 기록의 해시), [key]는 이 방에서만 쓰는 내 서명 키, [previous]는 닫혀서 이 방으로 이어진 방이다.
 */
internal class RoomRow(val id: Long, val number: Id, val name: String, val key: ByteArray, val myName: String, val previous: Long?)

/** 방의 참여자. [number]는 그 사람이 이 방에서 쓰는 서명 키의 공개 키다. */
internal class RoomMember(
    val id: Long, val room: Long, val number: Id, val identity: ByteArray?, val name: String, val learned: Long = 0,
    /** 방의 글 사이에 "들어옴"을 표시했고 아직 "나감"은 표시하지 않았다. */
    val shown: Boolean = false,
)

/** 연락처가 보낸 방 초대. 수락하거나 거절할 때까지 둔다. [member]와 [memberName]은 초대한 사람이 그 방에서 쓰는 번호와 이름이다. */
internal class RoomOffer(
    val id: Long, val contact: Long, val number: Id, val name: String, val count: Int, val created: Long, val member: Id, val memberName: String,
    /** 함께 있는 방의 참여자가 그 방을 대신할 새 방에 초대한 것이면, 예전 방의 방장도 초대했는지. 연락처의 초대면 없다. */
    val renew: Boolean? = null,
)

/** 1:1 연결로 보낼 방의 알림(초대, 수락, 기록 전달). 상대가 받았다고 답하면 지운다. */

internal class Note(val id: Id, val contact: Long, val kind: Int, val plain: ByteArray, val sentAt: Long?)

/**
 * 전해 줄 소개 하나. [to]에게 보내면 지운다. [about]이 [target] 앞으로 만든 초대이고, [about]이 0이면 내가 만든 것이다.
 * [sealed]는 [target]만 열 수 있게 잠근 초대의 비밀이고(표에서는 secret 칸), [proof]는 [about]이 서명한 때와 서명이다. 전하는 사람은 안을 보지 못한다.
 */
internal class Intro(val room: Long, val to: Long, val about: Long, val target: Long, val sealed: ByteArray, val proof: ByteArray)

/** 보관함에는 썼지만 [member]에게는 아직 보내지 못한 내 글. [slot]은 첫 조각이 있는 칸이다. */
internal class Waiting(val room: Long, val id: Id, val member: Long, val slot: Int, val time: Long, val seq: Long = 0)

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
            addColumn("contact", "room_member", "INTEGER")
            for (name in listOf("room_sent", "room_got")) addColumn("contact", name, "INTEGER NOT NULL DEFAULT 0")
            addColumn("invite", "room", "INTEGER")
            addColumn("invite", "room_member", "INTEGER")
            addColumn("room_intro", "proof", "BLOB")
            addColumn("room_offer", "renew", "INTEGER")
            addColumn("invite", "signed_at", "INTEGER")
            addColumn("invite", "welcome", "BLOB")
            addColumn("invite", "welcome_at", "INTEGER")
            // 들어올 때 초대를 묶음으로 만들어 맡기던 때의 표와 서명 없는 소개. 방 기능이 배포되기 전의 것이다.
            db.run("DELETE FROM room_intro WHERE proof IS NULL")
            db.run("DROP TABLE IF EXISTS room_spare")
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

    /** 연락처. 방 안의 연결은 빼고 준다. */
    fun peers(): List<Peer> = selectPeers("WHERE room_member IS NULL")

    /** 방 안에서 참여자마다 맺은 연결. */
    fun connections(): List<Peer> = selectPeers("WHERE room_member IS NOT NULL")
    fun connection(member: Long): Peer? = selectPeers("WHERE room_member = ?", member).firstOrNull()
    fun peer(id: Long): Peer? = selectPeers("WHERE id = ?", id).firstOrNull()

    private fun selectPeers(where: String, vararg args: Any?) = db.query(
        """SELECT id, my_mailbox, my_key, mailbox, key, name, verified, burn, burn_rev, setting_id, setting_sent_at, burn_stopped,
             photo_week, photo_rev, photo_peer, photo_peer_rev, room_member, room_sent, room_got
           FROM contact $where ORDER BY id""",
        *args,
    ) {
        Peer(
            it.long(0), Id(it.blob(1)), it.blob(2),
            if (it.isNull(3)) null else Id(it.blob(3)), if (it.isNull(4)) null else it.blob(4),
            it.text(5), it.long(6) != 0L, it.long(7) != 0L, it.long(8),
            if (it.isNull(9)) null else Id(it.blob(9)), if (it.isNull(10)) null else it.long(10), it.long(11) != 0L, 
            it.long(12) != 0L, it.long(13), it.long(14) != 0L, it.long(15),
            if (it.isNull(16)) null else it.long(16), it.long(17), it.long(18),
        )
    }

    fun addPeer(name: String, roomMember: Long? = null): Peer {
        val id = db.insert(
            "INSERT INTO contact(name, my_mailbox, my_key, room_member) VALUES(?, ?, ?, ?)",
            name, randomBytes(32), randomBytes(32), roomMember,
        )
        return peer(id)!!
    }

    fun setRoomSent(connection: Long, seq: Long) = db.run("UPDATE contact SET room_sent = max(room_sent, ?) WHERE id = ?", seq, connection)
    fun setRoomGot(connection: Long, seq: Long) = db.run("UPDATE contact SET room_got = max(room_got, ?) WHERE id = ?", seq, connection)

    fun setPeerAddress(id: Long, mailbox: Id, key: ByteArray) =
        db.run("UPDATE contact SET mailbox = ?, key = ? WHERE id = ?", mailbox.bytes, key, id)

    fun peerIdentity(id: Long): IdentityKey? =
        db.query("SELECT identity FROM contact WHERE id = ? AND identity IS NOT NULL", id) { IdentityKey(it.blob(0)) }.firstOrNull()

    /** 신원 키를 아는 연락처의 번호와 그 키. */
    fun identities(): Map<Long, IdentityKey> =
        db.query("SELECT id, identity FROM contact WHERE identity IS NOT NULL AND room_member IS NULL") { it.long(0) to IdentityKey(it.blob(1)) }.toMap()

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
        db.run("DELETE FROM note WHERE contact = ?", id)
        db.run("DELETE FROM room_offer WHERE contact = ?", id)
        db.run("DELETE FROM room_asked WHERE contact = ?", id)
        db.run("DELETE FROM room_known WHERE connection = ?", id)
        setMeta("intake-$id", null)
        setMeta("sync-$id", null)
        setMeta("regive-$id", null)
        setMeta("$ROOM_HERE-$id", null)
        setMeta("$ROOM_TOLD-$id", null)
        setMeta("photos-$id", null)
    }

    /** 오늘 이 상대에게서 받아 보관함에 쓴 바이트. */
    fun intake(contact: Long, now: Long): Long = today("intake-$contact", now)
    fun addIntake(contact: Long, bytes: Int, now: Long) = addToday("intake-$contact", bytes, now)

    /** 오늘 이 연결로 받은 방 기록 묶음의 바이트. */
    fun syncIntake(connection: Long, now: Long): Long = today("sync-$connection", now)
    fun addSyncIntake(connection: Long, bytes: Int, now: Long) = addToday("sync-$connection", bytes, now)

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
        "SELECT id, state, secret, created, fingerprint, contact, hello_hash, name, phrase, room, room_member, signed_at, welcome, welcome_at FROM invite ORDER BY created, id",
    ) {
        InviteRow(
            it.long(0), InviteState.valueOf(it.text(1)), it.blob(2), it.long(3),
            it.blob(4).takeIf { f -> f.isNotEmpty() }, if (it.isNull(8)) null else it.blob(8),
            if (it.isNull(5)) null else it.long(5), if (it.isNull(6)) null else it.blob(6), it.text(7),
            if (it.isNull(9)) null else it.long(9), if (it.isNull(10)) null else it.long(10),
            if (it.isNull(11)) null else it.long(11), if (it.isNull(12)) null else it.blob(12), if (it.isNull(13)) null else it.long(13),
        )
    }

    fun setInvite(id: Long, state: InviteState, contact: Long) =
        db.run("UPDATE invite SET state = ?, contact = ? WHERE id = ?", state.name, contact, id)

    /** 인사를 받았다. 1회용 키를 함께 지운다. */
    fun joinInvite(id: Long, contact: Long, helloHash: ByteArray) = db.run(
        "UPDATE invite SET state = ?, contact = ?, hello_hash = ?, prekey = NULL, signed = NULL, kyber = NULL WHERE id = ?",
        InviteState.JOINED.name, contact, helloHash, id,
    )

    /** 방의 초대에 보낸 답을 적어 둔다. 상대가 받았는지 알 때까지 다시 넣을 것이다. */
    fun setWelcome(id: Long, welcome: ByteArray, now: Long) = db.run("UPDATE invite SET welcome = ?, welcome_at = ? WHERE id = ?", welcome, now, id)
    fun setWelcomeAt(id: Long, now: Long) = db.run("UPDATE invite SET welcome_at = ? WHERE id = ?", now, id)

    /** 상대의 초대를 다 썼다. 다시 비추면 알아볼 만큼만 남기고, 누구의 초대였는지는 지운다. */
    fun finishInvite(id: Long, secretHash: ByteArray) {
        db.run(
            "UPDATE invite SET state = ?, secret = ?, fingerprint = ?, contact = NULL, name = '' WHERE id = ?",
            InviteState.DONE.name, secretHash, ByteArray(0), id,
        )
        db.run("DELETE FROM outgoing WHERE invite = ?", id)
    }

    /**
     * 방의 참여자에게 주려던 초대가 쓰이지 않고 끝났다. 맡겼던 사람들을 적어 두고 지운다. 다음 초대는 다른 사람에게 먼저 맡긴다.
     * 맡은 사람이 인사를 지워 막았을 수 있고, 같은 사람이 매번 먼저 받으면 그 짝을 영영 막을 수 있다.
     */
    fun retireInvite(row: InviteRow) {
        val asked = meta("$INVITE_RELAYS-${row.id}")
        if (row.roomMember != null && asked != null && asked.size > 8) setMeta("$ROOM_RELAYED-${row.roomMember}", asked.copyOfRange(8, asked.size))
        removeInvite(row.id)
    }

    fun removeInvite(id: Long) {
        setMeta("$INVITE_RELAYS-$id", null)
        db.run("DELETE FROM invite WHERE id = ?", id)
        db.run("DELETE FROM outgoing WHERE invite = ?", id)
    }

    fun queue(invite: Long, mailbox: Id, body: ByteArray) =
        db.run("INSERT INTO outgoing(invite, mailbox, body) VALUES(?, ?, ?)", invite, mailbox.bytes, body)

    fun outgoing(): List<Outgoing> =
        db.query("SELECT id, mailbox, body FROM outgoing ORDER BY id") { Outgoing(it.long(0), Id(it.blob(1)), it.blob(2)) }

    fun sent(outgoing: Long) = db.run("DELETE FROM outgoing WHERE id = ?", outgoing)

    // 방

    fun rooms(): List<RoomRow> = selectRooms("")
    fun room(id: Long): RoomRow? = selectRooms("WHERE id = ?", id).firstOrNull()

    private fun selectRooms(where: String, vararg args: Any?) =
        db.query("SELECT id, number, name, my_key, my_name, previous FROM room $where ORDER BY id", *args) {
            RoomRow(it.long(0), Id(it.blob(1)), it.text(2), it.blob(3), it.text(4), if (it.isNull(5)) null else it.long(5))
        }

    /** 닫힌 [room]을 이은 방. 이 폰에서 옮겨 갔을 때만 있다. */
    fun successor(room: Long): RoomRow? = selectRooms("WHERE previous = ?", room).firstOrNull()

    fun addRoom(number: Id, name: String, key: ByteArray, myName: String, previous: Long? = null): RoomRow {
        // 지운 방의 번호를 다시 쓰지 않는다. 다시 쓰면 지운 방을 가리키던 것이 상관없는 새 방을 가리키게 된다.
        val top = db.query("SELECT max(id) FROM room") { if (it.isNull(0)) null else it.long(0) }.single() ?: (FIRST_ROOM - 1)
        val id = maxOf(top, meta(LAST_ROOM)?.let { ByteReader(it).i64() } ?: 0) + 1
        setMeta(LAST_ROOM, ByteWriter().i64(id).done())
        db.run("INSERT INTO room(id, number, name, my_key, my_name, previous) VALUES(?, ?, ?, ?, ?, ?)", id, number.bytes, name, key, myName, previous)
        return room(id)!!
    }

    /** 방의 참여자, 기록, 연결, 아직 못 보낸 글의 목록을 함께 지운다. 보관함의 글은 [Vault.delete]가 지운다. */
    fun removeRoom(id: Long) {
        // 이 방의 번호가 든 쪽지. 상대가 받아 가기 전에 방을 지우면 보낼 줄에 방 번호가 남는다. 방의 쪽지는 모두 종류 다음에 방 번호가 온다.
        room(id)?.let { db.run("DELETE FROM note WHERE kind = ? AND substr(plain, 2, ?) = ?", Kind.ROOM_NOTE.code.toLong(), it.number.bytes.size.toLong(), it.number.bytes) }
        for (m in roomMembers(id)) {
            removeConnection(m.id)
            setMeta("$ROOM_PARTED-${m.id}", null)
            setMeta("$ROOM_ANSWERED-${m.id}", null)
        }
        for (row in invites().filter { it.room == id }) removeInvite(row.id)
        for (table in listOf("room_member", "room_record", "room_waiting", "room_intro", "room_asked", "room_failed", "room_next", "room_carry")) {
            db.run("DELETE FROM $table WHERE room = ?", id)
        }
        db.run("DELETE FROM room WHERE id = ?", id)
        // 이 방을 이은 방은 남는다. 이전 방이 없는 방이 된다.
        db.run("UPDATE room SET previous = NULL WHERE previous = ?", id)
        db.run("DELETE FROM received WHERE contact = ?", id)
        db.run("DELETE FROM vaulted WHERE contact = ?", id)
        for (key in ROOM_META) setMeta("$key-$id", null)
        // 이 방을 "대신할 방"으로 적어 둔 것도 지운다.
        db.run("DELETE FROM meta WHERE k LIKE '$ROOM_RENEW-%' AND v = ?", ByteWriter().i64(id).done())
    }

    /**
     * 닫힌 방의 참여자 [from]과 맺은 연결을, 이어지는 방 [room]의 같은 사람 [to]에게 옮겨 단다.
     * 맺는 중인 초대와 전해 줄 소개도 함께 옮긴다. 아직 못 보낸 예전 방의 글은 예전 방에 남고, 옮긴 연결로 나간다.
     */
    fun moveConnection(from: Long, to: Long, room: Long) {
        db.run("UPDATE contact SET room_member = ? WHERE room_member = ?", to, from)
        db.run("UPDATE invite SET room = ?, room_member = ? WHERE room_member = ?", room, to, from)
        db.run("UPDATE room_intro SET room = ?, to_member = ? WHERE to_member = ?", room, to, from)
        db.run("UPDATE room_intro SET room = ?, about = ? WHERE about = ?", room, to, from)
        db.run("UPDATE room_intro SET room = ?, target = ? WHERE target = ?", room, to, from)
        meta("$ROOM_RELAYED-$from")?.let {
            setMeta("$ROOM_RELAYED-$to", it)
            setMeta("$ROOM_RELAYED-$from", null)
        }
    }

    /** 옮겨 온 소개 가운데 새 방에 오지 않은 사람이 걸린 것을 지운다. */
    fun dropStrayIntros(room: Long) = db.run(
        """DELETE FROM room_intro WHERE room = ? AND (to_member NOT IN (SELECT id FROM room_member WHERE room = ?)
             OR target NOT IN (SELECT id FROM room_member WHERE room = ?)
             OR (about != 0 AND about NOT IN (SELECT id FROM room_member WHERE room = ?)))""",
        room, room, room, room,
    )

    /** 닫힌 방을 이을 방의 첫 기록. 닫기 기록이 가리키는 것이 오면 그것으로 옮겨 간다. 넣은 순서로 준다. */
    fun nextRooms(room: Long): List<Id> = db.query("SELECT hash FROM room_next WHERE room = ? ORDER BY rowid", room) { Id(it.blob(0)) }
    fun nextRoom(room: Long, hash: Id): ByteArray? =
        db.query("SELECT wire FROM room_next WHERE room = ? AND hash = ?", room, hash.bytes) { it.blob(0) }.firstOrNull()
    fun addNextRoom(room: Long, hash: Id, wire: ByteArray) = db.run("INSERT OR IGNORE INTO room_next VALUES(?, ?, ?)", room, hash.bytes, wire)
    fun removeNextRoom(room: Long, hash: Id) = db.run("DELETE FROM room_next WHERE room = ? AND hash = ?", room, hash.bytes)

    /** 이 방이 이은 방들에서 쓰인 나가기 기록. 이전 방을 지워도 남아야 명단이 다른 사람들과 같다. */
    fun carried(room: Long): List<Pair<Id, ByteArray>> =
        db.query("SELECT hash, wire FROM room_carry WHERE room = ? ORDER BY hash", room) { Id(it.blob(0)) to it.blob(1) }
    fun carriedCount(room: Long): Int = db.query("SELECT count(*) FROM room_carry WHERE room = ?", room) { it.int(0) }.single()
    fun addCarried(room: Long, hash: Id, wire: ByteArray) = db.run("INSERT OR IGNORE INTO room_carry VALUES(?, ?, ?)", room, hash.bytes, wire)

    fun roomByNumber(number: Id): RoomRow? = selectRooms("WHERE number = ?", number.bytes).firstOrNull()
    fun roomMember(id: Long): RoomMember? = selectMembers("WHERE id = ?", id).firstOrNull()

    private fun selectMembers(where: String, vararg args: Any?) =
        db.query("SELECT id, room, number, identity, name, learned, shown FROM room_member $where ORDER BY id", *args) {
            RoomMember(it.long(0), it.long(1), Id(it.blob(2)), if (it.isNull(3)) null else it.blob(3), it.text(4), it.long(5), it.long(6) != 0L)
        }

    fun setShown(member: Long, shown: Boolean) = db.run("UPDATE room_member SET shown = ? WHERE id = ?", if (shown) 1L else 0L, member)

    /** 7일 안에 [member]에게 보내지 못한 내 글. [key]는 보관함에서의 번호다. */
    fun addFailed(room: Long, key: Id, member: Long, now: Long) = db.run("INSERT OR IGNORE INTO room_failed VALUES(?, ?, ?, ?)", room, key.bytes, member, now)
    fun failed(room: Long): Map<Id, List<Long>> =
        db.query("SELECT key, member FROM room_failed WHERE room = ? ORDER BY member", room) { Id(it.blob(0)) to it.long(1) }.groupBy({ it.first }, { it.second })
    fun expireFailed(before: Long) = db.run("DELETE FROM room_failed WHERE time < ?", before)

    /** 방에서 사라진 참여자가 다시 보낸 초대를 받은 횟수와, 그 사람을 뺀 기록을 다 보냈는지. */
    class Parted(val count: Int, val told: Boolean)

    fun parted(member: Long): Parted = meta("$ROOM_PARTED-$member")?.let { Parted(it[0].toInt(), it[1] != 0.toByte()) } ?: Parted(0, false)

    fun setParted(member: Long, count: Int? = null, told: Boolean? = null) {
        val now = parted(member)
        setMeta("$ROOM_PARTED-$member", byteArrayOf((count ?: now.count).toByte(), if (told ?: now.told) 1 else 0))
    }

    /** 방의 연결 하나와 거기에 딸린 초대, 소개, 못 보낸 글의 줄을 지운다. 참여자의 이름은 지난 글에 필요하므로 남긴다. */
    fun removeConnection(member: Long) {
        connection(member)?.let {
            setMeta("$ROOM_GREET-${it.id}", null)
            removePeer(it.id)
        }
        for (row in invites().filter { it.roomMember == member }) removeInvite(row.id)
        setMeta("$ROOM_RELAYED-$member", null)
        setMeta("$ROOM_RETRIED-$member", null)
        db.run("DELETE FROM room_intro WHERE to_member = ? OR about = ? OR target = ?", member, member, member)
        db.run("DELETE FROM room_waiting WHERE member = ?", member)
    }

    fun setRoomMember(id: Long, identity: ByteArray, name: String, now: Long) =
        db.run("UPDATE room_member SET identity = ?, name = ?, learned = ? WHERE id = ?", identity, name, now, id)

    /** 이 연결의 상대가 이미 가진 기록. 내가 보냈거나 그에게서 받은 것이다. */
    fun knownRecords(connection: Long): Set<Id> = db.query("SELECT hash FROM room_known WHERE connection = ?", connection) { Id(it.blob(0)) }.toSet()
    fun markKnown(connection: Long, hash: Id) = db.run("INSERT OR IGNORE INTO room_known VALUES(?, ?)", connection, hash.bytes)
    fun forgetKnown(connection: Long) = db.run("DELETE FROM room_known WHERE connection = ?", connection)

    // 방 초대

    fun roomOffers(): List<RoomOffer> = db.query("SELECT id, contact, number, name, count, created, member, member_name, renew FROM room_offer ORDER BY id") {
        RoomOffer(it.long(0), it.long(1), Id(it.blob(2)), it.text(3), it.int(4), it.long(5), Id(it.blob(6)), it.text(7), if (it.isNull(8)) null else it.long(8) != 0L)
    }

    fun addRoomOffer(contact: Long, number: Id, name: String, count: Int, now: Long, member: Id, memberName: String, renew: Boolean? = null) = db.run(
        "INSERT OR REPLACE INTO room_offer(contact, number, name, count, created, member, member_name, renew) VALUES(?, ?, ?, ?, ?, ?, ?, ?)",
        contact, number.bytes, name, count.toLong(), now, member.bytes, memberName, renew?.let { if (it) 1L else 0L },
    )

    fun removeRoomOffer(id: Long) = db.run("DELETE FROM room_offer WHERE id = ?", id)

    /** 내가 이 방에 초대해 둔 연락처와 초대한 순서. */
    fun asked(room: Long): Map<Long, Long> = db.query("SELECT contact, n FROM room_asked WHERE room = ? ORDER BY n", room) { it.long(0) to it.long(1) }.toMap()
    fun addAsked(room: Long, contact: Long, now: Long) = db.run(
        "INSERT INTO room_asked(room, contact, created, n) VALUES(?, ?, ?, (SELECT coalesce(max(n), 0) + 1 FROM room_asked))", room, contact, now,
    )

    /** 들어온 사람이 만든 초대 가운데 아직 아무에게도 주지 않은 것. 뒤에 들어오는 사람에게 준다. [asked]는 그 사람을 초대한 순서다. */
    fun expireAsked(before: Long) = db.run("DELETE FROM room_asked WHERE created < ?", before)
    fun removeAsked(room: Long, contact: Long) = db.run("DELETE FROM room_asked WHERE room = ? AND contact = ?", room, contact)

    fun notes(contact: Long): List<Note> = db.query("SELECT id, contact, kind, plain, sent_at FROM note WHERE contact = ? ORDER BY n", contact) {
        Note(Id(it.blob(0)), it.long(1), it.int(2), it.blob(3), if (it.isNull(4)) null else it.long(4))
    }

    fun addNote(contact: Long, kind: Int, plain: ByteArray) =
        db.run("INSERT INTO note(id, contact, kind, plain) VALUES(?, ?, ?, ?)", randomBytes(Envelope.ID_SIZE), contact, kind.toLong(), plain)

    fun noteSent(id: Id, now: Long) = db.run("UPDATE note SET sent_at = ? WHERE id = ?", now, id.bytes)
    fun removeNote(id: Id) = db.run("DELETE FROM note WHERE id = ?", id.bytes)

    /** 상대가 받았다. 그런 알림이 있었으면 true. */
    fun noteConfirmed(contact: Long, id: Id): Boolean {
        val found = db.query("SELECT 1 FROM note WHERE id = ? AND contact = ?", id.bytes, contact) { }.isNotEmpty()
        if (found) db.run("DELETE FROM note WHERE id = ?", id.bytes)
        return found
    }

    fun intros(to: Long): List<Intro> =
        db.query("SELECT room, to_member, about, target, secret, proof FROM room_intro WHERE to_member = ? ORDER BY about, target", to) {
            Intro(it.long(0), it.long(1), it.long(2), it.long(3), it.blob(4), it.blob(5))
        }

    fun addIntro(i: Intro) = db.run(
        "INSERT OR REPLACE INTO room_intro(room, to_member, about, target, secret, proof) VALUES(?, ?, ?, ?, ?, ?)", i.room, i.to, i.about, i.target, i.sealed, i.proof,
    )
    fun allIntros(): List<Intro> =
        db.query("SELECT room, to_member, about, target, secret, proof FROM room_intro") {
            Intro(it.long(0), it.long(1), it.long(2), it.long(3), it.blob(4), it.blob(5))
        }

    /** 내가 [target]에게 주려고 만든 초대의 소개를 지운다. 아직 전해 줄 사람에게 보내지 않은 것이다. */
    fun removeMyIntros(target: Long) = db.run("DELETE FROM room_intro WHERE about = 0 AND target = ?", target)

    fun removeIntro(i: Intro) = db.run("DELETE FROM room_intro WHERE to_member = ? AND about = ? AND target = ?", i.to, i.about, i.target)

    /** 오늘 이 방에서, 그리고 모든 방에서 받아 보관함에 쓴 바이트. */
    fun roomIntake(room: Long, now: Long): Long = today("room-intake-$room", now)
    fun allRoomsIntake(now: Long): Long = today("rooms-intake", now)
    fun addRoomIntake(room: Long, bytes: Int, now: Long) {
        addToday("room-intake-$room", bytes, now)
        addToday("rooms-intake", bytes, now)
    }

    /** 이 연결의 상대에게 기록을 처음부터 다시 달라고 한 날. 하루에 한 번만 청한다. */
    fun askedAgain(connection: Long, now: Long): Boolean = today("resync-$connection", now) > 0

    /** 오늘 이 연결의 다시 달라는 청을 들어주었는지. */
    fun gaveAgain(connection: Long, now: Long): Boolean = today("regive-$connection", now) > 0
    fun setGaveAgain(connection: Long, now: Long) = addToday("regive-$connection", 1, now)
    fun setAskedAgain(connection: Long, now: Long) = addToday("resync-$connection", 1, now)

    fun setInviteRoom(id: Long, room: Long, member: Long?) = db.run("UPDATE invite SET room = ?, room_member = ? WHERE id = ?", room, member, id)
    fun setRoomMemberOf(contact: Long, member: Long) = db.run("UPDATE contact SET room_member = ? WHERE id = ?", member, contact)

    fun roomMembers(room: Long): List<RoomMember> = selectMembers("WHERE room = ?", room)

    /** [now]는 이 사람의 명함을 알게 된 때다. */
    fun addRoomMember(room: Long, number: Id, identity: ByteArray?, name: String, now: Long = 0): Long =
        db.insert("INSERT INTO room_member(room, number, identity, name, learned) VALUES(?, ?, ?, ?, ?)", room, number.bytes, identity, name, now)

    /** 받은 그대로의 기록(서명 포함). 같은 기록은 한 번만 남는다. */
    fun addRoomRecord(room: Long, hash: Id, wire: ByteArray) = db.run("INSERT OR IGNORE INTO room_record VALUES(?, ?, ?)", room, hash.bytes, wire)
    fun roomRecordCount(room: Long): Int = db.query("SELECT count(*) FROM room_record WHERE room = ?", room) { it.int(0) }.single()

    fun roomRecord(room: Long, hash: Id): ByteArray? =
        db.query("SELECT wire FROM room_record WHERE room = ? AND hash = ?", room, hash.bytes) { it.blob(0) }.firstOrNull()

    /** [after]보다 나중에 넣은 기록을 넣은 순서로. 앞은 그 줄의 번호로, 다음에 부를 때 [after]로 준다. */
    fun roomRecordsAfter(room: Long, after: Long): List<Pair<Long, ByteArray>> =
        db.query("SELECT rowid, wire FROM room_record WHERE room = ? AND rowid > ? ORDER BY rowid", room, after) { it.long(0) to it.blob(1) }

    fun roomRecords(room: Long): List<ByteArray> = db.query("SELECT wire FROM room_record WHERE room = ? ORDER BY hash", room) { it.blob(0) }

    fun waiting(room: Long? = null): List<Waiting> = db.query(
        "SELECT room, id, member, slot, time, seq FROM room_waiting ${if (room == null) "" else "WHERE room = ?"} ORDER BY rowid",
        *listOfNotNull(room).toTypedArray(),
    ) { Waiting(it.long(0), Id(it.blob(1)), it.long(2), it.int(3), it.long(4), it.long(5)) }

    fun addWaiting(w: Waiting) = db.run(
        "INSERT OR IGNORE INTO room_waiting(room, id, member, slot, time) VALUES(?, ?, ?, ?, ?)", w.room, w.id.bytes, w.member, w.slot.toLong(), w.time,
    )

    /** 이 글을 [member]에게 보낼 때 쓸 순번. 다시 보내도 같은 순번으로 나간다. */
    fun setWaitingSeq(id: Id, member: Long, seq: Long) = db.run("UPDATE room_waiting SET seq = ? WHERE id = ? AND member = ?", seq, id.bytes, member)

    /** [member]의 우편함에 넣었다. */
    fun delivered(id: Id, member: Long) = db.run("DELETE FROM room_waiting WHERE id = ? AND member = ?", id.bytes, member)

    /** 보관함에서 덮어써 없어진 칸의 글은 더 보낼 수 없다. */
    fun dropWaitingAt(slot: Int) = db.run("DELETE FROM room_waiting WHERE slot = ?", slot.toLong())
    fun dropWaitingIn(room: Long) = db.run("DELETE FROM room_waiting WHERE room = ?", room)

    companion object {
        const val RECEIVED_DAYS = 14L

        /** 방의 번호는 여기부터 매긴다. 연락처 번호는 1부터 올라가므로 만나지 않는다. */
        const val FIRST_ROOM = 1L shl 30

        /** 방마다 meta에 적는 것. 뒤에 방의 번호를 붙인다. */
        const val ROOM_SHOWN = "room-shown"
        const val ROOM_CLOSED = "room-closed"
        const val ROOM_LEAVING = "room-leaving"
        const val ROOM_HANDOVER = "room-handover"
        const val ROOM_PROMOTED = "room-promoted"
        const val ROOM_READD = "room-readd"
        const val ROOM_RENEW = "room-renew"

        /** 이어 만든 방으로 내가 옮긴 때. */
        const val ROOM_MOVED = "room-moved"

        /** 연결마다 적는다: 상대가 자기가 있다고 알려 온 방의 번호. 뒤에 연결의 번호를 붙인다. */
        const val ROOM_HERE = "room-here"

        /** 방에서 만든 초대마다 적는다: 소개를 마지막으로 맡긴 때와, 지금까지 맡긴 참여자들의 번호. 뒤에 초대의 번호를 붙인다. */
        const val INVITE_RELAYS = "invite-relays"

        /** 참여자마다 적는다: 그 사람에게 줄 초대가 쓰이지 않고 거둬졌을 때, 그 초대를 맡겼던 참여자들의 번호. */
        const val ROOM_RELAYED = "room-relayed"

        /** 내가 방에 들인 참여자마다 적는다: 그 사람이 1대1 대화로 다시 보낸 초대를 마지막으로 받은 때. 하루에 한 번만 받는다. */
        const val ROOM_RETRIED = "room-retried"

        /**
         * 내가 들였지만 지금 명단에 없는 참여자마다 적는다: 그 사람이 다시 보낸 초대에 "당신은 이 방에 없다"로 마지막으로 답한 때. 하루에 한 번만 답한다.
         * [ROOM_RETRIED]와 따로 둔다. 그 표시는 그 사람 앞의 줄과 연결을 7일 남기는 데도 쓰여서, 답할 때마다 새로 적으면 줄이 끝없이 남는다.
         * 연결을 지워도 남고 방을 지울 때 지운다.
         */
        const val ROOM_ANSWERED = "room-answered"

        /** 방에서 사라진 참여자마다 적는다: 다시 보낸 초대를 받은 횟수(1바이트)와 그 사람을 뺀 기록을 다 보냈는지(1바이트). 연결을 지워도 남고 방을 지울 때 지운다. */
        const val ROOM_PARTED = "room-parted"

        /** 방의 연결마다 적는다: 답을 받아 연결됐다. 보낼 것이 없어도 한 번은 보내서, 상대가 답을 다시 넣지 않게 한다. */
        const val ROOM_GREET = "room-greet"

        /** 내가 초대를 받아 들어온 방마다 적는다: 나를 들인 연락처(8바이트)와 그 사람의 방 번호. 그 사람과의 첫 연결이 안 되면 1대1 대화로 초대를 다시 보낸다. 이어 만든 방으로는 옮기지 않는다. */
        const val ROOM_INVITER = "room-inviter"

        /** 내가 초대를 받아 들어온 방마다 적는다: 나를 들인 사람이 1대1 대화로 알려 온, 연결해 줄 수 없는 까닭(1바이트). */
        const val ROOM_WHY = "room-why"

        /** 연결마다 적는다: 내가 이 방으로 옮겼다고 상대에게 알린 방. */
        const val ROOM_TOLD = "room-told"

        /** 지금까지 매긴 가장 큰 방 번호. */
        private const val LAST_ROOM = "last-room"
        private val ROOM_META = listOf("room-intake", ROOM_SHOWN, ROOM_CLOSED, ROOM_LEAVING, ROOM_HANDOVER, ROOM_PROMOTED, ROOM_READD, ROOM_RENEW, ROOM_MOVED, ROOM_INVITER, ROOM_WHY)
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
            "CREATE TABLE IF NOT EXISTS group_slot(n INTEGER PRIMARY KEY, tag BLOB NOT NULL)",
            """CREATE TABLE IF NOT EXISTS room(
                 id INTEGER PRIMARY KEY, number BLOB NOT NULL UNIQUE, name TEXT NOT NULL, my_key BLOB NOT NULL, my_name TEXT NOT NULL,
                 previous INTEGER)""",
            """CREATE TABLE IF NOT EXISTS room_member(
                 id INTEGER PRIMARY KEY AUTOINCREMENT, room INTEGER NOT NULL, number BLOB NOT NULL, identity BLOB, name TEXT NOT NULL,
                 learned INTEGER NOT NULL DEFAULT 0, shown INTEGER NOT NULL DEFAULT 0, UNIQUE(room, number))""",
            "CREATE TABLE IF NOT EXISTS room_failed(room INTEGER NOT NULL, key BLOB, member INTEGER, time INTEGER NOT NULL, PRIMARY KEY(key, member))",
            "CREATE TABLE IF NOT EXISTS room_record(room INTEGER, hash BLOB, wire BLOB NOT NULL, PRIMARY KEY(room, hash))",
            "CREATE TABLE IF NOT EXISTS room_next(room INTEGER, hash BLOB, wire BLOB NOT NULL, PRIMARY KEY(room, hash))",
            "CREATE TABLE IF NOT EXISTS room_carry(room INTEGER, hash BLOB, wire BLOB NOT NULL, PRIMARY KEY(room, hash))",
            "CREATE TABLE IF NOT EXISTS room_known(connection INTEGER, hash BLOB, PRIMARY KEY(connection, hash)) WITHOUT ROWID",
            """CREATE TABLE IF NOT EXISTS room_offer(
                 id INTEGER PRIMARY KEY AUTOINCREMENT, contact INTEGER NOT NULL, number BLOB NOT NULL, name TEXT NOT NULL, count INTEGER NOT NULL,
                 created INTEGER NOT NULL, member BLOB NOT NULL, member_name TEXT NOT NULL, UNIQUE(contact, number))""",
            "CREATE TABLE IF NOT EXISTS room_asked(room INTEGER, contact INTEGER, created INTEGER NOT NULL, n INTEGER NOT NULL, PRIMARY KEY(room, contact))",
            """CREATE TABLE IF NOT EXISTS room_intro(
                 room INTEGER NOT NULL, to_member INTEGER, about INTEGER, target INTEGER, secret BLOB NOT NULL, PRIMARY KEY(to_member, about, target))""",
            """CREATE TABLE IF NOT EXISTS note(
                 n INTEGER PRIMARY KEY AUTOINCREMENT, id BLOB NOT NULL UNIQUE, contact INTEGER NOT NULL, kind INTEGER NOT NULL, plain BLOB NOT NULL,
                 sent_at INTEGER)""",
            """CREATE TABLE IF NOT EXISTS room_waiting(
                 room INTEGER NOT NULL, id BLOB, member INTEGER, slot INTEGER NOT NULL, time INTEGER NOT NULL, seq INTEGER NOT NULL DEFAULT 0,
                 PRIMARY KEY(id, member))""",
        )
    }
}
