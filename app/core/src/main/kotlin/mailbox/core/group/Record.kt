package mailbox.core.group

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.MalformedException
import org.signal.libsignal.protocol.InvalidKeyException
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.ecc.ECPublicKey
import java.security.MessageDigest

/** 기록이 놓이는 줄. 방장의 줄은 방에 하나, 부방장의 줄과 나가기는 쓴 사람마다 하나다. */
enum class Line(val code: Int) { OWNER(0), VICE(1), LEAVE(2) }

/** 기록을 쓸 때 알고 있던 다른 줄의 마지막 기록. [member]는 방장의 줄이면 없다. */
class Seen(val line: Line, val member: Id?, val hash: Id)

/** 기록이 하는 일. [target]은 그 일의 대상이 되는 참여자다. */
sealed interface Act {
    val target: Id? get() = null
}

/** 명단의 한 사람. [card]는 명함(신원 키와 이름)의 해시다. */
class Entry(val member: Id, val card: Id)

/**
 * 방의 첫 기록. 쓴 사람이 방장이다. [limit]은 부방장 수, [cap]은 정원이다.
 * 닫힌 방을 잇는 방이면 그때의 명단, 부방장, 막힌 사람, 전체 막기와 [previous](닫힌 방의 번호)를 적는다.
 */
class Genesis(
    val limit: Int,
    val cap: Int,
    val roster: List<Entry>,
    val vices: List<Id> = emptyList(),
    val muted: List<Id> = emptyList(),
    val all: Boolean = false,
    val previous: Id? = null,
) : Act

class Add(override val target: Id, val card: Id) : Act
class Kick(override val target: Id) : Act
class Promote(override val target: Id) : Act
class Demote(override val target: Id) : Act
class Mute(override val target: Id, val on: Boolean) : Act
class MuteAll(val on: Boolean) : Act
class Limit(val limit: Int) : Act

/** 방을 닫는다. [next]는 이어지는 방의 번호다. */
class Close(val next: Id) : Act
data object Dissolve : Act

/** 방장이 그때까지 본 부방장의 기록을 확정한다. 하는 일은 [Record.seen]에 있다. */
data object Pin : Act
data object Leave : Act

/**
 * 서명된 권한 기록 하나. [hash]는 서명을 뺀 본문의 SHA-256이고, 다른 기록은 이 값으로 이 기록을 가리킨다.
 * 받은 기록은 [RecordFormat.open]으로만 만든다. 거기서 형식과 서명을 확인한다.
 *
 * @param room 방 번호. 첫 기록에는 없고, 첫 기록의 해시가 방 번호다.
 * @param writer 쓴 사람의 번호. 그 방에서만 쓰는 서명 키의 공개 키다.
 * @param seq 줄 안의 순번. 방장의 줄은 첫 기록이 0, 부방장의 줄은 1부터다.
 * @param prev 같은 줄의 바로 앞 기록.
 */
class Record(
    val hash: Id,
    val room: Id?,
    val line: Line,
    val writer: Id,
    val seq: Int,
    val prev: Id?,
    val seen: List<Seen>,
    val act: Act,
) {
    val roomNumber: Id get() = room ?: hash

    /** [member]의 부방장 줄에서 이 기록이 본 마지막 기록. */
    fun sees(member: Id): Id? = seen.lastOrNull { it.line == Line.VICE && it.member == member }?.hash
}

/** 길이가 같으면 16진수로 적었을 때의 순서와 같다. */
internal fun compareBytes(a: ByteArray, b: ByteArray): Int {
    for (i in 0 until minOf(a.size, b.size)) {
        val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
        if (d != 0) return d
    }
    return a.size - b.size
}

internal val byHash = Comparator<Record> { a, b -> compareBytes(a.hash.bytes, b.hash.bytes) }

/**
 * 기록을 바이트로 적는 형식. 같은 기록은 한 가지로만 적힌다. 그래야 해시가 하나다.
 *
 *     본문: 형식(1) | 방 번호 있음(1) [방 번호(32)] | 줄(1) | 쓴 사람(33) | 순번(4) | 앞 기록 있음(1) [앞 기록(32)]
 *           | 본 기록 수(2) { 줄(1) [참여자(33)] 해시(32) }... | 종류(1) | 값
 *     보내는 것: 본문 길이(4) | 본문 | 서명(64)
 */
object RecordFormat {
    const val HASH = 32
    const val MEMBER = 33
    private const val FORMAT = 1
    private const val SIGNATURE = 64

    /** 이 서명 키로 다른 것에 서명하게 되더라도 기록으로 읽히지 않게 한다. */
    private val PURPOSE = "Thyrida group record 1".toByteArray()

    private val seenOrder = Comparator<Seen> { a, b ->
        if (a.line != b.line) a.line.code - b.line.code else compareBytes(a.member?.bytes ?: ByteArray(0), b.member?.bytes ?: ByteArray(0))
    }

    /** 기록을 쓰고 서명한다. 돌려주는 것은 보낼 바이트다. [open]하면 [Record]가 나온다. */
    fun write(key: ECPrivateKey, room: Id?, line: Line, writer: Id, seq: Int, prev: Id?, seen: List<Seen>, act: Act): ByteArray {
        val body = body(room, line, writer, seq, prev, seen, act)
        return ByteWriter().blob(body).raw(key.calculateSignature(PURPOSE + body)).done()
    }

    fun open(wire: ByteArray): Record {
        val r = ByteReader(wire)
        val body = r.blob()
        val signature = r.raw(SIGNATURE)
        r.end()
        val record = parse(body)
        val valid = try {
            ECPublicKey(record.writer.bytes).verifySignature(PURPOSE + body, signature)
        } catch (_: InvalidKeyException) {
            false
        }
        if (!valid) throw MalformedException("bad record signature")
        return record
    }

    private fun body(room: Id?, line: Line, writer: Id, seq: Int, prev: Id?, seen: List<Seen>, act: Act): ByteArray {
        val w = ByteWriter().u8(FORMAT)
        w.optional(room, HASH)
        w.u8(line.code).id(writer, MEMBER).i32(seq)
        w.optional(prev, HASH)
        w.u16(seen.size)
        for (s in seen.sortedWith(seenOrder)) {
            w.u8(s.line.code)
            if (s.line != Line.OWNER) w.id(s.member!!, MEMBER)
            w.id(s.hash, HASH)
        }
        when (act) {
            is Genesis -> {
                w.u8(0).u8(act.limit).u8(act.cap).u16(act.roster.size)
                for (e in act.roster) w.id(e.member, MEMBER).id(e.card, HASH)
                w.members(act.vices).members(act.muted).flag(act.all).optional(act.previous, HASH)
            }
            is Add -> w.u8(1).id(act.target, MEMBER).id(act.card, HASH)
            is Kick -> w.u8(2).id(act.target, MEMBER)
            is Promote -> w.u8(3).id(act.target, MEMBER)
            is Demote -> w.u8(4).id(act.target, MEMBER)
            is Mute -> w.u8(5).id(act.target, MEMBER).flag(act.on)
            is MuteAll -> w.u8(6).flag(act.on)
            is Limit -> w.u8(7).u8(act.limit)
            is Close -> w.u8(8).id(act.next, HASH)
            Dissolve -> w.u8(9)
            Pin -> w.u8(10)
            Leave -> w.u8(11)
        }
        val body = w.done()
        parse(body)
        return body
    }

    /** 형식에 맞지 않으면 [MalformedException]. 누가 쓸 수 있는 기록인지는 [Rules]가 가린다. */
    private fun parse(body: ByteArray): Record {
        val r = ByteReader(body)
        if (r.u8() != FORMAT) throw MalformedException("unknown record format")
        val room = r.optional(HASH)
        val line = Line.entries.getOrNull(r.u8()) ?: throw MalformedException("unknown line")
        val writer = Id(r.raw(MEMBER))
        val seq = r.i32()
        val prev = r.optional(HASH)
        val seen = ArrayList<Seen>()
        repeat(r.u16()) {
            val l = Line.entries.getOrNull(r.u8()) ?: throw MalformedException("unknown line")
            val s = Seen(l, if (l == Line.OWNER) null else Id(r.raw(MEMBER)), Id(r.raw(HASH)))
            if (seen.isNotEmpty() && seenOrder.compare(seen.last(), s) >= 0) throw MalformedException("seen records out of order")
            seen.add(s)
        }
        val act: Act = when (r.u8()) {
            0 -> {
                val limit = r.u8()
                val cap = r.u8()
                val roster = List(r.u16()) { Entry(Id(r.raw(MEMBER)), Id(r.raw(HASH))) }
                Genesis(limit, cap, roster, r.members(), r.members(), r.flag(), r.optional(HASH))
            }
            1 -> Add(Id(r.raw(MEMBER)), Id(r.raw(HASH)))
            2 -> Kick(Id(r.raw(MEMBER)))
            3 -> Promote(Id(r.raw(MEMBER)))
            4 -> Demote(Id(r.raw(MEMBER)))
            5 -> Mute(Id(r.raw(MEMBER)), r.flag())
            6 -> MuteAll(r.flag())
            7 -> Limit(r.u8())
            8 -> Close(Id(r.raw(HASH)))
            9 -> Dissolve
            10 -> Pin
            11 -> Leave
            else -> throw MalformedException("unknown record kind")
        }
        r.end()
        val fits = when (line) {
            Line.OWNER -> if (act is Genesis) room == null && seq == 0 && prev == null && wellFormed(act, writer) else act !is Leave && room != null && seq >= 1 && prev != null
            Line.VICE -> (act is Add || act is Kick || act is Mute || act is MuteAll) && room != null && seq >= 1 && (prev == null) == (seq == 1)
            Line.LEAVE -> act is Leave && room != null && seq == 0 && prev == null
        }
        if (!fits) throw MalformedException("record does not fit its line")
        if (act is Limit && act.limit > Rules.MAX_CAP) throw MalformedException("limit too large")
        if (Rules.tooManyLeaves(Record(Id(ByteArray(HASH)), room, line, writer, seq, prev, seen, act))) throw MalformedException("too many leaves seen")
        return Record(Id(MessageDigest.getInstance("SHA-256").digest(body)), room, line, writer, seq, prev, seen, act)
    }

    private fun wellFormed(g: Genesis, writer: Id): Boolean {
        val roster = g.roster.map { it.member }
        return g.cap in 1..Rules.MAX_CAP && g.limit <= Rules.MAX_VICES && roster.size <= g.cap + 1 + g.limit && writer in roster &&
            roster.toSet().size == roster.size && g.vices.toSet().size == g.vices.size && g.muted.toSet().size == g.muted.size &&
            roster.containsAll(g.vices) && roster.containsAll(g.muted) && writer !in g.vices && g.vices.size <= g.limit
    }

    private fun ByteWriter.id(v: Id, size: Int) = apply { require(v.bytes.size == size); raw(v.bytes) }
    private fun ByteWriter.optional(v: Id?, size: Int) = apply { if (v == null) u8(0) else u8(1).id(v, size) }
    private fun ByteWriter.flag(v: Boolean) = u8(if (v) 1 else 0)
    private fun ByteWriter.members(v: List<Id>) = apply { u16(v.size); for (m in v) id(m, MEMBER) }

    private fun ByteReader.flag(): Boolean = when (u8()) {
        0 -> false
        1 -> true
        else -> throw MalformedException("bad flag")
    }
    private fun ByteReader.optional(size: Int): Id? = if (flag()) Id(raw(size)) else null
    private fun ByteReader.members(): List<Id> = List(u16()) { Id(raw(MEMBER)) }
}
