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

    /** 대화나 이름 칸. 섞지 않는다. */
    private val plain = KeyboardHost.Target(state, Int.MAX_VALUE, multiline = true) {}

    /** 문구나 초대 코드 칸. 켜면 글쇠마다 섞는다. */
    private val phrase = KeyboardHost.Target(state, Int.MAX_VALUE, multiline = false, each = true) {}
    private val password = KeyboardHost.Target(state, Int.MAX_VALUE, multiline = false, secret = true) {}

    private fun typed() = state.text.toString()

    private fun board() = host.rows.joinToString("")

    private fun places() = host.rows.flatMapIndexed { row, keys -> keys.indices.map { row to it } }

    /** 섞은 뒤의 쉬는 시간을 넘긴다. */
    private fun rested() = host.settle(host.board)

    private fun on(target: KeyboardHost.Target, layer: Layer = Layer.HANGUL) {
        host.focus(target)
        host.show(layer)
        if (!target.secret) host.switch(true)
        rested()
    }

    private fun press(c: Char) {
        host.shift = c !in board()
        val (row, at) = places().first { (row, at) -> host.rows[row][at] == c }
        host.type(row, at, host.board)
        rested()
    }

    @Test
    fun offIsTheUsualBoard() {
        for (target in listOf(plain, phrase)) {
            host.focus(target)
            assertFalse(host.mixed)
            for (layer in Layer.entries) {
                host.show(layer)
                assertEquals(layer.rows, host.rows)
                host.shift = true
                assertEquals(layer.shifted, host.rows)
            }
            host.switch(true)
            host.switch(false)
            host.show(Layer.LATIN)
            assertEquals(Layer.LATIN.rows, host.rows)
            state.clearText()
            host.type(0, 0)
            host.type(0, 0)
            assertEquals("qq", typed())
        }
    }

    @Test
    fun drawnKeyIsTypedKey() {
        for (target in listOf(phrase, password)) for (layer in Layer.entries) for (shift in listOf(false, true)) {
            on(target, layer)
            repeat(20) {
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
        for (target in listOf(phrase, password)) for (layer in Layer.entries) {
            on(target, layer)
            repeat(50) {
                assertEquals(listOf(10, 10, layer.cells.length - 20), host.rows.map { it.length })
                assertEquals(layer.cells.toList().sorted(), board().toList().sorted())
                host.shift = true
                assertEquals(layer.shiftedCells.toList().sorted(), board().toList().sorted())
                host.type(0, 0)
                rested()
            }
        }
    }

    @Test
    fun shiftedKeyKeepsItsPlace() {
        for (target in listOf(phrase, password)) for (layer in Layer.entries) {
            on(target, layer)
            repeat(50) {
                val low = board()
                host.shift = true
                val high = board()
                low.forEachIndexed { at, c -> assertEquals(layer.shiftedCells[layer.cells.indexOf(c)], high[at]) }
                host.type(1, 3)
                rested()
            }
        }
    }

    /** 문구 칸과 비밀번호 칸은 글자와 띄어쓰기를 넣을 때마다 다시 섞는다. */
    @Test
    fun boardChangesAfterEveryLetterAndSpace() {
        for (target in listOf(phrase, password)) {
            state.clearText()
            on(target, Layer.LATIN)
            val seen = List(27) { HashSet<Char>() }
            var same = 0
            repeat(2000) {
                val before = board()
                before.forEachIndexed { at, c -> seen[at] += c }
                // 띄어쓰기도 섞는 글쇠다.
                val space = places().first { (row, at) -> host.rows[row][at] == ' ' }
                val letter = places().first { it != space }
                if (it % 2 == 0) host.type(letter.first, letter.second) else host.type(space.first, space.second)
                rested()
                if (board() == before) same++
            }
            assertEquals(2000, typed().length)
            assertEquals(1000, typed().count { it == ' ' })
            assertEquals(0, same)
            // 자리마다 거의 모든 글쇠가 온다.
            assertTrue(seen.all { it.size >= 25 })
        }
    }

    /** 대화나 이름 칸에는 단추가 없고, 켜려고 해도 섞이지 않는다. 실제 폰에서 너무 느려서 뺐다. */
    @Test
    fun plainFieldIsNeverShuffled() {
        for (layer in Layer.entries) {
            host.focus(plain)
            host.show(layer)
            val board = host.board
            host.switch(true)
            assertFalse(host.mixed)
            assertFalse(host.resting)
            assertEquals(board, host.board)
            assertEquals(layer.rows, host.rows)
            state.clearText()
            host.type(0, 0, host.board)
            host.type(0, 0, host.board)
            assertEquals("${layer.rows[0][0]}".repeat(2), typed())
            assertEquals(layer.rows, host.rows)
        }
        // 섞던 칸에서 옮겨 와도 꺼져 있다.
        on(phrase)
        host.focus(plain)
        assertFalse(host.mixed)
        assertEquals(Layer.HANGUL.rows, host.rows)
    }

    @Test
    fun otherKeysDoNotShuffle() {
        for (target in listOf(phrase, password)) {
            on(target)
            val before = host.rows
            val board = host.board
            host.type(',')
            host.type('\n')
            host.erase()
            assertEquals(before, host.rows)
            assertEquals(board, host.board)
        }
    }

    @Test
    fun pressOnAnOldBoardTypesNothing() {
        for (target in listOf(phrase)) {
            state.clearText()
            on(target, Layer.LATIN)
            // 글자판을 바꾸면 글쇠의 그림이 통째로 바뀐다. 옛 그림을 보고 누른 글쇠는 버린다.
            var drawn = host.board
            host.show(Layer.SYMBOLS)
            rested()
            host.type(0, 0, drawn)
            // 켜고 끄는 순간도 같다.
            drawn = host.board
            host.switch(false)
            host.type(0, 0, drawn)
            drawn = host.board
            host.switch(true)
            rested()
            host.type(0, 0, drawn)
            assertEquals("", typed())
        }
        // 글쇠마다 섞는 칸에서는 넣을 때마다 판이 바뀐다.
        on(phrase, Layer.LATIN)
        val old = host.board
        host.type(0, 0, old)
        rested()
        host.type(0, 0, old)
        host.type(2, 1, old)
        assertEquals(1, typed().length)
    }

    @Test
    fun pressRightAfterShuffleTypesNothing() {
        for (target in listOf(phrase, password)) {
            state.clearText()
            on(target, Layer.LATIN)
            repeat(50) {
                state.clearText()
                host.type(1, 4, host.board)
                assertTrue(host.resting)
                // 같은 글자를 두 번 치려고 같은 자리를 이어 누른 경우. 그 자리에는 이제 다른 글자가 있다.
                host.type(1, 4, host.board)
                host.type(1, 4, host.board - 1)
                assertEquals(1, typed().length)
                rested()
            }
            // 지우기는 쉬는 동안에도 듣는다.
            host.type(0, 0, host.board)
            host.erase()
            host.erase()
            assertEquals("", typed())
            rested()
            assertFalse(host.resting)
            // 지난 판의 쉬는 시간이 끝났다는 알림은 지금 판을 풀지 않는다.
            host.type(0, 0, host.board)
            host.settle(host.board - 1)
            assertTrue(host.resting)
            rested()
        }
    }

    @Test
    fun pressAfterShiftFellBackTypesNothing() {
        for (target in listOf(phrase, password)) {
            state.clearText()
            on(target, Layer.LATIN)
            host.shift = true
            val drawn = host.board
            // 쉼표는 판을 섞지 않지만 윗글자를 푼다. 대문자가 그려진 채로 누른 글쇠는 소문자를 넣으면 안 된다.
            host.type(',')
            host.type(0, 0, drawn)
            assertEquals(",", typed())
            host.type(0, 0, host.board)
            assertEquals(2, typed().length)
        }
    }

    @Test
    fun hangulJoinsOnAShuffledBoard() {
        for (target in listOf(phrase, password)) {
            state.clearText()
            on(target)
            "ㄲㅗㅏㄱ ㅇㅣㅆㅇㅓ".forEach(::press)
            assertEquals("꽉 있어", typed())
        }
    }

    @Test
    fun turnsOffWhenTheFieldChangesOrCloses() {
        for (target in listOf(phrase)) {
            on(target)
            assertTrue(host.mixed)
            host.focus(null)
            assertFalse(host.mixed)
            // 다시 열면 꺼져 있다. 한 번 쓰는 비밀을 넣는 칸도 꺼진 채로 열린다.
            host.focus(target)
            assertFalse(host.mixed)
            host.switch(true)
            host.focus(KeyboardHost.Target(TextFieldState(), 40, multiline = false) {})
            assertFalse(host.mixed)
            assertEquals(Layer.HANGUL.rows, host.rows)
        }
    }

    @Test
    fun passwordFieldIsAlwaysShuffled() {
        host.focus(password)
        assertTrue(host.mixed)
        assertTrue(host.each)
        // 끌 수 없다.
        host.mix(false)
        host.switch(false)
        assertTrue(host.mixed)
        rested()
        for (layer in Layer.entries) {
            host.show(layer)
            assertTrue(host.mixed)
            assertTrue(host.resting)
            rested()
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
}
