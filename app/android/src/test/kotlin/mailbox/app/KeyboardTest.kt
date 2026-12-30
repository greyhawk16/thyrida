package mailbox.app

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import mailbox.app.ui.KeyboardHost
import mailbox.app.ui.Layer
import mailbox.app.ui.Secret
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
    private val secret = Secret()
    private val password = KeyboardHost.Target(secret.dots, Int.MAX_VALUE, multiline = false, secret = secret) {}

    /** 비밀번호 칸의 글 칸에는 점만 있다. 글자는 [secret]에서 읽는다. */
    private fun typed() = if (host.target === password) String(secret.copy()) else state.text.toString()

    private fun wipe() {
        state.clearText()
        secret.clear()
    }

    private fun board() = host.rows.joinToString("")

    private fun places() = host.rows.flatMapIndexed { row, keys -> keys.indices.map { row to it } }

    /** 섞은 뒤의 쉬는 시간을 넘긴다. */
    private fun rested() = host.settle(host.board)

    private fun on(target: KeyboardHost.Target, layer: Layer = Layer.HANGUL) {
        host.focus(target)
        host.show(layer)
        if (target.secret == null) host.switch(true)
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
            wipe()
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
                    wipe()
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
            wipe()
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
            // 비밀번호 칸은 정해진 길이까지만 받는다. 그 뒤에 누른 글쇠도 판은 섞는다.
            val kept = if (target === password) Secret.LIMIT else 2000
            assertEquals(kept, typed().length)
            assertEquals(kept / 2, typed().count { it == ' ' })
            assertEquals(0, same)
            // 자리마다 거의 모든 글쇠가 온다.
            assertTrue(seen.all { it.size >= 25 })
        }
    }

    /** 대화 칸은 켤 때 한 번만 섞는다. 글자판을 오가도 글자판마다 판 하나를 켜져 있는 동안 쓴다. */
    @Test
    fun plainFieldShufflesOnceWhenTurnedOn() {
        on(plain, Layer.LATIN)
        val latin = board()
        assertNotEquals(Layer.LATIN.cells, latin)
        assertTrue(' ' in latin)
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
            wipe()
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
            wipe()
            on(target, Layer.LATIN)
            repeat(50) {
                wipe()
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
        wipe()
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
            wipe()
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
            wipe()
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
        val again = Secret()
        host.focus(KeyboardHost.Target(again.dots, Int.MAX_VALUE, multiline = false, secret = again) {})
        assertTrue(host.mixed)
        host.type(0, 0, drawn)
        rested()
        host.type(0, 0, drawn)
        assertEquals(0, again.length)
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

    private fun arrayOf(secret: Secret, name: String = "chars") =
        Secret::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(secret) as CharArray

    private fun zero(chars: CharArray) = chars.all { it == '\u0000' }

    /** 비밀번호의 글자는 배열 하나에만 있고 글 칸에는 점만 있다. 넘기거나 비우면 그 배열은 0이다. */
    @Test
    fun passwordIsInOneArrayAndTheFieldHasDots() {
        val chars = arrayOf(secret)
        on(password)
        "ㅎㅏㄴㄱㅡㄹ".forEach(::press)
        assertEquals("한글", String(chars, 0, secret.length))
        assertEquals("••", secret.dots.text.toString())
        assertTrue(zero(arrayOf(secret, "joined")))

        // 넘기는 것은 길이가 맞는 사본이다. 넘긴 뒤 칸의 배열은 0이고, 받은 것은 받은 쪽이 덮을 때까지 그대로다.
        val taken = secret.take()
        assertEquals("한글", String(taken))
        assertTrue(zero(chars))
        assertEquals("", secret.dots.text.toString())
        assertEquals(0, secret.length)

        // 다시 쳐도 같은 배열에 쓴다.
        "ㄷㅏ ㅅㅣ".forEach(::press)
        assertTrue(chars === arrayOf(secret))
        assertEquals("다 시", String(chars, 0, secret.length))
        assertEquals("•••", secret.dots.text.toString())
        // 지운 자리는 0이 된다.
        repeat(2) { host.erase() }
        assertEquals("다 ", String(chars, 0, secret.length))
        assertTrue(zero(chars.copyOfRange(2, chars.size)))
        secret.clear()
        assertTrue(zero(chars))
        assertTrue(zero(arrayOf(secret, "joined")))
        assertEquals("", secret.dots.text.toString())
    }

    /** 배열에 바로 모으는 한글이 글 칸에 모으는 한글과 같다. 다르면 같은 비밀번호를 쳐도 열리지 않는다. */
    @Test
    fun passwordComposesLikeAnyOtherField() {
        val random = java.util.Random(7)
        val keys = "ㄱㄴㄷㄹㅁㅂㅅㅇㅈㅊㅋㅌㅍㅎㄲㄸㅃㅆㅉㅏㅑㅓㅕㅗㅛㅜㅠㅡㅣㅐㅔㅒㅖ "
        repeat(200) {
            // 0은 지우기다.
            val presses = List(1 + random.nextInt(24)) { if (random.nextInt(6) == 0) '\u0000' else keys[random.nextInt(keys.length)] }
            val results = listOf(plain, password).map { target ->
                wipe()
                on(target)
                for (c in presses) if (c == '\u0000') host.erase() else press(c)
                assertEquals("•".repeat(secret.length), secret.dots.text.toString())
                typed()
            }
            assertEquals(presses.joinToString(""), results[0], results[1])
        }
    }

    /** 정해진 길이를 넘는 글자는 받지 않고, 배열을 새로 만들지도 않는다. */
    @Test
    fun passwordStopsAtTheLimit() {
        val chars = arrayOf(secret)
        on(password, Layer.LATIN)
        repeat(Secret.LIMIT + 10) { press('a') }
        assertEquals(Secret.LIMIT, secret.length)
        assertEquals(Secret.LIMIT, secret.dots.text.length)
        assertTrue(chars === arrayOf(secret))
        // 꽉 찬 뒤에 낱자를 이어 붙여 넘치는 것도 받지 않는다.
        secret.clear()
        on(password)
        repeat(Secret.LIMIT - 1) { press(' ') }
        "ㄱㅏㅂㅅㅏ".forEach(::press)
        assertEquals(Secret.LIMIT, secret.length)
        assertEquals("값", String(secret.copy()).trim())
    }
}
