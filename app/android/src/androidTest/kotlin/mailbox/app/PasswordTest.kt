package mailbox.app

import android.content.Intent
import android.os.Bundle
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
 * `password-test.sh`가 부른다. 비밀번호를 정하는 화면, 바꾸는 화면, 잠금 화면에서 앱 안의 키보드로 비밀번호를 치고,
 * 단추를 누르기 전에 멈춰 스크립트가 앱의 메모리를 뜰 틈을 준다.
 *
 * 이 시험은 앱과 같은 프로세스에서 돌아서, 비밀번호를 통째로 들고 있으면 그것이 나온다.
 * 그래서 알파벳을 13자 민 것을 받아 한 글자씩 풀어 누른다.
 */
@RunWith(AndroidJUnit4::class)
class PasswordTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as MailboxApp
    private val args = InstrumentationRegistry.getArguments()
    private val fingers = Fingers(instrumentation)

    /** 이 글은 그대로 들고 있는다. 앱의 메모리에서 이것이 나오지 않으면 메모리를 제대로 뜨지 못한 것이다. */
    private val control = args.getString("control")

    @Test
    fun typeAndWait() {
        assumeTrue("password-test.sh로만 돌린다", control != null)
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
                    type("비밀번호", "first")
                    type("한 번 더", "first")
                }
                pause("join")
                fingers.press("완료")
                fingers.press("가입하기")
                withTimeout(3.minutes) {
                    until { session() != null }
                    session()!!.go(Page.ChangePassword)
                    type("지금 비밀번호", "first")
                    type("새 비밀번호", "second")
                    type("한 번 더", "second")
                }
                pause("change")
                fingers.press("완료")
                fingers.press("바꾸기")
                withTimeout(3.minutes) { until { session()!!.view.value.page != Page.ChangePassword } }
                pause("changed")
            } else {
                withTimeout(3.minutes) {
                    until { messenger.stage.value is Stage.Locked }
                    type("비밀번호", "second")
                }
                pause("unlock")
                fingers.press("열기")
                withTimeout(3.minutes) { until { session() != null } }
                pause("opened")
            }
            // 스크립트가 화면을 끄면 앱이 이 시험과 함께 끝난다.
            delay(10.minutes)
        }
    }

    private suspend fun type(field: String, password: String) {
        fingers.press(field)
        delay(500)
        fingers.press("한/영")
        for (c in args.getString(password)!!) {
            // 비밀번호 자판은 글쇠마다 섞이고, 섞은 뒤 0.25초 동안 누른 글쇠를 버린다. 하나라도 빠지면 가입하거나 열 수 없어 시험이 멈춘다.
            delay(600)
            fingers.press("${'a' + (c - 'a' + 13) % 26}")
        }
    }

    /** 다 됐다고 알리고, 스크립트가 같은 이름을 보낼 때까지 그대로 있는다. */
    private suspend fun pause(step: String) {
        delay(1_000)
        instrumentation.sendStatus(0, Bundle().apply { putString("stage", step) })
        withTimeout(10.minutes) { until { signal() == step } }
    }
}
