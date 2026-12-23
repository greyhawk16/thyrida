package mailbox.app

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mailbox.core.Access
import mailbox.core.Invite
import mailbox.core.Status
import mailbox.protocol.hex
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.libsignal.protocol.IdentityKeyPair
import java.security.SecureRandom
import kotlin.time.Duration.Companion.minutes

/**
 * `forensic-test.sh`가 에뮬레이터에서 부른다. 진짜 앱 화면을 띄우고 가입해 대화한 뒤, 대화를 열어 둔 채 기다린다.
 * 스크립트가 화면을 꺼서 앱을 잠그면 이 시험도 함께 종료된다.
 *
 * 글을 키보드로 넣거나 화면 읽기 기능을 쓰면 다른 프로세스에도 글이 남으므로, 화면 뒤의 함수를 바로 부른다.
 */
@RunWith(AndroidJUnit4::class)
class ForensicTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as MailboxApp

    @Test
    fun talkAndStayOpen() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("forensic-test.sh로만 돌린다", args.getString("forensic") != null)
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        runBlocking {
            withTimeout(3.minutes) { talk(args.getString("invite")!!, args.getString("friend")!!) }
            instrumentation.sendStatus(0, android.os.Bundle().apply { putString("stage", "ready") })
            delay(10.minutes)
        }
    }

    private suspend fun talk(invite: String, friend: String) {
        val messenger = app.messenger
        until { messenger.stage.value is Stage.Join }
        messenger.readInvite(invite)
        val password = randomText()
        messenger.setPassword(password)
        until { messenger.stage.value is Stage.Open }
        val session = (messenger.stage.value as Stage.Open).session
        until { session.view.value.loaded }

        session.acceptInvite(Invite.decode(friend), "상대")
        until { session.view.value.people.singleOrNull()?.contact?.connected == true }
        val id = session.view.value.people.single().contact.id
        session.go(Page.Chat(id))
        // 찾아볼 값을 상대에게 알린다. 글로 된 값은 16진수로 바꿔 보내므로 이 말 때문에 찾아지지는 않는다.
        val access = field<Access>(session, "access")
        exchange(session, id, "key password ${password.toByteArray().hex()}", answers = 0)
        exchange(session, id, "key database-key ${access.databaseKey.hex()}", answers = 0)
        exchange(session, id, "key vault-key ${field<ByteArray>(access, "vaultKey").hex()}", answers = 0)
        // 이 값과 폰의 보안 칩만 있으면 비밀번호 없이 서버 조각을 받는다.
        exchange(session, id, "key verifier-key ${field<ByteArray>(access, "verifier").hex()}", answers = 0)
        val identity = field<IdentityKeyPair>(field(field(session, "engine"), "store"), "identity")
        exchange(session, id, "key identity-key ${identity.privateKey.serialize().hex()}", answers = 0)
        repeat(3) { exchange(session, id, randomText(), answers = 1) }
        session.setBurn(id, true)
        until { session.view.value.person(id)!!.contact.let { it.burn && !it.burnPending } }
        repeat(3) { exchange(session, id, randomText(), answers = 1) }
        // 화면에 그려질 틈을 준다.
        delay(2_000)
    }

    /** 보낸 것이 전달되고 상대의 답이 화면에 나올 때까지 기다린다. */
    private suspend fun exchange(session: Session, id: Long, text: String, answers: Int) {
        val received = session.view.value.messages.count { !it.outgoing }
        session.send(id, text) {}
        until {
            val messages = session.view.value.messages
            messages.any { it.text == text && it.status == Status.DELIVERED } && messages.count { !it.outgoing } == received + answers
        }
    }

    private suspend fun until(done: () -> Boolean) {
        while (!done()) delay(50)
    }

    private fun randomText(): String {
        val random = SecureRandom()
        return String(CharArray(24) { '가' + random.nextInt(11_172) })
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(owner: Any, name: String): T =
        owner.javaClass.declaredFields.single { it.name.substringBefore('$') == name }.run {
            isAccessible = true
            get(owner) as T
        }
}
