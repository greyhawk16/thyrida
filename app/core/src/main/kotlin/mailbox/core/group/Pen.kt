package mailbox.core.group

import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import java.security.MessageDigest

/** 내 기록을 쓴다. 어느 줄에 몇 번째로 놓을지와 "본 기록"은 지금 가진 기록에서 정한다. */
object Pen {
    private val CARD = "Thyrida group card 1".toByteArray()

    /** 명함의 해시. 기록에는 이것만 들어가고, 신원 키와 이름은 참여자끼리만 주고받는다. */
    fun card(identity: ByteArray, name: String): Id =
        Id(MessageDigest.getInstance("SHA-256").digest(ByteWriter().raw(CARD).blob(identity).raw(name.toByteArray()).done()))

    /** 새 방의 첫 기록. 쓴 사람이 방장이고 명단에는 방장만 있다. */
    fun genesis(key: ECPrivateKey, me: Id, card: Id, limit: Int, cap: Int): ByteArray =
        RecordFormat.write(key, null, Line.OWNER, me, 0, null, emptyList(), Genesis(limit, cap, listOf(Entry(me, card))))

    /** 닫히는 방을 이을 방의 첫 기록. 쓴 사람이 새 방의 방장이다. 형식에 맞지 않으면 [mailbox.protocol.MalformedException]. */
    fun successor(key: ECPrivateKey, me: Id, first: Genesis): ByteArray = RecordFormat.write(key, null, Line.OWNER, me, 0, null, emptyList(), first)

    /** [records]는 지금 가진 기록 전부, [state]는 그것으로 계산한 방의 상태다. */
    fun write(key: ECPrivateKey, me: Id, records: Collection<Record>, state: RoomState, act: Act): ByteArray {
        val room = state.chain.first().hash
        val owner = Seen(Line.OWNER, null, state.chain.last().hash)
        val others = heads(records, state)
        if (act is Leave) {
            val seen = listOf(owner) + others
            return RecordFormat.write(key, room, Line.LEAVE, me, 0, null, seen + leaves(records, null, seen), act)
        }
        if (state.owner == me) {
            val prev = state.chain.last().hash
            return RecordFormat.write(key, room, Line.OWNER, me, state.chain.size, prev, others + leaves(records, prev, others), act)
        }
        val last = records.filter { it.line == Line.VICE && it.writer == me }.maxByOrNull { it.seq }
        val seen = listOf(owner) + others.filter { it.member != me }
        return RecordFormat.write(key, room, Line.VICE, me, (last?.seq ?: 0) + 1, last?.hash, seen + leaves(records, last?.hash, seen), act)
    }

    /** 부방장 줄마다 받아들여진 마지막 기록. */
    private fun heads(records: Collection<Record>, state: RoomState): List<Seen> =
        records.filter { it.line == Line.VICE && it.hash in state.accepted }.groupBy { it.writer }
            .map { (writer, line) -> Seen(Line.VICE, writer, line.maxBy { it.seq }.hash) }

    /**
     * 나간 사람들의 기록 가운데 이번 기록에 적을 것. 앞 기록이나 다른 본 기록을 거쳐 닿는 것은 적지 않는다.
     * 그러지 않으면 나간 사람 수만큼 모든 기록이 커진다. 그러고도 한도를 넘으면 해시순으로 앞의 것만 적고, 나머지는 다음 기록이 적는다.
     */
    private fun leaves(records: Collection<Record>, prev: Id?, seen: List<Seen>): List<Seen> {
        val by = records.associateBy { it.hash }
        val reached = HashSet<Id>()
        val stack = ArrayList(listOfNotNull(prev) + seen.map { it.hash })
        while (stack.isNotEmpty()) {
            val h = stack.removeAt(stack.size - 1)
            if (!reached.add(h)) continue
            by[h]?.let { stack += it.parents }
        }
        return records.filter { it.line == Line.LEAVE && it.hash !in reached }.sortedWith { a, b -> compareBytes(a.hash.bytes, b.hash.bytes) }
            .take(Rules.MAX_SEEN_LEAVES).map { Seen(Line.LEAVE, it.writer, it.hash) }
    }
}

/** 이 기록이 가리키는 다른 기록. */
val Record.parents: List<Id> get() = listOfNotNull(prev) + seen.map { it.hash }
