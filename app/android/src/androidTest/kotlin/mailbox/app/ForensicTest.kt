package mailbox.app

import android.content.Intent
import android.graphics.Bitmap
import android.view.ViewGroup
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mailbox.app.ui.picture
import mailbox.core.Access
import mailbox.core.Invite
import mailbox.core.Secret
import mailbox.core.Status
import mailbox.protocol.hex
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.libsignal.protocol.IdentityKeyPair
import java.nio.ByteBuffer
import java.security.SecureRandom
import kotlin.time.Duration.Companion.minutes

/**
 * `forensic-test.sh`가 에뮬레이터에서 부른다. 진짜 앱 화면을 띄우고 가입해 대화한 뒤, 대화를 열어 둔 채 기다린다.
 * 스크립트가 화면을 꺼서 앱을 잠그면 이 시험도 함께 종료된다.
 *
 * 비밀번호와 메시지 하나는 앱 안의 키보드를 눌러서 친다. 화면 읽기 기능을 쓰면 다른 프로세스에도 글이 남으므로,
 * 누를 것은 이 프로세스 안에서 찾아 부른다. 나머지 글은 화면 뒤의 함수를 바로 불러 보낸다.
 */
@RunWith(AndroidJUnit4::class)
class ForensicTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as MailboxApp

    /** 앱이 열려 있는 동안 붙들어 둔다. 그래야 검색이 이 값을 찾을 수 있는지 알 수 있다. */
    private var next = ""

    @Test
    fun talkAndStayOpen() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("forensic-test.sh로만 돌린다", args.getString("forensic") != null)
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        runBlocking {
            withTimeout(4.minutes) { talk(args.getString("invite")!!, args.getString("friend")!!) }
            instrumentation.sendStatus(0, android.os.Bundle().apply { putString("stage", "ready") })
            delay(10.minutes)
        }
    }

    private suspend fun talk(invite: String, friend: String) {
        val messenger = app.messenger
        until { messenger.stage.value == Stage.ChooseLanguage }
        instrumentation.runOnMainSync { messenger.setLanguage(Language.KOREAN) }
        until { messenger.stage.value is Stage.Join }
        messenger.readInvite(invite)
        until { messenger.stage.value is Stage.NewPassword }
        val password = String(CharArray(20) { 'a' + SecureRandom().nextInt(26) })
        for (field in listOf("비밀번호", "한 번 더")) {
            press(field)
            delay(500)
            press("한/영")
            // 비밀번호 자판은 열 때와 칸을 옮길 때 자리를 섞고, 섞은 직후에 누른 것은 버린다.
            for (c in password) {
                delay(400)
                press("$c")
            }
        }
        press("완료")
        press("가입하기")
        until { messenger.stage.value is Stage.Open }
        val session = (messenger.stage.value as Stage.Open).session
        until { session.view.value.loaded }

        // 알림 프로세스에 비밀이 들어가지 않는 것도 함께 본다.
        session.setAlert(true)
        session.acceptInvite(Invite.decode(friend), "상대")
        until { session.view.value.people.singleOrNull()?.contact?.connected == true }
        val id = session.view.value.people.single().contact.id
        session.go(Page.Chat(id))
        // 찾아볼 값을 상대에게 알린다. 글로 된 값은 16진수로 바꿔 보내므로 이 말 때문에 찾아지지는 않는다.
        val access = field<Access>(session, "access")
        exchange(session, id, "key password ${password.toByteArray().hex()}", answers = 0)
        fun verifier() = field<Secret>(field(access, "entry"), "verifier").use { it.hex() }
        exchange(session, id, "key master-key ${field<Secret>(access, "master").use { it.hex() }}", answers = 0)
        // 비밀번호를 한 번 바꿔, 예전 것도 새것도 남지 않는지 본다.
        val old = verifier()
        exchange(session, id, "key old-verifier-key $old", answers = 0)
        next = String(CharArray(20) { 'a' + SecureRandom().nextInt(26) })
        session.go(Page.ChangePassword)
        for ((field, typed) in listOf("지금 비밀번호" to password, "새 비밀번호" to next, "한 번 더" to next)) {
            press(field)
            delay(500)
            press("한/영")
            // 비밀번호 자판은 열 때와 칸을 옮길 때 자리를 섞고, 섞은 직후에 누른 것은 버린다.
            for (c in typed) {
                delay(400)
                press("$c")
            }
        }
        press("완료")
        press("바꾸기")
        until { verifier() != old && session.view.value.let { it.page == Page.Chat(id) && it.messages.isNotEmpty() } }
        exchange(session, id, "key new-password ${next.toByteArray().hex()}", answers = 0)
        exchange(session, id, "key database-key ${access.databaseKey.use { it.hex() }}", answers = 0)
        exchange(session, id, "key vault-key ${field<Secret>(access, "vaultKey").use { it.hex() }}", answers = 0)
        // 이 값과 폰의 보안 칩만 있으면 비밀번호 없이 서버 조각을 받는다.
        exchange(session, id, "key verifier-key ${verifier()}", answers = 0)
        val identity = field<IdentityKeyPair>(field(field(session, "engine"), "store"), "identity")
        exchange(session, id, "key identity-key ${identity.privateKey.serialize().hex()}", answers = 0)
        press("메시지")
        press("한/영")
        repeat(24) { press("${'a' + SecureRandom().nextInt(26)}") }
        press("보내기")
        until { session.view.value.messages.lastOrNull()?.outgoing == false }
        repeat(3) { exchange(session, id, randomText(), answers = 1) }
        exchangePhotos(session, id)
        session.setBurn(id, true)
        until { session.view.value.person(id)!!.contact.let { it.burn && !it.burnPending } }
        repeat(3) { exchange(session, id, randomText(), answers = 1) }
        exchangePhotos(session, id)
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

    /** 사진을 보내고, 답으로 온 사진을 크게 열어 본다. 화면에 그린 픽셀도 찾을 값으로 알린다. */
    private suspend fun exchangePhotos(session: Session, id: Long) {
        val random = SecureRandom()
        val noise = Bitmap.createBitmap(IntArray(400 * 300) { random.nextInt() or (0xFF shl 24) }, 400, 300, Bitmap.Config.ARGB_8888)
        val received = session.view.value.messages.count { !it.outgoing }
        session.sendPhoto(id) { picture(noise) }
        until { session.view.value.let { v -> v.transfer == null && v.messages.count { !it.outgoing } == received + 1 } }
        val answer = session.view.value.messages.last { !it.outgoing }
        val bitmap = (session.picture(answer, full = true) as Shown.Here).bitmap
        val pixels = ByteBuffer.allocate(bitmap.byteCount).also(bitmap::copyPixelsToBuffer).array()
        exchange(session, id, "key photo-pixels ${pixels.copyOfRange(pixels.size / 2, pixels.size / 2 + 48).hex()}", answers = 0)
        press("사진")
        delay(1_000)
        press("닫기")
    }

    /** 이 이름이나 글이 붙은 것이 화면에 나오면 누른다. */
    private suspend fun press(label: String) {
        var action: (() -> Boolean)? = null
        until {
            instrumentation.runOnMainSync {
                action = nodes().firstOrNull { label in names(it) && SemanticsActions.OnClick in it.config }?.config[SemanticsActions.OnClick]?.action
            }
            action != null
        }
        instrumentation.runOnMainSync { action!!() }
        delay(60)
    }

    private fun names(node: SemanticsNode) =
        node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() } + node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.map { it.text }

    private fun nodes(): Sequence<SemanticsNode> {
        fun walk(node: SemanticsNode): Sequence<SemanticsNode> = sequenceOf(node) + node.children.asSequence().flatMap(::walk)
        val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).firstOrNull()
        val views = (activity?.window?.decorView as? ViewGroup)?.descendants ?: emptySequence()
        return views.filterIsInstance<RootForTest>().flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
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
