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

    /** [records]는 지금 가진 기록 전부, [state]는 그것으로 계산한 방의 상태다. */
    fun write(key: ECPrivateKey, me: Id, records: Collection<Record>, state: RoomState, act: Act): ByteArray {
        val room = state.chain.first().hash
        val owner = Seen(Line.OWNER, null, state.chain.last().hash)
        val others = heads(records, state)
        if (act is Leave) return RecordFormat.write(key, room, Line.LEAVE, me, 0, null, listOf(owner) + others, act)
        if (state.owner == me) return RecordFormat.write(key, room, Line.OWNER, me, state.chain.size, state.chain.last().hash, others, act)
        val last = records.filter { it.line == Line.VICE && it.writer == me }.maxByOrNull { it.seq }
        val seen = listOf(owner) + others.filter { !(it.line == Line.VICE && it.member == me) }
        return RecordFormat.write(key, room, Line.VICE, me, (last?.seq ?: 0) + 1, last?.hash, seen, act)
    }

    /** 부방장 줄마다 받아들여진 마지막 기록과, 나간 사람들의 기록. */
    private fun heads(records: Collection<Record>, state: RoomState): List<Seen> {
        val vices = records.filter { it.line == Line.VICE && it.hash in state.accepted }.groupBy { it.writer }
            .map { (writer, line) -> Seen(Line.VICE, writer, line.maxBy { it.seq }.hash) }
        return vices + records.filter { it.line == Line.LEAVE }.map { Seen(Line.LEAVE, it.writer, it.hash) }
    }
}

/** 이 기록이 가리키는 다른 기록. */
val Record.parents: List<Id> get() = listOfNotNull(prev) + seen.map { it.hash }
