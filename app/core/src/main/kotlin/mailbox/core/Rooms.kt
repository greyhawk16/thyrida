package mailbox.core

import mailbox.core.group.Act
import mailbox.core.group.Add
import mailbox.core.group.Close
import mailbox.core.group.Demote
import mailbox.core.group.Dissolve
import mailbox.core.group.Entry
import mailbox.core.group.Genesis
import mailbox.core.group.Kick
import mailbox.core.group.Leave
import mailbox.core.group.Limit
import mailbox.core.group.Line
import mailbox.core.group.Mute
import mailbox.core.group.MuteAll
import mailbox.core.group.Pen
import mailbox.core.group.Pin
import mailbox.core.group.Promote
import mailbox.core.group.RecordFormat
import mailbox.core.group.RoomState
import mailbox.core.group.Rules
import mailbox.core.group.compareBytes
import mailbox.core.group.parents
import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import mailbox.protocol.hex
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.InvalidKeyException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kdf.HKDF
import mailbox.core.group.Record as Deed

/**
 * 방의 기록, 명단, 초대를 다룬다. 방에 쓴 글은 [Vault]에 있고 여기서는 다루지 않는다.
 *
 * [Invites]처럼 서버와 직접 통신하지 않는다. 보낼 내용을 만들어 주고 받은 내용을 폰 DB에 적용할 뿐이고,
 * 암호화하고 보내고 지우는 것은 [Engine]이 자기 잠금과 순서 안에서 한다.
 */
internal class Rooms(private val db: Db, private val store: LocalStore, private val invites: Invites, private val clock: () -> Long) {
    /** 방의 기록과 그것으로 계산한 상태. 첫 기록을 아직 못 받았으면 없다. */
    class View(val records: Map<Id, Deed>, val state: RoomState) {
        /** 다른 기록이 가리키지 않는 기록. 내가 어디까지 아는지 상대에게 알릴 때 쓴다. */
        val heads: List<Id> by lazy {
            val pointed = records.values.flatMap { it.parents }.toSet()
            records.keys.filter { it !in pointed }.sortedWith { a, b -> compareBytes(a.bytes, b.bytes) }
        }

        /** [from]과 거기서 거슬러 올라가 닿는 기록. 내가 가진 것만 따라간다. */
        fun closure(from: Collection<Id>): Set<Id> {
            val seen = HashSet<Id>()
            val stack = ArrayList(from.filter { it in records })
            while (stack.isNotEmpty()) {
                val h = stack.removeAt(stack.size - 1)
                if (!seen.add(h)) continue
                stack += records.getValue(h).parents.filter { it in records && it !in seen }
            }
            return seen
        }

        /**
         * 내가 가진 기록 가운데 [member]를 방에 넣은 것이 있는지. 기록이 많은 방은 봉투 여럿으로 나뉘어 와서,
         * 앞의 것만 받은 동안에는 기록은 있어도 나를 들인 기록이 아직 없다. 그때는 나온 것이 아니라 들어가는 중이다.
         */
        fun admitted(member: Id): Boolean = records.values.any { r ->
            when (val act = r.act) {
                is Genesis -> r.writer == member || act.roster.any { it.member == member }
                is Add -> act.target == member
                else -> false
            }
        }

        /**
         * 지금 방에 있는 사람. 깨진 방에서는 갈라지기 전의 명단에서, 내가 아는 어느 가지에서든 내보내졌거나 나간 사람을 뺀다.
         * 방장이 서명한 내보내기는 인정되지 않은 가지의 것도 센다. 부방장의 것은 인정된 것만 센다. 그러지 않으면 아무나 남을 뺄 수 있다.
         */
        val audience: Set<Id> by lazy {
            if (!state.frozen) return@lazy state.members.keys
            val gone = records.values.mapNotNull { r ->
                when {
                    r.act is Leave -> r.writer
                    r.act is Kick && (r.line == Line.OWNER && r.writer == state.owner || r.hash in state.accepted) -> r.act.target
                    else -> null
                }
            }
            state.members.keys - gone.toSet()
        }

        fun role(member: Id): RoomRole = when (member) {
            state.owner -> RoomRole.OWNER
            in state.vices -> RoomRole.VICE
            else -> RoomRole.MEMBER
        }

        /** 따로 막혔거나, 전체가 막혀 있는데 역할이 없다. */
        fun muted(member: Id): Boolean = role(member) == RoomRole.MEMBER && (state.all || member in state.muted)

        /**
         * 이 사람의 글을 받아들일지. 깨진 방과 닫힌 방에서도 받기는 한다. 보낸 사람은 그런 줄 모르고 보냈을 수 있다.
         * 닫힌 방에 쓰지 못하게 하는 것은 쓰는 쪽의 [Rooms.canTalk]이다.
         */
        fun mayTalk(member: Id): Boolean = member in audience && !muted(member) && !state.dead

        /** 이 사람을 명단에 넣은 기록에 적힌 명함의 해시. */
        fun card(member: Id): Id? = when (val act = state.members[member]?.act) {
            is Add -> act.card
            is Genesis -> act.roster.find { it.member == member }?.card
            else -> null
        }
    }

    /** 한 방의 기록을 읽어 둔 것. 서명 확인이 비싸서, 새로 들어온 기록만 읽는다. */
    private class Loaded(
        var last: Long = 0, val records: HashMap<Id, Deed> = HashMap(), var resolved: Int = -1, var view: View? = null,
        /** 이 방이 이은 방들에서 넘어온 나가기 기록. */
        var carried: List<Deed>? = null,
    )

    private val loaded = HashMap<Long, Loaded>()

    private fun load(room: Long): Loaded {
        var l = loaded.getOrPut(room) { Loaded() }
        // 기록은 더해지기만 한다. 수가 맞지 않으면 쓰다가 되돌린 것이 남은 것이니 처음부터 다시 읽는다.
        repeat(2) {
            for ((row, wire) in store.roomRecordsAfter(room, l.last)) {
                val r = RecordFormat.open(wire)
                l.records[r.hash] = r
                l.last = row
            }
            if (l.records.size == store.roomRecordCount(room)) return l
            l = Loaded().also { loaded[room] = it }
        }
        return l
    }
    private val numbers = HashMap<Long, Id>()

    /** 기록을 처음부터 다시 달라고 할 연결. 내가 모르는 기록을 안다고 한 상대다. */
    private val behind = HashSet<Pair<Long, Long>>()

    /** 닫힌 방에서 이어지는 방으로 옮겨 간 횟수. [Engine]이 옮겼는지 알아보는 데 쓴다. */
    var moves = 0
        private set

    fun view(room: Long): View? {
        val l = load(room)
        if (l.carried?.size != store.carriedCount(room)) {
            l.carried = store.carried(room).map { RecordFormat.open(it.second) }
            l.resolved = -1
        }
        if (l.resolved != l.records.size) {
            val records = HashMap(l.records)
            l.view = Rules.resolve(records.values, l.carried!!)?.let { View(records, it) }
            l.resolved = records.size
        }
        return l.view
    }

    /** 내가 이 방에서 쓰는 번호. */
    fun number(room: RoomRow): Id = numbers.getOrPut(room.id) { Id(ECPrivateKey(room.key).getPublicKey().serialize()) }

    /** 방을 지웠다. */
    fun forget(room: Long) {
        loaded.remove(room)
        numbers.remove(room)
    }

    // 만들기와 초대

    /** [vices]가 아니면 부방장을 두지 않는 방이다. 방장이 나중에 바꿀 수 있다. */
    fun create(name: String, myName: String, vices: Boolean): RoomRow = db.tx { make(name, myName, if (vices) Rules.MAX_VICES else 0) }

    /** 반드시 [Db.tx] 안에서 부른다. */
    private fun make(name: String, myName: String, limit: Int): RoomRow {
        checkName(name)
        checkName(myName)
        val key = ECKeyPair.generate()
        val me = Id(key.publicKey.serialize())
        val wire = Pen.genesis(key.privateKey, me, Pen.card(store.identity.publicKey.serialize(), myName), limit, Rules.MAX_CAP)
        val row = store.addRoom(RecordFormat.open(wire).hash, name, key.privateKey.serialize(), myName)
        store.addRoomRecord(row.id, row.number, wire)
        return row
    }

    /** 들일 수 있는 사람인지. 방장과 부방장만 들인다. */
    fun canInvite(room: RoomRow): Boolean {
        val view = view(room.id) ?: return false
        return open(view) && view.role(number(room)) != RoomRole.MEMBER
    }

    /** 바꾸거나 글을 쓸 수 있는 방인지. 깨졌거나 닫혔거나 없어진 방은 읽기만 한다. */
    private fun open(view: View) = !view.state.frozen && !view.state.dead && view.state.closed == null

    /** 내가 지금 글을 쓸 수 있는지. */
    fun canTalk(room: RoomRow): Boolean = view(room.id)?.let { open(it) && it.mayTalk(number(room)) } ?: false

    /**
     * 내 기록 하나를 쓴다. 써도 받아들여지지 않을 것이면 쓰지 않고 false. 권한이 없거나, 대상이 방장이거나, 이미 그 상태인 경우다.
     * 다른 앱도 같은 규칙으로 계산하므로, 앱을 고쳐 억지로 써서 보내도 버려진다.
     */
    fun write(room: RoomRow, act: Act): Boolean {
        val (hash, wire) = draft(room, act) ?: return false
        db.tx { store.addRoomRecord(room.id, hash, wire) }
        return true
    }

    /** 쓸 기록을 만들기만 한다. 저장은 부른 쪽이 한다. 받아들여지지 않을 것이면 null. */
    private fun draft(room: RoomRow, act: Act): Pair<Id, ByteArray>? {
        val view = view(room.id) ?: return null
        val me = number(room)
        if (me !in view.state.members) return null
        // 나가기는 닫힌 방에서도 쓴다. 이어지는 방으로 옮기지 못한 채 나가는 사람을 그 방의 명단에서 빼야 한다.
        if (if (act is Leave) view.state.frozen || view.state.dead else !open(view)) return null
        // 방장 줄의 마지막 순번은 방을 닫거나 없애는 데만 쓴다. 그러지 않으면 한도가 찬 방을 이을 수 없다.
        if (me == view.state.owner && view.state.chain.size >= Rules.MAX_OWNER && act !is Close && act != Dissolve) return null
        val wire = try {
            Pen.write(ECPrivateKey(room.key), me, view.records.values, view.state, act)
        } catch (_: MalformedException) {
            // 이 줄에는 쓸 수 없는 종류다.
            return null
        }
        val record = RecordFormat.open(wire)
        val after = Rules.resolve(view.records.values + record, load(room.id).carried.orEmpty()) ?: return null
        val counted = if (record.line == Line.OWNER) after.chain.any { it.hash == record.hash } else record.line == Line.LEAVE || record.hash in after.accepted
        val before = view.state
        val done = counted && when (act) {
            is Kick -> act.target in before.members && act.target !in after.members
            is Promote -> act.target !in before.vices && act.target in after.vices
            is Demote -> act.target in before.vices && act.target !in after.vices
            is Mute -> (act.target in before.muted) != act.on && (act.target in after.muted) == act.on
            is MuteAll -> before.all != act.on && after.all == act.on
            is Limit -> before.limit != act.limit && after.limit == act.limit
            Leave -> me !in after.members
            Pin -> true
            is Close -> after.closed == act.next
            Dissolve -> after.dead
            else -> false
        }
        return if (done) record.hash to wire else null
    }

    /**
     * 방장의 앱은 새로 본 부방장의 기록을 확정한다. 확정한 뒤에는 그 부방장이 앞을 고쳐 쓰지 못한다. 쓴 것이 있으면 true.
     */
    fun pin(): Boolean {
        var wrote = false
        for (room in store.rooms()) {
            val view = view(room.id) ?: continue
            if (view.state.owner != number(room) || !open(view)) continue
            val seen = view.state.chain.flatMap { it.seen }.filter { it.line == Line.VICE }.map { it.hash }.toSet()
            val heads = view.records.values.filter { it.line == Line.VICE && it.hash in view.state.accepted }.groupBy { it.writer }.map { (_, line) -> line.maxBy { it.seq }.hash }
            if (heads.any { it !in seen } && write(room, Pin)) wrote = true
        }
        return wrote
    }

    /** 방의 글 사이에 표시할 "들어옴"과 "나감". [id]는 그 표시의 번호로, 같은 일에는 늘 같다. */
    class Mark(val member: RoomMember, val joined: Boolean, val id: Id)

    /**
     * 계산한 명단이 지난번에 표시한 것과 달라진 사람들. 어떤 기록 때문에 바뀌었든 표시한다.
     * 방에 막 들어와 처음 명단을 받았을 때는 표시할 것이 없다. [shown]으로 적기만 한다.
     */
    fun marks(room: RoomRow): List<Mark> {
        val view = view(room.id) ?: return emptyList()
        val changed = store.roomMembers(room.id).filter { it.identity != null && (it.number in view.audience) != it.shown }
        if (store.meta("${LocalStore.ROOM_SHOWN}-${room.id}") == null) {
            db.tx {
                changed.forEach { store.setShown(it.id, true) }
                store.setMeta("${LocalStore.ROOM_SHOWN}-${room.id}", ByteArray(1))
            }
            return emptyList()
        }
        return changed.map { Mark(it, !it.shown, Id(sha256(it.number.bytes + byteArrayOf(if (it.shown) 0 else 1)).copyOf(Envelope.ID_SIZE))) }
    }

    /** 방에서 사라진 사람. 연결을 지울 사람들이다. 내 기록을 아직 못 받았으면 아무도 없다. */
    fun gone(room: RoomRow): List<RoomMember> {
        val view = view(room.id) ?: return emptyList()
        return store.roomMembers(room.id).filter { it.number !in view.audience }
    }

    /**
     * 연락처에게 보낼 방 초대를 줄 세운다. 이미 초대해 두었으면 아무것도 하지 않는다.
     *
     * 초대에는 상대가 1회용 초대를 몇 개 만들어야 하는지 적는다. 지금 있는 사람 수에, 내가 먼저 초대해 두고 아직 답이 없는 사람 수를 더한다.
     * 그래야 여러 명을 한꺼번에 초대해도 그들끼리 연결할 초대가 모자라지 않는다.
     */
    fun invite(room: RoomRow, contact: Long): Boolean = db.tx { ask(room, contact, null) }

    /** [renew]가 있으면 함께 있는 방의 연결로 보내는, 그 방을 대신할 방의 초대다. 반드시 [Db.tx] 안에서 부른다. */
    private fun ask(room: RoomRow, contact: Long, renew: Boolean?): Boolean {
        val state = view(room.id)!!.state
        val asked = store.asked(room.id)
        if (contact in asked || inside(room, contact)) return false
        val plain = ByteWriter().u8(if (renew == null) NOTE_INVITE else NOTE_RENEW).raw(room.number.bytes).u16(minOf(state.members.size + asked.size, MAX_MEMBERS))
            .raw(number(room).bytes).text(room.myName).text(room.name)
        if (renew != null) plain.u8(if (renew) 1 else 0)
        store.addAsked(room.id, contact, clock())
        store.addNote(contact, Kind.ROOM_NOTE.code, plain.done())
        return true
    }

    /**
     * 방장이 사라졌거나 방이 깨졌을 때: 새 방을 만들고, 이 방에 남은 사람 가운데 연결된 사람을 모두 초대한다.
     * 초대는 이 방의 연결로 간다. 남은 사람이 내 연락처에 없어도 되게 하려는 것이다. 받은 사람이 수락해야 들어오고, 연결은 새로 맺는다.
     * 이미 만들어 둔 방이 있으면 그 방에, 아직 초대하지 않은 사람만 초대한다.
     */
    fun renew(room: RoomRow): RoomRow {
        val view = view(room.id) ?: error("room is not joined yet")
        val me = number(room)
        check(me in view.audience) { "not in this room" }
        val people = recipients(room.id)
        val owner = view.state.owner == me || people.any { it.number == view.state.owner && link(it)?.mailbox != null }
        return db.tx {
            val made = store.meta("${LocalStore.ROOM_RENEW}-${room.id}")?.let { store.room(ByteReader(it).i64()) }?.takeIf { canInvite(it) }
                ?: make(room.name, room.myName, view.state.limit).also { store.setMeta("${LocalStore.ROOM_RENEW}-${room.id}", ByteWriter().i64(it.id).done()) }
            for (m in people) {
                val c = link(m)?.takeIf { it.mailbox != null } ?: continue
                ask(made, c.id, owner)
            }
            made
        }
    }

    /** 이 연락처가 이미 이 방에 있는지. 같은 사람이 번호 둘로 들어오지 못하게 한다. */
    fun inside(room: RoomRow, contact: Long): Boolean {
        val identity = store.peerIdentity(contact)?.serialize() ?: return false
        val audience = view(room.id)?.audience ?: return false
        return store.roomMembers(room.id).any { it.number in audience && it.identity?.contentEquals(identity) == true }
    }

    /** 더 들을 수 있는 우편함 수. 참여자마다 하나씩 듣는다. */
    private fun spare(): Int = Limits.LISTEN_MAX - store.peers().size - store.connections().size - store.invites().count { it.state != InviteState.DONE }

    /**
     * 방 초대를 받아들인다. 방에서만 쓸 서명 키와, 초대한 사람이 나와 연결할 때 쓸 1회용 초대 하나를 만들어 그에게 보낸다.
     * 1대1 대화로 보내므로 이 초대는 둘만 안다. 방의 다른 사람과는 명단을 받은 뒤에 한 사람씩 잠긴 초대로 연결한다([repair]).
     * @throws RoomsFull 듣는 우편함이 거의 다 찼으면
     */
    fun accept(offer: RoomOffer, name: String, myName: String): RoomRow {
        checkName(name)
        checkName(myName)
        // 이미 들어간 방의 초대가 남아 있었다. 다시 들어가지 않는다.
        store.roomByNumber(offer.number)?.let { had ->
            db.tx { store.removeRoomOffer(offer.id) }
            return had
        }
        // 방의 사람마다 초대 하나와 연결 하나가 우편함을 듣는다. 들어온 뒤에 자리가 모자라면 연결이 조용히 멈추므로 미리 본다.
        if (Limits.LISTEN_MAX - spare() + 2 * offer.count > JOIN_LIMIT) throw RoomsFull()
        val identity = store.peerIdentity(offer.contact) ?: error("not connected yet")
        val key = ECKeyPair.generate()
        val secret = randomBytes(32)
        val plain = ByteWriter().u8(NOTE_ACCEPT).raw(offer.number.bytes).raw(key.publicKey.serialize()).text(myName).raw(secret)
        return db.tx {
            val row = store.addRoom(offer.number, name, key.privateKey.serialize(), myName)
            // 초대한 사람의 번호와 이름은 그가 말한 대로 적어 둔다. 기록과 명함을 받으면 거기에 맞는지 다시 본다.
            val inviter = store.addRoomMember(row.id, offer.member, identity.serialize(), offer.memberName, clock())
            invites.host(secret, row.id, inviter)
            store.setMeta("${LocalStore.ROOM_INVITER}-${row.id}", ByteWriter().i64(offer.contact).raw(offer.member.bytes).done())
            store.addNote(offer.contact, Kind.ROOM_NOTE.code, plain.done())
            store.removeRoomOffer(offer.id)
            // 방장과 부방장이 같은 방에 따로 초대했을 수 있다. 하나를 받았으면 나머지는 거절로 답하고 지운다.
            for (other in store.roomOffers().filter { it.number == offer.number }) {
                store.addNote(other.contact, Kind.ROOM_NOTE.code, ByteWriter().u8(NOTE_DECLINE).raw(other.number.bytes).done())
                store.removeRoomOffer(other.id)
            }
            row
        }
    }

    fun decline(offer: RoomOffer) = db.tx {
        store.addNote(offer.contact, Kind.ROOM_NOTE.code, ByteWriter().u8(NOTE_DECLINE).raw(offer.number.bytes).done())
        store.removeRoomOffer(offer.id)
    }

    /** 연락처에게서 온 방 초대나 그 답. 형식에 맞지 않으면 [MalformedException]. */
    sealed interface Note {
        class Invite(val room: Id, val count: Int, val member: Id, val memberName: String, val name: String, val renew: Boolean? = null) : Note
        class Accept(val room: Id, val member: Id, val name: String, val secret: ByteArray) : Note

        /** 들어온 사람이 들인 사람에게: 처음 보낸 초대로 연결되지 않았다. [time]에 새로 만든 이것으로 다시 해 달라. */
        class Retry(val room: Id, val secret: ByteArray, val time: Long) : Note
        class Decline(val room: Id) : Note

        /** 들인 사람이 들어온 사람에게: 그 방에서 연결해 줄 수 없다. [reason]은 [WHY_ABSENT]부터 [WHY_OUT]까지다. */
        class State(val room: Id, val reason: Int) : Note

        /** 방장이 다음 방장에게: 이 내용으로 이어지는 방의 첫 기록을 만들어 달라. */
        class Handover(val room: Id, val first: Genesis) : Note

        /** 다음 방장의 답: 서명한 첫 기록. */
        class Successor(val room: Id, val record: Deed, val wire: ByteArray) : Note
    }

    fun parseNote(plain: ByteArray): Note {
        val r = ByteReader(plain)
        val note = when (r.u8()) {
            NOTE_INVITE -> Note.Invite(Id(r.raw(RecordFormat.HASH)), r.u16(), Id(r.raw(RecordFormat.MEMBER)), r.text(), r.text())
            NOTE_ACCEPT -> Note.Accept(Id(r.raw(RecordFormat.HASH)), Id(r.raw(RecordFormat.MEMBER)), r.text(), r.raw(32))
            NOTE_RETRY -> Note.Retry(Id(r.raw(RecordFormat.HASH)), r.raw(32), r.i64())
            NOTE_DECLINE -> Note.Decline(Id(r.raw(RecordFormat.HASH)))
            NOTE_STATE -> Note.State(Id(r.raw(RecordFormat.HASH)), r.u8())
            NOTE_RENEW -> Note.Invite(Id(r.raw(RecordFormat.HASH)), r.u16(), Id(r.raw(RecordFormat.MEMBER)), r.text(), r.text(), r.flag())
            NOTE_HANDOVER -> {
                val room = Id(r.raw(RecordFormat.HASH))
                val limit = r.u8()
                val cap = r.u8()
                val roster = List(r.u16().also { if (it > MAX_MEMBERS) throw MalformedException("roster") }) { Entry(Id(r.raw(RecordFormat.MEMBER)), Id(r.raw(RecordFormat.HASH))) }
                Note.Handover(room, Genesis(limit, cap, roster, r.members(), r.members(), r.flag(), room))
            }
            NOTE_SUCCESSOR -> {
                val room = Id(r.raw(RecordFormat.HASH))
                val wire = r.blob()
                Note.Successor(room, RecordFormat.open(wire), wire)
            }
            else -> throw MalformedException("unknown room note")
        }
        r.end()
        if (note is Note.Invite && note.count !in 1..MAX_MEMBERS) throw MalformedException("member count")
        return note
    }

    /** 무엇이 바뀌었는지. */
    class Applied(val room: Long? = null, val offer: Boolean = false, val shown: Long? = null)

    /** 반드시 [Db.tx] 안에서 부른다. */
    fun apply(p: Peer, note: Note): Applied = when (note) {
        is Note.Invite -> {
            // 이미 들어가 있거나 들어가는 중인 방이면 무시한다. 한 사람이 초대를 끝없이 쌓지도 못한다.
            val waiting = store.roomOffers().filter { it.contact == p.id }
            // 방의 연결로는 그 방을 대신할 방의 초대만, 연락처의 연결로는 보통의 초대만 받는다.
            if (store.roomByNumber(note.room) != null || (note.renew == null) != (p.roomMember == null)) {
                // 끊긴 사람을 내보내고 다시 초대했는데 그 사람이 아직 그 방을 지우지 않았다. 말없이 버리면 초대한 쪽은 7일 동안 다시 초대하지 못한다.
                // 거절을 돌려주면 그 줄이 지워진다. 그 사람이 방을 나간 뒤에 바로 다시 초대할 수 있다.
                // 같은 거절이 아직 보낼 줄에 있으면 더 넣지 않는다. 같은 초대를 연달아 보내 줄을 쌓지 못한다.
                val decline = ByteWriter().u8(NOTE_DECLINE).raw(note.room.bytes).done()
                if (note.renew == null && p.roomMember == null && store.notes(p.id).none { it.plain.contentEquals(decline) }) {
                    store.addNote(p.id, Kind.ROOM_NOTE.code, decline)
                }
                Applied()
            } else if (note.renew != null) {
                // 한 사람이 한 방에서 걸어 둘 수 있는 것은 하나다. 새것이 오면 바꾼다.
                waiting.forEach { store.removeRoomOffer(it.id) }
                store.addRoomOffer(p.id, note.room, note.name, note.count, clock(), note.member, note.memberName, note.renew)
                Applied(offer = true)
            } else if (waiting.size >= MAX_OFFERS && waiting.none { it.number == note.room }) {
                Applied()
            } else {
                store.addRoomOffer(p.id, note.room, note.name, note.count, clock(), note.member, note.memberName)
                Applied(offer = true)
            }
        }
        is Note.Handover -> Applied(room = sign(p, note))
        is Note.Successor -> Applied(room = close(p, note))
        is Note.Accept -> Applied(room = admit(p, note))
        is Note.Retry -> Applied(room = retry(p, note))
        is Note.State -> Applied(shown = told(p, note))
        is Note.Decline -> {
            store.roomByNumber(note.room)?.let { store.removeAsked(it.id, p.id) }
            Applied()
        }
    }

    /** 내가 초대한 연락처가 받아들였다. 들이는 기록을 쓰고, 그가 보낸 초대로 연결하기 시작한다. */
    private fun admit(p: Peer, note: Note.Accept): Long? {
        val room = store.roomByNumber(note.room) ?: return null
        if (p.id !in store.asked(room.id)) return null
        store.removeAsked(room.id, p.id)
        val view = view(room.id) ?: return null
        val identity = store.peerIdentity(p.id) ?: return null
        val me = number(room)
        val people = store.roomMembers(room.id)
        if (!canInvite(room) || note.member == me || people.any { it.number == note.member } || inside(room, p.id)) return null
        try {
            ECPublicKey(note.member.bytes)
        } catch (_: InvalidKeyException) {
            return null
        }
        val wire = Pen.write(ECPrivateKey(room.key), me, view.records.values, view.state, Add(note.member, Pen.card(identity.serialize(), note.name)))
        val record = RecordFormat.open(wire)
        // 정원이 찼으면 써도 받아들여지지 않는다.
        if (Rules.resolve(view.records.values + record)?.members?.containsKey(note.member) != true) return null
        store.addRoomRecord(room.id, record.hash, wire)
        val added = store.addRoomMember(room.id, note.member, identity.serialize(), note.name, clock())
        // 그가 보낸 초대는 내가 쓴다. 방의 다른 사람과는 명단을 받은 그와 그 사람들이 짝마다 잠긴 초대를 만들어 연결한다([repair]).
        // 이 짝은 먼저 그가 1대1 대화로 보낸 초대로 연결한다. 7일이 지나도 안 되면 다른 짝처럼 번호가 큰 쪽이 만든다.
        invites.guest(Invite(note.secret, fingerprint(identity)), note.name, room.id, added)
        return room.id
    }

    /**
     * 내가 들인 사람이 초대를 다시 보냈다. 처음 것으로 한 인사가 서버에서 사라졌거나 내가 그 초대를 쓰기 전에 끝났다.
     * 보낸 연락처의 신원 키가 이 방 참여자의 명함과 같고, 그 사람이 지금 참여자이고, 그 사람을 들이는 기록을 내가 이 방에 썼을 때만 받는다.
     * 이어 만든 방에는 들이는 기록이 없으므로 받지 않는다. 거기서는 모두 보통 짝이다([repair]).
     * 받는 것은 하루에 한 번이다. 연달아 보내 그때마다 인사를 다시 하게 만들지 못한다.
     *
     * 닫힌 방의 것도 받는다. 닫힐 때 참여자였으면 된다. 들어온 사람은 나와 연결되기 전에는 기록이 없어서 방이 닫힌 것을 모르고,
     * 알려 줄 수 있는 사람은 나뿐이다. 그 사람이 이어지는 방에도 있으면 거기서 연결한다. 예전 방의 기록과 닫기는 그 연결로 간다.
     * 없으면 닫힌 방에서 연결해 닫힌 것만 알린다. 그렇게 만든 줄과 연결은 받은 때부터 7일 뒤에 다른 닫힌 방의 것처럼 지운다([late]).
     * 다른 사람이 전해 주는 소개는 닫힌 방에서 받지 않는다. 이 길만이다.
     */
    private fun retry(p: Peer, note: Note.Retry): Long? {
        val first = store.roomByNumber(note.room) ?: return null
        val view = view(first.id) ?: return null
        val identity = store.peerIdentity(p.id) ?: return null
        val key = identity.serialize()
        val now = clock()
        fun recent(stamp: String) = store.meta(stamp)?.let { now - ByteReader(it).i64() < Engine.DAY_MS } == true
        val joined = store.roomMembers(first.id).find { it.number in view.audience && it.identity?.contentEquals(key) == true }
        if (joined == null) {
            // 그 사람의 줄이 지금 명단에 하나도 없다. 내가 들였던 사람이면 방에 없다고만 알린다. 방이 그 뒤 어떻게 됐는지, 내가 아직 있는지는 알리지 않는다.
            // 연결은 맺지 않는다. 방에 들어온 적이 없는 사람에게 방의 기록을 줄 까닭이 없다.
            val was = admittedOnce(view, number(first), first, key) ?: return null
            val gate = "${LocalStore.ROOM_ANSWERED}-${was.id}"
            if (recent(gate)) return null
            store.addNote(p.id, Kind.ROOM_NOTE.code, state(first.number, WHY_OUT))
            store.setMeta(gate, ByteWriter().i64(now).done())
            return null
        }
        if (!admitted(view, number(first), joined)) return null
        // 내가 이 방에서 내보내졌다. 그 뒤의 일을 모르므로 연결하지 않는다. 연결하면 상대는 아무와도 이어지지 못할 방을 연결된 방으로 본다.
        // 이어 만든 방에서 내보내졌어도 같다. 첫 방의 명단에는 그대로 있지만 지금 있는 방에서는 아무와도 이어 줄 수 없다.
        // 그 사람이 참여자인 방까지만 본다. 그 사람이 먼저 내보내진 방에서는 내가 있든 없든 답이 같아야 한다.
        val out = generateSequence(first) { store.successor(it.id) }.takeWhile { r -> view(r.id)?.audience?.contains(joined.number) == true }
            .any { r -> view(r.id)?.let { number(r) !in it.audience } == true }
        // 기록으로 알릴 길이 없는 것은 1대1 대화로 까닭을 알린다([Note.State]). 이것도 하루에 한 번이다.
        val why = when {
            out -> WHY_GONE
            view.state.dead || view.state.frozen -> WHY_BROKEN
            // 이어진 방의 첫 명단에 그 사람은 있고 나는 없다. 내가 아직 옮기지 않은 것과는 다르다.
            else -> view.state.closed?.let { store.nextRoom(first.id, it) }?.let { RecordFormat.open(it).act as? Genesis }?.roster?.map { it.member }
                ?.takeIf { joined.number in it && number(first) !in it }?.let { WHY_ABSENT }
        }
        val gate = "${LocalStore.ROOM_RETRIED}-${joined.id}"
        val noted = why != null && !recent(gate)
        if (why != null && noted) {
            store.addNote(p.id, Kind.ROOM_NOTE.code, state(first.number, why))
            store.setMeta(gate, ByteWriter().i64(now).done())
        }
        if (out || view.state.dead) return null
        var room = first
        var member = joined
        var gone = false
        while (view(room.id)?.state?.closed != null) {
            val next = store.successor(room.id) ?: break
            val there = view(next.id) ?: break
            // 번호와 신원 키가 같은 그 사람이 그 방의 기록에 있었으면 따라간다. 지금 참여자가 아니면 거기서 멈춘다.
            // 그 방의 그 사람 앞으로 연결을 달아야 사라진 사람에게 기록을 보내는 길이 돌아, 내보내진 것을 알린다.
            // 없어지거나 깨진 방이어도 참여자면 그 방 앞으로 단다. 그 연결로 없어졌다는 기록이 간다.
            member = store.roomMembers(next.id).find { it.number == joined.number && it.identity?.contentEquals(key) == true } ?: break
            room = next
            if (member.number !in there.audience) {
                gone = true
                break
            }
        }
        // 사라진 사람에게는 알렸으면 더 받지 않고, 알리지 못했어도 [MAX_PARTED]번까지만 받는다.
        // "이 방에 있다"를 끝내 알리지 않는 사람이 7일마다 다시 보내 우편함 둘을 계속 듣게 만들지 못한다.
        val parted = store.parted(member.id)
        if (gone && (parted.told || parted.count >= MAX_PARTED)) return null
        val stamp = "${LocalStore.ROOM_RETRIED}-${member.id}"
        if (recent(stamp) && !(noted && stamp == gate)) return null
        if (!take(room, member, identity, note.secret, note.time)) return null
        store.setMeta(stamp, ByteWriter().i64(now).done())
        if (gone) store.setParted(member.id, count = parted.count + 1)
        return room.id
    }

    private fun state(room: Id, why: Int): ByteArray = ByteWriter().u8(NOTE_STATE).raw(room.bytes).u8(why).done()

    /**
     * 나를 들인 사람이 그 방에서 연결해 줄 수 없다고 알려 왔다. 그 방에 나를 들인 연락처가 보낸 것만 받는다.
     * 방의 상태는 바꾸지 않는다. 기록으로 증명된 것이 아니라 그 사람의 말이다. 화면에 띄울 까닭만 적어 둔다. 돌려주는 것은 안내가 뜰 방이다.
     * 반드시 [Db.tx] 안에서 부른다.
     */
    private fun told(p: Peer, note: Note.State): Long? {
        if (p.roomMember != null || note.reason !in WHY_ABSENT..WHY_OUT) return null
        val room = store.roomByNumber(note.room) ?: return null
        if (inviter(room)?.first != p.id) return null
        store.setMeta("${LocalStore.ROOM_WHY}-${room.id}", byteArrayOf(note.reason.toByte()))
        return generateSequence(room) { store.successor(it.id) }.last().id
    }

    /** 이 방이나 이 방이 이은 방에 대해 나를 들인 사람이 알려 온 까닭. 없으면 0. 지금 있는 방에만 띄운다. */
    fun why(room: RoomRow): Int =
        if (!current(room)) 0 else lineage(room.id).firstNotNullOfOrNull { store.meta("${LocalStore.ROOM_WHY}-${it.id}") }?.get(0)?.toInt() ?: 0

    /** 방을 지우기 전에 1대1 대화로 알릴 것 하나. [room]은 그 사람이 있는 방 가운데 내가 가진 가장 새 방이다. */
    class Farewell(val contact: Long, val name: String, val room: RoomRow, val plain: ByteArray, val member: Long = 0)

    /**
     * [rows]의 방에 내가 들였는데 아직 나와 방의 연결이 없는 사람들. 연락처로 남아 있는 사람만이다. [only]를 주면 그 연락처만 본다.
     * 이 방들을 지우면 그 사람이 초대를 다시 보내도 나는 그 방을 몰라 답하지 못한다. 그래서 지우기 전에 알린다.
     * 지금도 방에 있는 사람에게는 "더 연결해 줄 수 없다", 이미 방에 없는 사람에게는 "당신은 이 방에 없다"만이다.
     * 나갔거나 내보내진 것을 이미 기록으로 안 사람과, 다른 번호로 다시 들어와 있는 사람에게는 알리지 않는다.
     */
    fun farewells(rows: List<RoomRow>, only: Long? = null): List<Farewell> {
        val peers = store.peers().filter { it.mailbox != null && (only == null || it.id == only) }
            .mapNotNull { p -> store.peerIdentity(p.id)?.let { it.serialize().hex() to p } }.toMap()
        if (peers.isEmpty()) return emptyList()
        val out = ArrayList<Farewell>()
        val seen = HashSet<Pair<Long, Id>>()
        for (row in rows) {
            val view = view(row.id) ?: continue
            val me = number(row)
            val mine = view.records.values.filter { it.writer == me }.mapNotNull { (it.act as? Add)?.target }.toSet()
            for (m in store.roomMembers(row.id)) {
                val p = peers[m.identity?.hex()] ?: continue
                if (m.number !in mine || (p.id to row.number) in seen) continue
                // 그 사람을 이어진 방들로 따라간다. 어느 방에서든 연결돼 있으면 기록으로 안다.
                val trail = generateSequence(row to m) { (r, _) ->
                    store.successor(r.id)?.let { next -> store.roomMembers(next.id).find { it.number == m.number && it.identity?.contentEquals(m.identity) == true }?.let { next to it } }
                }.toList()
                if (trail.any { (_, x) -> store.connection(x.id)?.mailbox != null }) continue
                val (last, there) = trail.last()
                val present = view(last.id)?.audience?.contains(there.number) == true
                if (!present && (store.parted(there.id).told || inside(last, p.id))) continue
                seen += p.id to row.number
                out += Farewell(p.id, m.name, last, state(row.number, if (present) WHY_GONE else WHY_OUT), there.id)
            }
        }
        return out
    }

    /**
     * 이 연락처가 유일한 길인 방들: 이 연락처가 나를 들였고, 그 방(이어졌으면 지금 있는 방)에서 내가 아직 아무와도 연결되지 않았다.
     * 연락처를 지우면 초대를 다시 보낼 길도, 까닭을 들을 길도 없어진다.
     * 그 사람과 방에서 이미 연결돼 있으면 세지 않는다. 방의 연결은 연락처와 따로라서 연락처를 지워도 남는다.
     */
    fun relying(contact: Long): List<RoomRow> = store.rooms().filter { inviter(it)?.first == contact }.mapNotNull { row ->
        val last = generateSequence(row) { store.successor(it.id) }.last()
        last.takeIf { store.roomMembers(last.id).none { store.connection(it.id)?.mailbox != null } }
    }.distinctBy { it.id }

    /** 신원 키가 [key]인 사람을 이 방에 들이는 기록을 [me]가 쓴 적이 있으면 그 사람의 줄. 인정되지 않은 기록도 센다. 그 사람도 방에 없다. */
    private fun admittedOnce(view: View, me: Id, room: RoomRow, key: ByteArray): RoomMember? {
        val mine = view.records.values.filter { it.writer == me }.mapNotNull { (it.act as? Add)?.target }.toSet()
        return store.roomMembers(room.id).find { it.number in mine && it.identity?.contentEquals(key) == true }
    }

    /**
     * 명단에서 막 사라진 [m]에게 1대1 대화로 "당신은 이 방에 없다"를 알려야 하면 그 연락처. 줄 세운 쪽지는 [state]다.
     * 내가 들였고, 방에서 연결된 적이 없고, 연락처로 남아 있고, 다른 번호로 다시 들어와 있지 않은 사람이다([farewells]와 같은 조건).
     * 연결된 사람은 기록으로 안다. 반드시 [Db.tx] 안에서 부른다.
     */
    fun tellRemoved(room: RoomRow, m: RoomMember): Long? {
        val key = m.identity ?: return null
        val p = store.peers().find { it.mailbox != null && store.peerIdentity(it.id)?.serialize()?.contentEquals(key) == true } ?: return null
        val f = farewells(listOf(room), p.id).find { it.room.id == room.id && it.member == m.id && it.plain.last().toInt() == WHY_OUT } ?: return null
        store.addNote(p.id, Kind.ROOM_NOTE.code, f.plain)
        return p.id
    }

    /** [m]을 이 방에 들이는 기록을 [me]가 썼는지. 이어 만든 방의 첫 명단에 있는 사람은 아무도 들이지 않은 것으로 본다. */
    private fun admitted(view: View, me: Id, m: RoomMember): Boolean = view.state.members[m.number]?.let { it.act is Add && it.writer == me } == true

    /**
     * 참여자 [about]이 만든 것이 확인된 초대로 연결을 시작하거나, 받아 둔 초대를 더 나중 것으로 바꾼다. 했으면 true.
     * 누가 누구를 들였는지는 가리지 않는다. 내가 그 사람에게 줄 초대를 따로 만들어 두었어도 받는다.
     * 둘이 서로의 초대로 동시에 연결하게 되면 번호가 큰 쪽이 만든 것만 남는다([Invites]).
     * 견주는 것은 이 방에서 그 사람 앞으로 받아 둔 줄뿐이다. 닫힌 방의 줄은 그 방의 것으로 남는다.
     * 반드시 [Db.tx] 안에서 부른다.
     */
    private fun take(room: RoomRow, about: RoomMember, identity: IdentityKey, secret: ByteArray, time: Long): Boolean {
        if (store.connection(about.id)?.mailbox != null) return false
        val held = store.invites().find { it.room == room.id && it.roomMember == about.id && (it.state == InviteState.WAITING || it.state == InviteState.GREETED) }
        val invite = Invite(secret, fingerprint(identity))
        if (held == null) {
            // 초대와 그 뒤의 연결이 우편함을 하나씩 듣는다.
            if (spare() < 2) return false
            invites.guest(invite, about.name, room.id, about.id, time)
        } else {
            // 소개만 받았거나 인사만 보내고 답이 없다. 만든 쪽이 그 초대를 거두고 새로 만들었으면 예전 것으로는 영영 연결되지 않는다.
            // 같은 초대를 여러 사람이 차례로 전해 온 것이나 더 일찍 서명한 것으로는 바꾸지 않는다.
            // 두 때는 모두 만든 쪽의 시계로 적힌 것이라 두 폰의 시계를 견주지 않는다.
            if (held.secret.contentEquals(secret) || time <= (held.signedAt ?: 0)) return false
            invites.replace(held, invite, about.name, time)
        }
        return true
    }

    // 기록 주고받기

    /**
     * 방의 연결로 보내는 것의 앞머리: 방 번호, 표시, 내가 아는 마지막 기록들.
     * 표시는 "다시 달라"([AGAIN])와 "나는 이 방에 있다"([HERE])다. [HERE]는 내가 지금 있는 방의 것에만 켠다.
     * 이미 다른 방으로 이어진 예전 방의 기록과 글도 같은 연결로 나가는데, 거기에 켜면 상대가 적어 둔 표시를 예전 방 번호로 덮는다.
     */
    private fun header(room: RoomRow, again: Boolean): ByteWriter =
        header(room.number, view(room.id)?.heads.orEmpty().take(MAX_HEADS), (if (current(room)) HERE else 0) or if (again) AGAIN else 0)

    /** 내가 이 방에서 다른 방으로 옮겨 가지 않았는지. */
    private fun current(room: RoomRow): Boolean = store.successor(room.id) == null

    private fun header(number: Id, heads: List<Id>, flags: Int): ByteWriter {
        val w = ByteWriter().raw(number.bytes).u8(flags).u16(heads.size)
        heads.forEach { w.raw(it.bytes) }
        return w
    }

    private class Header(val room: Id, val again: Boolean, val here: Boolean, val heads: List<Id>)

    /**
     * 이 연결의 상대가 이 방으로 옮겨 왔는지. 이어 만든 방에서만 따진다.
     * 옮기지 않은 사람에게 보낸 소개는 버려지므로, 소개는 옮긴 것을 확인한 연결로만 보낸다.
     * 첫 명단에 없는 사람은 이 방에 초대를 받아 바로 들어온 사람이라 확인할 것이 없다. 그런 사람은 보낼 것이 없으면 아무 말도
     * 하지 않으므로, 알려 오기를 기다리면 번호가 가장 작은 새 사람은 들인 사람 말고는 누구와도 연결되지 못한다.
     */
    private fun here(c: Peer, room: RoomRow): Boolean =
        room.previous == null || store.meta("${LocalStore.ROOM_HERE}-${c.id}")?.contentEquals(room.number.bytes) == true ||
            c.roomMember?.let(store::roomMember)?.let { it.room == room.id && it.number !in carriedOver(room) } == true

    /**
     * 상대가 방 [room]에 있다고 알려 왔다. 내가 아직 그 방으로 옮기지 않았어도 적어 둔다. 상대는 한 번만 알린다.
     * 새 방 번호가 붙은 것을 받은 것만으로는 적지 않는다. 옮기지 않은 사람도 새 방의 첫 기록은 보낸다.
     */
    private fun arrived(p: Peer, room: Id, here: Boolean) {
        val key = "${LocalStore.ROOM_HERE}-${p.id}"
        // 내가 이미 떠난 방에 있다는 말은 적지 않는다. 적으면 지금 방의 표시가 지워진다.
        // 그 방에서 사라진 사람의 줄에 달린 연결은 그 방의 것만 오가므로 적는다. 적어야 그 사람을 뺀 기록을 보낸다([syncFor]).
        val mine = store.roomByNumber(room)
        if (!here || (mine != null && !current(mine) && p.roomMember?.let(store::roomMember)?.room != mine.id)) return
        if (store.meta(key)?.contentEquals(room.bytes) != true) store.setMeta(key, room.bytes)
    }

    /** 이어 만든 방이면 그 방의 첫 명단. 아니면 비어 있다. */
    private fun carriedOver(room: RoomRow): Set<Id> =
        (load(room.id).records[room.number]?.act as? Genesis)?.takeIf { it.previous != null }?.roster?.map { it.member }?.toSet().orEmpty()

    /** 소개의 서명에 들어갈 수 있는 방 번호: 이 방과, 이 방이 이은 방. 옮기기 전에 서명한 소개가 옮긴 뒤에도 쓰인다. */
    private fun signedIn(room: RoomRow): List<Id> = listOfNotNull(room.number, (load(room.id).records[room.number]?.act as? Genesis)?.previous)

    /** 한 번에 보낼 기록, 명함, 소개. [plain]을 보낸 뒤 [sent]를 부른다. */
    class SyncOut(val plain: ByteArray, val connection: Long, val records: List<Id>, val intros: List<Intro>, val again: Boolean, val told: Long? = null, val greeted: Boolean = false)

    /** 이 연결의 상대가 아직 모르는 것. 없으면 null. 한 봉투에 다 들어가지 않으면 [sent] 뒤에 다시 부른다. */
    fun syncFor(c: Peer, member: RoomMember, room: RoomRow): SyncOut? {
        val view = view(room.id)
        val known = store.knownRecords(c.id)
        val me = number(room)
        if (view != null && member.number !in view.audience) return parting(c, member, room, view, known)
        val people = store.roomMembers(room.id)
        var size = 0
        val records = ArrayList<Deed>()
        val cards = LinkedHashMap<Id, Pair<ByteArray, String>>()
        val pending = inOrder(view, known)
        val wires = ArrayList<Pair<Id, ByteArray>>()
        for (r in pending) {
            val wire = store.roomRecord(room.id, r.hash)!!
            val named = when (val act = r.act) {
                is Add -> listOf(act.target)
                is Genesis -> act.roster.map { it.member }
                else -> emptyList()
            }
            // 내보내졌거나 나간 사람의 이름과 신원 키는 새로 온 사람에게 알리지 않는다.
            val extra = named.filter { it !in cards && it in view!!.audience }.mapNotNull { n ->
                if (n == me) n to (store.identity.publicKey.serialize() to room.myName)
                else people.find { it.number == n }?.takeIf { it.identity != null }?.let { n to (it.identity!! to it.name) }
            }
            val cost = wire.size + 4 + extra.sumOf { RecordFormat.MEMBER + 8 + it.second.first.size + it.second.second.toByteArray().size }
            if (records.isNotEmpty() && size + cost > SYNC_ROOM) break
            size += cost
            records += r
            wires += r.hash to wire
            cards += extra
        }
        // 이 방이 이은 방에서 넘어온 나가기 기록. 이전 방에 없던 사람은 이것을 받아야 같은 명단을 계산한다.
        var more = pending.size > records.size
        if (!more && view != null) {
            for ((hash, wire) in store.carried(room.id).filter { it.first !in known }) {
                if (wires.isNotEmpty() && size + wire.size + 4 > SYNC_ROOM) {
                    more = true
                    break
                }
                size += wire.size + 4
                wires += hash to wire
            }
        }
        // 소개는 그 사람의 명함이 먼저 가 있어야 쓸 수 있다. 기록을 다 보낸 뒤에 넣는다.
        // 방을 옮기면서 한쪽만 따라온 소개는 쓸 수 없다.
        val now = clock()
        val intros = if (more || !here(c, room)) emptyList() else store.intros(member.id)
            .filter { i -> (i.about == 0L || people.any { it.id == i.about }) && people.any { it.id == i.target } && alive(i.proof, now) }.take(MAX_INTROS)
        val again = ((c.id to room.id) in behind || stuck(room, view)) && !store.askedAgain(c.id, clock())
        // 이어 만든 방으로 옮겼으면 보낼 것이 없어도 한 번은 알린다. 상대는 그것을 보고 이 연결로 소개를 보낸다.
        // 연결마다 하나만 적으므로 지금 있는 방에서만 알린다. 예전 방에서도 알리면 두 번 이은 방에서 서로 덮어써 끝없이 보낸다.
        val tell = room.previous != null && view != null && current(room) && store.meta("${LocalStore.ROOM_TOLD}-${c.id}")?.let { ByteReader(it).i64() } != room.id
        // 방금 답을 받아 연결됐으면 보낼 것이 없어도 한 번은 보낸다. 상대는 그것을 받을 때까지 답을 서버에 다시 넣는다.
        val greet = store.meta("${LocalStore.ROOM_GREET}-${c.id}") != null
        if (wires.isEmpty() && intros.isEmpty() && !again && !tell && !greet) return next(c, room, view, known)
        val w = header(room, again).u16(wires.size)
        wires.forEach { w.blob(it.second) }
        w.u16(cards.size)
        for ((n, card) in cards) w.raw(n.bytes).blob(card.first).text(card.second)
        w.u16(intros.size)
        for (i in intros) {
            val about = if (i.about == 0L) me else people.first { it.id == i.about }.number
            w.raw(about.bytes).raw(people.first { it.id == i.target }.number.bytes).raw(i.sealed).raw(i.proof)
        }
        return SyncOut(w.done(), c.id, wires.map { it.first }, intros, again, room.id.takeIf { tell }, greet)
    }

    /**
     * 이 방에서 [member]를 뺀 기록. 방장이나 부방장의 내보내기 가운데 인정된 것과 본인의 나가기다. 여럿일 수 있다.
     * 들이는 기록이 정원이나 갈라진 줄에 밀려 인정되지 않은 사람은 뺀 기록이 없다.
     */
    private fun removals(view: View, member: Id): List<Deed> = view.records.values.filter { r ->
        when (val act = r.act) {
            is Leave -> r.writer == member
            is Kick -> act.target == member && (r.line == Line.OWNER && r.writer == view.state.owner || r.hash in view.state.accepted)
            else -> false
        }
    }

    /**
     * 방에서 사라진 사람에게 보낼 것. 그 사람을 뺀 기록과, 그것을 읽는 데 필요한 앞 기록들뿐이다. 명함과 소개는 붙이지 않는다.
     * 그 뒤의 기록까지 보내면 내보내진 사람이 그 뒤에 들어온 사람의 이름과 신원 키, 방의 변화를 받아 본다.
     * 앞머리에도 뺀 기록만 싣는다. 내가 아는 마지막 기록을 다 실으면 상대는 뒤처졌다고 보고 다시 달라고 한다.
     * 다시 온 초대로 맺은 연결이면([retry]) 그 사람이 이 방으로 옮겨 왔다고 알린 뒤에만 보낸다. 그 사람은 이 방을 아직 모르고, 모르는 방의 기록은 받아도 버린다.
     * 원래 있던 연결로는 기다리지 않고 바로 보낸다. 그 연결은 다 보내면 지워지므로, 기다리면 알리지 못한 채 지운다.
     * 뺀 기록이 없는 사람도 있다. 들인 기록이 인정되지 않았거나 정원에 밀린 사람이다. 그런 사람에게는 명함과 소개만 빼고 기록을 다 보낸다.
     * 그래야 자기가 명단에 없다는 것을 계산한다.
     */
    private fun parting(c: Peer, member: RoomMember, room: RoomRow, view: View, known: Set<Id>): SyncOut? {
        val greet = store.meta("${LocalStore.ROOM_GREET}-${c.id}") != null
        val out = removals(view, member.number).map { it.hash }.sortedWith { a, b -> compareBytes(a.bytes, b.bytes) }
        val wires = ArrayList<Pair<Id, ByteArray>>()
        if (store.meta("${LocalStore.ROOM_RETRIED}-${member.id}") == null || here(c, room)) {
            val needed = if (out.isEmpty()) view.records.keys else view.closure(out)
            var size = 0
            for (r in inOrder(view, known).filter { it.hash in needed }) {
                val wire = store.roomRecord(room.id, r.hash)!!
                if (wires.isNotEmpty() && size + wire.size + 4 > SYNC_ROOM) break
                size += wire.size + 4
                wires += r.hash to wire
            }
            // 이 방이 이은 방에서 넘어온 본인의 나가기.
            for ((hash, wire) in store.carried(room.id).filter { it.first !in known && RecordFormat.open(it.second).writer == member.number }) {
                if (wires.isNotEmpty() && size + wire.size + 4 > SYNC_ROOM) break
                size += wire.size + 4
                wires += hash to wire
            }
        }
        if (wires.isEmpty() && !greet) return null
        val w = header(room.number, out.ifEmpty { view.heads }.take(MAX_HEADS), if (current(room)) HERE else 0).u16(wires.size)
        wires.forEach { w.blob(it.second) }
        w.u16(0).u16(0)
        return SyncOut(w.done(), c.id, wires.map { it.first }, emptyList(), false, greeted = greet)
    }

    /**
     * 사라진 사람 [member]에게 그 사람을 뺀 기록을 다 보냈으면 그렇게 적는다. 적은 뒤에는 그 사람이 다시 보낸 초대를 받지 않는다([retry]).
     * 내보내진 사람이 초대를 거듭 보내 연결을 되살리고 기록을 처음부터 다시 받지 못한다. 다시 달라는 청으로도 지워지지 않는다.
     */
    fun partingDone(c: Peer, member: RoomMember, room: RoomRow) {
        val view = view(room.id) ?: return
        val out = removals(view, member.number)
        if (out.isEmpty() || member.number in view.audience) return
        val known = store.knownRecords(c.id)
        if (out.any { it.hash !in known }) return
        db.tx { store.setParted(member.id, told = true) }
    }

    /** 닫기는 받았는데 이어지는 방의 첫 기록이 없다. 가진 사람에게 다시 달라고 한다. */
    private fun stuck(room: RoomRow, view: View?): Boolean {
        val next = view?.state?.closed ?: return false
        return store.roomByNumber(next) == null && store.nextRoom(room.id, next) == null
    }

    /**
     * 닫힌 방을 잇는 방의 첫 기록을 보낸다. 닫기 기록 바로 뒤에 간다. 새 방에 들어가지 않는 예전 방장도 이것은 보낸다.
     * 받는 쪽은 자기가 그 명단에 있으면 옮겨 가고, 없으면 방이 닫혔다고만 보인다.
     */
    private fun next(c: Peer, room: RoomRow, view: View?, known: Set<Id>): SyncOut? {
        val next = view?.state?.closed?.takeIf { it !in known } ?: return null
        val wire = store.nextRoom(room.id, next) ?: return null
        return SyncOut(header(next, listOf(next), 0).u16(1).blob(wire).u16(0).u16(0).done(), c.id, listOf(next), emptyList(), false)
    }

    /** 상대가 모르는 기록을, 가리키는 기록이 먼저 오게 늘어놓는다. 그래야 중간까지만 받아도 쓸 수 있다. */
    private fun inOrder(view: View?, known: Set<Id>): List<Deed> {
        if (view == null) return emptyList()
        // 줄마다 순번이 하나씩 늘고 다른 줄은 해시로만 가리키므로 돌아오는 길이 없다.
        // 방장 줄은 4,000개까지 이어지므로 자기를 다시 부르는 식으로 세면 스택이 넘친다. 할 일을 쌓아 두고 센다.
        val depth = HashMap<Id, Int>()
        val todo = ArrayList<Deed>()
        for (start in view.records.values) {
            todo += start
            while (todo.isNotEmpty()) {
                val r = todo.last()
                if (r.hash in depth) {
                    todo.removeAt(todo.size - 1)
                    continue
                }
                val parents = r.parents.mapNotNull { view.records[it] }
                val missing = parents.filter { it.hash !in depth }
                if (missing.isEmpty()) {
                    depth[r.hash] = 1 + (parents.maxOfOrNull { depth.getValue(it.hash) } ?: 0)
                    todo.removeAt(todo.size - 1)
                } else {
                    todo += missing
                }
            }
        }
        return view.records.values.filter { it.hash !in known }
            .sortedWith(compareBy<Deed> { depth.getValue(it.hash) }.thenComparing { a, b -> compareBytes(a.hash.bytes, b.hash.bytes) })
    }

    /** 서버가 받았다. */
    fun sent(out: SyncOut) = db.tx {
        out.records.forEach { store.markKnown(out.connection, it) }
        out.intros.forEach { store.removeIntro(it) }
        if (out.again) store.setAskedAgain(out.connection, clock())
        if (out.told != null) store.setMeta("${LocalStore.ROOM_TOLD}-${out.connection}", ByteWriter().i64(out.told).done())
        if (out.greeted) store.setMeta("${LocalStore.ROOM_GREET}-${out.connection}", null)
    }

    class Card(val member: Id, val identity: ByteArray, val name: String)
    /** [about]이 [target]만 열 수 있게 잠근 초대([sealed])와 [about] 본인의 서명([proof]). */
    class Relay(val about: Id, val target: Id, val sealed: ByteArray, val proof: ByteArray)
    class SyncIn(val room: Id, val again: Boolean, val here: Boolean, val heads: List<Id>, val records: List<Pair<Deed, ByteArray>>, val cards: List<Card>, val intros: List<Relay>)

    /** 형식이나 서명이 맞지 않으면 [MalformedException]. */
    fun parseSync(plain: ByteArray): SyncIn {
        val r = ByteReader(plain)
        val h = header(r)
        val records = List(r.u16()) { r.blob().let { wire -> RecordFormat.open(wire) to wire } }
        val cards = List(r.u16()) { Card(Id(r.raw(RecordFormat.MEMBER)), r.blob(), r.text()) }
        val intros = List(r.u16()) { Relay(Id(r.raw(RecordFormat.MEMBER)), Id(r.raw(RecordFormat.MEMBER)), r.raw(SEALED), r.raw(PROOF)) }
        r.end()
        return SyncIn(h.room, h.again, h.here, h.heads, records, cards, intros)
    }

    /**
     * 방의 연결로 온 기록, 명함, 소개를 적용한다. 반드시 [Db.tx] 안에서 부른다. 방의 상태나 명단, 연결할 것이 바뀌었으면 true.
     *
     * 연결의 방이나 그 방이 이은 방의 것이면 그 방에 적용한다. 닫힌 방의 기록은 옮겨 단 연결로 계속 오간다.
     * 그러지 않으면 아직 옮기지 못한 사람이 닫기를 받지 못하고, 닫기가 둘이었다는 것도 알 수 없다.
     * 모르는 방의 것이면 내 방을 잇는 방의 첫 기록인지 본다.
     */
    fun receive(p: Peer, sync: SyncIn): Boolean {
        val member = p.roomMember?.let(store::roomMember) ?: return false
        arrived(p, sync.room, sync.here)
        place(member) { it.number == sync.room }?.let { return apply(p, it.member, it.room, sync) }
        val room = store.room(member.room) ?: return false
        var changed = false
        for ((record, wire) in sync.records) {
            // 이 폰에서는 지운 이전 방의 나가기 기록일 수 있다.
            if (carry(p, room, record, wire)) changed = true
            val first = record.act as? Genesis ?: continue
            if (record.hash == sync.room && first.previous == room.number) keepNext(room, record.hash, wire, mine = false)
        }
        val made = advance(room) ?: return changed
        val now = store.peer(p.id)?.roomMember?.let(store::roomMember)
        if (now != null && now.room == made.id) apply(p, now, made, sync)
        return true
    }

    private fun apply(p: Peer, member: RoomMember, room: RoomRow, sync: SyncIn): Boolean {
        val changed = absorb(p, member, room, sync)
        return advance(room) != null || changed
    }

    /** 이어지는 방의 첫 기록일 수 있는 것을 둔다. 닫기 기록이 가리키는 것만 쓰이므로, 그 전에는 몇 개까지만 둔다. */
    private fun keepNext(room: RoomRow, hash: Id, wire: ByteArray, mine: Boolean) {
        val closed = view(room.id)?.state?.closed
        val have = store.nextRooms(room.id)
        if (hash in have || (closed != null && closed != hash)) return
        if (closed == null) {
            if (!mine && have.size >= MAX_NEXT) return
            if (have.size >= 2 * MAX_NEXT) store.removeNextRoom(room.id, have.first())
        }
        store.addNextRoom(room.id, hash, wire)
    }

    /**
     * 이 방이 이은 방에서 쓴 나가기 기록이면 받아 둔다. 본인 서명이라 누가 전해도 유효하다. 한 사람 것을 끝없이 쌓지는 않는다.
     * 닫힌 방을 이은 방이 아니거나, 그 방의 첫 명단에 없는 사람의 것이면 받지 않는다.
     */
    private fun carry(p: Peer, room: RoomRow, record: Deed, wire: ByteArray): Boolean {
        if (record.act !is Leave || record.line != Line.LEAVE || record.roomNumber == room.number) return false
        val first = (load(room.id).records[room.number]?.act as? Genesis)?.takeIf { it.previous != null } ?: return false
        if (first.roster.none { it.member == record.writer }) return false
        store.markKnown(p.id, record.hash)
        val have = store.carried(room.id)
        if (have.any { it.first == record.hash } || have.count { RecordFormat.open(it.second).writer == record.writer } >= 2) return false
        store.addCarried(room.id, record.hash, wire)
        return true
    }

    private fun absorb(p: Peer, member: RoomMember, room: RoomRow, sync: SyncIn): Boolean {
        var changed = false
        val before = store.roomRecordCount(room.id) + store.carriedCount(room.id)
        val intake = Intake(room, load(room.id).records)
        // 방의 첫 기록부터 본다. 그것이 있어야 나머지를 누가 썼는지 가릴 수 있다.
        for ((record, wire) in sync.records.sortedBy { it.first.hash != room.number }) {
            if (record.roomNumber != room.number) {
                carry(p, room, record, wire)
                continue
            }
            if (intake.take(record)) {
                store.addRoomRecord(room.id, record.hash, wire)
                // 닫힌 방에서 뒤늦게 온 나가기는 이어지는 방들의 명단에서도 그 사람을 뺀다.
                if (record.act is Leave) {
                    var next = store.successor(room.id)
                    while (next != null) {
                        store.addCarried(next.id, record.hash, wire)
                        changed = true
                        next = store.successor(next.id)
                    }
                }
            }
            // 한도 때문에 받지 않은 것도 상대는 보냈다고 적는다. 빠진 것은 하루 한 번의 다시 받기로 채운다.
            store.markKnown(p.id, record.hash)
        }
        if (store.roomRecordCount(room.id) + store.carriedCount(room.id) != before) changed = true
        // 다시 달라는 청은 하루에 한 번만 들어준다. 들어줄 때마다 방의 기록을 처음부터 다시 보내야 한다.
        if (sync.again && !store.gaveAgain(p.id, clock())) {
            store.forgetKnown(p.id)
            store.setGaveAgain(p.id, clock())
        }
        val view = view(room.id) ?: return changed
        heard(p, room.id, view, sync.heads)
        val me = number(room)
        for (card in sync.cards) {
            // 신원 키로 읽히지 않는 바이트가 든 명함은 쓰지 않는다. 받아 두면 그 사람과 연결하려 할 때마다 앱이 멈춘다.
            if (card.member == me || identityKey(card.identity) == null || view.card(card.member) != Pen.card(card.identity, card.name)) continue
            val row = store.roomMembers(room.id).find { it.number == card.member }
            if (row == null) {
                store.addRoomMember(room.id, card.member, card.identity, card.name, clock())
            } else if (row.identity?.contentEquals(card.identity) != true || row.name != card.name) {
                // 초대한 사람이 말한 것과 기록이 다르면 기록을 따른다. 신원 키가 다르면 그 연결은 이 사람의 것이 아니다.
                if (row.identity != null && !row.identity.contentEquals(card.identity)) store.connection(row.id)?.let { store.removePeer(it.id) }
                store.setRoomMember(row.id, card.identity, card.name, clock())
            } else {
                continue
            }
            changed = true
        }
        // 닫히거나 없어진 방에서는 새로 연결하지 않는다.
        if (view.state.closed != null || view.state.dead) return changed
        val people = store.roomMembers(room.id)
        val rooms = signedIn(room)
        val now = clock()
        for (i in sync.intros) {
            val about = people.find { it.number == i.about } ?: continue
            if (i.target == me) {
                val identity = about.identity?.let(::identityKey) ?: continue
                if (about.number !in view.audience) continue
                if (store.connection(about.id)?.mailbox != null) continue
                // 소개는 그 사람 본인이 서명한 것만 받는다. 아무 소개나 받으면 방의 누구든 가짜 초대를 먼저 보내,
                // 진짜 초대가 쓰이지 못하게 두 사람의 연결을 여러 날 막을 수 있다.
                val signedIn = rooms.firstOrNull { signed(it, about.number, me, i.sealed, i.proof, now) } ?: continue
                val time = ByteReader(i.proof).i64()
                val secret = unlock(room, signedIn, about.number, time, i.sealed) ?: continue
                if (!take(room, about, identity, secret, time)) continue
                changed = true
            } else if (about.id == member.id) {
                // 보낸 사람이 자기 초대를 다른 사람에게 전해 달라고 했다. 남의 초대는 전하지 않는다. 본인의 서명이 있어야 받는 쪽이 믿는다.
                // 받을 사람과 아직 연결되지 않았어도 버리지 않고 쥔다. 연결되고 그 사람이 이 방에 온 것이 확인되면 보낸다([syncFor]).
                // 버리면 만든 쪽은 모르는 채로 초대가 끝나는 7일을 기다린다. 쥐는 것은 (만든 사람, 받을 사람)마다 하나다.
                val target = people.find { it.number == i.target }?.takeIf { it.number in view.audience } ?: continue
                if (rooms.none { signed(it, about.number, target.number, i.sealed, i.proof, now) }) continue
                store.addIntro(Intro(room.id, target.id, about.id, target.id, i.sealed, i.proof))
                changed = true
            }
        }
        return changed
    }

    /**
     * 받은 기록을 둘지 가린다. 서명이 맞는 기록이라도 끝없이 쌓이게 두지 않는다. 서명 키는 누구나 얼마든지 만들 수 있다.
     * - 방의 첫 기록을 받기 전에는 첫 기록만 받는다.
     * - 방에 들어온 적이 있는 사람이 쓴 것만 받는다. 첫 명단에 있거나, 방장이나 부방장이었던 사람이 들인 사람이다.
     * - 줄의 한도를 넘는 순번은 영영 유효하지 않으므로 받지 않는다.
     * - 한 사람이 쓴 기록은 줄 한도의 1.5배까지만 둔다. 한도보다 많이 두는 것은 갈라 쓴 줄도 봐야 방이 깨진 것을 알기 때문이다.
     * - 나가기 기록은 방 전체에 [MAX_LEAVES]개까지만 둔다.
     * - 앞 기록이 아직 없어서 적용하지 못하는 기록과, 부방장이었던 적이 없는 사람이 부방장 줄에 쓴 기록은
     *   한 사람에 [WAITING]개, 방 전체에 [WAITING_ROOM]개까지만 둔다.
     *
     * 한도 때문에 받지 않은 기록이 나중에 받을 수 있게 되면 하루 한 번의 다시 받기로 채워진다.
     */
    private class Intake(private val room: RoomRow, have: Map<Id, Deed>) {
        private val all = HashMap(have)
        private val whole = HashSet<Id>()
        private var owner: Id? = null
        private val everVice = HashSet<Id>()
        private val admitted = HashSet<Id>()
        private val count = HashMap<Pair<Id, Line>, Int>()
        private val waiting = HashMap<Id, Int>()
        private var waitingAll = 0
        private var leaves = 0

        init {
            all[room.number]?.let(::first)
            for (r in all.values) {
                val act = r.act
                if (act is Promote && r.line == Line.OWNER && r.writer == owner) everVice += act.target
            }
            for (r in all.values) {
                count.merge(r.writer to r.line, 1, Int::plus)
                if (r.line == Line.LEAVE) leaves++
                if (waits(r)) {
                    waiting.merge(r.writer, 1, Int::plus)
                    waitingAll++
                } else if (r.act is Add) {
                    admitted += r.act.target
                }
            }
        }

        /** 방의 첫 기록. 방장, 첫 명단, 넘겨받은 부방장이 적혀 있다. */
        private fun first(r: Deed) {
            val act = r.act as? Genesis ?: return
            owner = r.writer
            admitted += r.writer
            admitted += act.roster.map { it.member }
            everVice += act.vices
        }

        /** 앞 기록이 모두 있는지. */
        private fun whole(r: Deed): Boolean {
            if (r.hash in whole) return true
            val seen = HashSet<Id>()
            val stack = arrayListOf(r)
            while (stack.isNotEmpty()) {
                val x = stack.removeAt(stack.size - 1)
                if (x.hash in whole || !seen.add(x.hash)) continue
                for (h in x.parents) stack += all[h] ?: return false
            }
            whole += seen
            return true
        }

        private fun waits(r: Deed) = !whole(r) || r.line == Line.VICE && r.writer !in everVice || r.line == Line.OWNER && r.writer != owner

        fun take(r: Deed): Boolean {
            if (r.hash in all) return false
            if (r.hash == room.number) first(r)
            if (owner == null || r.writer !in admitted) return false
            val cap = when (r.line) {
                Line.OWNER -> Rules.MAX_OWNER
                Line.VICE -> Rules.MAX_VICE
                Line.LEAVE -> 2
            }
            if (r.seq > cap || (count[r.writer to r.line] ?: 0) >= cap * 3 / 2) return false
            if (r.line == Line.LEAVE && leaves >= MAX_LEAVES) return false
            all[r.hash] = r
            if (waits(r)) {
                if ((waiting[r.writer] ?: 0) >= WAITING || waitingAll >= WAITING_ROOM) {
                    all.remove(r.hash)
                    return false
                }
                waiting.merge(r.writer, 1, Int::plus)
                waitingAll++
            } else if (r.act is Add) {
                admitted += r.act.target
            }
            count.merge(r.writer to r.line, 1, Int::plus)
            if (r.line == Line.LEAVE) leaves++
            if (r.act is Promote && r.line == Line.OWNER && r.writer == owner) everVice += r.act.target
            return true
        }
    }

    /** 상대가 아는 기록을 들었다. 내가 아는 것은 그도 안다고 적고, 내가 모르는 것이 있으면 다시 달라고 할 준비를 한다. */
    private fun heard(p: Peer, room: Long, view: View, heads: List<Id>) {
        val known = store.knownRecords(p.id)
        (view.closure(heads) - known).forEach { store.markKnown(p.id, it) }
        if (heads.any { it !in view.records }) behind += p.id to room else behind -= p.id to room
    }

    // 글

    class TextIn(val room: Id, val here: Boolean, val heads: List<Id>, val seq: Long, val got: Long, val time: Long, val text: ByteArray)

    /** 방에 쓴 글 하나를 [c]에게 보낼 내용. [seq]는 이 연결에서 이 글의 순번이다. */
    fun text(room: RoomRow, c: Peer, seq: Long, time: Long, text: ByteArray): ByteArray =
        header(room, false).i64(seq).i64(c.roomGot).i64(time).raw(text).done()

    /** 반드시 [Db.tx] 안에서 부른다. */
    fun heard(p: Peer, room: RoomRow, text: TextIn) {
        arrived(p, room.number, text.here)
        view(room.id)?.let { heard(p, room.id, it, text.heads) }
    }

    // 닫기와 이어지는 방

    /** 방의 연결로 온 것이 어느 방의 것인지. 연결의 방이거나 그 방이 이은 방이다. [member]는 그 방에서 같은 사람이다. */
    class Place(val room: RoomRow, val member: RoomMember)

    fun place(member: RoomMember, match: (RoomRow) -> Boolean): Place? {
        var room = store.room(member.room) ?: return null
        var m = member
        while (true) {
            if (match(room)) return Place(room, m)
            room = room.previous?.let(store::room) ?: return null
            m = store.roomMembers(room.id).find { it.number == member.number } ?: return null
        }
    }

    /** 이 참여자와의 연결. 방이 닫혀 이어졌으면 이어지는 방으로 옮겨 단 연결이다. */
    fun link(member: RoomMember): Peer? {
        var m = member
        while (true) {
            store.connection(m.id)?.let { return it }
            val next = store.successor(m.room) ?: return null
            m = store.roomMembers(next.id).find { it.number == member.number } ?: return null
        }
    }

    /** 이 방과 이 방이 이은 방들. 가까운 것부터다. */
    fun lineage(room: Long): List<RoomRow> {
        val out = ArrayList<RoomRow>()
        var r = store.room(room)
        while (r != null) {
            out += r
            r = r.previous?.let(store::room)
        }
        return out
    }

    /** 방장이 넘기기를 청해 두고 답을 기다리는 중인 것. [member]는 다음 방장, [leaving]이면 방장이 새 방에 들어가지 않는다. */
    class Handover(val member: Long, val leaving: Boolean, val time: Long)

    fun handover(room: Long): Handover? = store.meta("${LocalStore.ROOM_HANDOVER}-$room")?.let(::ByteReader)?.let { Handover(it.i64(), it.u8() == 1, it.i64()) }

    /**
     * 방장을 [to]에게 넘기자고 청한다. 방은 [to]의 앱이 답할 때까지 그대로다. 답이 오면 방을 닫고 [to]가 방장인 방으로 잇는다.
     * 방장이 아니거나, [to]와 아직 연결되지 않았으면 false. 다른 사람에게 청해 둔 것이 있으면 이것으로 바꾼다.
     */
    fun handOver(room: RoomRow, to: RoomMember, leaving: Boolean): Boolean {
        val c = store.connection(to.id)?.takeIf { it.mailbox != null } ?: return false
        val first = successorOf(room, to.number, leaving) ?: return false
        db.tx {
            store.setMeta("${LocalStore.ROOM_HANDOVER}-${room.id}", ByteWriter().i64(to.id).u8(if (leaving) 1 else 0).i64(clock()).done())
            store.addNote(c.id, Kind.ROOM_NOTE.code, handoverNote(room, first))
        }
        return true
    }

    fun cancelHandOver(room: Long) = db.tx { store.setMeta("${LocalStore.ROOM_HANDOVER}-$room", null) }

    /** 방장이 방을 없앤다. 남은 사람들에게 알린 뒤 이 폰에서 지운다([leaving]). */
    fun dissolve(room: RoomRow): Boolean {
        if (view(room.id)?.state?.owner != number(room)) return false
        val (hash, wire) = draft(room, Dissolve) ?: return false
        db.tx {
            store.addRoomRecord(room.id, hash, wire)
            store.setMeta("${LocalStore.ROOM_HANDOVER}-${room.id}", null)
            store.setMeta("${LocalStore.ROOM_LEAVING}-${room.id}", ByteArray(1))
        }
        return true
    }

    /** 방장이 방을 닫거나 없애고 나가는 중이다. 남은 사람들에게 알린 뒤 지운다. 방 목록에는 보이지 않는다. */
    fun leaving(room: Long): Boolean = store.meta("${LocalStore.ROOM_LEAVING}-$room") != null

    private fun handoverNote(room: RoomRow, first: Genesis): ByteArray {
        val w = ByteWriter().u8(NOTE_HANDOVER).raw(room.number.bytes).u8(first.limit).u8(first.cap).u16(first.roster.size)
        for (e in first.roster) w.raw(e.member.bytes).raw(e.card.bytes)
        return w.members(first.vices).members(first.muted).u8(if (first.all) 1 else 0).done()
    }

    /**
     * 지금 이 방을 [next]가 방장인 방으로 이으면 그 방의 첫 기록에 들어갈 내용. 방장만 계산한다.
     * 명단은 지금의 순서에서 새 방장을 맨 앞에 두고, 정원을 넘으면 역할이 없는 사람을 뒤에서부터 뺀다.
     */
    private fun successorOf(room: RoomRow, next: Id, leaving: Boolean): Genesis? {
        val view = view(room.id) ?: return null
        val state = view.state
        val me = number(room)
        if (!open(view) || state.owner != me || next == me || next !in state.members) return null
        val vices = state.vices.filter { it != next }
        val named = vices.toSet() + next
        var order = listOf(next) + state.order.filter { it != next && !(leaving && it == me) }
        while (order.size > state.cap) order = order - (order.lastOrNull { it !in named } ?: break)
        val roster = order.map { Entry(it, view.card(it) ?: return null) }
        val muted = state.muted.filter { it in order && it !in named }.sortedWith { a, b -> compareBytes(a.bytes, b.bytes) }
        return Genesis(state.limit, state.cap, roster, vices, muted, state.all, room.number)
    }

    private fun same(a: Genesis, b: Genesis): Boolean =
        a.limit == b.limit && a.cap == b.cap && a.roster.map { it.member to it.card } == b.roster.map { it.member to it.card } &&
            a.vices == b.vices && a.muted.toSet() == b.muted.toSet() && a.muted.size == b.muted.size && a.all == b.all && a.previous == b.previous

    /**
     * 다음 방장이 될 내 앱: 방장이 보낸 내용으로 이어지는 방의 첫 기록에 서명해 돌려준다. 사용자에게 묻지 않는다.
     * 방장은 내용을 마음대로 정할 수 있지만, 그 방에서 방장이 할 수 없는 일을 새로 하게 되지는 않는다.
     * 방은 방장이 닫기를 쓸 때까지 그대로다.
     */
    private fun sign(p: Peer, note: Note.Handover): Long? {
        val member = p.roomMember?.let(store::roomMember) ?: return null
        val room = store.room(member.room)?.takeIf { it.number == note.room } ?: return null
        val view = view(room.id) ?: return null
        val me = number(room)
        val mine = note.first.roster.firstOrNull()?.takeIf { it.member == me } ?: return null
        if (!open(view) || view.state.owner != member.number || mine.card != Pen.card(store.identity.publicKey.serialize(), room.myName)) return null
        val wire = try {
            Pen.successor(ECPrivateKey(room.key), me, note.first)
        } catch (_: MalformedException) {
            return null
        }
        keepNext(room, RecordFormat.open(wire).hash, wire, mine = true)
        store.addNote(p.id, Kind.ROOM_NOTE.code, ByteWriter().u8(NOTE_SUCCESSOR).raw(room.number.bytes).blob(wire).done())
        return null
    }

    /**
     * 방장의 앱: 다음 방장이 서명한 첫 기록을 받았다. 지금 계산한 상태와 같을 때만 닫기를 쓴다.
     * 그사이 명단이나 권한이 바뀌었으면 바뀐 내용으로 다시 청한다. 닫기와 옮기기는 같은 DB 작업이다.
     */
    private fun close(p: Peer, note: Note.Successor): Long? {
        val member = p.roomMember?.let(store::roomMember) ?: return null
        val room = store.room(member.room)?.takeIf { it.number == note.room } ?: return null
        val pending = handover(room.id)?.takeIf { it.member == member.id } ?: return null
        val first = note.record.act as? Genesis ?: return null
        if (note.record.writer != member.number) return null
        val expected = successorOf(room, member.number, pending.leaving)
        if (expected == null) {
            store.setMeta("${LocalStore.ROOM_HANDOVER}-${room.id}", null)
            return room.id
        }
        if (!same(expected, first)) {
            store.addNote(p.id, Kind.ROOM_NOTE.code, handoverNote(room, expected))
            return null
        }
        val (hash, wire) = draft(room, Close(note.record.hash)) ?: return null
        store.addRoomRecord(room.id, hash, wire)
        keepNext(room, note.record.hash, note.wire, mine = true)
        store.setMeta("${LocalStore.ROOM_HANDOVER}-${room.id}", null)
        if (pending.leaving) store.setMeta("${LocalStore.ROOM_LEAVING}-${room.id}", ByteArray(1))
        advance(room)
        return room.id
    }

    /** 오래 쉬었다 돌아온 뒤 하루 동안은 옮기지 않는다. 그동안 닫기가 둘이었는지 드러날 시간을 준다. */
    private fun deferred(): Boolean = store.meta(RETURNED)?.let { clock() - ByteReader(it).i64() < Engine.DAY_MS } ?: false

    /**
     * 닫힌 방에서 이어지는 방으로 옮긴다. 닫기 기록이 가리키는 첫 기록이 있고 내가 그 명단에 있을 때만이다. 옮겼으면 새 방.
     * 반드시 [Db.tx] 안에서 부른다. 새 방을 만들고 연결을 옮겨 다는 것이 한 번에 남거나 하나도 남지 않는다.
     *
     * 사람들은 예전 방의 번호(서명 키)를 그대로 쓰고, 예전 방과 그 글은 읽기 전용으로 남는다.
     * 명단에 없으면 옮기지 않는다. 그 방은 닫혔다고만 보인다.
     */
    fun advance(room: RoomRow): RoomRow? {
        val view = view(room.id) ?: return null
        val next = view.state.closed ?: return null
        if (store.roomByNumber(next) != null || leaving(room.id) || deferred()) return null
        val wire = store.nextRoom(room.id, next) ?: return null
        val record = RecordFormat.open(wire)
        val first = record.act as? Genesis ?: return null
        val me = number(room)
        if (record.hash != next || first.previous != room.number || first.roster.none { it.member == me }) return null
        val made = store.addRoom(next, room.name, room.key, room.myName, room.id)
        store.addRoomRecord(made.id, next, wire)
        for ((hash, leave) in store.carried(room.id)) store.addCarried(made.id, hash, leave)
        for (r in view.records.values) if (r.act is Leave) store.addCarried(made.id, r.hash, store.roomRecord(room.id, r.hash)!!)
        val old = store.roomMembers(room.id).associateBy { it.number }
        for (e in first.roster) {
            val m = old[e.member]?.takeIf { it.identity != null && Pen.card(it.identity, it.name) == e.card }
            if (m == null) {
                // 새 방에 있는 사람인데 명함이 맞지 않아 연결을 옮기지 못했다. 그 사람 앞의 초대가 닫힌 방에 남으면 우편함을 계속 듣고,
                // 명함을 받아 새 방에서 다시 만들 때 줄이 둘이 된다. 새 방에 오지 않는 사람 앞의 것은 둔다. 그 연결로 방이 닫힌 것을 알린다.
                old[e.member]?.let { dropInvites(room.id, it.id) }
                continue
            }
            val id = store.addRoomMember(made.id, m.number, m.identity, m.name, m.learned)
            // 옮겨 온 사람은 이미 있던 사람이다. "들어옴"은 표시하지 않고, 여기서 빠지면 "나감"을 표시한다.
            store.setShown(id, true)
            store.moveConnection(m.id, id, made.id)
        }
        store.dropStrayIntros(made.id)
        store.setMeta("${LocalStore.ROOM_MOVED}-${made.id}", ByteWriter().i64(clock()).done())
        store.setMeta("${LocalStore.ROOM_SHOWN}-${made.id}", ByteArray(1))
        if (record.writer == me) store.setMeta("${LocalStore.ROOM_PROMOTED}-${made.id}", ByteArray(1))
        loaded.remove(made.id)
        numbers.remove(made.id)
        // 방장이 못 보고 닫아서 새 방에 빠진 내 기록을 새 방에 다시 쓴다. 들임은 다시 쓰지 않는다. 그 사람은 다시 초대해야 한다.
        val seen = view.closure(listOf(view.state.chain.last().hash))
        val names = ArrayList<String>()
        for (r in view.records.values.filter { it.line == Line.VICE && it.writer == me && it.hash in view.state.accepted && it.hash !in seen }.sortedBy { it.seq }) {
            when (val act = r.act) {
                is Add -> if (first.roster.none { it.member == act.target } && act.target in view.audience) old[act.target]?.name?.let(names::add)
                is Kick, is Mute, is MuteAll -> draft(made, act)?.let { (hash, again) -> store.addRoomRecord(made.id, hash, again) }
                else -> {}
            }
        }
        if (names.isNotEmpty()) store.setMeta("${LocalStore.ROOM_READD}-${made.id}", names.joinToString("\n").toByteArray())
        moves++
        return made
    }

    /** 닫기를 받아 두고 아직 옮기지 못한 방을 옮긴다. 옮겨서 생긴 방들. */
    fun advanceAll(): List<RoomRow> = db.tx { store.rooms().mapNotNull { advance(it) } }

    /** 지금 이 방의 글과 기록을 받을 사람들. 명함을 아는 참여자다. */
    fun recipients(room: Long): List<RoomMember> {
        val view = view(room) ?: return emptyList()
        return store.roomMembers(room).filter { it.number in view.audience && it.identity != null }
    }

    /** 오늘 받을 수 있는 양을 넘겼는지. 한 방이나 한 사람이 보관함을 다 채우지 못하게 한다. */
    fun full(c: Peer, room: Long): Boolean {
        val now = clock()
        return store.intake(c.id, now) >= MEMBER_INTAKE || store.roomIntake(room, now) >= ROOM_INTAKE || store.allRoomsIntake(now) >= ALL_INTAKE
    }

    // 끊어진 짝 잇기

    /**
     * 아직 연결하지 못한 참여자에게 쓸 초대를 새로 만든다. 번호가 큰 쪽이 만들어 받을 사람만 열 수 있게 잠그고, 연결된 사람이 전해 준다.
     * 방에 들어와 명함을 알게 됐거나, 만든 초대가 7일 안에 쓰이지 않았을 때 일어난다. 만든 것이 있으면 true.
     *
     * 들인 사람과 들어온 사람의 짝은 먼저 1대1 대화로 보낸 초대로 연결한다([retryInviter]). 들어온 지 7일이 지나도 안 되거나
     * 들어온 사람이 그 연락처를 지웠으면 이 짝도 번호가 큰 쪽이 만든다. 한쪽이 상대를 연락처에서 지워도 길이 남는다.
     * 누가 들였는지는 이 방의 들이는 기록으로만 본다. 이어 만든 방에서는 모두 보통 짝이다.
     */
    fun repair(): Boolean {
        val now = clock()
        var made = false
        for (room in store.rooms()) {
            if (retryInviter(room, now)) made = true
            val view = view(room.id) ?: continue
            val state = view.state
            val me = number(room)
            if (me !in view.audience || state.frozen || state.closed != null || state.dead) continue
            val rows = store.invites().filter { it.room == room.id && it.state != InviteState.DONE }
            val people = recipients(room.id)
            // 이어 만든 방에서는 옮겨 온 것을 확인한 사람에게만 전해 달라고 한다. 옮기지 않은 사람은 새 방의 소개를 버린다.
            val relays = people.filter { m -> store.connection(m.id)?.let { it.mailbox != null && here(it, room) } == true }
            val carried = carriedOver(room)
            val moved = store.meta("${LocalStore.ROOM_MOVED}-${room.id}")?.let { ByteReader(it).i64() }
            val inviter = inviter(room)
            for (m in people) {
                if (store.connection(m.id)?.mailbox != null) continue
                val mine = rows.filter { it.roomMember == m.id }
                val bigger = compareBytes(me.bytes, m.number.bytes) > 0
                if (m.number == inviter?.second) {
                    // 나를 들인 사람이다. 1대1 대화가 있고 들어온 지 7일이 안 됐으면 그 길로만 한다.
                    if (store.peer(inviter.first) != null && now - m.learned < Engine.RESEND_MS) continue
                    if (mine.isNotEmpty()) continue
                } else if (admitted(view, me, m)) {
                    // 내가 들인 사람이다. 그가 1대1 대화로 보낸 초대를 7일 동안 기다린다.
                    // 그 초대에 인사만 보낸 줄은 저절로 지워지지 않으므로, 7일이 넘은 그런 줄만 있으면 초대가 없는 것으로 친다.
                    if (now - m.learned < Engine.RESEND_MS) continue
                    if (mine.any { it.state != InviteState.GREETED || now - it.created < Engine.RESEND_MS }) continue
                } else if (mine.isNotEmpty()) {
                    continue
                }
                // 명함을 알면 곧바로 만든다. 다른 길로 올 초대가 없으므로 기다릴 것이 없다.
                // 방을 옮겨 온 짝만 옮긴 때부터 잠깐 기다린다. 옮긴 직후에 모두가 한꺼번에 초대를 만들지 않게 하려는 것이다.
                val waited = moved == null || me !in carried || m.number !in carried || now - moved >= GRACE_MS
                if (!bigger || !waited || relays.isEmpty() || spare() < 2) continue
                val secret = randomBytes(32)
                val via = pick(room, m, relays, emptyList())
                db.tx {
                    invites.host(secret, room.id, m.id)
                    val row = store.invites().first { it.secret.contentEquals(secret) }
                    val (sealed, proof) = lock(room, m.number, row.created, secret)
                    store.addIntro(Intro(room.id, via.id, 0, m.id, sealed, proof))
                    store.setMeta("${LocalStore.INVITE_RELAYS}-${row.id}", ByteWriter().i64(now).raw(via.number.bytes).done())
                }
                made = true
            }
            // 맡긴 사람이 받을 사람과 연결돼 있지 않으면 소개를 쥐고만 있다. 나는 그것을 알 수 없고, 인사가 오지 않는다는 것만 안다.
            // 한 시간이 지나도 인사가 없으면 같은 초대를 아직 맡기지 않은 사람에게 맡긴다. 모두 [MAX_RELAYS]명까지다.
            // 맡은 사람은 초대를 열지 못하지만, 전하지 않고 버릴 수는 있다. 그래서 한 사람에게만 기대지 않는다.
            for (row in rows) {
                val target = row.roomMember ?: continue
                if (row.state != InviteState.OFFERED) continue
                val m = people.find { it.id == target }?.takeIf { store.connection(it.id)?.mailbox == null } ?: continue
                val key = "${LocalStore.INVITE_RELAYS}-${row.id}"
                val r = store.meta(key)?.let(::ByteReader) ?: continue
                val last = r.i64()
                val asked = List(r.remaining / RecordFormat.MEMBER) { Id(r.raw(RecordFormat.MEMBER)) }
                if (asked.size >= MAX_RELAYS || now - last < GRACE_MS || !alive(row.created, now)) continue
                val left = relays.filter { it.number !in asked }
                if (left.isEmpty()) continue
                val via = pick(room, m, left, asked)
                db.tx {
                    // 다시 잠가도 비밀과 서명한 때는 같다. 받는 쪽은 같은 초대로 본다.
                    val (sealed, proof) = lock(room, m.number, row.created, row.secret)
                    store.addIntro(Intro(room.id, via.id, 0, m.id, sealed, proof))
                    val w = ByteWriter().i64(now)
                    (asked + via.number).forEach { w.raw(it.bytes) }
                    store.setMeta(key, w.done())
                }
                made = true
            }
        }
        return made
    }

    /** 이 방에 나를 들인 연락처와 그 사람의 방 번호. 내가 초대를 받아 들어온 방에만 있다. 이어 만든 방에는 없다. */
    private fun inviter(room: RoomRow): Pair<Long, Id>? =
        store.meta("${LocalStore.ROOM_INVITER}-${room.id}")?.let(::ByteReader)?.let { it.i64() to Id(it.raw(RecordFormat.MEMBER)) }

    /**
     * [m]에게 줄 초대를 맡길 사람을 [among]에서 고른다. [among]은 비어 있지 않다.
     * 먼저 [m]을 방에 들인 사람, 다음은 나를 들인 사람, 그다음은 아무나다. 들인 사람은 그 사람과 반드시 연결돼 있고,
     * 그 사람이 방에 들어올 때 이미 유일한 길이었으므로 새로 얻는 힘이 없다. 방장이나 부방장을 앞세우지 않는다.
     * 맡은 사람은 초대를 열지 못해도 전하지 않을 수는 있다. 정해진 사람이 늘 먼저 받으면 그 사람이 두 사람을 오래 떼어 놓을 수 있다.
     * 같은 까닭으로, 지난번 초대가 쓰이지 않고 끝났으면 그때 맡겼던 사람들은 다른 사람이 있는 한 고르지 않는다.
     */
    private fun pick(room: RoomRow, m: RoomMember, among: List<RoomMember>, asked: List<Id>): RoomMember {
        val before = store.meta("${LocalStore.ROOM_RELAYED}-${m.id}")?.let(::ByteReader)?.let { r -> List(r.remaining / RecordFormat.MEMBER) { Id(r.raw(RecordFormat.MEMBER)) } }.orEmpty()
        val fresh = among.filter { it.number !in before && it.number !in asked }.ifEmpty { among }
        for (first in listOf(admitter(room, m.number), admitter(room, number(room)))) fresh.find { it.number == first }?.let { return it }
        return fresh[random.nextInt(fresh.size)]
    }

    /**
     * [who]를 실제로 방에 들인 사람. 이어 만든 방의 첫 명단은 새 방장이 썼을 뿐이므로, 이 방이 이은 방들을 거슬러
     * 그 사람을 들이는 기록을 쓴 사람을 찾는다. 예전 방이 이 폰에 없거나 처음 방의 첫 명단에 있던 사람이면 모른다.
     */
    private fun admitter(room: RoomRow, who: Id): Id? {
        for (r in lineage(room.id)) {
            val record = view(r.id)?.state?.members?.get(who) ?: return null
            if (record.act is Add) return record.writer
        }
        return null
    }

    /**
     * 나를 들인 사람에게 준 초대는 1대1 대화로 보낸 하나뿐이었다. 그것이 쓰이지 않고 끝났으면 같은 길로 다시 보낸다. 보냈으면 true.
     * 그와 연결되기 전에는 방의 기록도 없고 전해 줄 사람도 없으므로, 번호와 상관없이 내가 만든다.
     * 들어온 지 7일이 지났고 내 번호가 더 크면 같은 초대를 방의 다른 사람에게도 맡긴다([repair]). 그가 나를 연락처에서 지웠을 수 있다.
     */
    private fun retryInviter(room: RoomRow, now: Long): Boolean {
        val (contact, number) = inviter(room) ?: return false
        val view = view(room.id)
        val state = view?.state
        if (state != null && (state.closed != null || state.dead || state.frozen)) return false
        val m = store.roomMembers(room.id).find { it.number == number } ?: return false
        if (store.connection(m.id) != null || store.invites().any { it.room == room.id && it.roomMember == m.id && it.state != InviteState.DONE }) return false
        if (store.peer(contact)?.mailbox == null || spare() < 2) return false
        val secret = randomBytes(32)
        val both = view != null && now - m.learned >= Engine.RESEND_MS && compareBytes(number(room).bytes, number.bytes) > 0
        db.tx {
            invites.host(secret, room.id, m.id)
            store.addNote(contact, Kind.ROOM_NOTE.code, ByteWriter().u8(NOTE_RETRY).raw(room.number.bytes).raw(secret).i64(now).done())
            // 아직 아무에게도 맡기지 않았다고 적어 둔다. 맡길 사람은 [repair]가 고른다.
            if (both) store.invites().first { it.secret.contentEquals(secret) }.let { store.setMeta("${LocalStore.INVITE_RELAYS}-${it.id}", ByteWriter().i64(0).done()) }
        }
        return true
    }

    /**
     * 닫힌 방에서 [member]가 다시 보낸 초대를 받은 지 7일이 안 됐는지([retry]). 그 줄과 연결은 방이 닫힌 때가 아니라 받은 때부터 센다.
     * 닫힌 지 오래된 방이면 그러지 않고는 만들자마자 지워진다.
     */
    fun late(member: Long, now: Long): Boolean = store.meta("${LocalStore.ROOM_RETRIED}-$member")?.let { now - ByteReader(it).i64() <= Engine.RESEND_MS } == true

    /**
     * 방 [room]에 남은 초대를, [member]가 있으면 그 사람 앞의 것만 지운다. 인사만 보낸 초대의 반쯤 만든 연결도 지운다.
     * [now]를 주면 닫힌 뒤에 받은 지 7일이 안 된 것은 둔다. 반드시 [Db.tx] 안에서 부른다.
     */
    private fun dropInvites(room: Long, member: Long? = null, now: Long? = null) {
        for (row in store.invites()) {
            if (row.room != room || row.state == InviteState.DONE || (member != null && row.roomMember != member)) continue
            if (now != null && row.roomMember != null && late(row.roomMember, now)) continue
            if (row.state == InviteState.GREETED) store.removePeer(row.contact!!)
            store.removeInvite(row.id)
        }
    }

    /** 답이 없는 초대를 7일 뒤에 거둔다. */
    fun expire() {
        val now = clock()
        db.tx {
            for (o in store.roomOffers()) if (now - o.created > Engine.RESEND_MS) store.removeRoomOffer(o.id)
            store.expireFailed(now - 8 * Engine.RESEND_MS)
            // 서명이 죽었거나 곧 죽을 소개는 전하지 않는다. 받는 쪽이 만든 쪽에서 이미 거둔 초대를 붙들게 된다.
            for (i in store.allIntros()) if (!alive(i.proof, now)) store.removeIntro(i)
            // 끝난 방에 남은 초대. 이어 만든 방으로 옮길 것은 옮긴 뒤다. 인사만 보낸 줄과 답을 다시 넣는 줄은 저절로 지워지지 않는다.
            for (room in store.rooms()) {
                val closed = store.meta("${LocalStore.ROOM_CLOSED}-${room.id}")?.let { ByteReader(it).i64() } ?: continue
                if (now - closed > Engine.RESEND_MS + Engine.DAY_MS) dropInvites(room.id, now = now)
            }
            store.expireAsked(now - Engine.RESEND_MS)
        }
    }

    /** 신원 키로 읽히면 그 키. 남이 보낸 바이트는 키가 아닐 수 있다. */
    private fun identityKey(bytes: ByteArray): IdentityKey? = try {
        IdentityKey(bytes)
    } catch (_: InvalidKeyException) {
        null
    }

    private fun checkName(name: String) = require(name.isNotBlank() && name.toByteArray().size <= MAX_NAME && cleanName(name) == name) { "name" }

    private fun ByteWriter.text(v: String) = blob(v.toByteArray())

    private fun ByteReader.text(): String {
        val data = blob()
        if (data.isEmpty() || data.size > MAX_NAME) throw MalformedException("name length")
        val name = try {
            data.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw MalformedException("name")
        }
        if (name.isBlank() || cleanName(name) != name) throw MalformedException("name")
        return name
    }

    private fun ByteWriter.members(v: List<Id>) = apply {
        u16(v.size)
        for (m in v) raw(m.bytes)
    }

    private fun ByteReader.members(): List<Id> = List(u16().also { if (it > MAX_MEMBERS) throw MalformedException("members") }) { Id(raw(RecordFormat.MEMBER)) }

    companion object {
        private const val AGAIN = 1
        private const val HERE = 2

        private fun header(r: ByteReader): Header {
            val room = Id(r.raw(RecordFormat.HASH))
            val flags = r.u8()
            if (flags and (AGAIN or HERE).inv() != 0) throw MalformedException("bad flags")
            return Header(room, flags and AGAIN != 0, flags and HERE != 0, List(r.u16()) { Id(r.raw(RecordFormat.HASH)) })
        }

        private fun ByteReader.flag(): Boolean = when (u8()) {
            0 -> false
            1 -> true
            else -> throw MalformedException("bad flag")
        }

        fun parseText(plain: ByteArray): TextIn {
            val r = ByteReader(plain)
            val h = header(r)
            val t = TextIn(h.room, h.here, h.heads, r.i64(), r.i64(), r.i64(), r.raw(r.remaining))
            // 앞 글자가 0이나 1이면 화면이 "빠진 글"이나 "들어옴/나감" 표시로 읽는다. 앱은 그런 글을 보내지 않는다.
            if (t.text.isEmpty() || t.text.size > Engine.MAX_TEXT || t.seq < 1 || t.text[0].toInt() in 0..1) throw MalformedException("room text")
            try {
                t.text.decodeToString(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                throw MalformedException("room text")
            }
            return t
        }

        /** 적용하지 못하고 기다리는 기록을 한 사람에 몇 개까지 둘지. */
        const val WAITING = 64

        /** 그런 기록을 한 방에 몇 개까지 둘지. */
        const val WAITING_ROOM = 256

        /** 한 방에 두는 나가기 기록의 수. 이만큼 사람이 드나든 방은 새 방으로 이어야 나가기가 다시 적용된다. */
        const val MAX_LEAVES = 512

        /** 방장 줄이 여기까지 차면 방을 이어야 한다고 알린다. */
        const val RENEW_AT = 3600

        /** 방과 참여자 이름의 UTF-8 바이트. */
        const val MAX_NAME = 96

        /** 새 방의 부방장 수. 방장이 나중에 바꿀 수 있다. */
        private const val NOTE_INVITE = 1
        private const val NOTE_ACCEPT = 2
        private const val NOTE_RETRY = 7
        private const val NOTE_DECLINE = 3
        private const val NOTE_STATE = 8

        /** [Note.State]의 까닭: 이어진 방에 나는 없다, 방을 더 쓸 수 없다, 내가 더 연결해 줄 수 없다, 당신은 이 방에 없다. */
        const val WHY_ABSENT = 1
        const val WHY_BROKEN = 2
        const val WHY_GONE = 3
        const val WHY_OUT = 4
        private const val NOTE_RENEW = 4
        private const val NOTE_HANDOVER = 5
        private const val NOTE_SUCCESSOR = 6

        /** 닫기를 받기 전에 받아 두는, 이어지는 방의 첫 기록일 수 있는 것의 수. */
        private const val MAX_NEXT = 4

        /** 방의 글 봉투 앞에 붙이는 방 번호의 앞부분. 받는 쪽이 풀기 전에 어느 방의 글인지 본다. */
        const val TAG = 8

        /** 오래 쉬었다 돌아온 때를 적는 meta. */
        const val RETURNED = "returned"

        /** 명단이 가장 클 때: 정원, 방장, 정원 밖의 부방장. */
        private const val MAX_MEMBERS = 2 * Rules.MAX_CAP + 1
        private const val MAX_HEADS = 48

        /** 한 연락처에게서 받아 두는, 아직 답하지 않은 방 초대. */
        private const val MAX_OFFERS = 20
        private const val MAX_INTROS = 24

        /** 소개에 하는 서명의 쓰임. 같은 열쇠로 한 기록의 서명과 섞이지 않게 한다. */
        // 문구의 번호 1은 초대의 비밀에 바로 서명하던 때의 것이다. 그때의 서명은 받지 않는다.
        private val INTRO = "Thyrida room introduction 2".toByteArray()
        private val LOCK = "Thyrida room invite lock 1".toByteArray()

        /** 소개의 증명: 만든 때(8)와 서명(64). */
        private const val PROOF = 72

        /** 잠긴 초대: 한 번 쓰는 공개 키(33)와 잠근 비밀(32). */
        private const val SEALED = 33 + Seal.OVERHEAD + 32

        /**
         * 서명에도 잠글 때에도 묶는 값: 쓰임 | 방 번호 | 만든 사람 | 받을 사람 | 만든 때.
         * 받을 사람이 들어 있어서, 자기 몫으로 받은 초대를 서명째 남에게 넘겨도 쓰이지 않는다.
         */
        private fun bound(room: Id, by: Id, target: Id, time: Long) =
            INTRO + ByteWriter().raw(room.bytes).raw(by.bytes).raw(target.bytes).i64(time).done()

        private fun lockKey(shared: ByteArray, once: ByteArray, bound: ByteArray) = HKDF.deriveSecrets(shared, LOCK + once + bound, 32)

        /**
         * 초대의 비밀을 [target]만 열 수 있게 잠그고 서명한다. 한 번 쓰고 버리는 키와 받을 사람의 방 번호(그 방에서만 쓰는 공개 키)로
         * 키를 맞춘다. 전해 주는 사람은 서명과 수명만 볼 수 있다. 비밀을 모르므로 초대의 우편함도 모른다.
         * 서명은 한 번 쓰는 공개 키와 잠근 것에 한다.
         */
        private fun lock(room: RoomRow, target: Id, time: Long, secret: ByteArray): Pair<ByteArray, ByteArray> {
            val key = ECPrivateKey(room.key)
            val once = ECKeyPair.generate()
            val bound = bound(room.number, Id(key.getPublicKey().serialize()), target, time)
            val public = once.publicKey.serialize()
            val sealed = public + Seal.seal(lockKey(once.privateKey.calculateAgreement(ECPublicKey(target.bytes)), public, bound), bound, secret)
            return sealed to ByteWriter().i64(time).raw(key.calculateSignature(bound + sealed)).done()
        }

        /** [by]가 방 [signedIn]에서 나에게 잠가 보낸 초대의 비밀. 내 것이 아니거나 바뀌었으면 null. 서명은 먼저 확인한다([signed]). */
        private fun unlock(room: RoomRow, signedIn: Id, by: Id, time: Long, sealed: ByteArray): ByteArray? {
            if (sealed.size != SEALED) return null
            val key = ECPrivateKey(room.key)
            val bound = bound(signedIn, by, Id(key.getPublicKey().serialize()), time)
            val public = sealed.copyOf(33)
            return try {
                Seal.open(lockKey(key.calculateAgreement(ECPublicKey(public)), public, bound), bound, sealed.copyOfRange(33, sealed.size))?.takeIf { it.size == 32 }
            } catch (_: InvalidKeyException) {
                null
            }
        }

        /**
         * 소개의 초대가 아직 넉넉히 살아 있는지. 초대는 만든 때부터 7일 동안 유효하고, 만든 쪽은 그때 초대를 거둔다.
         * 수명이 하루도 남지 않은 소개는 전하는 쪽도 받는 쪽도 버린다. 받으면 곧 거둬질 초대에 인사를 보내게 된다.
         */
        private fun alive(time: Long, now: Long): Boolean = now - time <= Engine.RESEND_MS - Engine.DAY_MS && time - now <= Engine.DAY_MS

        private fun alive(proof: ByteArray, now: Long): Boolean = proof.size == PROOF && alive(ByteReader(proof).i64(), now)

        /** [by]가 방 [room]에서 [sealed]를 [target]에게 준다고 한 서명이 맞고 초대가 살아 있을 때의 것인지([alive]). */
        private fun signed(room: Id, by: Id, target: Id, sealed: ByteArray, proof: ByteArray, now: Long): Boolean {
            if (!alive(proof, now)) return false
            val r = ByteReader(proof)
            val time = r.i64()
            return try {
                ECPublicKey(by.bytes).verifySignature(bound(room, by, target, time) + sealed, r.raw(64))
            } catch (_: InvalidKeyException) {
                false
            }
        }

        /** 한 봉투에 넣는 기록과 명함의 바이트. */
        private const val SYNC_ROOM = 9_000

        /** 초대를 받지 못한 채 명함만 알게 됐을 때, 초대가 뒤따라오는지 기다리는 시간. */
        const val GRACE_MS = 3_600_000L

        /** 초대 하나의 소개를 맡기는 사람의 수. 처음 맡긴 사람까지 센다. */
        const val MAX_RELAYS = 3

        /** 방에서 사라진 사람이 다시 보낸 초대를 받는 횟수. 그 방의 그 사람마다 센다. */
        const val MAX_PARTED = 3

        /** 듣는 우편함이 이만큼 넘게 되면 새 방에 들어가지 않는다. */
        const val JOIN_LIMIT = 360

        /** 한 방에서 하루에 받아 보관함에 쓰는 바이트, 그 가운데 한 사람의 몫, 모든 방을 합친 양. */
        const val ROOM_INTAKE = 256L shl 10
        const val MEMBER_INTAKE = 64L shl 10
        const val ALL_INTAKE = 512L shl 10

        /** 한 연결로 하루에 받는 기록 묶음의 바이트. 한도까지 찬 방의 기록을 처음 받을 때 드는 양보다 넉넉하다. */
        const val SYNC_INTAKE = 4L shl 20
    }
}

/** 듣는 우편함이 거의 다 차서 새 방에 들어갈 수 없다. 방이나 연락처를 줄여야 한다. */
class RoomsFull : Exception("too many mailboxes to join another room")

/**
 * 방과 참여자의 이름에서 줄바꿈, 제어 문자, 글의 방향을 바꾸는 문자, 보이지 않는 문자를 뺀다. 있으면 화면의 다른 글처럼 보이게 꾸밀 수 있다.
 * 글자를 잇는 U+200C와 U+200D는 페르시아어 같은 글과 이모지에 쓰이므로 둔다. 받은 이름에 이런 문자가 있으면 받지 않는다.
 */
fun cleanName(name: String): String = name.filterNot {
    it.isISOControl() || it == '\u061C' || it == '\u200B' || it in '\u200E'..'\u200F' || it in '\u2028'..'\u202E' ||
        it in '\u2060'..'\u2069' || it == '\uFEFF'
}
