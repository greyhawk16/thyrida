package mailbox.app

import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.Window
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.minutes

/**
 * 문질러서 여는 막대를 진짜 터치로 잰다. 글자를 치고 문지르는 것은 이 시험이 아니라 밖에서 evdev로 한다.
 * 시험은 누를 자리를 알려 주고, 앱의 창에 들어온 점을 세고, 막대가 얼마나 찼는지와 언제 열렸는지를 적는다.
 *
 * invite를 주면 가입하고 자판 섞기를 끈다(문지르기는 함께 켜진다). 주지 않으면 잠금 화면에서 잰다.
 */
@RunWith(AndroidJUnit4::class)
class RubOnPhoneTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as MailboxApp
    private val args = InstrumentationRegistry.getArguments()
    private val fingers = Fingers(instrumentation)

    private class Seen(private val old: Window.Callback) : Window.Callback by old {
        var downs = 0
        var moves = 0
        var batched = 0
        var history = 0
        var events = 0
        var firstDown = 0L
        var last = 0L
        private var x = Float.NaN
        private var y = Float.NaN

        private fun point(x: Float, y: Float) {
            events += 1 + (if (x != this.x) 1 else 0) + (if (y != this.y) 1 else 0)
            this.x = x
            this.y = y
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                if (downs++ == 0) firstDown = event.eventTime
                x = Float.NaN
                y = Float.NaN
            }
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                moves++
                if (event.historySize > 0) batched++
                history += event.historySize
                for (i in 0 until event.historySize) point(event.getHistoricalX(i), event.getHistoricalY(i))
            }
            if (event.actionMasked != MotionEvent.ACTION_UP) point(event.x, event.y)
            last = event.eventTime
            return old.dispatchTouchEvent(event)
        }

        override fun toString() = "downs=$downs moves=$moves batched=$batched history=$history events=$events ms=${last - firstDown}"
    }

    @Test
    fun rub() {
        assumeTrue("손으로만 돌린다", args.getString("rub") != null)
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val messenger = app.messenger
        fun session() = (messenger.stage.value as? Stage.Open)?.session?.takeIf { it.view.value.loaded }
        runBlocking {
            val invite = args.getString("invite")
            if (invite != null) {
                withTimeout(3.minutes) {
                    until { messenger.stage.value == Stage.ChooseLanguage }
                    instrumentation.runOnMainSync { messenger.setLanguage(Language.KOREAN) }
                    until { messenger.stage.value is Stage.Join }
                    messenger.readInvite(invite)
                    until { messenger.stage.value is Stage.NewPassword }
                    for (field in listOf("비밀번호", "한 번 더")) {
                        fingers.press(field)
                        delay(500)
                        fingers.press("한/영")
                        for (c in args.getString("password")!!) {
                            delay(600)
                            fingers.press("${'a' + (c - 'a' + 13) % 26}")
                        }
                    }
                    fingers.press("완료")
                    fingers.press("가입하기")
                    until { session() != null }
                    instrumentation.runOnMainSync { session()!!.setPasswordKeysMixed(false) }
                }
                say("joined", "mixed=${PasswordKeys.mixed} rub=${PasswordKeys.rub}")
                delay(10.minutes)
                return@runBlocking
            }
            withTimeout(3.minutes) {
                until { messenger.stage.value is Stage.Locked }
                fingers.press("비밀번호")
                delay(500)
                fingers.press("한/영")
                delay(600)
            }
            say("keys", ('a'..'z').joinToString(";") { "$it=${fingers.middle("$it")}" })
            withTimeout(10.minutes) { until { signal() == "typed" } }
            fingers.press("완료")
            delay(800)
            lateinit var seen: Seen
            instrumentation.runOnMainSync {
                val window = fingers.window()
                seen = Seen(window.callback)
                window.callback = seen
            }
            var length = -1
            instrumentation.runOnMainSync { length = fingers.typed() }
            // 앱이 받은 글자의 수. 친 수와 다르면 문지르지 말고 멈춘다. 틀린 비밀번호는 서버가 센다.
            say("length", "$length")
            say("bar", fingers.box(BAR) ?: "없음")
            var most = 0f
            var before: Stage? = null
            withTimeout(10.minutes) {
                until {
                    instrumentation.runOnMainSync {
                        val now = fingers.find(BAR)?.config?.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current ?: 0f
                        most = maxOf(most, now)
                    }
                    val stage = messenger.stage.value
                    if (stage != before) {
                        // 틀렸는지, 서버에 닿지 못했는지가 여기 나온다.
                        say("now", if (stage is Stage.Locked) "잠김 busy=${stage.busy} error=${stage.error} wait=${stage.waitUntil}" else stage::class.java.simpleName)
                        before = stage
                    }
                    session() != null || signal() == "stop"
                }
            }
            var line = ""
            instrumentation.runOnMainSync { line = "opened=${session() != null} most=$most $seen" }
            say("rubbed", line)
            delay(10.minutes)
        }
    }

    private fun say(step: String, more: String) = instrumentation.sendStatus(0, Bundle().apply {
        putString("more", more)
        putString("stage", step)
    })

    private companion object {
        const val BAR = "문질러서 열기"
    }
}
