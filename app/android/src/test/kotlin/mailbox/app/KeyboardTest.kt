package mailbox.app

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import mailbox.app.ui.KeyboardHost
import mailbox.app.ui.Layer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 자판 섞기. 그려진 글자와 들어가는 글자가 어긋나면 사용자는 틀린 까닭을 알 수 없다. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class KeyboardTest {
    private val state = TextFieldState()
    private val host = KeyboardHost()
    private val plain = KeyboardHost.Target(state, Int.MAX_VALUE, multiline = true) {}

    private fun typed() = state.text.toString()

    private fun places() = host.rows.flatMapIndexed { row, keys -> keys.indices.map { row to it } }

    /** 섞은 뒤의 쉬는 시간을 넘긴다. */
    private fun rested() = host.settle(host.board)

    private fun on(layer: Layer = Layer.HANGUL) {
        host.focus(plain)
        host.show(layer)
        host.mix(true)
        rested()
    }

    @Test
    fun offIsTheUsualBoard() {
        host.focus(plain)
        for (layer in Layer.entries) {
            host.show(layer)
            assertEquals(layer.rows, host.rows)
            host.shift = true
            assertEquals(layer.shifted, host.rows)
        }
        host.mix(true)
        host.mix(false)
        host.show(Layer.LATIN)
        assertEquals(Layer.LATIN.rows, host.rows)
        host.type(0, 0)
        host.type(0, 0)
        assertEquals("qq", typed())
    }

    @Test
    fun drawnKeyIsTypedKey() {
        for (layer in Layer.entries) for (shift in listOf(false, true)) {
            on(layer)
            repeat(40) {
                for ((row, at) in places()) {
                    state.clearText()
                    host.shift = shift
                    val drawn = host.rows[row][at]
                    host.type(row, at, host.board)
                    assertEquals("$layer $shift $row $at", "$drawn", typed())
                    rested()
                }
            }
        }
    }

    @Test
    fun everyKeyIsOnTheBoardOnce() {
        for (layer in Layer.entries) {
            on(layer)
            repeat(100) {
                assertEquals(listOf(10, 10, layer.cells.length - 20), host.rows.map { it.length })
                assertEquals(layer.cells.toList().sorted(), host.rows.joinToString("").toList().sorted())
                host.shift = true
                assertEquals(layer.shiftedCells.toList().sorted(), host.rows.joinToString("").toList().sorted())
                host.type(0, 0)
                rested()
            }
        }
    }

    @Test
    fun shiftedKeyKeepsItsPlace() {
        for (layer in Layer.entries) {
            on(layer)
            repeat(100) {
                val low = host.rows.joinToString("")
                host.shift = true
                val high = host.rows.joinToString("")
                low.forEachIndexed { at, c -> assertEquals(layer.shiftedCells[layer.cells.indexOf(c)], high[at]) }
                host.type(1, 3)
                rested()
            }
        }
    }

    @Test
    fun boardChangesAfterEveryLetterAndSpace() {
        on(Layer.LATIN)
        val seen = List(27) { HashSet<Char>() }
        var same = 0
        repeat(2000) {
            val before = host.rows.joinToString("")
            before.forEachIndexed { at, c -> seen[at] += c }
            // 띄어쓰기도 섞는 글쇠다.
            val space = places().first { (row, at) -> host.rows[row][at] == ' ' }
            val letter = places().first { it != space }
            if (it % 2 == 0) host.type(letter.first, letter.second) else host.type(space.first, space.second)
            rested()
            if (host.rows.joinToString("") == before) same++
        }
        assertEquals(2000, typed().length)
        assertEquals(1000, typed().count { it == ' ' })
        assertEquals(0, same)
        // 자리마다 거의 모든 글쇠가 온다.
        assertTrue(seen.all { it.size >= 25 })
    }

    @Test
    fun otherKeysDoNotShuffle() {
        on()
        val before = host.rows
        val board = host.board
        host.type(',')
        host.type('\n')
        host.erase()
        host.shift = true
        host.shift = false
        assertEquals(before, host.rows)
        assertEquals(board, host.board)
    }

    @Test
    fun pressOnAnOldBoardTypesNothing() {
        on(Layer.LATIN)
        val old = host.board
        host.type(0, 0, old)
        rested()
        assertEquals(1, typed().length)
        // 판이 바뀐 뒤 화면이 다시 그려지기 전에 누른 글쇠.
        host.type(0, 0, old)
        host.type(2, 1, old)
        assertEquals(1, typed().length)
        // 글자판을 바꿔도, 켜고 꺼도 판이 바뀐다.
        val drawn = host.board
        host.show(Layer.SYMBOLS)
        rested()
        host.type(0, 0, drawn)
        val shown = host.board
        host.mix(false)
        host.type(0, 0, shown)
        val off = host.board
        host.mix(true)
        rested()
        host.type(0, 0, off)
        assertEquals(1, typed().length)
    }

    @Test
    fun pressRightAfterShuffleTypesNothing() {
        on(Layer.LATIN)
        host.type(0, 0, host.board)
        assertTrue(host.resting)
        // 같은 글자를 두 번 치려고 같은 자리를 이어 누른 경우.
        host.type(0, 0, host.board)
        assertEquals(1, typed().length)
        // 지우기와 윗글자는 그동안에도 듣는다.
        host.erase()
        assertEquals("", typed())
        rested()
        assertFalse(host.resting)
        host.type(0, 0, host.board)
        assertEquals(1, typed().length)
        // 지난 판의 쉬는 시간이 끝났다는 알림은 지금 판을 풀지 않는다.
        host.settle(host.board - 1)
        assertTrue(host.resting)
    }

    @Test
    fun hangulJoinsOnAShuffledBoard() {
        on()
        fun press(c: Char) {
            val shift = c !in host.rows.joinToString("")
            host.shift = shift
            val (row, at) = places().first { (row, at) -> host.rows[row][at] == c }
            host.type(row, at, host.board)
            rested()
        }
        "ㄲㅗㅏㄱ ㅇㅣㅆㅇㅓ".forEach(::press)
        assertEquals("꽉 있어", typed())
    }

    @Test
    fun turnsOffWhenTheFieldChangesOrCloses() {
        on()
        assertTrue(host.mixed)
        host.focus(null)
        assertFalse(host.mixed)
        host.focus(plain)
        assertFalse(host.mixed)
        host.mix(true)
        host.focus(KeyboardHost.Target(TextFieldState(), 40, multiline = false) {})
        assertFalse(host.mixed)
        assertEquals(Layer.HANGUL.rows, host.rows)
        // 켠 채로 여는 칸.
        val phrase = KeyboardHost.Target(TextFieldState(), Int.MAX_VALUE, multiline = false, mixed = true) {}
        host.focus(phrase)
        assertTrue(host.mixed)
        assertNotEquals(Layer.HANGUL.rows, host.rows)
        host.mix(false)
        host.focus(plain)
        host.focus(phrase)
        assertTrue(host.mixed)
    }

    @Test
    fun passwordFieldIsAlwaysShuffled() {
        val password = KeyboardHost.Target(state, Int.MAX_VALUE, multiline = false, secret = true) {}
        host.focus(password)
        assertTrue(host.mixed)
        // 끌 수 없다.
        host.mix(false)
        assertTrue(host.mixed)
        rested()
        for (layer in Layer.entries) {
            host.show(layer)
            assertTrue(host.mixed)
            rested()
            repeat(50) {
                state.clearText()
                val before = host.rows
                val drawn = host.rows[1][4]
                host.type(1, 4, host.board)
                assertEquals("$drawn", typed())
                assertNotEquals(before, host.rows)
                // 같은 글자를 두 번 치려고 같은 자리를 이어 누르면, 그 자리에는 이제 다른 글자가 있다. 아무것도 넣지 않는다.
                val length = typed().length
                host.type(1, 4, host.board)
                host.type(1, 4, host.board - 1)
                assertEquals(length, typed().length)
                rested()
            }
        }
        // 다른 비밀번호 칸으로 옮기면 판이 바뀌고, 옛 그림을 누른 것은 버린다.
        val drawn = host.board
        val again = TextFieldState()
        host.focus(KeyboardHost.Target(again, Int.MAX_VALUE, multiline = false, secret = true) {})
        assertTrue(host.mixed)
        host.type(0, 0, drawn)
        rested()
        host.type(0, 0, drawn)
        assertEquals("", again.text.toString())
        host.focus(plain)
        assertFalse(host.mixed)
    }

    @Test
    fun pressAfterShiftFellBackTypesNothing() {
        on(Layer.LATIN)
        host.shift = true
        val drawn = host.board
        // 쉼표는 판을 섞지 않지만 윗글자를 푼다. 대문자가 그려진 채로 누른 글쇠는 소문자를 넣으면 안 된다.
        host.type(',')
        host.type(0, 0, drawn)
        assertEquals(",", typed())
        host.type(0, 0, host.board)
        assertEquals(2, typed().length)
    }

    @Test
    fun sendingTurnsItOffOnlyIfUntouchedSince() {
        on(Layer.LATIN)
        host.type(0, 0, host.board)
        rested()
        // 보내기를 누르고, 아무것도 만지지 않은 채 답이 온다.
        var mark = host.touched
        host.sent(mark)
        assertFalse(host.mixed)

        // 답이 오기 전에 다음 글을 위해 다시 켰다.
        host.switch(true)
        rested()
        mark = host.touched
        host.switch(false)
        host.switch(true)
        host.sent(mark)
        assertTrue(host.mixed)

        // 답이 오기 전에 새로 치기 시작했거나 지웠다.
        rested()
        mark = host.touched
        host.type(0, 0, host.board)
        host.sent(mark)
        assertTrue(host.mixed)
        mark = host.touched
        host.erase()
        host.sent(mark)
        assertTrue(host.mixed)

        // 다른 칸으로 옮겨 켰다. 앞 칸의 답은 이 칸의 것을 끄지 않는다.
        mark = host.touched
        host.focus(KeyboardHost.Target(TextFieldState(), Int.MAX_VALUE, multiline = true) {})
        host.switch(true)
        host.sent(mark)
        assertTrue(host.mixed)
    }
}
