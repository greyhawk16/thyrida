package mailbox.harness

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.assertEquals

class PasswordSearchTest {
    private val word = "qwmznxbcvlaksjdhfgpo"

    private fun runs(memory: ByteArray, chunk: Int) = buildList { findRuns(memory.inputStream(), listOf(word), chunk) { _, run -> add(run) } }

    /** 버퍼의 어느 경계에 걸려도 자리마다 한 번만, 제 길이대로 센다. */
    @Test
    fun countsEachCopyOnce() {
        var memory = ByteArray(7)
        val expected = mutableListOf<Run>()
        fun put(width: Int, start: Int, length: Int) {
            expected += Run(memory.size.toLong(), width, start, length)
            val text = word.substring(start, start + length)
            memory += text.toByteArray(if (width == 1) Charsets.ISO_8859_1 else Charsets.UTF_16LE) + ByteArray(3)
        }
        for (length in 6..word.length) for (width in 1..2) put(width, 0, length)
        put(1, 5, 9)
        put(2, 14, 6)
        memory += word.take(5).toByteArray()
        for (chunk in 1..200) assertEquals(expected, runs(memory, chunk), "chunk $chunk")
    }
}
