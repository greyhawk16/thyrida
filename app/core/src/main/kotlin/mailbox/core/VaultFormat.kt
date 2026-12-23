package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits

/** 칸 하나에 암호화해 넣을 수 있는 평문의 크기. */
internal const val SLOT_PLAIN = Limits.SLOT_SIZE - Seal.OVERHEAD

/**
 * 메시지 조각. 짧은 메시지는 조각 하나, 긴 메시지는 이어진 칸에 나뉜다.
 *
 * 보낸 메시지는 [Status.UNCONFIRMED]로 쓰고, "보내는 중"과 "보냄"은 목차의 [Pending]이 나타낸다.
 * 그래서 상태가 바뀔 때마다 메시지 칸을 다시 쓰지 않아도 된다.
 */
internal class Record(
    val id: Id,
    val contact: Long,
    val status: Status,
    val time: Long,
    val part: Int,
    val parts: Int,
    val data: ByteArray,
) {
    val outgoing get() = status != Status.RECEIVED
    fun with(status: Status) = Record(id, contact, status, time, part, parts, data)

    companion object {
        const val HEADER = 16 + 4 + 1 + 8 + 1 + 1 + 2
        val STORED = listOf(Status.RECEIVED, Status.UNCONFIRMED, Status.DELIVERED)
    }
}

internal fun encodeSlot(records: List<Record>): ByteArray {
    val w = ByteWriter().u16(records.size)
    for (r in records) {
        w.raw(r.id.bytes).i32(r.contact.toInt()).u8(Record.STORED.indexOf(r.status)).i64(r.time)
            .u8(r.part).u8(r.parts).u16(r.data.size).raw(r.data)
    }
    check(w.size <= SLOT_PLAIN)
    return w.done().copyOf(SLOT_PLAIN)
}

internal fun decodeSlot(plain: ByteArray): List<Record> {
    val r = ByteReader(plain)
    return List(r.u16()) {
        Record(Id(r.raw(16)), r.i32().toLong(), Record.STORED[r.u8()], r.i64(), r.u8(), r.u8(), r.raw(r.u16()))
    }
}

internal fun slotUsed(records: List<Record>) = 2 + records.sumOf { Record.HEADER + it.data.size }

/** 아직 "받음"이 오지 않은 보낸 메시지. [slot]은 첫 조각이 있는 칸이다. */
internal class Pending(val id: Id, val contact: Long, val slot: Int, val sent: Boolean, val time: Long)

internal class Conv(val contact: Long, val lastTime: Long, val unread: Int, val deleting: Boolean)

/** 0번 칸. 대화 목록과 전송 대기 목록이 들어 있어 잠금을 풀 때 늘 함께 받는다. */
internal class Index(val head: Int, val convs: List<Conv>, val pending: List<Pending>) {
    fun copy(head: Int = this.head, convs: List<Conv> = this.convs, pending: List<Pending> = this.pending) = Index(head, convs, pending)

    fun conv(contact: Long) = convs.find { it.contact == contact }

    /** 최근 대화가 앞에 온다. 넘치면 가장 오래된 대화가 목록에서 빠진다. */
    fun withConv(c: Conv) = copy(convs = (listOf(c) + convs.filter { it.contact != c.contact }).sortedByDescending { it.lastTime }.take(MAX_CONVS))

    fun encode(): ByteArray {
        val w = ByteWriter().u8(1).u16(head).u16(convs.size)
        convs.forEach { w.i32(it.contact.toInt()).i64(it.lastTime).u16(it.unread.coerceAtMost(0xffff)).u8(if (it.deleting) 1 else 0) }
        w.u16(pending.size)
        pending.forEach { w.raw(it.id.bytes).i32(it.contact.toInt()).u16(it.slot).u8(if (it.sent) 1 else 0).i64(it.time) }
        check(w.size <= SLOT_PLAIN)
        return w.done().copyOf(SLOT_PLAIN)
    }

    companion object {
        const val MAX_CONVS = 100
        const val MAX_PENDING = 80
        val EMPTY = Index(1, emptyList(), emptyList())

        fun decode(plain: ByteArray): Index {
            val r = ByteReader(plain)
            check(r.u8() == 1) { "unknown index version" }
            return Index(
                r.u16(),
                List(r.u16()) { Conv(r.i32().toLong(), r.i64(), r.u16(), r.u8() == 1) },
                List(r.u16()) { Pending(Id(r.raw(16)), r.i32().toLong(), r.u16(), r.u8() == 1, r.i64()) },
            )
        }
    }
}
