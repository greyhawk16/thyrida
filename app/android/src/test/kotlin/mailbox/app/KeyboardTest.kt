package mailbox.app

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import mailbox.app.ui.KeyboardHost
import mailbox.app.ui.Layer
import mailbox.app.ui.Secret
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 자판 섞기. 그려진 글자와 들어가는 글자가 어긋나면 사용자는 틀린 까닭을 알 수 없다. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class KeyboardTest {
    /** 비밀번호 자판 섞기는 앱 전체의 값이다. 시험마다 처음 값(켜짐)으로 돌린다. */
    @Before
    @After
    fun passwordKeysOn() {
        PasswordKeys.mixed = true
    }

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
        // 비밀번호 칸의 띄어쓰기는 판에 없고 아랫줄의 제자리에 있다.
        if (c == ' ' && host.spaceFixed) {
            host.space()
            return rested()
        }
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
                    // 비밀번호 칸은 비우면 판이 바뀐다.
                    rested()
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
            // 숫자판은 비밀번호 칸에서만 쓴다.
            if (layer == Layer.DIGITS && target !== password) continue
            on(target, layer)
            repeat(50) {
                if (target === password) {
                    // 비밀번호 칸은 띄어쓰기를 섞지 않는다. 글자 글쇠만 보통 배열의 줄 길이대로 놓인다.
                    assertEquals(layer.rows.map { it.length }, host.rows.map { it.length })
                    assertEquals(layer.cells.filter { it != ' ' }.toList().sorted(), board().toList().sorted())
                    host.shift = true
                    assertEquals(layer.shiftedCells.filter { it != ' ' }.toList().sorted(), board().toList().sorted())
                    host.space()
                } else if (target === plain) {
                    // 글쇠는 자기 줄을 떠나지 않는다. 띄어쓰기는 판에 없다.
                    assertEquals(layer.rows.map { it.toList().sorted() }, host.rows.map { it.toList().sorted() })
                    host.shift = true
                    assertEquals(layer.shifted.map { it.toList().sorted() }, host.rows.map { it.toList().sorted() })
                    host.type(0, 0)
                } else {
                    assertEquals(listOf(10, 10, layer.cells.length - 20), host.rows.map { it.length })
                    assertEquals(layer.cells.toList().sorted(), board().toList().sorted())
                    host.shift = true
                    assertEquals(layer.shiftedCells.toList().sorted(), board().toList().sorted())
                    host.type(0, 0)
                }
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

    /** 문구 칸은 글자와 띄어쓰기를 넣을 때마다 다시 섞는다. */
    @Test
    fun boardChangesAfterEveryLetterAndSpace() {
        on(phrase, Layer.LATIN)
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

    /** 세 글자판의 지금 판. 글자판을 오가며 읽는다. 오가는 것으로 판이 바뀌면 읽을 때마다 달라져 시험이 실패한다. */
    private fun boards(): List<String> {
        val was = host.layer
        val shift = host.shift
        val resting = host.resting
        val all = Layer.entries.map { layer ->
            host.show(layer)
            board()
        }
        host.show(was)
        host.shift = shift
        assertEquals(resting, host.resting)
        return all
    }

    /** 판의 [n]째 글자 글쇠(띄어쓰기가 아닌 것)를 누르고 그 글자를 돌려준다. */
    private fun letter(n: Int = 0): Char {
        val (row, at) = places().filter { (row, at) -> host.rows[row][at] != ' ' }[n]
        val c = host.rows[row][at]
        host.type(row, at, host.board)
        return c
    }

    /** 비밀번호 칸의 띄어쓰기는 아랫줄의 제자리에 있다. */
    private fun space() = host.space()

    /**
     * 비밀번호 칸은 띄어쓰기를 넣은 뒤에만 판을 바꾼다. 단어 안에서 글자를 아무리 쳐도, 글자판을 오가도, 윗글자를 눌러도,
     * 지워도 바뀌지 않는다. 글자 수를 세어 바꾸면 판이 바뀐 횟수가 비밀번호 길이의 단서가 된다. 바꿀 때는 세 글자판을 함께 바꾼다.
     */
    @Test
    fun passwordBoardChangesOnlyAfterSpace() {
        on(password, Layer.LATIN)
        var now = boards()
        val expected = StringBuilder()
        fun unchanged() {
            assertEquals(now, boards())
            // 판이 그대로면 쉬지 않는다. 같은 글자를 이어 쳐도 버려지지 않는다.
            assertFalse(host.resting)
        }
        fun changed() {
            val next = boards()
            for (i in now.indices) assertNotEquals(now[i], next[i])
            assertTrue(host.resting)
            // 판이 바뀐 직후에 누른 글쇠는 아무것도 넣지 않는다.
            val before = typed()
            letter()
            assertEquals(before, typed())
            assertEquals(next, boards())
            rested()
            now = next
        }
        repeat(5) { round ->
            // 띄어쓰기 없는 긴 글도 한 판에서 친다.
            repeat(40) {
                expected.append(letter(it % 5))
                unchanged()
            }
            host.show(Layer.SYMBOLS)
            unchanged()
            expected.append(letter(round))
            host.show(Layer.HANGUL)
            unchanged()
            host.show(Layer.LATIN)
            unchanged()
            host.shift = true
            expected.append(letter(5))
            unchanged()
            repeat(2) {
                host.erase()
                expected.setLength(expected.length - 1)
            }
            unchanged()
            // 띄어쓰기는 몇째든 바로 바꾼다. 이어서 눌러도 누를 때마다 바꾼다.
            repeat(1 + round % 2) {
                space()
                expected.append(' ')
                changed()
            }
        }
        // 그려진 글자와 들어간 글자가 같다.
        assertEquals(expected.toString(), typed())
    }

    /** 비밀번호 칸의 띄어쓰기는 판이 바뀐 직후에 눌러도 들어간다. 자리가 정해져 있어 다른 글자가 들어갈 수 없다. */
    @Test
    fun passwordSpaceIsTakenWhileResting() {
        on(password, Layer.LATIN)
        val a = letter()
        host.space()
        assertTrue(host.resting)
        host.space()
        host.space()
        letter()
        rested()
        val b = letter()
        assertEquals("$a   $b", typed())
        // 판에는 띄어쓰기가 없다.
        assertFalse(boards().any { ' ' in it })
    }

    /**
     * 설정에서 끄면 비밀번호 칸의 글자와 기호는 보통 배열이고 판이 바뀌지 않는다. 숫자만 섞인다([digitsAreAlwaysMixed]). 글자는 여전히 배열에만 들어간다.
     * 켜고 끄는 것은 열려 있는 비밀번호 자판에 바로 적용되고, 다른 칸의 자판 섞기 단추와는 상관없다.
     */
    @Test
    fun passwordKeysCanBeTurnedOff() {
        PasswordKeys.mixed = false
        host.focus(password)
        assertFalse(host.mixed)
        for (layer in listOf(Layer.HANGUL, Layer.LATIN)) {
            host.show(layer)
            assertEquals(layer.rows, host.rows)
            host.shift = true
            assertEquals(layer.shifted, host.rows)
        }
        host.show(Layer.LATIN)
        // 숫자만 섞은 직후에도 제자리인 글자는 바로 받는다.
        assertTrue(host.resting)
        host.type(0, 0)
        host.type(0, 0)
        host.space()
        host.type(0, 1)
        assertEquals("qq w", typed())
        assertEquals("••••", secret.dots.text.toString())
        assertEquals("", state.text.toString())
        assertFalse(host.mixed)
        // 칸이 비워져도 글자는 섞지 않는다.
        secret.clear()
        assertFalse(host.mixed)
        assertEquals(Layer.LATIN.rows, host.rows)
        rested()

        // 가입 화면의 스위치를 켜면 열려 있는 자판이 바로 섞인다.
        PasswordKeys.mixed = true
        host.passwordKeys(true)
        assertTrue(host.mixed)
        assertNotEquals(Layer.LATIN.rows, host.rows)
        // 켜져 있으면 자판 위의 단추로는 끌 수 없다.
        host.switch(false)
        host.mix(false)
        assertTrue(host.mixed)
        PasswordKeys.mixed = false
        host.passwordKeys(false)
        assertFalse(host.mixed)
        assertEquals(Layer.LATIN.rows, host.rows)

        // 다른 칸의 자판 섞기 단추는 이 값을 따르지 않는다.
        host.focus(plain)
        host.passwordKeys(true)
        assertFalse(host.mixed)
        host.switch(true)
        assertTrue(host.mixed)
        host.passwordKeys(false)
        assertTrue(host.mixed)
        // 끈 채로 다른 비밀번호 칸으로 옮겨도 섞지 않는다.
        host.focus(password)
        assertFalse(host.mixed)
    }

    /** 자판을 닫았다 열거나, 다른 비밀번호 칸으로 옮기거나, 틀려서 칸이 비면 새 판이다. 옛 비밀번호와 새 비밀번호가 같은 판에서 쳐지지 않는다. */
    /** 숫자판은 열 때, 칸을 옮길 때, 칸이 빌 때만 섞인다. 치는 동안은 그대로이고, 그려진 숫자가 들어간다. */
    @Test
    fun digitBoard() {
        val pad = KeyboardHost.Target(secret.dots, Int.MAX_VALUE, multiline = false, secret = secret, digits = true) {}
        var orders = 0
        var last = ""
        repeat(30) {
            secret.clear()
            host.show(Layer.HANGUL)
            host.show(Layer.DIGITS)
            host.focus(pad)
            assertTrue(host.mixed)
            rested()
            val rows = host.rows
            assertEquals(listOf(5, 5, 0), rows.map { it.length })
            assertEquals("0123456789", board().toList().sorted().joinToString(""))
            if (board() != last) orders++
            last = board()
            // 열네 자리를 치는 동안 판은 그대로다.
            val before = host.board
            val want = StringBuilder()
            repeat(14) { i ->
                val (row, at) = places()[(i * 7) % 10]
                want.append(host.rows[row][at])
                host.type(row, at, host.board)
            }
            assertEquals(want.toString(), String(secret.copy()))
            assertEquals(rows, host.rows)
            assertEquals(before, host.board)
            assertFalse(host.resting)
            // 글자판에 갔다 와도 그대로다.
            host.show(Layer.LATIN)
            host.show(Layer.DIGITS)
            assertEquals(rows, host.rows)
            host.focus(null)
        }
        assertTrue(orders > 25)
        // 틀려서 칸이 비면 새 판이다.
        host.focus(pad)
        val seen = (1..20).map { secret.clear(); board() }.toSet()
        assertTrue(seen.size > 15)
        // 숫자판에서 돌아가는 글자판은 숫자판이 아니다.
        assertEquals(Layer.LATIN, host.letters)
        // 섞기를 꺼도 숫자판은 섞인다.
        PasswordKeys.mixed = false
        host.passwordKeys(false)
        assertFalse(host.mixed)
        val off = (1..20).map { secret.clear(); board() }.toSet()
        assertTrue(off.size > 15)
        assertTrue(off.all { it.toList().sorted().joinToString("") == "0123456789" })
    }

    /**
     * 비밀번호 칸의 숫자 글쇠는 스위치를 꺼도 늘 섞인다. 숫자판은 열 개 모두, 기호판은 첫 줄의 숫자 열 자리끼리만.
     * 글자, 기호, 띄어쓰기, 지우기는 제자리다. 열 때, 칸이 바뀌거나 비워질 때에만 바뀌고 판을 오가거나 윗글자를 눌러서는 바뀌지 않는다.
     * 어느 판으로 여는지([KeyboardHost.Target.digits])와 상관없다. 비밀번호 칸이 아니면 숫자는 제자리다.
     */
    @Test
    fun digitsAreAlwaysMixed() {
        PasswordKeys.mixed = false
        val digits = "1234567890"
        val pads = mutableSetOf<String>()
        val firsts = mutableSetOf<String>()
        var differ = 0
        repeat(30) {
            host.focus(password)
            assertFalse(host.mixed)
            assertTrue(host.resting)
            // 섞은 직후에 누른 글쇠는 받지 않는다.
            host.show(Layer.SYMBOLS)
            host.type(0, 0, host.board)
            assertEquals("", typed())
            rested()
            val symbols = host.rows
            assertEquals(digits.toList().sorted(), symbols[0].toList().sorted())
            assertEquals(Layer.SYMBOLS.rows.drop(1), symbols.drop(1))
            // 윗글자에서도 같은 숫자 줄이고, 기호는 제자리다.
            host.shift = true
            assertEquals(listOf(symbols[0]) + Layer.SYMBOLS.shifted.drop(1), host.rows)
            host.shift = false
            assertEquals(symbols, host.rows)
            // 글자는 제자리다.
            host.show(Layer.HANGUL)
            assertEquals(Layer.HANGUL.rows, host.rows)
            host.show(Layer.LATIN)
            assertEquals(Layer.LATIN.rows, host.rows)
            host.show(Layer.DIGITS)
            val pad = board()
            assertEquals(digits.toList().sorted(), pad.toList().sorted())
            // 판을 오가도 두 판 모두 그대로다.
            host.show(Layer.SYMBOLS)
            assertEquals(symbols, host.rows)
            host.show(Layer.DIGITS)
            assertEquals(pad, board())
            // 그려진 숫자가 들어가고, 치는 동안과 띄어쓰기 뒤에도 판은 그대로다.
            host.show(Layer.SYMBOLS)
            val before = host.board
            for (at in 0 until 10) host.type(0, at, host.board)
            host.space()
            host.type(1, 0, host.board)
            assertEquals(symbols[0] + " @", typed())
            assertEquals(before, host.board)
            assertEquals(symbols, host.rows)
            pads += pad
            firsts += symbols[0]
            if (pad != symbols[0]) differ++
            // 칸이 비워지면 둘 다 새 판이다.
            secret.clear()
            assertTrue(host.resting)
            pads += host.also { it.show(Layer.DIGITS) }.let { board() }
            host.focus(null)
        }
        assertTrue("$pads", pads.size > 40)
        assertTrue("$firsts", firsts.size > 25)
        assertTrue(differ > 25)
        // 숫자판으로 여는 칸도 같다.
        val pad = KeyboardHost.Target(secret.dots, Int.MAX_VALUE, multiline = false, secret = secret, digits = true) {}
        assertTrue((1..20).map { host.focus(pad); host.show(Layer.SYMBOLS); host.rows[0] }.toSet().size > 15)
        // 비밀번호 칸이 아니면 숫자는 제자리다.
        for (target in listOf(plain, phrase)) {
            host.focus(target)
            host.show(Layer.SYMBOLS)
            assertEquals(Layer.SYMBOLS.rows, host.rows)
            assertFalse(host.resting)
        }
        // 스위치를 켜면 판 전체를 섞고, 다시 끄면 숫자만 섞인 판으로 돌아온다.
        host.focus(password)
        PasswordKeys.mixed = true
        host.passwordKeys(true)
        assertTrue(host.mixed)
        PasswordKeys.mixed = false
        host.passwordKeys(false)
        assertFalse(host.mixed)
        host.show(Layer.SYMBOLS)
        assertEquals(Layer.SYMBOLS.rows.drop(1), host.rows.drop(1))
        assertEquals(digits.toList().sorted(), host.rows[0].toList().sorted())
    }

    @Test
    fun passwordBoardChangesWhenTheFieldChangesOrIsWiped() {
        on(password, Layer.LATIN)
        var now = boards()
        fun changed() {
            val next = boards()
            for (i in now.indices) assertNotEquals(now[i], next[i])
            assertTrue(host.resting)
            rested()
            now = next
        }
        repeat(3) { letter(it) }
        host.focus(null)
        host.focus(password)
        host.show(Layer.LATIN)
        changed()
        repeat(7) { letter(it % 2) }
        assertEquals(now, boards())

        val other = Secret()
        host.focus(KeyboardHost.Target(other.dots, Int.MAX_VALUE, multiline = false, secret = other) {})
        host.show(Layer.LATIN)
        changed()
        repeat(3) { letter(it) }
        assertEquals(now, boards())
        // 틀리면 화면이 칸을 비운다.
        other.clear()
        changed()
        repeat(7) { letter(it % 2) }
        assertEquals(now, boards())
        // 떠난 칸이 비워지는 것은 지금 칸의 판을 바꾸지 않는다.
        secret.clear()
        assertEquals(now, boards())
        assertFalse(host.resting)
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
        for (target in listOf(phrase)) {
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
        // 글쇠마다 섞는 칸이 아니다. 띄어쓰기 뒤에만 섞는다.
        assertFalse(host.each)
        // 끌 수 없다.
        host.mix(false)
        host.switch(false)
        host.sent(host.touched)
        assertTrue(host.mixed)
        rested()
        for (layer in Layer.entries) {
            host.show(layer)
            assertTrue(host.mixed)
            // 글자판을 오가는 것으로는 섞지 않으므로 쉬지 않는다.
            assertFalse(host.resting)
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
        // 칸이 비면 판이 바뀐다.
        assertTrue(host.resting)
        rested()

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
