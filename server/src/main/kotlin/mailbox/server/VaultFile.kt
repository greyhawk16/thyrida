package mailbox.server

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.SlotData
import java.security.MessageDigest

/** 보관함 쓰기의 단계. 시험에서 이 사이마다 서버를 죽인다. */
enum class VaultStep { JOURNAL_WRITTEN, SLOT_WRITTEN, APPLIED, JOURNAL_WIPED }

/**
 * 가입자 한 명의 보관함. 자기 자리에서 크기가 고정된 두 부분을 늘 제자리에서 덮어쓴다.
 *
 * - 보관함: 머리말(표식) 4 KB + 4 KB 칸 [slotCount]개. 1:1용은 512개, 그룹용은 2,048개다.
 * - 사본: 쓰는 도중 끊길 때를 대비한다. 쓰기가 끝나면 무작위 값으로 덮는다.
 *
 * SQLite를 쓰지 않는 이유는 지운 내용이 볼륨의 빈 공간에 남기 때문이다.
 */
class VaultFile internal constructor(
    private val vault: Region,
    private val journal: Region,
    private val hook: (VaultStep) -> Unit = {},
    private val slotCount: Int = Limits.SLOT_COUNT,
) : AutoCloseable {
    private var closed = false

    var tag: Id
        private set

    init {
        require(vault.size == size(slotCount) && journal.size == JOURNAL_SIZE)
        recover()
        tag = Id(vault.readAt(0, Limits.TAG))
    }

    @Synchronized
    fun read(slots: List<Int>): List<SlotData> {
        check(!closed) { "vault closed" }
        return slots.map { SlotData(it, vault.readAt(offset(it), Limits.SLOT_SIZE)) }
    }

    /** [expected]가 지금 표식과 같을 때만 쓴다. 같은 요청이 다시 오면 이미 쓴 것으로 답한다. */
    @Synchronized
    fun write(expected: Id, next: Id, slots: List<SlotData>): Boolean {
        check(!closed) { "vault closed" }
        if (tag == next) return true
        if (tag != expected) return false
        journal.writeAt(0, encodeJournal(next, slots))
        journal.force()
        hook(VaultStep.JOURNAL_WRITTEN)
        apply(next, slots)
        tag = next
        return true
    }

    private fun apply(next: Id, slots: List<SlotData>) {
        for (s in slots) {
            vault.writeAt(offset(s.slot), s.data)
            hook(VaultStep.SLOT_WRITTEN)
        }
        vault.writeAt(0, next.bytes)
        vault.force()
        hook(VaultStep.APPLIED)
        wipeJournal()
        hook(VaultStep.JOURNAL_WIPED)
    }

    private fun wipeJournal() {
        journal.writeAt(0, randomBytes(JOURNAL_SIZE))
        journal.force()
    }

    /** 사본이 온전하면 끝까지 쓰고, 반만 쓰였으면 버린다. 어느 쪽이든 사본을 덮는다. */
    private fun recover() {
        val pending = decodeJournal(journal.readAt(0, JOURNAL_SIZE)) ?: return wipeJournal()
        apply(pending.first, pending.second)
    }

    /** 진행 중인 쓰기가 끝나기를 기다린다. 돌아온 뒤에는 이 자리에 쓰지 않으므로 지워도 된다. */
    @Synchronized
    override fun close() {
        closed = true
    }

    private fun offset(slot: Int): Long {
        require(slot in 0 until slotCount)
        return (slot + 1L) * Limits.SLOT_SIZE
    }

    companion object {
        const val VAULT_SIZE = Limits.SLOT_SIZE * (1 + Limits.SLOT_COUNT)
        const val JOURNAL_SIZE = Limits.SLOT_SIZE * (1 + Limits.SLOTS_PER_WRITE)
        private const val HASH = 32

        fun size(slotCount: Int) = Limits.SLOT_SIZE * (1 + slotCount)

        /** SHA-256 + 표식 + 칸 번호 + 칸 내용. 남는 자리는 무작위 값이라 크기가 늘 같다. */
        internal fun encodeJournal(next: Id, slots: List<SlotData>): ByteArray {
            require(slots.size in 1..Limits.SLOTS_PER_WRITE)
            val head = ByteWriter().raw(next.bytes).u16(slots.size)
            slots.forEach { head.u16(it.slot) }
            val out = randomBytes(JOURNAL_SIZE)
            head.done().copyInto(out, HASH)
            slots.forEachIndexed { i, s -> s.data.copyInto(out, Limits.SLOT_SIZE * (1 + i)) }
            digest(out).copyInto(out)
            return out
        }

        internal fun decodeJournal(data: ByteArray): Pair<Id, List<SlotData>>? {
            if (!digest(data).contentEquals(data.copyOf(HASH))) return null
            val r = ByteReader(data, HASH)
            val next = Id(r.raw(Limits.TAG))
            val numbers = List(r.u16()) { r.u16() }
            return next to numbers.mapIndexed { i, n ->
                val at = Limits.SLOT_SIZE * (1 + i)
                SlotData(n, data.copyOfRange(at, at + Limits.SLOT_SIZE))
            }
        }

        private fun digest(journal: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").apply { update(journal, HASH, journal.size - HASH) }.digest()
    }
}
