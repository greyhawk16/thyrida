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

    /** 대화나 이름 칸. 켜면 한 번만 섞는다. */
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
        // 줄 안에서만 섞는 칸의 띄어쓰기는 판에 없고 아랫줄의 제자리에 있다.
        val place = places().firstOrNull { (row, at) -> host.rows[row][at] == c }
        if (place == null && c == ' ') host.type(' ') else host.type(place!!.first, place.second, host.board)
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
        for (target in listOf(plain, phrase, password)) for (layer in Layer.entries) for (shift in listOf(false, true)) {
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
        for (target in listOf(plain, phrase, password)) for (layer in Layer.entries) {
            on(target, layer)
            repeat(50) {
                if (target === plain) {
                    // 글쇠는 자기 줄을 떠나지 않는다. 띄어쓰기는 판에 없다.
                    assertEquals(layer.rows.map { it.toList().sorted() }, host.rows.map { it.toList().sorted() })
                    host.shift = true
                    assertEquals(layer.shifted.map { it.toList().sorted() }, host.rows.map { it.toList().sorted() })
                } else {
                    assertEquals(listOf(10, 10, layer.cells.length - 20), host.rows.map { it.length })
                    assertEquals(layer.cells.toList().sorted(), board().toList().sorted())
                    host.shift = true
                    assertEquals(layer.shiftedCells.toList().sorted(), board().toList().sorted())
                }
                host.type(0, 0)
                rested()
            }
        }
    }

    @Test
    fun shiftedKeyKeepsItsPlace() {
        for (target in listOf(plain, phrase, password)) for (layer in Layer.entries) {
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

    /**
     * 대화 칸은 켤 때 한 번만, 줄 안에서만 섞는다. 글자판을 오가도 글자판마다 판 하나를 켜져 있는 동안 쓴다.
     * 한 글을 치는 동안 판이 그대로이고, 끄고 다시 켜면(보낸 뒤, 칸을 옮긴 뒤, 자판을 다시 연 뒤가 모두 그렇다) 새 판이다.
     */
    @Test
    fun plainFieldShufflesOnceWhenTurnedOn() {
        on(plain, Layer.LATIN)
        assertNotEquals(Layer.LATIN.rows.joinToString(""), board())
        assertFalse(' ' in board())
        // 모든 줄이 섞인다. 200번 켜면 줄마다 보통 순서와 다른 판이 나온다.
        for (row in 0..2) assertTrue((1..200).any { host.switch(false); host.switch(true); host.rows[row] != Layer.LATIN.rows[row] })
        // 윗글자는 아랫글자와 같은 자리다.
        host.shift = true
        val upper = host.rows
        host.shift = false
        assertEquals(upper.map { it.lowercase() }, host.rows)
        rested()
        val latin = board()
        repeat(200) {
            host.type(it % 3, it % 7, host.board)
            // 넣은 뒤에 쉬지 않는다. 판이 그대로라 이어서 눌러도 보인 글자가 들어간다.
            assertFalse(host.resting)
            assertEquals(latin, board())
        }
        assertEquals(200, typed().length)
        host.show(Layer.SYMBOLS)
        val symbols = board()
        assertNotEquals(Layer.SYMBOLS.cells, symbols)
        host.show(Layer.HANGUL)
        val hangul = board()
        host.show(Layer.LATIN)
        assertEquals(latin, board())
        host.show(Layer.SYMBOLS)
        assertEquals(symbols, board())
        host.show(Layer.HANGUL)
        assertEquals(hangul, board())
        // 끄고 다시 켜면 새 판이다.
        host.switch(false)
        assertEquals(Layer.HANGUL.rows, host.rows)
        host.switch(true)
        assertTrue(host.resting)
        assertNotEquals(hangul, board())
        // 같은 판이 되풀이되지 않는다.
        val boards = HashSet<String>()
        repeat(200) {
            host.switch(false)
            host.switch(true)
            boards += board()
        }
        assertEquals(200, boards.size)
    }

    @Test
    fun otherKeysDoNotShuffle() {
        for (target in listOf(plain, phrase, password)) {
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
        for (target in listOf(plain, phrase)) {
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
        // 한 번 섞는 칸은 켠 직후에만 쉰다.
        state.clearText()
        host.focus(plain)
        host.show(Layer.LATIN)
        host.switch(true)
        assertTrue(host.resting)
        host.type(0, 0, host.board)
        assertEquals("", typed())
        rested()
        host.type(0, 0, host.board)
        host.type(0, 0, host.board)
        assertEquals(2, typed().length)
    }

    @Test
    fun pressAfterShiftFellBackTypesNothing() {
        for (target in listOf(plain, phrase, password)) {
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
        for (target in listOf(plain, phrase, password)) {
            state.clearText()
            on(target)
            "ㄲㅗㅏㄱ ㅇㅣㅆㅇㅓ".forEach(::press)
            assertEquals("꽉 있어", typed())
        }
    }

    @Test
    fun turnsOffWhenTheFieldChangesOrCloses() {
        for (target in listOf(plain, phrase)) {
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
        host.sent(host.touched)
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

    @Test
    fun sendingTurnsItOffOnlyIfUntouchedSince() {
        on(plain, Layer.LATIN)
        host.type(0, 0, host.board)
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
