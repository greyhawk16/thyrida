package mailbox.core

import mailbox.core.group.Act
import mailbox.core.group.Add
import mailbox.core.group.Demote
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
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.InvalidKeyException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.ecc.ECPublicKey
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

        /** 이 사람의 글을 받아들일지. 깨진 방에서도 받기는 한다. 보낸 사람은 깨진 줄 모르고 보냈을 수 있다. */
        fun mayTalk(member: Id): Boolean = member in audience && !muted(member) && !state.dead && state.closed == null

        /** 이 사람을 명단에 넣은 기록에 적힌 명함의 해시. */
        fun card(member: Id): Id? = when (val act = state.members[member]?.act) {
            is Add -> act.card
            is Genesis -> act.roster.find { it.member == member }?.card
            else -> null
        }
    }

    /** 한 방의 기록을 읽어 둔 것. 서명 확인이 비싸서, 새로 들어온 기록만 읽는다. */
    private class Loaded(var last: Long = 0, val records: HashMap<Id, Deed> = HashMap(), var resolved: Int = -1, var view: View? = null)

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
    private val behind = HashSet<Long>()

    fun view(room: Long): View? {
        val l = load(room)
        if (l.resolved != l.records.size) {
            val records = HashMap(l.records)
            l.view = Rules.resolve(records.values)?.let { View(records, it) }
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

    fun create(name: String, myName: String): RoomRow {
        checkName(name)
        checkName(myName)
        val key = ECKeyPair.generate()
        val me = Id(key.publicKey.serialize())
        val wire = Pen.genesis(key.privateKey, me, Pen.card(store.identity.publicKey.serialize(), myName), VICES, Rules.MAX_CAP)
        return db.tx {
            val row = store.addRoom(RecordFormat.open(wire).hash, name, key.privateKey.serialize(), myName)
            store.addRoomRecord(row.id, row.number, wire)
            row
        }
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
        val view = view(room.id) ?: return false
        val me = number(room)
        if (!open(view) || me !in view.state.members) return false
        // 방장 줄의 마지막 순번은 방을 닫거나 없애는 데만 쓴다. 그러지 않으면 한도가 찬 방을 이을 수 없다.
        if (me == view.state.owner && view.state.chain.size >= Rules.MAX_OWNER) return false
        val wire = try {
            Pen.write(ECPrivateKey(room.key), me, view.records.values, view.state, act)
        } catch (_: MalformedException) {
            // 이 줄에는 쓸 수 없는 종류다.
            return false
        }
        val record = RecordFormat.open(wire)
        val after = Rules.resolve(view.records.values + record) ?: return false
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
            else -> false
        }
        if (!done) return false
        db.tx { store.addRoomRecord(room.id, record.hash, wire) }
        return true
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
        if (store.meta("room-shown-${room.id}") == null) {
            db.tx {
                changed.forEach { store.setShown(it.id, true) }
                store.setMeta("room-shown-${room.id}", ByteArray(1))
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
    fun invite(room: RoomRow, contact: Long): Boolean {
        val state = view(room.id)!!.state
        val asked = store.asked(room.id)
        if (contact in asked || inside(room, contact)) return false
        val plain = ByteWriter().u8(NOTE_INVITE).raw(room.number.bytes).u16(minOf(state.members.size + asked.size, MAX_MEMBERS))
            .raw(number(room).bytes).text(room.myName).text(room.name).done()
        db.tx {
            store.addAsked(room.id, contact, clock())
            store.addNote(contact, Kind.ROOM_NOTE.code, plain)
        }
        return true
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
     * 방 초대를 받아들인다. 방에서만 쓸 서명 키와, 지금 있는 사람마다 하나씩 쓸 1회용 초대를 만들어 초대한 사람에게 보낸다.
     * @throws RoomsFull 듣는 우편함이 거의 다 찼으면
     */
    fun accept(offer: RoomOffer, name: String, myName: String): RoomRow {
        checkName(name)
        checkName(myName)
        if (Limits.LISTEN_MAX - spare() + offer.count > JOIN_LIMIT) throw RoomsFull()
        val identity = store.peerIdentity(offer.contact) ?: error("not connected yet")
        val key = ECKeyPair.generate()
        val secrets = List(offer.count) { randomBytes(32) }
        val plain = ByteWriter().u8(NOTE_ACCEPT).raw(offer.number.bytes).raw(key.publicKey.serialize()).text(myName).u16(secrets.size)
        secrets.forEach { plain.raw(it) }
        return db.tx {
            val row = store.addRoom(offer.number, name, key.privateKey.serialize(), myName)
            // 초대한 사람의 번호와 이름은 그가 말한 대로 적어 둔다. 기록과 명함을 받으면 거기에 맞는지 다시 본다.
            store.addRoomMember(row.id, offer.member, identity.serialize(), offer.memberName, clock())
            for (s in secrets) invites.host(s, row.id, null)
            store.addNote(offer.contact, Kind.ROOM_NOTE.code, plain.done())
            store.removeRoomOffer(offer.id)
            row
        }
    }

    fun decline(offer: RoomOffer) = db.tx {
        store.addNote(offer.contact, Kind.ROOM_NOTE.code, ByteWriter().u8(NOTE_DECLINE).raw(offer.number.bytes).done())
        store.removeRoomOffer(offer.id)
    }

    /** 연락처에게서 온 방 초대나 그 답. 형식에 맞지 않으면 [MalformedException]. */
    sealed interface Note {
        class Invite(val room: Id, val count: Int, val member: Id, val memberName: String, val name: String) : Note
        class Accept(val room: Id, val member: Id, val name: String, val secrets: List<ByteArray>) : Note
        class Decline(val room: Id) : Note
    }

    fun parseNote(plain: ByteArray): Note {
        val r = ByteReader(plain)
        val note = when (r.u8()) {
            NOTE_INVITE -> Note.Invite(Id(r.raw(RecordFormat.HASH)), r.u16(), Id(r.raw(RecordFormat.MEMBER)), r.text(), r.text())
            NOTE_ACCEPT -> Note.Accept(Id(r.raw(RecordFormat.HASH)), Id(r.raw(RecordFormat.MEMBER)), r.text(), List(r.u16()) { r.raw(32) })
            NOTE_DECLINE -> Note.Decline(Id(r.raw(RecordFormat.HASH)))
            else -> throw MalformedException("unknown room note")
        }
        r.end()
        if (note is Note.Invite && note.count !in 1..MAX_MEMBERS) throw MalformedException("member count")
        if (note is Note.Accept && note.secrets.size !in 1..MAX_MEMBERS) throw MalformedException("invite count")
        return note
    }

    /** 무엇이 바뀌었는지. */
    class Applied(val room: Long? = null, val offer: Boolean = false)

    /** 반드시 [Db.tx] 안에서 부른다. */
    fun apply(p: Peer, note: Note): Applied = when (note) {
        is Note.Invite -> {
            // 이미 들어가 있거나 들어가는 중인 방이면 무시한다. 한 사람이 초대를 끝없이 쌓지도 못한다.
            val waiting = store.roomOffers().filter { it.contact == p.id }
            if (store.roomByNumber(note.room) != null || (waiting.size >= MAX_OFFERS && waiting.none { it.number == note.room })) {
                Applied()
            } else {
                store.addRoomOffer(p.id, note.room, note.name, note.count, clock(), note.member, note.memberName)
                Applied(offer = true)
            }
        }
        is Note.Accept -> Applied(room = admit(p, note))
        is Note.Decline -> {
            store.roomByNumber(note.room)?.let { store.removeAsked(it.id, p.id) }
            Applied()
        }
    }

    /** 내가 초대한 연락처가 받아들였다. 들이는 기록을 쓰고, 그가 만든 초대를 지금 있는 사람들에게 나눠 줄 준비를 한다. */
    private fun admit(p: Peer, note: Note.Accept): Long? {
        val room = store.roomByNumber(note.room) ?: return null
        val asked = store.asked(room.id)[p.id] ?: return null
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
        val others = people.filter { it.number in view.state.members }
        val added = store.addRoomMember(room.id, note.member, identity.serialize(), note.name, clock())
        // 첫 초대는 내가 쓴다. 나머지는 한 사람에 하나씩 주고, 남으면 뒤에 들어올 사람을 위해 둔다.
        // 이 사람보다 나중에 초대한 사람이 먼저 들어와 있으면 그 사람이 남긴 초대를 쓴다. 나중에 초대한 쪽이 더 많이 만들었기 때문이다.
        // 그래도 모자라면 못 받은 짝은 번호가 큰 쪽이 새로 만든다([repair]).
        invites.guest(Invite(note.secrets[0], fingerprint(identity)), note.name, room.id, added)
        val mine = ArrayList(note.secrets.drop(1))
        for (m in others) {
            val spare = store.spares(room.id, m.id).firstOrNull()
            if (spare != null && (spare.asked > asked || mine.isEmpty())) {
                store.removeSpare(spare.id)
                store.addIntro(Intro(room.id, added, m.id, added, spare.secret))
            } else if (mine.isNotEmpty()) {
                store.addIntro(Intro(room.id, m.id, added, m.id, mine.removeAt(0)))
            }
        }
        for (secret in mine) store.addSpare(room.id, added, secret, asked, clock())
        return room.id
    }

    // 기록 주고받기

    /** 방의 연결로 보내는 것의 앞머리: 방 번호, 다시 달라는 표시, 내가 아는 마지막 기록들. */
    private fun header(room: RoomRow, again: Boolean): ByteWriter {
        val heads = view(room.id)?.heads.orEmpty().take(MAX_HEADS)
        val w = ByteWriter().raw(room.number.bytes).u8(if (again) 1 else 0).u16(heads.size)
        heads.forEach { w.raw(it.bytes) }
        return w
    }

    private class Header(val room: Id, val again: Boolean, val heads: List<Id>)

    private fun header(r: ByteReader): Header {
        val room = Id(r.raw(RecordFormat.HASH))
        val again = r.flag()
        return Header(room, again, List(r.u16()) { Id(r.raw(RecordFormat.HASH)) })
    }

    /** 한 번에 보낼 기록, 명함, 소개. [plain]을 보낸 뒤 [sent]를 부른다. */
    class SyncOut(val plain: ByteArray, val connection: Long, val records: List<Id>, val intros: List<Intro>, val again: Boolean)

    /** 이 연결의 상대가 아직 모르는 것. 없으면 null. 한 봉투에 다 들어가지 않으면 [sent] 뒤에 다시 부른다. */
    fun syncFor(c: Peer, member: RoomMember, room: RoomRow): SyncOut? {
        val view = view(room.id)
        val known = store.knownRecords(c.id)
        val me = number(room)
        val people = store.roomMembers(room.id)
        var size = 0
        val records = ArrayList<Deed>()
        val cards = LinkedHashMap<Id, Pair<ByteArray, String>>()
        val pending = inOrder(view, known)
        for (r in pending) {
            val wire = store.roomRecord(room.id, r.hash)!!
            val named = when (val act = r.act) {
                is Add -> listOf(act.target)
                is Genesis -> act.roster.map { it.member }
                else -> emptyList()
            }
            val extra = named.filter { it !in cards }.mapNotNull { n ->
                if (n == me) n to (store.identity.publicKey.serialize() to room.myName)
                else people.find { it.number == n }?.takeIf { it.identity != null }?.let { n to (it.identity!! to it.name) }
            }
            val cost = wire.size + 4 + extra.sumOf { RecordFormat.MEMBER + 8 + it.second.first.size + it.second.second.toByteArray().size }
            if (records.isNotEmpty() && size + cost > SYNC_ROOM) break
            size += cost
            records += r
            cards += extra
        }
        // 소개는 그 사람의 명함이 먼저 가 있어야 쓸 수 있다. 기록을 다 보낸 뒤에 넣는다.
        val more = pending.size > records.size
        val intros = if (more) emptyList() else store.intros(member.id).take(MAX_INTROS)
        val again = c.id in behind && !store.askedAgain(c.id, clock())
        if (records.isEmpty() && intros.isEmpty() && !again) return null
        val w = header(room, again).u16(records.size)
        records.forEach { w.blob(store.roomRecord(room.id, it.hash)!!) }
        w.u16(cards.size)
        for ((n, card) in cards) w.raw(n.bytes).blob(card.first).text(card.second)
        w.u16(intros.size)
        for (i in intros) {
            val about = if (i.about == 0L) me else people.first { it.id == i.about }.number
            w.raw(about.bytes).raw(people.first { it.id == i.target }.number.bytes).raw(i.secret)
        }
        return SyncOut(w.done(), c.id, records.map { it.hash }, intros, again)
    }

    /** 상대가 모르는 기록을, 가리키는 기록이 먼저 오게 늘어놓는다. 그래야 중간까지만 받아도 쓸 수 있다. */
    private fun inOrder(view: View?, known: Set<Id>): List<Deed> {
        if (view == null) return emptyList()
        val depth = HashMap<Id, Int>()
        fun depth(r: Deed): Int = depth[r.hash] ?: run {
            // 줄마다 순번이 하나씩 늘고 다른 줄은 해시로만 가리키므로 돌아오는 길이 없다.
            val d = 1 + (r.parents.mapNotNull { view.records[it] }.maxOfOrNull { depth(it) } ?: 0)
            depth[r.hash] = d
            d
        }
        return view.records.values.filter { it.hash !in known }.sortedWith(compareBy<Deed> { depth(it) }.thenComparing { a, b -> compareBytes(a.hash.bytes, b.hash.bytes) })
    }

    /** 서버가 받았다. */
    fun sent(out: SyncOut) = db.tx {
        out.records.forEach { store.markKnown(out.connection, it) }
        out.intros.forEach { store.removeIntro(it) }
        if (out.again) store.setAskedAgain(out.connection, clock())
    }

    class Card(val member: Id, val identity: ByteArray, val name: String)
    class Relay(val about: Id, val target: Id, val secret: ByteArray)
    class SyncIn(val room: Id, val again: Boolean, val heads: List<Id>, val records: List<Pair<Deed, ByteArray>>, val cards: List<Card>, val intros: List<Relay>)

    /** 형식이나 서명이 맞지 않으면 [MalformedException]. */
    fun parseSync(plain: ByteArray): SyncIn {
        val r = ByteReader(plain)
        val h = header(r)
        val records = List(r.u16()) { r.blob().let { wire -> RecordFormat.open(wire) to wire } }
        val cards = List(r.u16()) { Card(Id(r.raw(RecordFormat.MEMBER)), r.blob(), r.text()) }
        val intros = List(r.u16()) { Relay(Id(r.raw(RecordFormat.MEMBER)), Id(r.raw(RecordFormat.MEMBER)), r.raw(32)) }
        r.end()
        return SyncIn(h.room, h.again, h.heads, records, cards, intros)
    }

    /** 받은 기록, 명함, 소개를 적용한다. 반드시 [Db.tx] 안에서 부른다. 방의 상태나 명단, 연결할 것이 바뀌었으면 true. */
    fun apply(p: Peer, member: RoomMember, room: RoomRow, sync: SyncIn): Boolean {
        var changed = false
        val before = store.roomRecordCount(room.id)
        val intake = Intake(room, load(room.id).records)
        for ((record, wire) in sync.records) {
            if (record.roomNumber != room.number) continue
            if (intake.take(record)) store.addRoomRecord(room.id, record.hash, wire)
            // 한도 때문에 받지 않은 것도 상대는 보냈다고 적는다. 빠진 것은 하루 한 번의 다시 받기로 채운다.
            store.markKnown(p.id, record.hash)
        }
        if (store.roomRecordCount(room.id) != before) changed = true
        if (sync.again) store.forgetKnown(p.id)
        val view = view(room.id) ?: return changed
        heard(p, view, sync.heads)
        val me = number(room)
        for (card in sync.cards) {
            if (card.member == me || view.card(card.member) != Pen.card(card.identity, card.name)) continue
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
        val people = store.roomMembers(room.id)
        for (i in sync.intros) {
            val about = people.find { it.number == i.about } ?: continue
            if (i.target == me) {
                val identity = about.identity ?: continue
                val busy = store.connection(about.id) != null || store.invites().any { it.room == room.id && it.roomMember == about.id && it.state != InviteState.DONE }
                // 초대와 그 뒤의 연결이 우편함을 하나씩 듣는다.
                if (busy || about.number !in view.audience || spare() < 2) continue
                invites.guest(Invite(i.secret, fingerprint(IdentityKey(identity))), about.name, room.id, about.id)
                changed = true
            } else if (about.id == member.id) {
                // 보낸 사람이 자기 초대를 다른 사람에게 전해 달라고 했다. 남의 초대는 전하지 않는다.
                val target = people.find { it.number == i.target } ?: continue
                if (store.connection(target.id)?.mailbox == null) continue
                store.addIntro(Intro(room.id, target.id, about.id, target.id, i.secret))
                changed = true
            }
        }
        return changed
    }

    /**
     * 받은 기록을 둘지 가린다. 서명이 맞는 기록이라도 끝없이 쌓이게 두지 않는다.
     * - 줄의 한도를 넘는 순번은 영영 유효하지 않으므로 받지 않는다.
     * - 한 사람이 쓴 기록은 줄 한도의 1.5배까지만 둔다. 한도보다 많이 두는 것은 갈라 쓴 줄도 봐야 방이 깨진 것을 알기 때문이다.
     * - 앞 기록이 아직 없어서 적용하지 못하는 기록과, 부방장이었던 적이 없는 사람이 부방장 줄에 쓴 기록은 한 사람에 [WAITING]개까지만 둔다.
     */
    private class Intake(room: RoomRow, have: Map<Id, Deed>) {
        private val all = HashMap(have)
        private val whole = HashSet<Id>()
        private val owner = all[room.number]?.writer
        private val everVice = HashSet<Id>()
        private val count = HashMap<Pair<Id, Line>, Int>()
        private val waiting = HashMap<Id, Int>()

        init {
            for (r in all.values) {
                when (val act = r.act) {
                    is Promote -> if (r.line == Line.OWNER && r.writer == owner) everVice += act.target
                    is Genesis -> if (r.hash == room.number) everVice += act.vices
                    else -> {}
                }
            }
            for (r in all.values) {
                count.merge(r.writer to r.line, 1, Int::plus)
                if (waits(r)) waiting.merge(r.writer, 1, Int::plus)
            }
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
            val cap = when (r.line) {
                Line.OWNER -> Rules.MAX_OWNER
                Line.VICE -> Rules.MAX_VICE
                Line.LEAVE -> 2
            }
            if (r.seq > cap || (count[r.writer to r.line] ?: 0) >= cap * 3 / 2) return false
            all[r.hash] = r
            if (waits(r)) {
                if ((waiting[r.writer] ?: 0) >= WAITING) {
                    all.remove(r.hash)
                    return false
                }
                waiting.merge(r.writer, 1, Int::plus)
            }
            count.merge(r.writer to r.line, 1, Int::plus)
            when (val act = r.act) {
                is Promote -> if (r.line == Line.OWNER && r.writer == owner) everVice += act.target
                else -> {}
            }
            return true
        }
    }

    /** 상대가 아는 기록을 들었다. 내가 아는 것은 그도 안다고 적고, 내가 모르는 것이 있으면 다시 달라고 할 준비를 한다. */
    private fun heard(p: Peer, view: View, heads: List<Id>) {
        val known = store.knownRecords(p.id)
        (view.closure(heads) - known).forEach { store.markKnown(p.id, it) }
        if (heads.any { it !in view.records }) behind += p.id else behind -= p.id
    }

    // 글

    class TextIn(val room: Id, val heads: List<Id>, val seq: Long, val got: Long, val time: Long, val text: ByteArray)

    /** 방에 쓴 글 하나를 [c]에게 보낼 내용. [seq]는 이 연결에서 이 글의 순번이다. */
    fun text(room: RoomRow, c: Peer, seq: Long, time: Long, text: ByteArray): ByteArray =
        header(room, false).i64(seq).i64(c.roomGot).i64(time).raw(text).done()

    fun parseText(plain: ByteArray): TextIn {
        val r = ByteReader(plain)
        val h = header(r)
        val t = TextIn(h.room, h.heads, r.i64(), r.i64(), r.i64(), r.raw(r.remaining))
        if (t.text.isEmpty() || t.text.size > Engine.MAX_TEXT || t.seq < 1) throw MalformedException("room text")
        try {
            t.text.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw MalformedException("room text")
        }
        return t
    }

    /** 반드시 [Db.tx] 안에서 부른다. */
    fun heard(p: Peer, room: RoomRow, text: TextIn) {
        view(room.id)?.let { heard(p, it, text.heads) }
    }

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
     * 아직 연결하지 못한 참여자에게 쓸 초대를 새로 만든다. 번호가 큰 쪽이 만들고, 둘 모두와 연결된 사람이 전해 준다.
     * 서로 모르는 채로 같이 들어왔거나, 받은 초대가 7일 안에 쓰이지 않았을 때 일어난다. 만든 것이 있으면 true.
     */
    fun repair(): Boolean {
        val now = clock()
        var made = false
        for (room in store.rooms()) {
            val state = view(room.id)?.state ?: continue
            val me = number(room)
            if (me !in view(room.id)!!.audience || state.frozen) continue
            val rows = store.invites().filter { it.room == room.id && it.state != InviteState.DONE }
            val people = recipients(room.id)
            val relays = people.filter { store.connection(it.id)?.mailbox != null }
            val apart = people.filter { store.connection(it.id) == null && rows.none { r -> r.roomMember == it.id } }
            // 들어올 때 만든 초대가 남은 사람 수만큼 있으면 그것으로 올 수 있으므로 초대가 끝나는 7일 뒤까지 기다린다.
            // 모자라면 초대를 못 받은 사람이 있다는 뜻이다. 누구인지는 모르므로 모두에게 새로 만든다.
            val unused = rows.count { it.roomMember == null && it.state == InviteState.OFFERED }
            val view = view(room.id)!!
            val joined = state.members[me]?.hash
            for (m in apart) {
                // 서로 모르는 채로 들어왔으면(들이는 기록이 서로를 보지 못했으면) 초대를 받을 길이 없다.
                val theirs = state.members[m.number]?.hash
                val strangers = joined != null && theirs != null && joined !in view.closure(listOf(theirs)) && theirs !in view.closure(listOf(joined))
                val grace = if (unused < apart.size || strangers) GRACE_MS else Engine.RESEND_MS
                if (compareBytes(me.bytes, m.number.bytes) < 0 || now - m.learned < grace || relays.isEmpty() || spare() < 2) continue
                val secret = randomBytes(32)
                val via = relays[random.nextInt(relays.size)]
                db.tx {
                    invites.host(secret, room.id, m.id)
                    store.addIntro(Intro(room.id, via.id, 0, m.id, secret))
                }
                made = true
            }
        }
        return made
    }

    /** 답이 없는 초대를 7일 뒤에 거둔다. */
    fun expire() {
        val now = clock()
        db.tx {
            for (o in store.roomOffers()) if (now - o.created > Engine.RESEND_MS) store.removeRoomOffer(o.id)
            store.expireFailed(now - 8 * Engine.RESEND_MS)
            store.expireSpares(now - Engine.RESEND_MS)
            store.expireAsked(now - Engine.RESEND_MS)
        }
    }

    private fun checkName(name: String) = require(name.isNotBlank() && name.toByteArray().size <= MAX_NAME) { "name length" }

    private fun ByteWriter.text(v: String) = blob(v.toByteArray())

    private fun ByteReader.text(): String {
        val data = blob()
        if (data.isEmpty() || data.size > MAX_NAME) throw MalformedException("name length")
        return try {
            data.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw MalformedException("name")
        }
    }

    private fun ByteReader.flag(): Boolean = when (u8()) {
        0 -> false
        1 -> true
        else -> throw MalformedException("bad flag")
    }

    companion object {
        /** 적용하지 못하고 기다리는 기록을 한 사람에 몇 개까지 둘지. */
        const val WAITING = 64

        /** 방장 줄이 여기까지 차면 방을 이어야 한다고 알린다. */
        const val RENEW_AT = 3600

        /** 방과 참여자 이름의 UTF-8 바이트. */
        const val MAX_NAME = 96

        /** 새 방의 부방장 수. 방장이 나중에 바꿀 수 있다. */
        private const val VICES = 3
        private const val NOTE_INVITE = 1
        private const val NOTE_ACCEPT = 2
        private const val NOTE_DECLINE = 3

        /** 명단이 가장 클 때: 정원, 방장, 정원 밖의 부방장. */
        private const val MAX_MEMBERS = 2 * Rules.MAX_CAP + 1
        private const val MAX_HEADS = 48

        /** 한 연락처에게서 받아 두는, 아직 답하지 않은 방 초대. */
        private const val MAX_OFFERS = 20
        private const val MAX_INTROS = 48

        /** 한 봉투에 넣는 기록과 명함의 바이트. */
        private const val SYNC_ROOM = 9_000

        /** 초대를 받지 못한 채 명함만 알게 됐을 때, 초대가 뒤따라오는지 기다리는 시간. */
        const val GRACE_MS = 3_600_000L

        /** 듣는 우편함이 이만큼 넘게 되면 새 방에 들어가지 않는다. */
        const val JOIN_LIMIT = 360

        /** 한 방에서 하루에 받아 보관함에 쓰는 바이트, 그 가운데 한 사람의 몫, 모든 방을 합친 양. */
        const val ROOM_INTAKE = 256L shl 10
        const val MEMBER_INTAKE = 64L shl 10
        const val ALL_INTAKE = 512L shl 10
    }
}

/** 듣는 우편함이 거의 다 차서 새 방에 들어갈 수 없다. 방이나 연락처를 줄여야 한다. */
class RoomsFull : Exception("too many mailboxes to join another room")
