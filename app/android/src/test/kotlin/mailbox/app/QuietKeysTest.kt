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
import mailbox.app.ui.KeyboardArea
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
    @get:Rule
    val compose = createComposeRule()

    private val secret = Secret()
    private val pad = Secret()
    private val plain = TextFieldState()

    @Before
    fun show() {
        Language.current = Language.KOREAN
        PasswordKeys.mixed = true
        compose.setContent {
            KeyboardArea {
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
}
