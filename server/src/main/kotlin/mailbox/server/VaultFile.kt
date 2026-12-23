package mailbox.server

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.SlotData
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest

/** 보관함 쓰기의 단계. 시험에서 이 사이마다 서버를 죽인다. */
enum class VaultStep { JOURNAL_WRITTEN, SLOT_WRITTEN, APPLIED, JOURNAL_WIPED }

/**
 * 가입자 한 명의 보관함. 크기가 고정된 파일 두 개를 늘 제자리에서 덮어쓴다.
 *
 * - `<번호>.vault`: 머리말(표식) 4 KB + 4 KB 칸 512개
 * - `<번호>.journal`: 쓰는 도중 끊길 때를 대비한 사본. 쓰기가 끝나면 무작위 값으로 덮는다.
 *
 * SQLite를 쓰지 않는 이유는 지운 내용이 볼륨의 빈 공간에 남기 때문이다.
 */
class VaultFile private constructor(
    private val vault: FileChannel,
    private val journal: FileChannel,
    private val hook: (VaultStep) -> Unit,
) : AutoCloseable {
    var tag: Id
        private set

    init {
        recover()
        tag = Id(vault.readAt(0, Limits.TAG))
    }

    fun read(slots: List<Int>): List<SlotData> =
        slots.map { SlotData(it, vault.readAt(offset(it), Limits.SLOT_SIZE)) }

    /** [expected]가 지금 표식과 같을 때만 쓴다. 같은 요청이 다시 오면 이미 쓴 것으로 답한다. */
    fun write(expected: Id, next: Id, slots: List<SlotData>): Boolean {
        if (tag == next) return true
        if (tag != expected) return false
        journal.writeAt(0, encodeJournal(next, slots))
        journal.force(false)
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
        vault.force(false)
        hook(VaultStep.APPLIED)
        wipeJournal()
        hook(VaultStep.JOURNAL_WIPED)
    }

    private fun wipeJournal() {
        journal.writeAt(0, randomBytes(JOURNAL_SIZE))
        journal.force(false)
    }

    /** 사본이 온전하면 끝까지 쓰고, 반만 쓰였으면 버린다. 어느 쪽이든 사본을 덮는다. */
    private fun recover() {
        val pending = decodeJournal(journal.readAt(0, JOURNAL_SIZE)) ?: return wipeJournal()
        apply(pending.first, pending.second)
    }

    override fun close() {
        vault.close()
        journal.close()
    }

    companion object {
        const val VAULT_SIZE = Limits.SLOT_SIZE * (1 + Limits.SLOT_COUNT)
        const val JOURNAL_SIZE = Limits.SLOT_SIZE * (1 + Limits.SLOTS_PER_WRITE)
        private const val HASH = 32

        private fun offset(slot: Int): Long {
            require(slot in 0 until Limits.SLOT_COUNT)
            return (slot + 1L) * Limits.SLOT_SIZE
        }

        fun create(dir: Path, name: String) {
            createRandomFile(dir.resolve("$name.journal"), JOURNAL_SIZE)
            createRandomFile(dir.resolve("$name.vault"), VAULT_SIZE)
        }

        fun open(dir: Path, name: String, hook: (VaultStep) -> Unit = {}): VaultFile {
            val vault = FileChannel.open(dir.resolve("$name.vault"), READ, WRITE)
            val journal = FileChannel.open(dir.resolve("$name.journal"), READ, WRITE)
            try {
                check(vault.size() == VAULT_SIZE.toLong()) { "bad vault size" }
                return VaultFile(vault, journal, hook)
            } catch (t: Throwable) {
                vault.close()
                journal.close()
                throw t
            }
        }

        fun destroy(dir: Path, name: String) {
            destroyFile(dir.resolve("$name.vault"))
            destroyFile(dir.resolve("$name.journal"))
        }

        fun exists(dir: Path, name: String) = Files.exists(dir.resolve("$name.vault"))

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
