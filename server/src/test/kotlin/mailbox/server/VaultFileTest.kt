package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.SlotData
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

class VaultFileTest {
    @TempDir
    lateinit var dir: Path

    private class Stop : Error()

    private fun tag() = Id(randomBytes(Limits.TAG))
    private fun slots(vararg n: Int) = n.map { SlotData(it, randomBytes(Limits.SLOT_SIZE)) }
    private fun contains(where: Region, data: ByteArray) =
        Collections.indexOfSubList(where.readAt(0, where.size).toList(), data.copyOf(64).toList()) >= 0

    private fun open(seat: Int, hook: (VaultStep) -> Unit = {}) = VaultFile(seats.vault(seat), seats.journal(seat), hook)

    private val seats by lazy { Seats(dir.resolve("seats.bin")) }

    @AfterEach
    fun close() = seats.close()

    @Test
    @DisplayName("표식이 맞을 때만 쓰고, 같은 요청이 다시 오면 이미 쓴 것으로 답한다")
    fun writesOnlyWithExpectedTag() {
        open(1).use { v ->
            val first = v.tag
            val next = tag()
            val data = slots(0, 511)
            assertTrue(v.write(first, next, data))
            assertTrue(v.write(first, next, data))
            assertFalse(v.write(first, tag(), slots(0)))
            assertEquals(next, v.tag)
            v.read(listOf(0, 511)).zip(data).forEach { (a, b) -> assertArrayEquals(b.data, a.data) }
        }
    }

    @Test
    @DisplayName("쓰는 중 어느 단계에서 죽어도 여러 칸이 모두 바뀌거나 하나도 바뀌지 않는다")
    fun crashIsAllOrNothing() {
        val steps = 1 + 3 + 2
        for (stopAt in 0 until steps) {
            val old = slots(3, 4, 5)
            val new = slots(3, 4, 5)
            val before = tag()
            val after = tag()
            open(stopAt).use { it.write(it.tag, before, old) }
            var n = 0
            runCatching { open(stopAt) { if (n++ == stopAt) throw Stop() }.write(before, after, new) }
            open(stopAt).use { v ->
                assertEquals(after, v.tag)
                v.read(listOf(3, 4, 5)).zip(new).forEach { (a, b) -> assertArrayEquals(b.data, a.data) }
            }
            // 복구한 뒤에는 사본에도 내용이 없다.
            new.forEach { assertFalse(contains(seats.journal(stopAt), it.data)) }
            old.forEach { assertFalse(contains(seats.vault(stopAt), it.data)) }
        }
    }

    @Test
    @DisplayName("그룹용 보관함도 어느 단계에서 죽든 모두 바뀌거나 하나도 바뀌지 않고, 2,048칸을 쓴다")
    fun groupVaultCrashIsAllOrNothing() {
        GroupVaults(dir.resolve("groups.bin"), 8, fill = false).use { groups ->
            fun open(seat: Int, hook: (VaultStep) -> Unit = {}) = VaultFile(groups.vault(seat), groups.journal(seat), hook, Limits.GROUP_SLOT_COUNT)
            for (stopAt in 0 until 1 + 3 + 2) {
                val old = listOf(0, 1024, 2047).map { SlotData(it, randomBytes(Limits.SLOT_SIZE)) }
                val new = listOf(0, 1024, 2047).map { SlotData(it, randomBytes(Limits.SLOT_SIZE)) }
                val before = tag()
                val after = tag()
                open(stopAt).use { it.write(it.tag, before, old) }
                var n = 0
                runCatching { open(stopAt) { if (n++ == stopAt) throw Stop() }.write(before, after, new) }
                open(stopAt).use { v ->
                    assertEquals(after, v.tag)
                    v.read(listOf(0, 1024, 2047)).zip(new).forEach { (a, b) -> assertArrayEquals(b.data, a.data) }
                    assertThrows(IllegalArgumentException::class.java) { v.read(listOf(2048)) }
                }
                new.forEach { assertFalse(contains(groups.journal(stopAt), it.data)) }
                old.forEach { assertFalse(contains(groups.vault(stopAt), it.data)) }
                // 옆 자리로 넘치지 않는다
                assertFalse(contains(groups.journal((stopAt + 1) % 8), new[2].data) || contains(groups.vault((stopAt + 7) % 8), new[0].data))
            }
            groups.wipe(3)
            assertFalse(open(3).use { it.tag } == open(2).use { it.tag })
        }
    }

    @Test
    @DisplayName("사본이 반만 쓰였으면 버리고 예전 내용을 지킨다")
    fun tornJournalIsDiscarded() {
        val before = tag()
        val old = slots(7)
        open(1).use { it.write(it.tag, before, old) }
        val full = VaultFile.encodeJournal(tag(), slots(7, 8))
        for (cut in listOf(1, 31, 32, 60, 4096, 5000, 12_287)) {
            seats.journal(1).writeAt(0, full.copyOf(cut))
            open(1).use { v ->
                assertEquals(before, v.tag)
                assertArrayEquals(old[0].data, v.read(listOf(7))[0].data)
            }
        }
    }

    @Test
    @DisplayName("쓰기를 거듭해도 파일 크기와 위치가 그대로다")
    fun fileStaysInPlace() {
        val path = dir.resolve("seats.bin")
        seats
        val inode = Files.getAttribute(path, "unix:ino")
        open(1).use { v -> repeat(20) { v.write(v.tag, tag(), slots(it, it + 1)) } }
        assertEquals(Seats.SEAT * Limits.MAX_MEMBERS, Files.size(path))
        assertEquals(inode, Files.getAttribute(path, "unix:ino"))
    }
}
