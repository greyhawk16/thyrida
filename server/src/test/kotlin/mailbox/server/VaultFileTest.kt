package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.SlotData
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
    private fun contains(file: Path, data: ByteArray) =
        Collections.indexOfSubList(Files.readAllBytes(file).toList(), data.copyOf(64).toList()) >= 0

    @Test
    @DisplayName("표식이 맞을 때만 쓰고, 같은 요청이 다시 오면 이미 쓴 것으로 답한다")
    fun writesOnlyWithExpectedTag() {
        VaultFile.create(dir, "m")
        VaultFile.open(dir, "m").use { v ->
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
            val name = "m$stopAt"
            VaultFile.create(dir, name)
            val old = slots(3, 4, 5)
            val new = slots(3, 4, 5)
            val before = tag()
            val after = tag()
            VaultFile.open(dir, name).use { it.write(it.tag, before, old) }
            var n = 0
            runCatching { VaultFile.open(dir, name) { if (n++ == stopAt) throw Stop() }.write(before, after, new) }
            VaultFile.open(dir, name).use { v ->
                assertEquals(after, v.tag)
                v.read(listOf(3, 4, 5)).zip(new).forEach { (a, b) -> assertArrayEquals(b.data, a.data) }
            }
            // 복구한 뒤에는 사본에도 내용이 없다.
            new.forEach { assertFalse(contains(dir.resolve("$name.journal"), it.data)) }
            old.forEach { assertFalse(contains(dir.resolve("$name.vault"), it.data)) }
        }
    }

    @Test
    @DisplayName("사본이 반만 쓰였으면 버리고 예전 내용을 지킨다")
    fun tornJournalIsDiscarded() {
        VaultFile.create(dir, "m")
        val before = tag()
        val old = slots(7)
        VaultFile.open(dir, "m").use { it.write(it.tag, before, old) }
        val full = VaultFile.encodeJournal(tag(), slots(7, 8))
        for (cut in listOf(1, 31, 32, 60, 4096, 5000, 12_287)) {
            val torn = Files.readAllBytes(dir.resolve("m.journal"))
            full.copyInto(torn, 0, 0, cut)
            Files.write(dir.resolve("m.journal"), torn)
            VaultFile.open(dir, "m").use { v ->
                assertEquals(before, v.tag)
                assertArrayEquals(old[0].data, v.read(listOf(7))[0].data)
            }
        }
    }

    @Test
    @DisplayName("쓰기를 거듭해도 파일 크기와 위치가 그대로다")
    fun fileStaysInPlace() {
        VaultFile.create(dir, "m")
        val path = dir.resolve("m.vault")
        val inode = Files.getAttribute(path, "unix:ino")
        VaultFile.open(dir, "m").use { v -> repeat(20) { v.write(v.tag, tag(), slots(it, it + 1)) } }
        assertEquals(VaultFile.VAULT_SIZE.toLong(), Files.size(path))
        assertEquals(VaultFile.JOURNAL_SIZE.toLong(), Files.size(dir.resolve("m.journal")))
        assertEquals(inode, Files.getAttribute(path, "unix:ino"))
    }
}
