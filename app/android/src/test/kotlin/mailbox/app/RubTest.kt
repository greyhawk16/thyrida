package mailbox.app

import android.content.Context
import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import mailbox.app.ui.Rub
import mailbox.app.ui.Secret
import mailbox.app.ui.SubmitPassword
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 문질러서 여는 막대. 문지른 만큼만 차고, 다 차면 한 번 넘긴다. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "ko-w411dp-h891dp-xhdpi", application = android.app.Application::class)
class RubTest {
    @get:Rule
    val compose = createComposeRule()

    private val secret = Secret()
    private var enabled by mutableStateOf(true)
    private var submitted = 0

    @Before
    fun rubOn() {
        PasswordKeys.mixed = false
        PasswordKeys.rub = true
    }

    @After
    fun firstValues() {
        PasswordKeys.mixed = true
        PasswordKeys.rub = false
    }

    private fun show() = compose.setContent { SubmitPassword("열기", "문질러서 열기", enabled, secret) { submitted++ } }

    /** 손가락을 대고 [points]번 비스듬히 옮기고 뗀다. 댄 점까지 점마다 이벤트 셋이다. */
    private fun rub(points: Int) {
        compose.onNodeWithText("문질러서 열기").performTouchInput {
            down(center)
            repeat(points - 1) { i -> moveTo(Offset(80f + (i % 40) * 5f, centerY + (i % 2) * 6f), delayMillis = 1) }
            up()
        }
        compose.waitForIdle()
    }

    private fun event(action: Int, x: Float, y: Float, time: Long) = MotionEvent.obtain(0, time, action, x, y, 0)

    @Test
    fun countsChangedAxesAndTheEndMark() {
        val rub = Rub()
        // 새로 댄 손가락은 두 축과 끝 표시.
        rub.add(event(MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        assertEquals(3, rub.events)
        // 가로로만 옮기면 둘.
        rub.add(event(MotionEvent.ACTION_MOVE, 20f, 10f, 8))
        assertEquals(5, rub.events)
        // 비스듬히 옮기면 셋.
        rub.add(event(MotionEvent.ACTION_MOVE, 30f, 20f, 16))
        assertEquals(8, rub.events)
        // 자리와 시각이 앞 점과 같으면 세지 않는다.
        rub.add(event(MotionEvent.ACTION_MOVE, 30f, 20f, 16))
        assertEquals(8, rub.events)
        // 떼는 것은 세지 않고, 다시 대면 이어서 센다.
        rub.add(event(MotionEvent.ACTION_UP, 30f, 20f, 24))
        assertEquals(8, rub.events)
        rub.add(event(MotionEvent.ACTION_DOWN, 30f, 20f, 100))
        assertEquals(11, rub.events)
    }

    /** 묶여 온 것은 지난 점만 센다. 마지막 점은 화면 주기에 맞춰 만들어진 것일 수 있다. */
    @Test
    fun countsOnlyThePastPointsOfABatch() {
        val rub = Rub()
        rub.add(event(MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        val batch = event(MotionEvent.ACTION_MOVE, 20f, 10f, 4)
        batch.addBatch(8, 30f, 10f, 1f, 1f, 0)
        batch.addBatch(11, 35f, 10f, 1f, 1f, 0)
        assertEquals(2, batch.historySize)
        rub.add(batch)
        assertEquals(3 + 2 + 2, rub.events)
    }

    @Test
    fun fullOnceThenStartsOver() {
        val rub = Rub()
        var full = 0
        rub.add(event(MotionEvent.ACTION_DOWN, 0f, 0f, 0))
        // 가로로만 밀면 1,024점쯤이다.
        var points = 1
        while (full == 0) {
            if (rub.add(event(MotionEvent.ACTION_MOVE, points.toFloat(), 0f, points * 8L))) full++
            points++
        }
        assertEquals((Rub.FULL - 3 + 1) / 2, points - 1)
        assertEquals(0, rub.events)
        assertFalse(rub.add(event(MotionEvent.ACTION_MOVE, 5000f, 0f, 100_000)))
    }

    @Test
    fun fillsAcrossLiftsAndSubmitsOnce() {
        secret.type('a')
        show()
        compose.onAllNodesWithText("열기").assertCountEquals(0)
        rub(300)
        assertEquals(0, submitted)
        // 손을 뗐다 대도 이어진다. 300점과 400점은 2,100개다.
        rub(400)
        assertEquals(1, submitted)
        // 넘긴 뒤에는 처음부터다.
        rub(600)
        assertEquals(1, submitted)
        rub(100)
        assertEquals(2, submitted)
    }

    @Test
    fun typingStartsOver() {
        secret.type('a')
        show()
        rub(400)
        compose.runOnIdle { secret.type('b') }
        rub(400)
        assertEquals(0, submitted)
        compose.runOnIdle { secret.erase() }
        rub(400)
        assertEquals(0, submitted)
        rub(300)
        assertEquals(1, submitted)
    }

    /** 틀린 뒤 기다리는 동안, 넘기는 중, 빈 칸에서는 차지 않는다. */
    @Test
    fun doesNotFillWhileDisabled() {
        enabled = false
        show()
        rub(700)
        assertEquals(0, submitted)
        enabled = true
        rub(400)
        assertEquals(0, submitted)
        rub(300)
        assertEquals(1, submitted)
    }

    @Test
    fun mouseDragFills() {
        secret.type('a')
        show()
        compose.onNodeWithText("문질러서 열기").performMouseInput {
            moveTo(center)
            press()
            repeat(1500) { i -> moveTo(Offset(80f + (i % 40) * 5f, centerY + (i % 2) * 6f), delayMillis = 1) }
            release()
        }
        compose.waitForIdle()
        assertTrue(submitted >= 1)
    }

    /** 화면을 더듬어 읽어 주는 접근성 서비스는 문지르는 몸짓을 가져간다. 보통 단추로 넘긴다. */
    @Test
    fun plainButtonWithTouchExploration() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        shadowOf(manager).setTouchExplorationEnabled(true)
        show()
        compose.onAllNodesWithText("문질러서 열기").assertCountEquals(0)
        compose.onNodeWithText("열기").performClick()
        assertEquals(1, submitted)
        // 끄면 막대로 돌아온다.
        shadowOf(manager).setTouchExplorationEnabled(false)
        compose.waitForIdle()
        compose.onAllNodesWithText("열기").assertCountEquals(0)
        compose.onNodeWithText("문질러서 열기").assertExists()
    }

    /** 세로로 미는 화면 안에서 위아래로 크게 흔들며 문질러도 그 화면이 몸짓을 가져가지 않는다. */
    @Test
    fun fillsInsideAScrollingScreen() {
        secret.type('a')
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Spacer(Modifier.height(300.dp))
                SubmitPassword("열기", "문질러서 열기", enabled, secret) { submitted++ }
                Spacer(Modifier.height(1500.dp))
            }
        }
        // xhdpi라 1dp는 2px다. 세로로 25dp까지 흔든다.
        compose.onNodeWithText("문질러서 열기").performTouchInput {
            down(center)
            repeat(900) { i -> moveTo(Offset(100f + (i % 40) * 10f, centerY + (if (i / 8 % 2 == 0) 1 else -1) * (i % 8) / 7f * 50f), delayMillis = 1) }
            up()
        }
        compose.waitForIdle()
        assertEquals(1, submitted)
    }

    /** 막대 자리에서는 화면 가장자리의 뒤로 가기 몸짓을 뺀다. 그러지 않으면 양 끝에서 시작한 문지르기가 막대에 오지 않는다. */
    @Test
    fun barKeepsEdgeSwipes() {
        lateinit var view: android.view.View
        compose.setContent {
            view = androidx.compose.ui.platform.LocalView.current
            SubmitPassword("열기", "문질러서 열기", enabled, secret) { submitted++ }
        }
        compose.waitForIdle()
        val bar = compose.onNodeWithText("문질러서 열기").fetchSemanticsNode().boundsInRoot
        val kept = generateSequence(view) { it.parent as? android.view.View }.flatMap { it.systemGestureExclusionRects }.toList()
        assertTrue("$kept", kept.any { it.height() > 0 && it.left <= bar.left.toInt() + 1 && it.right >= bar.right.toInt() - 1 })
    }

    /** 문지를 수 없는 사람의 접근성 서비스는 누르기로 넘긴다. 넘길 수 없는 때에는 누르기도 듣지 않는다. */
    @Test
    fun accessibilityClickSubmits() {
        secret.type('a')
        show()
        compose.onNodeWithText("문질러서 열기").performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, submitted)
        enabled = false
        compose.waitForIdle()
        assertTrue(compose.onNodeWithText("문질러서 열기").fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick) == null)
        // 손가락으로 누르는 것은 넘기지 않는다.
        enabled = true
        compose.onNodeWithText("문질러서 열기").performClick()
        assertEquals(1, submitted)
    }

    /** 처음 값과 다를 때만 파일이 있고, 읽을 수 없는 파일은 처음 값이다. */
    @Test
    fun settingsFile() {
        val file = java.io.File.createTempFile("password-keys", "")
        file.delete()
        val keys = PasswordKeysFile(file)
        assertTrue(keys.mixed && !keys.rub)
        keys.mixed = false
        assertEquals("1", file.readText())
        keys.rub = true
        assertEquals("3", file.readText())
        keys.mixed = true
        assertEquals("2", file.readText())
        assertTrue(PasswordKeysFile(file).run { mixed && rub })
        keys.digits = true
        assertEquals("6", file.readText())
        keys.mixed = false
        assertTrue(PasswordKeysFile(file).run { !mixed && rub && digits })
        keys.mixed = true
        keys.rub = false
        assertEquals("4", file.readText())
        keys.digits = false
        assertFalse(file.exists())
        assertFalse(java.io.File(file.path + ".new").exists())
        for (broken in listOf("", "8", "0", "x", "12")) {
            file.writeText(broken)
            assertTrue(keys.mixed && !keys.rub)
        }
        file.delete()
    }

    @Test
    fun plainButtonWhenOff() {
        PasswordKeys.rub = false
        show()
        compose.onAllNodesWithText("문질러서 열기").assertCountEquals(0)
        compose.onNodeWithText("열기").performClick()
        assertEquals(1, submitted)
    }
}
