package mailbox.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import mailbox.app.ui.KeyboardArea
import mailbox.app.ui.PasswordField
import mailbox.app.ui.Secret
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 비밀번호 칸. 글자는 앱의 키보드로만 들어가고, 글 칸에는 점만 있고, 화면이 사라지면 배열을 덮는다. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "ko-w411dp-h891dp-xhdpi", application = android.app.Application::class)
class PasswordFieldTest {
    @get:Rule
    val compose = createComposeRule()

    private val secret = Secret()
    private var shown by mutableStateOf(true)
    private var done = 0

    @Before
    fun show() {
        Language.current = Language.KOREAN
        compose.setContent { KeyboardArea { if (shown) PasswordField(secret, "비밀번호", true) { done++ } } }
        box().performClick()
        compose.waitForIdle()
    }

    private fun box() = compose.onNode(hasSetTextAction())

    private fun keys(vararg labels: String) = labels.forEach {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithContentDescription(it).performClick()
    }

    /** 칸에 그려진 글. 접근성 정보의 글은 늘 점이므로 그린 결과에서 읽는다. */
    private fun drawn(): String {
        compose.waitForIdle()
        val results = mutableListOf<TextLayoutResult>()
        box().fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!(results)
        return results.first().layoutInput.text.text
    }

    private fun typed() = String(secret.copy())

    private fun chars() = Secret::class.java.getDeclaredField("chars").also { it.isAccessible = true }.get(secret) as CharArray

    /** 붙여넣기, 바깥 키보드, 접근성 서비스가 넣는 글은 글 칸에 진짜 글자를 넣는다. 받지 않는다. */
    @Test
    fun onlyTheAppKeyboardTypes() {
        box().performTextInput("바깥")
        box().performTextReplacement("바깥")
        compose.waitForIdle()
        assertEquals("", secret.dots.text.toString())
        assertEquals(0, secret.length)

        // 블루투스 키보드의 글쇠는 폰의 키보드 앱을 거치지 않고 글 칸으로 바로 온다.
        box().performKeyInput { pressKey(Key.A) }
        compose.waitForIdle()
        assertEquals("", secret.dots.text.toString())
        assertEquals(0, secret.length)

        keys("ㄱ", "ㅏ", "ㄴ")
        box().performKeyInput { pressKey(Key.B) }
        box().performTextInput("바깥")
        box().performTextReplacement("")
        compose.waitForIdle()
        assertEquals("간", typed())
        assertEquals("•", secret.dots.text.toString())
        assertEquals("•", box().fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    /** 점만 있는 칸에서는 어디를 고쳤는지 알 수 없다. 커서는 끝에만 있고, 넣고 지우는 것도 끝에서만 한다. */
    @Test
    fun cursorStaysAtTheEnd() {
        keys("ㄱ", "ㅏ", "ㄴ", "ㅏ", "ㄷ", "ㅏ")
        compose.waitForIdle()
        assertEquals("가나다", typed())
        for (range in listOf(TextRange(0), TextRange(1), TextRange(0, 3), TextRange(1, 2))) {
            box().performTextInputSelection(range)
            compose.waitForIdle()
            assertEquals(TextRange(3), secret.dots.selection)
        }
        box().performTextInputSelection(TextRange(0))
        keys("ㄹ", "ㅏ")
        compose.waitForIdle()
        assertEquals("가나다라", typed())
        box().performTextInputSelection(TextRange(0, 2))
        keys("지우기", "지우기")
        compose.waitForIdle()
        assertEquals("가나다", typed())
        assertEquals("•••", secret.dots.text.toString())
    }

    /** "보기"를 눌러도 글 칸의 상태에는 점만 있다. 글자는 그릴 때만 만든다. */
    @Test
    fun showingKeepsDotsInTheField() {
        keys("ㄱ", "ㅏ", "ㄴ", "ㅏ")
        compose.onNodeWithText("보기").performClick()
        compose.waitForIdle()
        assertEquals("••", secret.dots.text.toString())
        assertEquals("가나", drawn())
        // 낱자가 앞 글자에 붙을 때는 점의 수가 그대로다. 그때도 보이는 글자는 바뀐다.
        keys("ㄷ")
        assertEquals("가낟", drawn())
        keys("ㅏ")
        assertEquals("가나다", drawn())
        keys("ㄹ", "지우기")
        assertEquals("가나다", drawn())
        assertEquals("가나다", typed())
        assertEquals("•••", secret.dots.text.toString())
        compose.onNodeWithText("숨기기").performClick()
        compose.waitForIdle()
        assertEquals("•••", secret.dots.text.toString())
    }

    /** 넘기지 않고 화면을 떠나면 친 글자가 배열에 남지 않게 덮는다. */
    @Test
    fun arrayIsWipedWhenTheScreenGoes() {
        val chars = chars()
        keys("ㄱ", "ㅏ", "ㄴ", "ㅏ")
        compose.waitForIdle()
        assertEquals("가나", String(chars, 0, 2))
        shown = false
        compose.waitForIdle()
        assertTrue(chars.all { it == '\u0000' })
        assertTrue(chars === chars())
        assertEquals(0, secret.length)
        assertEquals("", secret.dots.text.toString())
    }
}
