package mailbox.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalFocusManager
import mailbox.app.ui.Dark
import mailbox.app.ui.KeyboardArea
import mailbox.app.ui.Light
import mailbox.app.ui.enteredColors
import org.junit.Assert.assertTrue
import mailbox.app.ui.PasswordField
import mailbox.app.ui.PrivateTyping
import mailbox.app.ui.Secret
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 비밀번호를 칠 때는 누른 글쇠의 색이 바뀌지 않는다. 옆에서 어느 글쇠인지 보지 못하게 한다.
 * 대신 글자가 들어갈 때마다 자판의 바탕 전체가 잠깐 바뀐다.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "ko-w411dp-h891dp-xhdpi", application = android.app.Application::class)
class QuietKeysTest {
    /** 애니메이션을 끈 폰을 흉내 낼 때 true로 둔다. */
    private var still = false

    // 애니메이션 배율을 넣으려고 쓴다. 대신 쓰라는 ComposeUiTestConfig로는 아직 옮기지 않았다.
    @get:Rule
    @Suppress("DEPRECATION")
    val compose = createComposeRule(object : MotionDurationScale {
        override val scaleFactor get() = if (still) 0f else 1f
    })
    private lateinit var focusManager: FocusManager

    private val secret = Secret()
    private val pad = Secret()
    private val plain = TextFieldState()

    @Before
    fun show() {
        Language.current = Language.KOREAN
        PasswordKeys.mixed = true
        compose.setContent {
            KeyboardArea {
                focusManager = LocalFocusManager.current
                Column {
                    PasswordField(secret, "비밀번호", true) {}
                    PasswordField(pad, "숫자", true, digits = true) {}
                    PrivateTyping(plain) { OutlinedTextField(plain, it, label = { Text("이름") }) }
                }
            }
        }
    }

    @After
    fun firstValues() {
        PasswordKeys.mixed = true
    }

    private fun focus(label: String) {
        compose.onNode(hasText(label) and hasSetTextAction()).performClick()
        rested()
    }

    /** 섞은 뒤의 쉬는 시간과 바탕 표시가 켜져 있는 시간을 넘긴다. */
    private fun rested() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
    }

    private fun key(name: String) = compose.onNodeWithContentDescription(name)

    /** 글쇠의 바탕. 글자는 가운데에 있으므로 왼쪽 가장자리 안쪽을 본다. */
    private fun colorOf(name: String): Int {
        val image = key(name).captureToImage().asAndroidBitmap()
        return image.getPixel(6, image.height / 2)
    }

    /** 자판의 바탕. 아랫줄 마지막 글쇠인 완료의 바로 왼쪽 틈이다. */
    private fun board(): Int {
        val done = key("완료").fetchSemanticsNode().boundsInRoot
        val image = compose.onAllNodes(isRoot()).onFirst().captureToImage().asAndroidBitmap()
        return image.getPixel(done.left.toInt() - 4, done.center.y.toInt())
    }

    /** 누르고 있는 동안의 색과 누르기 전의 색. */
    private fun held(name: String): Pair<Int, Int> {
        val before = colorOf(name)
        key(name).performTouchInput { down(center) }
        compose.waitForIdle()
        val during = colorOf(name)
        key(name).performTouchInput { up() }
        rested()
        return before to during
    }

    @Test
    fun lettersKeepTheirColourInAPasswordField() {
        focus("비밀번호")
        for (name in listOf("ㄱ", "ㅏ", ",", ".", "?")) {
            val (before, during) = held(name)
            assertEquals(name, before, during)
        }
        assertEquals("가,.?", String(secret.copy()))
        // 자리가 정해진 글쇠는 지금처럼 색이 바뀐다.
        for (name in listOf("지우기", "윗글자", "한/영", "띄어쓰기")) {
            val (before, during) = held(name)
            assertNotEquals(name, before, during)
        }
    }

    @Test
    fun digitsKeepTheirColour() {
        focus("숫자")
        for (name in listOf("4", "8", "0")) {
            val (before, during) = held(name)
            assertEquals(name, before, during)
        }
        assertEquals("480", String(pad.copy()))
        val (before, during) = held("지우기")
        assertNotEquals(before, during)
    }

    /** 다른 칸의 자판은 그대로다. 누른 글쇠의 색이 바뀌고 바탕은 바뀌지 않는다. */
    @Test
    fun otherFieldsShowThePressedKey() {
        focus("이름")
        val base = board()
        val before = colorOf("ㄱ")
        key("ㄱ").performTouchInput { down(center) }
        compose.waitForIdle()
        assertNotEquals(before, colorOf("ㄱ"))
        assertEquals(base, board())
        key("ㄱ").performTouchInput { up() }
        assertEquals("ㄱ", plain.text.toString())
    }

    /** 글자가 들어갈 때마다 바탕이 잠깐 바뀐다. 이어 친 것은 다른 색이다. 판이 바뀐 직후라 버려진 누름에는 바뀌지 않는다. */
    @Test
    fun boardShowsEveryEnteredLetter() {
        focus("비밀번호")
        val base = board()
        compose.mainClock.autoAdvance = false
        fun press(name: String): Int {
            key(name).performTouchInput { down(center); up() }
            // 눌림이 들어가고, 표시가 켜지고, 그려지기까지 몇 장이 든다. 표시가 꺼지는 120ms보다는 짧다.
            repeat(4) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
            return board()
        }
        val first = press("ㄱ")
        assertNotEquals(base, first)
        // 한글은 낱자가 모여 점이 늘지 않는다. 그래도 바탕은 바뀐다.
        val second = press("ㅏ")
        assertNotEquals(base, second)
        assertNotEquals(first, second)
        assertEquals("가", String(secret.copy()))
        compose.mainClock.advanceTimeBy(400)
        assertEquals(base, board())

        // 칸이 비면 판이 바뀌고 잠깐 글쇠를 받지 않는다. 그때 누른 것은 들어가지 않고 바탕도 그대로다.
        compose.runOnUiThread { secret.clear() }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals(base, press("ㄱ"))
        assertEquals("", String(secret.copy()))
        compose.mainClock.advanceTimeBy(400)
        assertNotEquals(base, press("ㄱ"))
        assertEquals("ㄱ", String(secret.copy()))
    }

    /** 표시가 켜져 있는 화면 장 수. 글쇠를 누른 뒤 한 장씩 넘기며 바탕을 본다. */
    private fun framesLit(name: String, base: Int): Int {
        key(name).performTouchInput { down(center); up() }
        var lit = 0
        repeat(16) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            if (board() != base) lit++
        }
        compose.mainClock.advanceTimeBy(400)
        return lit
    }

    /** 애니메이션을 끈 폰에서도 표시는 같은 시간 동안 켜진다. 0.12초는 화면 일곱 장쯤이다. */
    @Test
    fun boardStaysLitWithAnimationsOff() {
        focus("비밀번호")
        val base = board()
        compose.mainClock.autoAdvance = false
        val moving = framesLit("ㄱ", base)
        still = true
        val stopped = framesLit("ㄴ", base)
        assertTrue("$moving", moving in 6..9)
        assertEquals(moving, stopped)
    }

    /** 비밀번호를 친 뒤에 자판을 다시 열기만 해서는 바탕이 바뀌지 않는다. 다른 칸의 자판도 그렇다. */
    @Test
    fun openingTheBoardDoesNotLightIt() {
        focus("비밀번호")
        key("ㄱ").performClick()
        rested()
        for (label in listOf("이름", "비밀번호", "숫자")) {
            compose.runOnUiThread { focusManager.clearFocus() }
            rested()
            compose.mainClock.autoAdvance = false
            compose.onNode(hasText(label) and hasSetTextAction()).performClick()
            val seen = List(16) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                runCatching { board() }.getOrNull()
            }.filterNotNull().toSet()
            // 자판이 열리는 동안에는 글쇠가 아직 없어 색을 읽지 못한다. 읽힌 것은 모두 같은 바탕색이다.
            assertEquals(label, 1, seen.size)
            compose.mainClock.autoAdvance = true
            rested()
        }
        // 다시 연 자판에서도 친 글자에는 켜진다.
        focus("비밀번호")
        val base = board()
        compose.mainClock.autoAdvance = false
        assertTrue(framesLit("ㅏ", base) > 0)
    }

    /** 표시의 두 색은 자판의 네 바탕(섞은 판과 섞지 않은 판, 밝은 테마와 어두운 테마) 어디서나 명암비가 3을 넘고, 서로 다르다. */
    @Test
    fun bothColoursShowOnEveryBoard() {
        fun contrast(a: Color, b: Color) = (maxOf(a.luminance(), b.luminance()) + 0.05f) / (minOf(a.luminance(), b.luminance()) + 0.05f)
        for (scheme in listOf(Light, Dark)) for (board in listOf(scheme.primary, scheme.secondaryContainer)) {
            val (even, odd) = enteredColors(board)
            assertNotEquals(even, odd)
            for (colour in listOf(even, odd)) assertTrue("${board.toArgb().toString(16)} ${colour.toArgb().toString(16)}", contrast(board, colour) >= 3f)
        }
    }
}
