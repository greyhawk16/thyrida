package mailbox.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Looper
import android.provider.Settings
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.view.WindowManager
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import com.google.zxing.RGBLuminanceSource
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mailbox.app.ui.App
import mailbox.app.ui.LocalScanner
import mailbox.app.ui.WideButton
import mailbox.app.ui.decodePicture
import mailbox.app.ui.findLinks
import mailbox.app.ui.picture
import mailbox.app.ui.qrBitmap
import mailbox.app.ui.clearSent
import mailbox.app.ui.decodeQr
import mailbox.app.ui.qrPixels
import mailbox.app.ui.qrMatrix
import mailbox.app.ui.qrText
import mailbox.core.AtomicStateFile
import mailbox.core.DeviceKeys
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.Invite
import mailbox.core.KeysBusy
import mailbox.core.KeysGone
import mailbox.core.LinkListener
import mailbox.core.LinkLost
import mailbox.core.Lock
import mailbox.core.PasswordHash
import mailbox.core.Passwords
import mailbox.core.Phrase
import mailbox.core.UnlockResult
import mailbox.harness.JdbcDb
import mailbox.harness.LoopbackLink
import mailbox.harness.NoListener
import mailbox.harness.PASSWORD
import mailbox.harness.SoftKeys
import mailbox.harness.testLock
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.ServerInvite
import mailbox.protocol.ServerPhrase
import mailbox.protocol.Words
import mailbox.server.Core
import mailbox.server.createInvite
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.InvalidKeyException
import java.security.MessageDigest
import java.security.ProviderException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.AEADBadTagException
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** 실제 화면과 엔진, 서버를 한 프로세스에서 돌린다. 보안 칩, 카메라, SQLCipher만 다른 것으로 바꿨다. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "ko-w411dp-h891dp-xhdpi", application = android.app.Application::class)
class ScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val dir = Files.createTempDirectory("screens")
    private var now = System.currentTimeMillis()
    /** 서버가 아는 가장 새 앱 버전. */
    private var newestApp = ""
    private val core = Core(dir.resolve("server"), { now }, capacity = 8, parcelCapacity = 64, fill = false, version = "0.1.12", newestApp = { newestApp })
    /** 진짜 앱이라면 앱을 끝냈을 예외. */
    private val crashes = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> crashes += e })
    @Volatile private var answerDelayMs = 0L
    private var reachable = true
    private var guarded = true
    @Volatile private var keysFailure: Exception? = null
    @Volatile private var exited = false

    /** 0보다 크면 그 번째 요청에서 [cutFault]가 난다. 그 뒤 앱은 스스로 다시 접속한다. */
    private val cut = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var cutFault = LoopbackLink.Fault.AFTER
    @Volatile private var cutDone = false
    @Volatile private var cutThen: Pair<Int, LoopbackLink.Fault>? = null
    @Volatile private var exitReason: String? = null
    private val links = CopyOnWriteArrayList<LoopbackLink>()
    private val alertUpdates = CopyOnWriteArrayList<Boolean>()
    private var scanned = ""
    private lateinit var activity: Activity
    private lateinit var back: OnBackPressedDispatcher
    private lateinit var messenger: Messenger

    /** 처음 설치한 폰은 null. */
    private var chosenLanguage: String? = "ko"

    /** 이 폰의 칩이 키 합의를 하는지. 못 하면 예전 계산(잠금 version 2)으로 가입한다. */
    private var chip = true

    private inner class FakePlatform : Platform {
        private val soft = SoftKeys(dir.resolve("me.keys"), chip)
        private fun soft() = soft.also { keysFailure?.let { throw it } }
        override val keys = object : DeviceKeys by soft {
            override fun sign(data: ByteArray) = soft().sign(data)
            override fun hmac(data: ByteArray) = soft().hmac(data)
            override fun wrap(plain: ByteArray) = soft().wrap(plain)
            override fun unwrap(sealed: ByteArray) = soft().unwrap(sealed)
        }
        override val guarded get() = this@ScreenTest.guarded
        override val state = AtomicStateFile(dir.resolve("me.lock").toFile())
        override val hash = PasswordHash { password, salt -> MessageDigest.getInstance("SHA-256").digest(salt + password) }
        override var language: String? = chosenLanguage
        override var alert = false
        private val passwordKeys = PasswordKeysFile(dir.resolve("me.password-keys").toFile())
        override var mixPasswordKeys by passwordKeys::mixed
        override var rubToOpen by passwordKeys::rub
        override var digitPassword by passwordKeys::digits
        override fun updateAlert() {
            alertUpdates += alert
        }
        override fun openDatabase(key: ByteArray) = JdbcDb(dir.resolve("me.db"), durable = false)
        override fun deleteDatabase() = listOf("", "-wal", "-shm").forEach { Files.deleteIfExists(dir.resolve("me.db$it")) }
        override suspend fun dial(url: String, listener: LinkListener, unverified: Boolean) =
            if (reachable) LoopbackLink(core, listener) {
                Thread.sleep(answerDelayMs)
                when {
                    !reachable -> LoopbackLink.Fault.BEFORE
                    cut.get() > 0 && cut.decrementAndGet() == 0 -> cutFault.also {
                        cutDone = true
                        // 이어서 한 번 더 끊을 것이 있으면 그 자리에서 건다. 시험이 걸기 전에 다시 접속해 버리면 안 된다.
                        cutThen?.let { (n, fault) ->
                            cutThen = null
                            cutFault = fault
                            cut.set(n)
                        }
                    }
                    else -> LoopbackLink.Fault.NONE
                }
            }.also(links::add) else throw LinkLost()
        override fun exit(reason: String?) {
            exited = true
            exitReason = reason
        }
    }

    /** 상대 폰의 시계가 늦은 정도. */
    private var friendBehindMs = 0L

    /** 켜 두면 상대 폰이 다시 접속하지 못한다. [Engine.run]은 끊기면 0.5초 뒤부터 다시 맺으므로, 끊기만 해서는 꺼진 것이 아니다. */
    @Volatile
    private var friendOff = false

    /** 화면 없는 상대. */
    private val friend: Engine by lazy {
        runBlocking {
            val lock = testLock(dir, "friend") { LoopbackLink(core, NoListener) }
            lock.join(ServerInvite("test", core.invite()), PASSWORD.toCharArray())
            val access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
            Engine(JdbcDb(dir.resolve("friend.db"), durable = false), access, object : EngineEvents {}, clock = { System.currentTimeMillis() - friendBehindMs }).also {
                scope.launch { it.run { l -> if (friendOff) throw LinkLost() else LoopbackLink(core, l) } }
                while (!it.connected) delay(5)
            }
        }
    }

    @After
    fun close() {
        scope.cancel()
        core.close()
        dir.toFile().deleteRecursively()
        assertEquals(emptyList<Throwable>(), crashes)
    }

    private fun start(offlineLimitMs: Long = 30_000) {
        messenger = Messenger(FakePlatform(), scope, offlineLimitMs = offlineLimitMs)
        compose.setContent {
            activity = LocalActivity.current!!
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            CompositionLocalProvider(LocalScanner provides { found -> WideButton("시험용 카메라") { found(scanned) } }) { App(messenger) }
        }
    }

    /**
     * 기다리다 못 본 채 끝나면 그때 화면에 있던 글과 쌓인 화면을 함께 남긴다.
     * GitHub에서 가끔만 실패하고 여기서는 되풀이해도 나지 않는 실패의 까닭을 찾기 위해서다.
     */
    private fun await(what: String, ms: Long, done: () -> Boolean) {
        try {
            compose.waitUntil(ms, done)
        } catch (e: ComposeTimeoutException) {
            fun texts(node: SemanticsNode): List<String> = listOfNotNull(
                node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text },
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")?.let { "[$it]" },
            ) + node.children.flatMap(::texts)
            val shown = compose.onAllNodes(isRoot()).fetchSemanticsNodes().flatMap(::texts)
            val stage = messenger.stage.value
            val pages = (stage as? Stage.Open)?.session?.view?.value?.pages?.map { it::class.simpleName }
            throw AssertionError("'$what'을 기다리다 끝났다. 단계: ${stage::class.simpleName}, 쌓인 화면: $pages, 보이는 글: $shown", e)
        }
    }

    /** 연결이 없을 때 화면을 덮는 가림막이 걷히기를 기다린다. 가림막에는 이 글이 있다. */
    private fun uncovered() = await("가림막 없음", 10_000) { compose.onAllNodesWithText("30초 안에 연결되지 않으면", substring = true).fetchSemanticsNodes().isEmpty() }

    private fun see(text: String) = await(text, 10_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun gone(text: String) = await("$text 없음", 5_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty() }

    /**
     * 느린 컴퓨터에서는 앞의 누르기로 바뀐 화면이 아직 나오지 않았을 수 있다.
     *
     * 서버에 연결되기 전에는 "연결하는 중" 가림막이 화면을 덮고 누르기를 받아 버린다. 가려진 화면의 글도 찾을 수는 있어서,
     * 연결이 느린 컴퓨터에서는 가림막 밑의 버튼을 눌러 놓고 다음 화면을 기다리다 끝났다. 가림막이 걷힌 뒤에 누른다.
     */
    private fun tap(text: String): SemanticsNodeInteraction {
        uncovered()
        await(text, 10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        return compose.onAllNodesWithText(text).onFirst().performClick()
    }
    private fun field(label: String): SemanticsNodeInteraction {
        await("$label 칸", 10_000) { compose.onAllNodes(hasText(label) and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNode(hasText(label) and hasSetTextAction())
    }
    private fun picture(name: String) {
        compose.waitForIdle()
        val file = File("build/screens/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { compose.onAllNodes(isRoot()).onFirst().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** 설정에 이 계정이 어느 계산으로 잠금을 푸는지 한 줄이 있다. 그 값은 잠금을 푼 뒤의 [Session]에만 있어 잠금 화면은 알 수 없다. */
    @Test
    fun settingsTellHowTheAccountUnlocks() {
        joinAndOpen()
        compose.onNodeWithContentDescription("설정").performClick()
        see("값을 가려서 보안 칩에 맡겨요")
        compose.onAllNodesWithText("예전 계산으로", substring = true).assertCountEquals(0)
    }

    @Test
    fun settingsTellTheOldComputation() {
        chip = false
        joinAndOpen()
        compose.onNodeWithContentDescription("설정").performClick()
        see("이 계정은 예전 계산으로 잠금을 풀어요.")
        compose.onAllNodesWithText("보안 칩에 맡겨요", substring = true).assertCountEquals(0)
    }

    private fun joinAndOpen(offlineLimitMs: Long = 30_000) {
        start(offlineLimitMs)
        see("서버 초대 QR")
        scanned = ServerInvite("test", core.invite()).encode()
        tap("시험용 카메라")
        see("비밀번호를 정해")
        typePassword("비밀번호", PASSWORD)
        typePassword("한 번 더", PASSWORD)
        picture("2-password")
        compose.onNodeWithText("가입하기").performScrollTo().performClick()
        see("아직 연결한 상대가 없어요")
        // 그 글은 가림막 밑에서도 찾아진다. 연결되어 가림막이 걷혀야 누를 수 있다.
        uncovered()
    }

    private fun meetFriend() {
        val invite = runBlocking { friend.createInvite("나") }
        tap("상대 추가하기")
        tap("상대의 QR 비추기")
        scanned = invite.encode()
        tap("시험용 카메라")
        see("뭐라고 부를까요")
        field("상대 이름").performTextInput("지우")
        tap("연결하기")
        see("지우")
        gone("연결을 마무리하는 중")
        compose.waitUntil(5_000) { runBlocking { friend.contacts().singleOrNull()?.connected == true } }
    }

    private fun friendSends(text: String) = runBlocking {
        val id = friend.contacts().single().id
        friend.openConversation(id)
        friend.send(id, text)
    }

    @Test
    fun wholeConversation() {
        joinAndOpen()
        picture("3-empty")
        meetFriend()
        friendSends("안녕, 도착했어?")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("1").fetchSemanticsNodes().isNotEmpty() }
        picture("4-list")

        tap("지우")
        see("안녕, 도착했어?")
        field("메시지").performTextInput("응, 방금 도착했어. 역 앞 카페에 있을게.")
        compose.onNodeWithContentDescription("보내기").performClick()
        see("받음")
        assertEquals("응, 방금 도착했어. 역 앞 카페에 있을게.", runBlocking { friend.history(friend.contacts().single().id).last().text })

        tap("상대 확인")
        see("번호가 같아요")
        picture("6-person")
        compose.onNodeWithText("사라지는 메시지").assertExists()
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        see("지난 대화도 지울까요?")
        picture("7-burn")
        tap("남겨 두고 켜기")
        gone("상대에게 적용 중")
        compose.onNodeWithContentDescription("뒤로").performClick()
        field("메시지").performTextInput("이건 사라져야 해")
        compose.onNodeWithContentDescription("보내기").performClick()
        see("저장 안 함 · 받음")
        picture("5-chat")

        // 닫았다가 열면 사라지는 메시지만 없다.
        compose.onNodeWithContentDescription("뒤로").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("지우").fetchSemanticsNodes().isNotEmpty() }
        tap("지우")
        see("방금 도착했어")
        compose.onNodeWithText("이건 사라져야 해").assertDoesNotExist()
    }

    @Test
    fun sameQrAndSamePersonAndRemoval() {
        joinAndOpen()
        meetFriend()
        fun scan(invite: String) {
            compose.onNodeWithContentDescription("상대 추가").performClick()
            tap("상대의 QR 비추기")
            scanned = invite
            tap("시험용 카메라")
        }
        scan(scanned)
        see("이미 연결에 쓴 QR이에요")
        picture("13-used")
        tap("다른 QR 비추기")
        scanned = runBlocking { friend.createInvite("나2") }.encode()
        tap("시험용 카메라")
        see("이미 연결한 지우님의 QR이에요")
        picture("14-known")
        field("상대 이름").performTextInput("지우 새것")
        tap("그래도 연결하기")
        see("지우님과 같은 사람")
        picture("15-same")
        tap("지우")
        see("상대 확인")
        tap("상대 확인")
        see("지우 새것님과 같은 사람이에요")
        compose.onNodeWithText("상대 지우기").performScrollTo()
        picture("16-remove")
        compose.onNodeWithText("상대 지우기").performClick()
        see("지우님을 지울까요?")
        see("지운 뒤 앱을 잠가요")
        assertFalse(exited)
        tap("지우기")
        see("상대와 대화를 지웠어요")
        compose.waitUntil(5_000) { exited }
        gone("같은 사람")
        compose.onNodeWithText("지우 새것").assertExists()
        compose.onNodeWithText("지우").assertDoesNotExist()
    }

    @Test
    fun friendStopsBurn() {
        joinAndOpen()
        meetFriend()
        val id = runBlocking { friend.contacts().single().id.also { friend.openConversation(it); friend.setBurn(it, true) } }
        tap("지우")
        see("대화를 닫으면 없어져요")
        field("메시지").performTextInput("비밀 얘기")
        runBlocking { friend.setBurn(id, false) }
        see("상대가 사라지는 메시지를 껐어요")
        picture("17-stopped")
        compose.onNodeWithContentDescription("보내기").assertIsNotEnabled()
        tap("다시 켜기")
        gone("상대가 사라지는 메시지를 껐어요")
        // 쓰던 글은 그대로 남아 있다.
        compose.onNodeWithContentDescription("보내기").performClick()
        see("저장 안 함 · 받음")
        runBlocking { friend.setBurn(id, false) }
        see("상대가 사라지는 메시지를 껐어요")
        tap("저장돼도 괜찮아요")
        gone("상대가 사라지는 메시지를 껐어요")
        field("메시지").performTextInput("이건 저장돼")
        compose.onNodeWithContentDescription("보내기").performClick()
        compose.waitUntil(5_000) { runBlocking { friend.history(id).map { it.text } == listOf("이건 저장돼") } }
    }

    private val clipboard get() = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)

    @Test
    fun invitesCanBeCopiedAndPasted() {
        joinAndOpen()
        val invite = runBlocking { friend.createInvite("나") }
        // 내 초대 문구를 복사한다. 경고를 확인하기 전에는 복사하지 않는다.
        tap("상대 추가하기")
        field("상대 이름").performTextInput("하나")
        tap("문구 만들기")
        see("문구 복사하기")
        tap("문구 복사하기")
        see("클립보드 기록에 남을 수 있어요")
        assertFalse(clipboard.hasPrimaryClip())
        tap("복사하기")
        see("초대를 복사했어요")
        val clip = clipboard.primaryClip!!
        assertNotNull(Phrase.parse(clip.getItemAt(0).text.toString()))
        assertTrue(clip.description.extras.getBoolean("android.content.extra.IS_SENSITIVE"))
        compose.onNodeWithContentDescription("뒤로").performClick()

        // 상대가 보낸 코드를 붙여 넣는다.
        clipboard.setPrimaryClip(ClipData.newPlainText("", "  초대가 아닌 글 "))
        compose.onNodeWithContentDescription("상대 추가").performClick()
        compose.onNodeWithText("상대의 QR 비추기").performScrollTo().performClick()
        compose.onNodeWithText("복사한 코드 붙여넣기").performScrollTo().performClick()
        see("상대 초대 QR이 아니에요")
        clipboard.setPrimaryClip(ClipData.newPlainText("", invite.encode() + "\n"))
        compose.onNodeWithText("복사한 코드 붙여넣기").performScrollTo().performClick()
        see("뭐라고 부를까요")
        compose.onNodeWithContentDescription("뒤로").performClick()

        // 문구는 줄이 나뉘어 있어도 붙여 넣을 수 있다.
        val phrase = Phrase.random()
        clipboard.setPrimaryClip(ClipData.newPlainText("", phrase.words(Language.KOREAN.words).chunked(3).joinToString("\n") { it.joinToString("  ") }))
        compose.onNodeWithText("들은 문구 입력하기").performScrollTo().performClick()
        compose.onNodeWithText("복사한 문구 붙여넣기").performScrollTo().performClick()
        see("문구 (6/6)")
        picture("31-paste-phrase")
    }

    @Test
    fun savedQrCanBeReadBack() {
        val code = runBlocking { friend.createInvite("나") }.encode()
        val picture = qrBitmap(code)
        assertEquals(code, picture.qrText())
        // 다른 메신저가 줄이고 흐리게 만든 사진.
        val small = ByteArrayOutputStream().also { Bitmap.createScaledBitmap(picture, 400, 400, true).compress(Bitmap.CompressFormat.JPEG, 60, it) }.toByteArray()
        assertEquals(code, BitmapFactory.decodeByteArray(small, 0, small.size).qrText())
        assertNull(Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888).qrText())
    }

    /** 만든 QR은 모두 다시 읽힌다. 읽는 쪽이 못 읽는 무늬가 3000개에 5개쯤 나오고, 그런 초대는 저장한 사진이 읽히지 않았다. */
    @Test
    fun everyQrReadsBack() {
        val sample = runBlocking { friend.createInvite("나") }.encode()
        val random = java.util.Random(5)
        val letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        repeat(3000) {
            val code = sample.map { c -> if (c in letters) letters[random.nextInt(64)] else c }.joinToString("")
            val (size, pixels) = qrPixels(qrMatrix(code))
            assertEquals(code, decodeQr(RGBLuminanceSource(size, size, pixels)))
        }
    }

    /** 답을 기다리는 사이에 새로 친 글은 보낸 글과 함께 지워지지 않는다. */
    @Test
    fun textTypedWhileSendingStays() {
        val field = TextFieldState("보낸 글")
        field.clearSent("보낸 글")
        assertEquals("", field.text.toString())
        field.setTextAndPlaceCursorAtEnd("보낸 글 그리고 더")
        field.clearSent("보낸 글")
        assertEquals(" 그리고 더", field.text.toString())
        field.setTextAndPlaceCursorAtEnd("고쳐 쓴 글")
        field.clearSent("보낸 글")
        assertEquals("고쳐 쓴 글", field.text.toString())
    }

    private fun typedBox() = compose.onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    /** [first]를 보내고, 답이 오기 전에 [during]을, 온 뒤에 [after]를 친다. 답이 온 직후와 끝의 칸을 돌려준다. */
    private fun typeAroundSend(first: List<String>, during: List<String>, after: List<String>): Pair<String, String> {
        joinAndOpen()
        meetFriend()
        tap("지우")
        field("메시지").performClick()
        keys(*first.toTypedArray())
        val sent = typedBox()
        answerDelayMs = 600
        keys("보내기")
        compose.waitForIdle()
        keys(*during.toTypedArray())
        compose.waitUntil(10_000) { compose.onAllNodesWithText(sent).fetchSemanticsNodes().isNotEmpty() && !typedBox().startsWith(sent) }
        answerDelayMs = 0
        val answered = typedBox()
        keys(*after.toTypedArray())
        compose.waitForIdle()
        return answered to typedBox()
    }

    @Test
    fun jamoTypedWhileSendingDoesNotJoinSentText() =
        assertEquals("ㄴ" to "나", typeAroundSend(listOf("ㄱ", "ㅏ"), listOf("ㄴ"), listOf("ㅏ")))

    @Test
    fun vowelTypedWhileSendingDoesNotSplitSentText() =
        assertEquals("ㅏ" to "ㅏㅁ", typeAroundSend(listOf("ㄱ", "ㅏ", "ㄴ"), listOf("ㅏ"), listOf("ㅁ")))

    @Test
    fun jamoLeftAfterSendStillJoins() =
        assertEquals("ㄴ" to "나", typeAroundSend(listOf("ㄱ", "ㅏ", "?"), listOf("ㄴ"), listOf("ㅏ")))

    @Test
    fun typingAfterSendStartsFresh() =
        assertEquals("" to "나", typeAroundSend(listOf("ㄱ", "ㅏ"), listOf(), listOf("ㄴ", "ㅏ")))

    /** 네 귀퉁이의 색이 다른 사진. */
    private fun testPicture() = picture(Bitmap.createBitmap(IntArray(800 * 600) { if (it % 800 < 400) 0xFF2E7D6B.toInt() else 0xFFE0A030.toInt() }, 800, 600, Bitmap.Config.ARGB_8888))
    private fun seePicture(label: String) = compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty() }

    /** 화면에서는 보내는 동안 단추가 없다. */
    private fun idle(session: Session) = compose.waitUntil(5_000) { session.view.value.transfer == null }

    @Test
    fun photosAndFiles() {
        joinAndOpen()
        meetFriend()
        val me = runBlocking { friend.contacts().single().id }
        val p = testPicture()
        fun friendSendsPhoto(full: ByteArray = p.full, preview: ByteArray = p.preview) =
            runBlocking { friend.openConversation(me); friend.send(friend.uploadPhoto(me, preview, full, 800, 600)) }
        friendSendsPhoto()
        tap("지우")
        seePicture("사진")
        compose.onNodeWithContentDescription("사진").performClick()
        seePicture("크게 본 사진")
        picture("40-photo-open")
        tap("닫기")

        // 화면이 부르는 것과 같은 길로 보낸다. 고르는 화면은 이 시험에 없다.
        val session = (messenger.stage.value as Stage.Open).session
        val contact = session.view.value.people.single().contact.id
        idle(session)
        session.sendPhoto(contact) { p }
        see("받음")
        val got = runBlocking { friend.history(me).last().let { friend.photo(it, full = true) } }!!
        assertTrue(p.full.contentEquals(got.full))
        idle(session)
        session.sendFile(contact) { "표.txt" to ByteArray(3000) { 'a'.code.toByte() } }
        see("표.txt")
        see("2 KB")
        // 무엇이 들었는지 모르는 파일은 확인해야 나간다.
        idle(session)
        session.sendFile(contact) { "모음.zip" to byteArrayOf(0, 1, 2) }
        see("정보가 남을 수 있는 파일이에요")
        picture("46-unsure")
        tap("취소")
        gone("정보가 남을 수 있는 파일이에요")
        compose.onNodeWithText("모음.zip").assertDoesNotExist()
        idle(session)
        session.sendFile(contact) { "모음.zip" to byteArrayOf(0, 1, 2) }
        see("정보가 남을 수 있는 파일이에요")
        tap("그래도 보내기")
        compose.waitUntil(5_000) { runBlocking { friend.history(me).any { it.attachment?.name == "모음.zip" } } }
        idle(session)
        session.sendFile(contact) { "큰 것" to null }
        see("파일은 10 MB까지 보낼 수 있어요.")
        tap("닫기")
        // 형식을 속인 사진은 해독기에 넘기지 않는다.
        friendSendsPhoto(full = p.full, preview = ByteArray(500) { 'G'.code.toByte() })
        see("열 수 없는 사진")
        picture("41-photos")
        compose.onNodeWithContentDescription("사진이나 파일 보내기").performClick()
        see("무엇을 보낼까요?")
        picture("42-attach")
        tap("취소")

        // 상대가 켜면 내가 보내는 것도 7일만 남는다.
        runBlocking { friend.setPhotoWeek(me, true) }
        compose.waitUntil(5_000) { session.view.value.people.single().contact.photoWeekByPeer }
        idle(session)
        session.sendPhoto(contact) { p }
        see("7일만 보관")
        session.go(Page.Person(contact))
        see("상대가 켜 두었어요")
        picture("43-week")
    }

    @Test
    fun onlySmallJpegsAreDecoded() {
        val p = testPicture()
        assertNotNull(decodePicture(p.full))
        assertTrue(p.full.size <= 500_000 && p.preview.size <= 40_000)
        fun encoded(format: Bitmap.CompressFormat, side: Int) =
            ByteArrayOutputStream().also { Bitmap.createBitmap(side, 10, Bitmap.Config.ARGB_8888).compress(format, 90, it) }.toByteArray()
        assertNull(decodePicture(encoded(Bitmap.CompressFormat.PNG, 10)))
        assertNull(decodePicture(encoded(Bitmap.CompressFormat.JPEG, 4000)))
        assertNull(decodePicture(p.full.copyOf(200)))
        assertNull(decodePicture(ByteArray(0)))
    }

    @Test
    fun linksShowWhereTheyReallyGo() {
        fun links(text: String) = findLinks(text).map { it.url }
        assertEquals(listOf("https://example.com/a?b=1"), links("여기 봐 https://example.com/a?b=1, 재밌어"))
        assertEquals(listOf("https://example.com"), links("https://example.com에서 샀어"))
        assertEquals(listOf("https://ko.wikipedia.org/wiki/고래"), links("(HTTPS://ko.wikipedia.org/wiki/고래)"))
        assertEquals(listOf("http://a.kr:8080/x", "https://b.kr"), links("http://a.kr:8080/x https://b.kr."))
        val fake = findLinks("https://\u0430pple.com/login").single()
        assertEquals("xn--pple-43d.com", fake.host)
        assertTrue(fake.foreign && fake.url.startsWith("https://xn--pple-43d.com/"))
        for (bad in listOf("https://good.com@evil.com/", "https://evil.com\\@good.com", "javascript:alert(1)", "file:///etc", "https://localhost/", "https://", "https://a..b/", "https://a.com:99x/")) {
            assertFalse(bad, links(bad).any { "@" in it || "good.com" in it || "x/" in it || "localhost" in it })
        }
        assertTrue(links("https://" + "a.".repeat(5990) + "com").isEmpty())
        // 글의 방향을 바꾸는 글자부터는 주소가 아니다.
        assertEquals(listOf("https://a.com/x"), links("https://a.com/x\u202Egnp.exe"))
        for (l in findLinks("가 https://a.com/b 나 https://c.com에서")) assertTrue(l.range.last < 40)
    }

    @Test
    fun pasteAndOpenLink() {
        joinAndOpen()
        meetFriend()
        friendSends("이거 봐 https://example.com/whale 어때?")
        tap("지우")
        see("https://example.com/whale")
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("", "가".repeat(5_000)))
        compose.onNodeWithContentDescription("붙여넣기").performClick()
        see("붙여넣을 글이 너무 길어요")
        tap("닫기")
        clipboard.setPrimaryClip(ClipData.newPlainText("", "붙인 글"))
        compose.onNodeWithContentDescription("붙여넣기").performClick()
        compose.onNodeWithContentDescription("보내기").performClick()
        see("받음")
        assertEquals("붙인 글", runBlocking { friend.history(friend.contacts().single().id).last().text })
        picture("44-link")
        compose.onNode(hasText("이거 봐", substring = true)).performFirstLinkClick()
        see("브라우저의 방문 기록에")
        picture("45-open-link")
        tap("브라우저로 열기")
        gone("브라우저의 방문 기록에")
        val sent = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals("https://example.com/whale", sent?.dataString)
    }

    private fun changePassword(current: String, next: String) {
        for ((label, text) in listOf("지금 비밀번호" to current, "새 비밀번호" to next, "한 번 더" to next)) {
            typePassword(label, text)
        }
        rested()
        compose.onNodeWithText("바꾸기").performScrollTo().performClick()
    }

    @Test
    fun passwordChange() {
        val next = "새로 정한 비밀번호"
        joinAndOpen()
        compose.onNodeWithContentDescription("설정").performClick()
        compose.onNodeWithText("비밀번호 바꾸기").performScrollTo().performClick()
        see("앱이 뽑은 비밀번호")
        // 같은 비밀번호로는 바꿀 수 없다.
        changePassword(PASSWORD, PASSWORD)
        see("지금 비밀번호와 같아요")
        changePassword("틀린 비밀번호", next)
        see("지금 비밀번호가 달라요. 4번 더")
        picture("27-change-password")
        // 틀리면 지금 비밀번호 칸만 빈다. 새 비밀번호는 섞인 자판에서 다시 치지 않는다.
        fun dots(label: String) = field(label).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertEquals("", dots("지금 비밀번호"))
        assertEquals("•".repeat(next.length), dots("새 비밀번호"))
        assertEquals("•".repeat(next.length), dots("한 번 더"))
        typePassword("지금 비밀번호", PASSWORD)
        compose.onNodeWithText("바꾸기").performScrollTo().performClick()
        see("비밀번호를 바꿨어요")
        see("내 가입자 번호")
        val lock = testLock(dir, "me") { LoopbackLink(core, NoListener) }
        runBlocking {
            assertTrue(lock.unlock(PASSWORD.toCharArray()) is UnlockResult.Wrong)
            assertTrue(lock.unlock(next.toCharArray()) is UnlockResult.Unlocked)
        }
    }

    @Test
    fun guessingCurrentPasswordLocks() {
        joinAndOpen()
        compose.onNodeWithContentDescription("설정").performClick()
        compose.onNodeWithText("비밀번호 바꾸기").performScrollTo().performClick()
        for (left in 4 downTo 1) {
            changePassword("틀린 비밀번호", "새로 정한 비밀번호")
            see("${left}번 더 틀리면 앱을")
        }
        assertFalse(exited)
        changePassword("틀린 비밀번호", "새로 정한 비밀번호")
        compose.waitUntil(5_000) { exited }
    }

    /**
     * 비밀번호 칸에는 앱 안의 키보드로만 넣을 수 있다. 칸에 남은 것을 지우고 [text]를 글쇠로 친다.
     * 한글은 낱자로 풀어 치고, 영문과 숫자는 글자판을 바꿔 친다.
     */
    private fun typePassword(label: String, text: String) {
        val box = field(label)
        box.performScrollTo().performClick()
        compose.waitForIdle()
        // 마지막 글자가 한글이면 낱자씩 지워지므로 빌 때까지 누른다.
        while (box.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isNotEmpty()) keys(tr("지우기"))
        val initials = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
        val vowels = listOf("ㅏ", "ㅐ", "ㅑ", "ㅒ", "ㅓ", "ㅔ", "ㅕ", "ㅖ", "ㅗ", "ㅗㅏ", "ㅗㅐ", "ㅗㅣ", "ㅛ", "ㅜ", "ㅜㅓ", "ㅜㅔ", "ㅜㅣ", "ㅠ", "ㅡ", "ㅡㅣ", "ㅣ")
        val finals = listOf("", "ㄱ", "ㄲ", "ㄱㅅ", "ㄴ", "ㄴㅈ", "ㄴㅎ", "ㄷ", "ㄹ", "ㄹㄱ", "ㄹㅁ", "ㄹㅂ", "ㄹㅅ", "ㄹㅌ", "ㄹㅍ", "ㄹㅎ", "ㅁ", "ㅂ", "ㅂㅅ", "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ")
        // 칸을 누르면 글자판은 언어에 맞는 것으로 열린다.
        var layer = if (Language.current == Language.KOREAN) 'k' else 'a'
        fun letters(want: Char) {
            // 기호에서 돌아오면 앞서 쓰던 글자판이다.
            if (layer == '1') {
                shuffledKeys(tr("기호와 숫자"))
                layer = lettersWas
            }
            if (layer != want) {
                shuffledKeys("한/영")
                layer = want
            }
        }
        fun jamo(j: Char) = if (j in "ㄲㄸㅃㅆㅉㅒㅖ") shuffledKeys(tr("윗글자"), "$j") else shuffledKeys("$j")
        for (c in text) when {
            c == ' ' -> shuffledKeys(tr("띄어쓰기"))
            c in ",.?" -> shuffledKeys("$c")
            c in '가'..'힣' -> {
                letters('k')
                val n = c - '가'
                jamo(initials[n / (21 * 28)])
                vowels[n / 28 % 21].forEach(::jamo)
                finals[n % 28].forEach(::jamo)
            }
            c in 'a'..'z' -> letters('a').also { shuffledKeys("$c") }
            c in 'A'..'Z' -> letters('a').also { shuffledKeys(tr("윗글자"), "$c") }
            c in '0'..'9' -> {
                if (layer != '1') {
                    lettersWas = layer
                    shuffledKeys(tr("기호와 숫자"))
                    layer = '1'
                }
                shuffledKeys("$c")
            }
            else -> error("no key for $c")
        }
        rested()
    }

    private var lettersWas = 'k'

    private fun keys(vararg labels: String) = labels.forEach { compose.onNodeWithContentDescription(it).performClick() }

    @Test
    fun ownKeyboardTypes() {
        joinAndOpen()
        meetFriend()
        tap("지우")
        field("메시지").performClick()
        compose.onNodeWithContentDescription("띄어쓰기").assertExists()
        assertEquals(ContentDataType.None, compose.onNode(hasSetTextAction(), useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.ContentDataType])
        keys("ㅇ", "ㅏ", "ㄴ", "ㄴ", "ㅕ", "ㅇ", "띄어쓰기", "윗글자", "ㄲ", "ㅗ", "ㅏ", "ㄱ", "지우기", "한/영", "윗글자", "A", "b", "기호와 숫자", "7", "기호와 숫자", "c", "기호와 숫자", "8", "한/영", "d", "줄바꿈", ".")
        picture("18-keyboard")
        keys("보내기")
        see("안녕 꽈Ab7c8d\n.")
        // 뒤로 가면 키보드부터 닫힌다.
        compose.runOnIdle { back.onBackPressed() }
        compose.onNodeWithContentDescription("띄어쓰기").assertDoesNotExist()
        see("안녕 꽈Ab7c8d")

        compose.onNodeWithContentDescription("뒤로").performClick()
        compose.onNodeWithContentDescription("설정").performClick()
        // 설정의 첫 스위치는 비밀번호 자판 섞기다.
        compose.onAllNodes(isToggleable())[2].performClick()
        compose.waitUntil(5_000) { (messenger.stage.value as Stage.Open).session.view.value.systemKeyboard }
        picture("19-settings")
        compose.onNodeWithContentDescription("뒤로").performClick()
        tap("지우")
        field("메시지").performClick()
        compose.onNodeWithContentDescription("띄어쓰기").assertDoesNotExist()
    }

    @Test
    fun screenshotsOnlyWhereAllowed() {
        joinAndOpen()
        meetFriend()
        fun blocked() = compose.runOnIdle { activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }
        val session = (messenger.stage.value as Stage.Open).session
        assertTrue(blocked())
        compose.onNodeWithContentDescription("설정").performClick()
        val switch = compose.onAllNodes(isToggleable())[4]
        switch.performScrollTo().performClick()
        see("화면 캡처를 허용할까요?")
        assertFalse(session.view.value.capture)
        picture("41-capture")
        tap("허용하기")
        compose.waitUntil(5_000) { session.view.value.capture }
        compose.waitUntil(5_000) { !blocked() }
        compose.runOnIdle { session.go(Page.ChangePassword) }
        assertTrue(blocked())
        compose.runOnIdle { session.back() }
        compose.waitUntil(5_000) { !blocked() }
        // 빨리 드나들어도 막힌 채로 남거나 풀린 채로 막을 화면이 나오지 않는다.
        repeat(20) {
            compose.runOnIdle { session.go(Page.ChangePassword) }
            assertTrue(blocked())
            if (it % 2 == 0) Thread.sleep(it * 20L)
            compose.runOnIdle { session.back() }
            if (it % 3 == 0) compose.waitUntil(5_000) { !blocked() }
        }
        compose.waitUntil(5_000) { !blocked() }
        compose.onNodeWithContentDescription("뒤로").performClick()
        tap("지우")
        compose.waitUntil(5_000) { !blocked() }
        session.setBurn(session.view.value.people.single().contact.id, true)
        compose.waitUntil(5_000) { session.view.value.people.single().contact.burn }
        assertTrue(blocked())
        compose.runOnIdle { messenger.lock() }
        compose.waitForIdle()
        assertTrue(blocked())
    }

    /** 화면을 다시 그리기 전에 다음 글쇠를 눌러도 그 글쇠의 글자가 들어가야 한다. */
    @Test
    fun ownKeyboardKeepsUpWithFastTyping() {
        start()
        tap("불러 준 문구로 가입하기")
        val box = compose.onNode(hasSetTextAction())
        box.performClick()
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        keys("윗글자", "ㄱ", "ㅏ", "ㅊ", "ㅣ", "띄어쓰기", "ㅇ", "ㅡ", "ㅣ", "ㅈ", "ㅏ", "띄어쓰기", "윗글자", "ㅅ", "ㅏ", "ㄹ")
        compose.mainClock.autoAdvance = true
        assertEquals("까치 의자 쌀", box.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    /** 섞은 판은 글쇠를 넣을 때마다 잠깐 쉰다. */
    private fun shuffledKeys(vararg labels: String) = labels.forEach {
        rested()
        keys(it)
    }

    private fun rested() {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(300)
    }

    /** 글쇠마다 섞는 칸과 한 번 섞는 칸의 안내. */
    private val shuffling = "자판을 섞는 중이에요"
    private val shuffled = "자판을 섞었어요. 비밀만 치고 끄세요."

    @Test
    fun shuffledKeyboardTypes() {
        joinAndOpen()
        meetFriend()
        tap("지우")
        field("메시지").performClick()
        compose.onNodeWithContentDescription("띄어쓰기").assertExists()
        gone(shuffled)
        tap("자판 섞기")
        see(shuffled)
        rested()
        // 대화 칸은 켤 때 한 번만 섞으므로 이어서 눌러도 다 들어간다.
        keys("ㅇ", "ㅏ", "ㄴ", "띄어쓰기", "윗글자", "ㄲ", "ㅗ", "ㅏ", "ㄱ", "한/영", "윗글자", "A", "b", "b", "기호와 숫자", "7", "7", ".", "줄바꿈", "지우기")
        picture("47-shuffled-keys")
        see("안 꽉Abb77.")
        // 보내면 꺼진다.
        keys("보내기")
        gone(shuffled)
        keys("기호와 숫자", "c", "d")
        compose.onNode(hasSetTextAction()).assertTextContains("cd", substring = true)
        // 칸을 닫았다가 열어도 꺼져 있다.
        tap("자판 섞기")
        see(shuffled)
        compose.runOnIdle { back.onBackPressed() }
        compose.onNodeWithContentDescription("띄어쓰기").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performClick()
        compose.onNodeWithContentDescription("띄어쓰기").assertExists()
        gone(shuffled)
        // 다시 누르면 꺼진다.
        tap("자판 섞기")
        see(shuffled)
        tap("자판 섞기")
        gone(shuffled)
    }

    /** 문구는 한 글자 틀리면 통째로 안 맞는다. 글쇠마다 섞는 칸에서 섞은 직후에 누른 글쇠는 들어가지 않는다. */
    @Test
    fun keysPressedRightAfterShuffleAreDropped() {
        start()
        tap("불러 준 문구로 가입하기")
        compose.onNode(hasSetTextAction()).performClick()
        tap("자판 섞기")
        rested()
        keys("ㄱ", "ㄴ", "ㄷ")
        rested()
        keys("ㅏ")
        compose.onNode(hasSetTextAction()).assertTextContains("가", substring = true)
    }

    /** 한 번 쓰는 비밀을 넣는 칸은 꺼진 채로 열리고, 켜면 글쇠마다 섞는다. 칸 아래에 켜라는 말이 있다. */
    @Test
    fun secretFieldsShuffleOnEveryKeyWhenTurnedOn() {
        start()
        tap("불러 준 문구로 가입하기")
        see("이 문구를 폰에 남기지 않으려면 자판 섞기를 켜세요.")
        compose.onNode(hasSetTextAction()).performClick()
        gone(shuffling)
        tap("자판 섞기")
        see(shuffling)
        shuffledKeys("ㄱ", "ㅏ", "띄어쓰기", "ㄴ")
        compose.onNode(hasSetTextAction()).assertTextContains("가 ㄴ", substring = true)
        tap("자판 섞기")
        gone(shuffling)
        compose.runOnIdle { back.onBackPressed() }

        tap("코드를 직접 넣기")
        see("이 코드를 폰에 남기지 않으려면 자판 섞기를 켜세요.")
        field("초대 코드").performClick()
        gone(shuffling)
        tap("자판 섞기")
        see(shuffling)
        shuffledKeys("a", "윗글자", "B")
        field("초대 코드").assertTextContains("aB", substring = true)
    }

    @Test
    fun contactPhraseShufflesOnEveryKeyWhenTurnedOn() {
        joinAndOpen()
        tap("상대 추가하기")
        tap("들은 문구 입력하기")
        see("이 문구를 폰에 남기지 않으려면 자판 섞기를 켜세요.")
        compose.onNode(hasText("문구 (0/6)") and hasSetTextAction()).performClick()
        gone(shuffling)
        tap("자판 섞기")
        see(shuffling)
    }

    @Test
    fun passwordKeyboardIsAlwaysShuffled() {
        joinAndOpen()
        meetFriend()
        compose.onNodeWithContentDescription("설정").performClick()
        see("'자판 섞기'를 켜지 않고 친 글은 폰을 분석하면 되살릴 수 있어요")
        compose.onNodeWithText("비밀번호 바꾸기").performScrollTo().performClick()
        val box = compose.onAllNodes(hasSetTextAction()).onFirst()
        box.performClick()
        see("비밀번호 자판이에요. 띄어쓰기를 누르면 자리가 바뀌어요.")
        // 끄는 단추가 없다.
        compose.onNodeWithText("자판 섞기").assertDoesNotExist()
        picture("48-password-keys")
        shuffledKeys("ㄱ", "ㅏ", "띄어쓰기", "윗글자", "ㅆ", "한/영", "a", "윗글자", "B", "기호와 숫자", "7")
        // 단어 안에서는 판이 그대로다. 같은 글쇠를 이어 눌러도 다 들어간다.
        keys("8", "8", "9")
        // 띄어쓰기 뒤에는 판이 바뀐다. 쉬는 동안 이어 누른 글쇠는 들어가지 않는다.
        keys("띄어쓰기", "1", "1")
        rested()
        keys("2")
        // 접근성 정보에는 가려서 내므로 길이만 본다.
        assertEquals("•".repeat("가 ㅆaB7889 2".length), box.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        // 다른 비밀번호 칸으로 옮겨도 섞인 채다.
        compose.onAllNodes(hasSetTextAction())[1].performClick()
        see("비밀번호 자판이에요")
        compose.onNodeWithText("자판 섞기").assertDoesNotExist()
    }

    /** 칸이 점이라 틀린 글자가 들어가도 보이지 않는다. 섞인 판으로 친 지금 비밀번호가 맞아야 바뀐다. */
    @Test
    fun passwordTypedOnShuffledKeysIsRight() {
        joinAndOpen()
        compose.onNodeWithContentDescription("설정").performClick()
        compose.onNodeWithText("비밀번호 바꾸기").performScrollTo().performClick()
        assertEquals("올바른 비밀번호", PASSWORD)
        field("지금 비밀번호").performScrollTo().performClick()
        shuffledKeys("ㅇ", "ㅗ", "ㄹ", "ㅂ", "ㅏ", "ㄹ", "ㅡ", "ㄴ", "띄어쓰기", "ㅂ", "ㅣ", "ㅁ", "ㅣ", "ㄹ", "ㅂ", "ㅓ", "ㄴ", "ㅎ", "ㅗ")
        for (label in listOf("새 비밀번호", "한 번 더")) {
            field(label).performScrollTo().performClick()
            shuffledKeys("한/영", "s", "h", "u", "f", "f", "l", "e", "띄어쓰기", "윗글자", "K", "e", "y", "s", "기호와 숫자", "4", "2", "윗글자", "_")
        }
        rested()
        compose.onNodeWithText("바꾸기").performScrollTo().performClick()
        gone("지금 비밀번호")
        see("비밀번호 바꾸기")
    }

    @Test
    fun englishFromSettings() {
        joinAndOpen()
        meetFriend()
        compose.onNodeWithContentDescription("설정").performClick()
        val updates = alertUpdates.size
        tap("English")
        see("Auto-lock")
        // 알림은 다른 프로세스에서 띄우므로 언어를 바꾼 것을 알린다.
        assertEquals(updates + 1, alertUpdates.size)
        picture("20-settings-en")
        compose.onNodeWithContentDescription("Back").performClick()
        see("Not verified")
        friendSends("hello")
        tap("지우")
        see("hello")
        picture("21-chat-en")
        field("Message").performClick()
        // 영어에서는 영어 글자판부터 나온다.
        keys("h", "i", "Symbols and numbers", "1", "한/영", "Space", "Send")
        see("Delivered")
        picture("22-keyboard-en")
        assertEquals("hi1 ", runBlocking { friend.history(friend.contacts().single().id).last().text })
        messenger.setLanguage(Language.KOREAN)
        see("받음")
    }

    /** 영어 소개 페이지에 쓰는 그림. */
    @Test
    fun englishPictures() {
        start()
        see("서버 초대 QR")
        tap("English")
        see("Scan your server invite")
        scanned = ServerInvite("test", core.invite()).encode()
        tap("시험용 카메라")
        see("Suggested password")
        typePassword(tr("비밀번호"), PASSWORD)
        typePassword(tr("한 번 더"), PASSWORD)
        picture("en/2-password")
        compose.onNodeWithText(tr("가입하기")).performScrollTo().performClick()
        see(tr("아직 연결한 상대가 없어요"))

        val invite = runBlocking { friend.createInvite("Alex") }
        tap(tr("상대 추가하기"))
        tap(tr("상대의 QR 비추기"))
        scanned = invite.encode()
        tap("시험용 카메라")
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(tr("상대 이름")) and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        field(tr("상대 이름")).performTextInput("Jamie")
        tap(tr("연결하기"))
        see("Jamie")
        compose.waitUntil(5_000) { runBlocking { friend.contacts().singleOrNull()?.connected == true } }
        friendSends("Hey, did you get there?")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("1").fetchSemanticsNodes().isNotEmpty() }
        tap("Jamie")
        see("Hey, did you get there?")
        val send = { text: String ->
            field(tr("메시지")).performTextInput(text)
            compose.onNodeWithContentDescription(tr("보내기")).performClick()
        }
        send("Yes, just arrived. I'm at the cafe by the station.")
        see(tr("받음"))
        tap(tr("상대 확인"))
        see(tr("사라지는 메시지"))
        picture("en/7-burn")
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        see(tr("남겨 두고 켜기"))
        tap(tr("남겨 두고 켜기"))
        gone(tr("사라지는 메시지 · 상대에게 적용 중"))
        compose.onNodeWithContentDescription(tr("뒤로")).performClick()
        send("This one should disappear.")
        see("${tr("저장 안 함")} · ${tr("받음")}")
        picture("en/5-chat")
        messenger.setLanguage(Language.KOREAN)
    }

    @Test
    fun spokenPhraseJoins() {
        start()
        see("서버 초대 QR")
        tap("불러 준 문구로 가입하기")
        val phrase = ServerPhrase.random("10.0.0.1")!!
        createInvite(dir.resolve("server"), now, phrase.secret())
        fun type(p: ServerPhrase) {
            compose.onNode(hasText("문구 (", substring = true) and hasSetTextAction()).performTextReplacement(p.words(Words.KOREAN).joinToString(" "))
            compose.onNodeWithText("이 문구로 가입하기").performScrollTo().performClick()
        }
        type(ServerPhrase.random("10.0.0.1")!!)
        see("이 문구는 쓸 수 없어요")
        picture("29-server-phrase")
        type(phrase)
        see("비밀번호를 정해")
        typePassword("비밀번호", PASSWORD)
        typePassword("한 번 더", PASSWORD)
        compose.onNodeWithText("가입하기").performScrollTo().performClick()
        see("아직 연결한 상대가 없어요")
    }

    @Test
    fun firstRunAsksLanguage() {
        chosenLanguage = null
        messenger = Messenger(FakePlatform(), scope)
        var debugging by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalScanner provides { found -> WideButton("시험용 카메라") { found(scanned) } }) { App(messenger, debugging) }
        }
        see("언어 · Language")
        picture("32-language")
        tap("English")
        // 뒤에 나오는 경고도 고른 언어로 나온다.
        see("Turn off USB debugging")
        debugging = false
        see("Scan your server invite")
        picture("23-join")
        scanned = ServerInvite("test", core.invite()).encode()
        tap("시험용 카메라")
        see("Suggested password")
        picture("24-password-en")
    }

    @Test
    fun passwordUsesOwnKeyboard() {
        start()
        scanned = ServerInvite("test", core.invite()).encode()
        see("서버 초대 QR")
        tap("시험용 카메라")
        see("비밀번호를 정해")
        field("비밀번호").performScrollTo().performClick()
        shuffledKeys("ㄱ", "ㅏ")
        compose.waitForIdle()
        // 단어 후보로 비밀번호가 드러나지 않는다.
        compose.onAllNodesWithText("가격").assertCountEquals(0)
        picture("20-password-keyboard")
        // 치던 글을 자동 완성에 알리지 않고, 접근성 정보에는 가려서 낸다.
        val first = compose.onAllNodes(hasSetTextAction(), useUnmergedTree = true).onFirst().fetchSemanticsNode().config
        assertEquals("•", first[SemanticsProperties.EditableText].text)
        assertEquals("•", first[SemanticsProperties.InputText].text)
        compose.onAllNodes(hasSetTextAction(), useUnmergedTree = true).fetchSemanticsNodes().forEach { assertEquals(ContentDataType.None, it.config[SemanticsProperties.ContentDataType]) }
    }

    @Test
    fun shownInviteConnects() {
        joinAndOpen()
        tap("상대 추가하기")
        field("상대 이름").performTextInput("민서")
        tap("QR 만들기")
        see("이 QR만 보여")
        picture("8-invite")
        val shown = (messenger.stage.value as Stage.Open).session.view.value.invites.single().invite!!.encode()
        runBlocking { friend.acceptInvite(Invite.decode(shown), "나") }
        see("이 초대는 끝났어요")
        compose.onNodeWithContentDescription("뒤로").performClick()
        see("민서")
    }

    @Test
    fun phraseConnectsAndQrVerifies() {
        joinAndOpen()
        tap("상대 추가하기")
        field("상대 이름").performTextInput("하준")
        tap("문구 만들기")
        see("전화로 불러 주세요")
        tap("English")
        see("한국어")
        picture("10-phrase")
        val shown = (messenger.stage.value as Stage.Open).session.view.value.invites.single().phrase!!.words(Words.KOREAN).joinToString(" ")
        runBlocking { friend.acceptInvite(Phrase.parse(shown)!!.invite(FakePlatform().hash), "나") }
        see("이 초대는 끝났어요")
        compose.onNodeWithContentDescription("뒤로").performClick()
        gone("연결을 마무리하는 중")
        tap("하준")
        see("상대 확인")
        tap("상대 확인")
        see("QR로 확인하기")
        tap("QR로 확인하기")
        picture("11-verify")
        tap("상대의 QR 비추기")
        scanned = "엉뚱한 QR"
        tap("시험용 카메라")
        see("확인용 QR이 아니에요")
        scanned = runBlocking { friend.verificationCode(friend.contacts().single().id)!! }
        tap("시험용 카메라")
        see("확인한 상대예요")
    }

    @Test
    fun typedPhraseConnects() {
        joinAndOpen()
        val phrase = Phrase.random()
        runBlocking { friend.createInvite("나", phrase, phrase.invite(FakePlatform().hash)) }
        tap("상대 추가하기")
        tap("들은 문구 입력하기")
        // 다른 문구를 넣으면 연결되지 않으므로 다시 입력한다.
        compose.onNode(hasText("문구 (0/6)") and hasSetTextAction()).performTextInput(Phrase.random().words(Words.KOREAN).joinToString(" "))
        field("상대 이름").performTextInput("하준")
        tap("연결하기")
        see("상대의 응답을 기다리는 중")
        tap("하준")
        see("문구를 다시 확인하세요")
        tap("문구 다시 입력하기")
        compose.onNode(hasText("문구 (0/6)") and hasSetTextAction()).performTextInput(phrase.words(Words.ENGLISH).joinToString(" "))
        picture("12-typed")
        tap("연결하기")
        see("하준")
        gone("연결을 마무리하는 중")
        compose.waitUntil(5_000) { runBlocking { friend.contacts().singleOrNull()?.connected == true } }
    }

    @Test
    fun offlineHidesAndComesBack() {
        joinAndOpen()
        loseServer()
        picture("9-offline")
        reachable = true
        gone("대화를 가렸어요")
        assertFalse(exited)
    }

    @Test
    fun offlineTooLongLocks() {
        joinAndOpen(offlineLimitMs = 1_500)
        loseServer()
        assertFalse(exited)
        compose.waitUntil(5_000) { exited }
    }

    /** 끊긴 줄 모르고 대화를 열면 여는 요청이 실패한다. 다시 연결되면 저절로 열려야 읽고 보낼 수 있다. */
    @Test
    fun conversationOpenedWhileLinkDiesWorksAfterReconnect() {
        joinAndOpen()
        meetFriend()
        friendSends("안녕, 도착했어?")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("1").fetchSemanticsNodes().isNotEmpty() }
        reachable = false
        tap("지우")
        see("대화를 가렸어요")
        reachable = true
        gone("대화를 가렸어요")
        see("안녕, 도착했어?")
        field("메시지").performTextInput("방금 왔어")
        compose.onNodeWithContentDescription("보내기").performClick()
        see("받음")
    }

    /** 지우고 켜는 도중이나 누르자마자 나가도 설정은 켜진다. */
    @Test
    fun leavingWhileTurningOnBurn() {
        joinAndOpen()
        meetFriend()
        val session = (messenger.stage.value as Stage.Open).session
        val id = session.view.value.people.single().contact.id
        for (wait in listOf(0L, 60L)) {
            repeat(3) { friendSends("지울 말 $it") }
            session.go(Page.Chat(id))
            compose.waitUntil(5_000) { session.view.value.messages.size == 3 }
            answerDelayMs = 40
            session.setBurn(id, on = true, deleteFirst = true)
            Thread.sleep(wait)
            session.back()
            compose.waitUntil(5_000) { session.view.value.person(id)!!.contact.let { it.burn && !it.burnPending } }
            answerDelayMs = 0
            session.go(Page.Chat(id))
            session.send(id, "남지 않을 말") {}
            compose.waitUntil(5_000) { session.view.value.messages.singleOrNull()?.burn == true }
            session.setBurn(id, on = false)
            compose.waitUntil(5_000) { session.view.value.person(id)!!.contact.let { !it.burn && !it.burnPending } }
            runBlocking { friend.confirmBurnStopped(friend.contacts().single().id) }
            session.back()
        }
    }

    /** 보내자마자 나가도 앱이 꺼지지 않고, 보냈다고 한 것은 남아 있다. */
    @Test
    fun leavingRightAfterSending() {
        joinAndOpen()
        meetFriend()
        val session = (messenger.stage.value as Stage.Open).session
        val id = session.view.value.people.single().contact.id
        val sent = CopyOnWriteArrayList<String>()
        val answered = CopyOnWriteArrayList<String>()
        answerDelayMs = 5
        repeat(15) { i ->
            session.go(Page.Chat(id))
            session.send(id, "말 $i") { ok -> if (ok) sent += "말 $i"; answered += "말 $i" }
            Thread.sleep(i * 3L)
            session.back()
            compose.waitUntil(5_000) { answered.size == i + 1 }
        }
        session.go(Page.Chat(id))
        compose.waitUntil(5_000) { session.view.value.messages.map { it.text } == sent.toList() }
    }

    /** 열자마자 보내도, 닫자마자 다시 열어도 대화는 열려 있다. */
    @Test
    fun repliesStayAfterWhatTheyAnswer() {
        friendBehindMs = 60_000
        joinAndOpen()
        meetFriend()
        val session = (messenger.stage.value as Stage.Open).session
        val id = session.view.value.people.single().contact.id
        session.go(Page.Chat(id))
        for ((i, burn) in listOf(false, true).withIndex()) {
            if (burn) session.setBurn(id, true)
            compose.waitUntil(5_000) { session.view.value.person(id)!!.contact.let { it.burn == burn && !it.burnPending } }
            session.send(id, "질문 $i") {}
            compose.waitUntil(5_000) { session.view.value.messages.lastOrNull()?.text == "질문 $i" }
            friendSends("답 $i")
            compose.waitUntil(5_000) { session.view.value.messages.size == 2 * i + 2 }
            compose.waitForIdle()
            assertEquals(listOf("질문 $i", "답 $i"), session.view.value.messages.takeLast(2).map { it.text })
        }
    }

    /** 화면이 한 번 그려지는 사이에 여러 개가 와도 맨 아래를 보고 있었으면 따라간다. */
    @Test
    fun followsMessagesThatArriveTogether() {
        joinAndOpen()
        meetFriend()
        val session = (messenger.stage.value as Stage.Open).session
        val id = session.view.value.people.single().contact.id
        session.go(Page.Chat(id))
        repeat(20) { friendSends("앞선 글 $it") }
        see("앞선 글 19")
        compose.mainClock.autoAdvance = false
        repeat(5) { friendSends("한꺼번에 $it") }
        val limit = System.nanoTime() + 5_000_000_000
        while (session.view.value.messages.size < 25 && System.nanoTime() < limit) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(25, session.view.value.messages.size)
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("한꺼번에 4").assertIsDisplayed()
    }

    @Test
    fun sendingRightAfterOpeningWorks() {
        joinAndOpen()
        meetFriend()
        val session = (messenger.stage.value as Stage.Open).session
        val id = session.view.value.people.single().contact.id
        repeat(50) { i ->
            session.go(Page.Chat(id))
            session.back()
            session.go(Page.Chat(id))
            var stored: Boolean? = null
            session.send(id, "$i") { stored = it }
            compose.waitUntil(5_000) { stored != null }
            assertEquals(true, stored)
            session.back()
        }
    }

    @Test
    fun alertsWhileLocked() {
        val app = RuntimeEnvironment.getApplication()
        joinAndOpen()
        meetFriend()
        compose.onNodeWithContentDescription("설정").performClick()
        val session = (messenger.stage.value as Stage.Open).session
        assertFalse(session.view.value.alert)
        compose.onAllNodes(isToggleable())[3].performScrollTo().performClick()
        compose.waitUntil(5_000) { alertUpdates.lastOrNull() == true }
        picture("28-alert")
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, shadowOf(app).nextStartedActivity.action)

        val alerts = CopyOnWriteArrayList<Id>()
        val listener = object : LinkListener {
            override fun onNewMail(mailbox: Id) = Unit
            override fun onClosed() = Unit
            override fun onAlert(token: Id) {
                alerts += token
            }
        }
        val phone = FakePlatform()
        val watching = runBlocking { Lock(phone.keys, phone.state, phone.hash, {}) { LoopbackLink(core, listener) }.watch() }
        assertTrue(watching.known)
        friendSends("열려 있을 때")
        compose.waitUntil(5_000) { session.view.value.people.single().unread == 1 }
        assertEquals(0, alerts.size)
        reachable = false
        links.forEach { it.close() }
        // 사람이 쓴 것이 아니면 뜨지 않는다.
        runBlocking { friend.setBurn(friend.contacts().single().id, true) }
        assertEquals(0, alerts.size)
        friendSends("잠겼을 때")
        assertEquals(1, alerts.size)
    }

    private fun loseServer() {
        reachable = false
        // 요청 하나가 실패해야 끊긴 것을 안다.
        tap("상대 추가하기")
        field("상대 이름").performTextInput("민서")
        tap("QR 만들기")
        see("대화를 가렸어요")
    }

    /** 보안 칩이 잠시 답하지 않는 것만으로는 데이터를 지우라고 하지 않는다. */
    @Test
    fun busyKeysDoNotOfferWiping() {
        keysFailure = KeysBusy(Exception())
        start()
        messenger.readInvite(ServerInvite("test", core.invite()).encode())
        messenger.setPassword(PASSWORD.toCharArray())
        see("보안 칩이 지금 답하지 않아요")
        keysFailure = null
        messenger.setPassword(PASSWORD.toCharArray())
        compose.waitUntil(10_000) { messenger.stage.value is Stage.Open }

        keysFailure = KeysBusy(Exception())
        messenger.start()
        see("지금은 열 수 없어요")
        compose.onAllNodesWithText("이 폰의 데이터 지우기").assertCountEquals(0)
        picture("32-keys-busy")
        keysFailure = null
        tap("다시 시도")
        compose.waitUntil(5_000) { messenger.stage.value is Stage.Locked }

        keysFailure = KeysBusy(Exception())
        messenger.tryPassword(PASSWORD.toCharArray())
        see("보안 칩이 지금 답하지 않아요")
        assertTrue(messenger.stage.value is Stage.Locked)

        keysFailure = KeysGone()
        messenger.tryPassword(PASSWORD.toCharArray())
        see("이 폰의 데이터 지우기")
    }

    @Test
    fun retriesBusyKeys() {
        var tries = 0
        assertEquals("ok", patiently(longArrayOf(1, 1)) { if (++tries < 3) throw InvalidKeyException() else "ok" })
        tries = 0
        assertThrows(KeysBusy::class.java) { patiently(longArrayOf(1, 1)) { tries++; throw ProviderException() } }
        assertEquals(3, tries)
        for (gone in listOf(KeyPermanentlyInvalidatedException(), AEADBadTagException())) {
            tries = 0
            assertThrows(KeysGone::class.java) { patiently(longArrayOf(1, 1)) { tries++; throw gone } }
            assertEquals(1, tries)
        }
    }

    @Test
    fun settingsShowMissingGuard() {
        guarded = false
        joinAndOpen()
        compose.onNodeWithContentDescription("설정").performClick()
        see("메모리 보호가 꺼져 있어요")
        compose.onNodeWithText("메모리 보호가 꺼져 있어요").performScrollTo()
        picture("33-no-guard")
    }

    @Test
    fun settingsShowVersions() {
        newestApp = "999.0"
        joinAndOpen()
        compose.onNodeWithContentDescription("설정").performClick()
        see("앱 ${BuildConfig.VERSION_NAME}")
        see("서버 0.1.12")
        see("새 앱 버전 999.0이 나왔어요.")
        compose.onNodeWithText("릴리스 페이지 열기").performScrollTo()
        picture("34-versions")
        tap("릴리스 페이지 열기")
        // 앱은 내려받지 않는다. 어디로 가는지 보여 주고 브라우저로 넘긴다.
        see("https://github.com/greyhawk16/thyrida/releases")
        see("브라우저로 열기")
    }

    @Test
    fun settingsWithoutNewVersion() {
        joinAndOpen()
        compose.onNodeWithContentDescription("설정").performClick()
        see("서버 0.1.12")
        see("서버가 새 앱 버전을 알려 주지 않았어요. 서버가 오래됐거나 아직 확인하지 못한 거예요.")
    }

    /**
     * 넘긴 배열은 열쇠를 다 만든 뒤에 덮는다. 먼저 덮으면 0으로 찬 비밀번호로 가입되어 다시 열 수 없고,
     * 맞는 비밀번호도 틀린 것으로 세어진다.
     */
    @Test
    fun passwordArrayIsWipedOnlyAfterTheKeysAreMade() {
        start()
        messenger.readInvite(ServerInvite("test", core.invite()).encode())
        compose.waitUntil(5_000) { messenger.stage.value is Stage.NewPassword }
        val first = PASSWORD.toCharArray()
        messenger.setPassword(first)
        compose.waitUntil(10_000) { messenger.stage.value is Stage.Open }
        compose.waitUntil(5_000) { first.all { it == '\u0000' } }

        val again = Messenger(FakePlatform(), scope)
        messenger = again
        compose.waitUntil(5_000) { again.stage.value is Stage.Locked }
        val wrong = "틀린 비밀번호".toCharArray()
        again.tryPassword(wrong)
        compose.waitUntil(5_000) { (again.stage.value as? Stage.Locked)?.error != null }
        assertEquals("비밀번호가 달라요.", (again.stage.value as Stage.Locked).error)
        compose.waitUntil(5_000) { wrong.all { it == '\u0000' } }
        // 틀린 것은 한 번뿐이다. 맞는 비밀번호는 틀린 횟수를 쓰지 않고 연다.
        val right = PASSWORD.toCharArray()
        again.tryPassword(right)
        compose.waitUntil(10_000) { again.stage.value is Stage.Open }
        compose.waitUntil(5_000) { right.all { it == '\u0000' } }
    }

    /**
     * "열기"가 다시 그려지기 전에 두 번 눌리면 둘째에는 칸이 이미 비어 있다. 빈 비밀번호를 시도하면 틀린 횟수를 하나 쓴다.
     * 10번이면 계정이 지워진다.
     */
    @Test
    fun secondPressDoesNotTryAnEmptyPassword() {
        start()
        messenger.readInvite(ServerInvite("test", core.invite()).encode())
        compose.waitUntil(5_000) { messenger.stage.value is Stage.NewPassword }
        messenger.setPassword(PASSWORD.toCharArray())
        compose.waitUntil(10_000) { messenger.stage.value is Stage.Open }

        val again = Messenger(FakePlatform(), scope)
        messenger = again
        compose.waitUntil(5_000) { again.stage.value is Stage.Locked }
        val seen = CopyOnWriteArrayList<Stage>()
        scope.launch(Dispatchers.Unconfined) { again.stage.collect { seen += it } }
        compose.runOnUiThread {
            again.tryPassword(PASSWORD.toCharArray())
            again.tryPassword(CharArray(0))
            again.tryPassword(PASSWORD.toCharArray())
        }
        compose.waitUntil(10_000) { again.stage.value is Stage.Open }
        compose.waitForIdle()
        Thread.sleep(500)
        assertEquals(emptyList<String?>(), seen.filterIsInstance<Stage.Locked>().mapNotNull { it.error })
        // 한 번만 연다.
        assertEquals(1, seen.count { it is Stage.Open })
        assertTrue(again.stage.value is Stage.Open)

        // 빈 것과 공백뿐인 것은 잠긴 화면에서도 시도하지 않는다.
        val third = Messenger(FakePlatform(), scope)
        messenger = third
        compose.waitUntil(5_000) { third.stage.value is Stage.Locked }
        val before = third.stage.value
        third.tryPassword(CharArray(0))
        third.tryPassword("  ".toCharArray())
        Thread.sleep(500)
        assertTrue(third.stage.value === before)
    }

    /** 가입하다 연결이 끊기면 친 비밀번호가 두 칸에 그대로 있다. 섞인 자판에서 다시 치지 않고 한 번 더 누른다. */
    @Test
    fun joinCutKeepsTheTypedPassword() {
        start()
        see("서버 초대 QR")
        scanned = ServerInvite("test", core.invite()).encode()
        tap("시험용 카메라")
        see("비밀번호를 정해")
        typePassword("비밀번호", PASSWORD)
        typePassword("한 번 더", PASSWORD)
        reachable = false
        compose.onNodeWithText("가입하기").performScrollTo().performClick()
        see("서버에 연결하지 못했어요")
        for (label in listOf("비밀번호", "한 번 더")) {
            assertEquals("•".repeat(PASSWORD.length), field(label).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        }
        reachable = true
        compose.onNodeWithText("가입하기").performScrollTo().performClick()
        see("아직 연결한 상대가 없어요")
        // 가입한 것은 친 비밀번호다.
        val lock = testLock(dir, "me") { LoopbackLink(core, NoListener) }
        runBlocking { assertTrue(lock.unlock(PASSWORD.toCharArray()) is UnlockResult.Unlocked) }
    }

    private val padNote = "숫자판이에요. 열 때마다 자리가 바뀌어요."

    /** 가입하며 "숫자로"를 고르면 앱이 숫자를 뽑아 주고 두 칸이 숫자판으로 열린다. 가입한 뒤의 잠금 화면도 숫자판으로 열린다. */
    @Test
    fun digitPasswordWhenJoining() {
        start()
        see("서버 초대 QR")
        scanned = ServerInvite("test", core.invite()).encode()
        tap("시험용 카메라")
        see("비밀번호를 정해")
        // 칸에 자판이 열린 채로 "숫자로"를 누르면 그 자리에서 숫자판으로 바뀌고, "단어로"를 누르면 글자판으로 돌아온다.
        fun words() = compose.onAllNodes(hasText(" ", substring = true)).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }.first { it.split(" ").size == Passwords.WORDS && Passwords.check(it) == null }
        val suggested = words()
        field("비밀번호").performScrollTo().performClick()
        compose.onNodeWithContentDescription("한/영").assertExists()
        compose.onNodeWithText("숫자로").performScrollTo().performClick()
        see(padNote)
        compose.onAllNodesWithContentDescription("한/영").assertCountEquals(0)
        rested()
        shuffledKeys("4")
        assertEquals("•", field("비밀번호").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        shuffledKeys("지우기")
        compose.onNodeWithText("단어로").performScrollTo().performClick()
        gone(padNote)
        compose.onNodeWithContentDescription("한/영").assertExists()
        // 숫자를 보다 돌아와도 외우던 단어는 그대로다.
        assertEquals(suggested, words())
        compose.onNodeWithText("숫자로").performScrollTo().performClick()
        see("14자리")
        // 뽑은 숫자는 네 자리씩 띄어 보여 준다.
        fun shown() = compose.onAllNodes(hasText(" ", substring = true)).fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }.first { it.matches(Regex("[0-9]{4}( [0-9]{1,4})+")) }
        val first = shown()
        assertEquals(14, first.count { it.isDigit() })
        assertEquals(null, Passwords.check(first.replace(" ", "")))
        tap("다른 숫자 보기")
        compose.waitForIdle()
        assertNotEquals(first, shown())
        // 자릿수는 6부터 14까지다.
        compose.onNodeWithText("길게").assertIsNotEnabled()
        repeat(8) { tap("짧게") }
        see("6자리")
        compose.onNodeWithText("짧게").assertIsNotEnabled()
        assertEquals(6, shown().count { it.isDigit() })
        see("짧은 숫자는 폰을 뺏겨 분석당하면 풀릴 수 있어요.")
        see("아는 사람이 맞힐 수 있는 숫자")
        picture("50-digit-password")

        // 두 칸은 숫자판으로 열린다. 글쇠는 숫자 열 개, 글자판으로 가는 글쇠, 지우기, 완료뿐이다.
        field("비밀번호").performScrollTo().performClick()
        see(padNote)
        compose.onAllNodesWithContentDescription("한/영").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("띄어쓰기").assertCountEquals(0)
        for (digit in "0123456789") compose.onNodeWithContentDescription("$digit").assertExists()
        picture("51-digit-pad")
        // 맞히기 쉬운 숫자는 칸을 떠날 때 거절한다.
        shuffledKeys("1", "2", "3", "4", "5", "6")
        field("한 번 더").performScrollTo().performClick()
        see("맞히기 쉬운 숫자예요.")
        // 글자판으로 갔다가 숫자판으로 돌아올 수 있다.
        shuffledKeys("글자판")
        compose.onNodeWithContentDescription("한/영").assertExists()
        shuffledKeys("숫자판")
        see(padNote)
        val digits = "48291506"
        for (label in listOf("비밀번호", "한 번 더")) {
            val box = field(label)
            box.performScrollTo().performClick()
            compose.waitForIdle()
            while (box.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isNotEmpty()) shuffledKeys(tr("지우기"))
            shuffledKeys(*digits.map { "$it" }.toTypedArray())
        }
        assertFalse(PasswordKeys.digits)
        compose.onNodeWithText("가입하기").performScrollTo().performClick()
        see("아직 연결한 상대가 없어요")
        // 가입이 끝난 뒤에 적는다. 길이는 적지 않는다.
        assertTrue(PasswordKeys.digits)
        assertEquals("4", dir.resolve("me.password-keys").toFile().readText())
        val lock = testLock(dir, "me") { LoopbackLink(core, NoListener) }
        runBlocking { assertTrue(lock.unlock(digits.toCharArray()) is UnlockResult.Unlocked) }
    }

    /** 직접 지은 여섯 자리 숫자로 가입한다. 막히면 무엇 때문인지 화면이 따로 말해 준다. */
    @Test
    fun ownSixDigits() {
        start()
        see("서버 초대 QR")
        scanned = ServerInvite("test", core.invite()).encode()
        tap("시험용 카메라")
        see("비밀번호를 정해")
        tap("숫자로")
        fun first(digits: String) {
            val box = field("비밀번호")
            box.performScrollTo().performClick()
            compose.waitForIdle()
            while (box.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isNotEmpty()) shuffledKeys(tr("지우기"))
            shuffledKeys(*digits.map { "$it" }.toTypedArray())
            field("한 번 더").performScrollTo().performClick()
            compose.waitForIdle()
        }
        first("990312")
        see("날짜로 읽히는 숫자예요.")
        first("112211")
        see("서로 다른 숫자가 4개 이상 들어 있어야 해요.")
        first("147258")
        see("많은 사람이 쓰는 숫자예요.")
        first("48291")
        see("숫자만이면 6자리 이상이어야 해요.")
        val digits = "482915"
        first(digits)
        for (refusal in listOf("날짜로", "서로 다른 숫자가", "많은 사람이", "6자리 이상이어야")) compose.onAllNodesWithText(refusal, substring = true).assertCountEquals(0)
        shuffledKeys(*digits.map { "$it" }.toTypedArray())
        compose.onNodeWithText("가입하기").performScrollTo().performClick()
        see("아직 연결한 상대가 없어요")
        val lock = testLock(dir, "me") { LoopbackLink(core, NoListener) }
        runBlocking { assertTrue(lock.unlock(digits.toCharArray()) is UnlockResult.Unlocked) }
    }

    /** 숫자 비밀번호인 계정의 잠금 화면은 숫자판으로 열린다. 단어 비밀번호로 바꾸면 글자판으로 돌아간다. */
    @Test
    fun digitPasswordOnTheLockScreen() {
        val digits = "48291506"
        val first = Messenger(FakePlatform(), scope)
        first.readInvite(ServerInvite("test", core.invite()).encode())
        val until = System.currentTimeMillis() + 10_000
        while (first.stage.value !is Stage.NewPassword && System.currentTimeMillis() < until) Thread.sleep(20)
        first.setPassword(digits.toCharArray())
        while (first.stage.value !is Stage.Open && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue(first.stage.value is Stage.Open)
        assertTrue(FakePlatform().digitPassword)
        PasswordKeys.digits = false

        start()
        see("잠겨 있어요")
        assertTrue(PasswordKeys.digits)
        field("비밀번호").performClick()
        see(padNote)
        // 틀리면 적힌 것은 그대로다.
        shuffledKeys("4", "8", "2", "9", "1", "5", "0", "7")
        tap("열기")
        see("비밀번호가 달라요.")
        assertTrue(FakePlatform().digitPassword)
        field("비밀번호").performClick()
        see(padNote)
        shuffledKeys(*digits.map { "$it" }.toTypedArray())
        tap("열기")
        see("아직 연결한 상대가 없어요")
        uncovered()

        // 단어 비밀번호로 바꾸면, 바꾸기가 끝난 뒤에 글자판으로 돌아간다.
        val session = (messenger.stage.value as Stage.Open).session
        session.changePassword(digits.toCharArray(), PASSWORD.toCharArray())
        compose.waitUntil(10_000) { !FakePlatform().digitPassword }
        assertFalse(PasswordKeys.digits)
        // 틀린 지금 비밀번호로는 바뀌지 않고, 적힌 것도 그대로다.
        session.changePassword("틀린 비밀번호".toCharArray(), digits.toCharArray())
        compose.waitUntil(10_000) { session.view.value.passwordError != null }
        assertFalse(FakePlatform().digitPassword)
        session.changePassword(PASSWORD.toCharArray(), digits.toCharArray())
        compose.waitUntil(10_000) { FakePlatform().digitPassword }

        // "이 폰의 데이터 지우기"는 이것도 지운다.
        messenger.wipe()
        compose.waitUntil(5_000) { messenger.stage.value is Stage.Join }
        assertFalse(dir.toFile().list()!!.any { it.startsWith("me.password-keys") })
        assertFalse(PasswordKeys.digits)
    }

    /** 문질러서 여는 막대는 비밀번호의 종류와 상관없다. 숫자 비밀번호도 정하는 화면, 잠금 화면, 바꾸는 화면에서 막대로 넘긴다. */
    @Test
    fun digitPasswordWithRub() {
        val digits = "48291506"
        start()
        see("서버 초대 QR")
        scanned = ServerInvite("test", core.invite()).encode()
        tap("시험용 카메라")
        see("비밀번호를 정해")
        tap("숫자로")
        // 섞기를 끄면 문질러서 열기가 함께 켜진다. 숫자판은 꺼도 섞인다.
        switchOf("비밀번호 자판 섞기").performScrollTo().performClick()
        field("비밀번호").performScrollTo().performClick()
        compose.waitForIdle()
        see(padNote)
        for (label in listOf("비밀번호", "한 번 더")) {
            field(label).performScrollTo().performClick()
            rested()
            keys(*digits.map { "$it" }.toTypedArray())
        }
        compose.onAllNodesWithText("가입하기").assertCountEquals(0)
        rub("문질러서 정하기", 700)
        see("아직 연결한 상대가 없어요")
        assertEquals("7", dir.resolve("me.password-keys").toFile().readText())
        uncovered()

        // 바꾸는 화면. 지금 비밀번호 칸은 숫자판으로 열린다.
        compose.onNodeWithContentDescription("설정").performClick()
        compose.onNodeWithText("비밀번호 바꾸기").performScrollTo().performClick()
        uncovered()
        field("지금 비밀번호").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("한/영").assertCountEquals(0)
        rested()
        keys(*digits.map { "$it" }.toTypedArray())
        typePassword("새 비밀번호", PASSWORD)
        typePassword("한 번 더", PASSWORD)
        compose.onAllNodesWithText("바꾸기").assertCountEquals(0)
        uncovered()
        rub("문질러서 바꾸기", 700)
        see("비밀번호를 바꿨어요.")
        compose.waitUntil(10_000) { !FakePlatform().digitPassword }
        assertEquals("3", dir.resolve("me.password-keys").toFile().readText())
    }

    /** 숫자 비밀번호인 잠금 화면도 막대로 연다. */
    @Test
    fun digitPasswordLockScreenWithRub() {
        val digits = "48291506"
        val first = Messenger(FakePlatform(), scope)
        first.readInvite(ServerInvite("test", core.invite()).encode())
        val until = System.currentTimeMillis() + 10_000
        while (first.stage.value !is Stage.NewPassword && System.currentTimeMillis() < until) Thread.sleep(20)
        first.setPasswordKeysMixed(false)
        first.setPassword(digits.toCharArray())
        while (first.stage.value !is Stage.Open && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue(first.stage.value is Stage.Open)

        start()
        see("잠겨 있어요")
        field("비밀번호").performClick()
        rested()
        keys(*digits.map { "$it" }.toTypedArray())
        compose.onAllNodesWithText("열기").assertCountEquals(0)
        keys("완료")
        compose.waitForIdle()
        assertEquals(Stage.Locked(), messenger.stage.value)
        rub("문질러서 열기", 700)
        see("아직 연결한 상대가 없어요")
    }

    /** 섞기를 끈 사람의 글자 비밀번호에 든 숫자도 섞인 자리에서 쳐진다. 그려진 숫자가 들어가 계정이 열린다. */
    @Test
    fun digitsInWordPasswordAreMixedWhenSwitchIsOff() {
        val words = "가을 37 하늘 8251"
        val first = Messenger(FakePlatform(), scope)
        first.readInvite(ServerInvite("test", core.invite()).encode())
        val until = System.currentTimeMillis() + 10_000
        while (first.stage.value !is Stage.NewPassword && System.currentTimeMillis() < until) Thread.sleep(20)
        first.setPasswordKeysMixed(false)
        first.setPassword(words.toCharArray())
        while (first.stage.value !is Stage.Open && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue(first.stage.value is Stage.Open)

        start()
        see("잠겨 있어요")
        field("비밀번호").performClick()
        rested()
        gone(mixNote)
        keys(tr("기호와 숫자"))
        rested()
        see("비밀번호의 숫자는 늘 자리가 섞여 있어요.")
        // 기호는 제자리다.
        val marks = "@#%&*".map { compose.onNodeWithContentDescription("$it").fetchSemanticsNode().boundsInRoot.left }
        assertEquals(marks.sorted(), marks)
        keys(tr("기호와 숫자"))
        typePassword("비밀번호", words)
        keys("완료")
        // 섞기를 끄면 문질러서 열기가 함께 켜져 있다.
        rub("문질러서 열기", 700)
        see("아직 연결한 상대가 없어요")
    }

    private val mixNote = "비밀번호 자판이에요. 띄어쓰기를 누르면 자리가 바뀌어요."

    /** 막대에 손가락을 대고 [points]번 비스듬히 옮기고 뗀다. 점마다 이벤트 셋이고, 2,048개가 차면 넘긴다. */
    private fun rub(label: String, points: Int) {
        compose.onNodeWithText(label).performScrollTo().performTouchInput {
            down(center)
            repeat(points - 1) { i -> moveTo(Offset(80f + (i % 40) * 5f, centerY + (i % 2) * 6f), delayMillis = 1) }
            up()
        }
    }

    private fun switchOf(title: String) = compose.onNode(isToggleable() and hasContentDescription(title))

    /** 가입하며 비밀번호를 정하는 화면의 스위치는 누르는 즉시 열려 있는 자판에 적용되고, 가입한 뒤 잠금 화면이 따른다. */
    @Test
    fun passwordKeysChosenWhenJoining() {
        start()
        see("서버 초대 QR")
        scanned = ServerInvite("test", core.invite()).encode()
        tap("시험용 카메라")
        see("비밀번호를 정해")
        see("직접 정할 때는 띄어쓰기를 넣어야 자판 섞기가 제대로 들어요.")
        // 처음에는 켜져 있다.
        assertTrue(PasswordKeys.mixed)
        field("비밀번호").performScrollTo().performClick()
        see(mixNote)
        // 켠 채로도 띄어쓰기는 아랫줄의 넓은 글쇠 그대로다.
        compose.onNodeWithText("띄어쓰기").assertIsDisplayed()
        picture("49-password-keys-choice")
        switchOf("비밀번호 자판 섞기").performScrollTo().performClick()
        gone(mixNote)
        assertFalse(PasswordKeys.mixed)
        // 끄면 보통 배열이다. 첫 줄이 늘 같은 차례다.
        field("비밀번호").performScrollTo().performClick()
        compose.waitForIdle()
        val row = "ㅂㅈㄷㄱㅅㅛㅕㅑㅐㅔ".map { compose.onNodeWithContentDescription("$it").fetchSemanticsNode().boundsInRoot.left }
        assertEquals(row.sorted(), row)
        assertEquals(1, "ㅂㅈㄷㄱㅅㅛㅕㅑㅐㅔ".map { compose.onNodeWithContentDescription("$it").fetchSemanticsNode().boundsInRoot.top }.toSet().size)
        typePassword("비밀번호", PASSWORD)
        typePassword("한 번 더", PASSWORD)
        // 섞기를 끄면 문질러서 열기가 함께 켜져, 이 화면의 단추가 막대로 바뀐다.
        assertTrue(PasswordKeys.rub)
        compose.onAllNodesWithText("가입하기").assertCountEquals(0)
        rub("문질러서 정하기", 300)
        compose.waitForIdle()
        assertTrue(messenger.stage.value is Stage.NewPassword)
        rub("문질러서 정하기", 400)
        see("아직 연결한 상대가 없어요")
        // 앱을 껐다 켜면 잠금을 풀기 전에 읽는다.
        PasswordKeys.mixed = true
        PasswordKeys.rub = false
        val again = Messenger(FakePlatform(), scope)
        assertFalse(PasswordKeys.mixed)
        assertTrue(PasswordKeys.rub)
        compose.waitUntil(5_000) { again.stage.value is Stage.Locked }
        again.tryPassword(PASSWORD.toCharArray())
        compose.waitUntil(10_000) { again.stage.value is Stage.Open }
    }

    /** 설정에서 바꾼 값을 잠금 화면과 비밀번호를 바꾸는 화면이 따른다. 이 폰의 데이터를 지우면 처음 값으로 돌아간다. */
    @Test
    fun passwordKeysChangedInSettings() {
        // 잠그면 앱이 끝난다. 가입은 화면 없이 해 두고, 화면은 잠긴 채로 연다.
        val first = Messenger(FakePlatform(), scope)
        first.readInvite(ServerInvite("test", core.invite()).encode())
        val until = System.currentTimeMillis() + 10_000
        while (first.stage.value !is Stage.NewPassword && System.currentTimeMillis() < until) Thread.sleep(20)
        first.setPasswordKeysMixed(false)
        first.setPassword(PASSWORD.toCharArray())
        while (first.stage.value !is Stage.Open && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue(first.stage.value is Stage.Open)
        PasswordKeys.mixed = true
        PasswordKeys.rub = false

        start()
        see("잠겨 있어요")
        assertTrue(PasswordKeys.rub)
        field("비밀번호").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(mixNote).assertCountEquals(0)
        typePassword("비밀번호", PASSWORD)
        // 문질러야 넘기는 동안에는 "열기" 단추가 없고, 자판의 완료는 넘기지 않고 자판만 닫는다.
        compose.onAllNodesWithText("열기").assertCountEquals(0)
        keys("완료")
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription("완료").assertCountEquals(0)
        assertEquals(Stage.Locked(), messenger.stage.value)
        assertTrue(field("비밀번호").fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isNotEmpty())
        rub("문질러서 열기", 700)
        see("아직 연결한 상대가 없어요")
        uncovered()
        compose.onNodeWithContentDescription("설정").performClick()
        switchOf("비밀번호 자판 섞기").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(PasswordKeys.mixed)
        assertTrue(FakePlatform().mixPasswordKeys)
        // 섞기를 켜면 문질러서 열기가 함께 꺼진다. 그 뒤에 따로 켜고 끌 수 있다.
        assertFalse(PasswordKeys.rub)
        assertFalse(FakePlatform().rubToOpen)
        switchOf("문질러서 열기").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(PasswordKeys.rub && PasswordKeys.mixed)
        assertTrue(FakePlatform().rubToOpen && FakePlatform().mixPasswordKeys)
        switchOf("문질러서 열기").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse(FakePlatform().rubToOpen)
        uncovered()
        compose.onNodeWithText("비밀번호 바꾸기").performScrollTo().performClick()
        uncovered()
        field("지금 비밀번호").performScrollTo().performClick()
        see(mixNote)
        uncovered()
        compose.onNodeWithContentDescription("뒤로").performClick()
        see("대화에서 폰 키보드 쓰기")
        switchOf("비밀번호 자판 섞기").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse(FakePlatform().mixPasswordKeys)
        assertTrue(FakePlatform().rubToOpen)
        // 섞기는 끄고 문지르기도 끌 수 있다.
        switchOf("문질러서 열기").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse(FakePlatform().mixPasswordKeys || FakePlatform().rubToOpen)
        switchOf("문질러서 열기").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(dir.toFile().list()!!.any { it == "me.password-keys" })

        // "이 폰의 데이터 지우기"는 이 파일도 지운다.
        messenger.wipe()
        compose.waitUntil(5_000) { messenger.stage.value is Stage.Join }
        assertFalse(dir.toFile().list()!!.any { it.startsWith("me.password-keys") })
        assertTrue(FakePlatform().mixPasswordKeys)
        assertTrue(PasswordKeys.mixed)
        assertFalse(PasswordKeys.rub)
    }

    /** 틀리면 칸이 빈다. 다시 처음부터 쳐서 맞으면 열린다. */
    @Test
    fun wrongPasswordEmptiesTheField() {
        // 잠그면 앱이 끝난다. 가입은 화면 없이 해 두고, 화면은 잠긴 채로 연다.
        val first = Messenger(FakePlatform(), scope)
        first.readInvite(ServerInvite("test", core.invite()).encode())
        val until = System.currentTimeMillis() + 10_000
        while (first.stage.value !is Stage.NewPassword && System.currentTimeMillis() < until) Thread.sleep(20)
        first.setPassword(PASSWORD.toCharArray())
        while (first.stage.value !is Stage.Open && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue(first.stage.value is Stage.Open)
        start()
        see("잠겨 있어요")
        typePassword("비밀번호", "틀린 비밀번호")
        tap("열기")
        see("비밀번호가 달라요.")
        assertEquals("", field("비밀번호").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        typePassword("비밀번호", PASSWORD)
        tap("열기")
        see("아직 연결한 상대가 없어요")
    }

    @Test
    fun wrongPasswordsDestroy() {
        joinAndOpen()
        val again = Messenger(FakePlatform(), scope)
        messenger = again
        compose.waitUntil(5_000) { again.stage.value is Stage.Locked }
        again.setPasswordKeysMixed(false)
        assertTrue(dir.toFile().list()!!.any { it == "me.password-keys" })
        repeat(9) { i ->
            val before = again.stage.value
            again.tryPassword("틀린 비밀번호 $i".toCharArray())
            // 5번째부터 틀린 횟수와 남은 횟수를 보여 준다.
            val expected = if (i < 4) "비밀번호가 달라요." else "비밀번호를 ${i + 1}번 틀렸어요. ${9 - i}번 더 틀리면 모든 대화와 계정이 영구히 지워져요."
            compose.waitUntil(5_000) { (again.stage.value as? Stage.Locked)?.let { it !== before && !it.busy } == true }
            assertEquals(expected, (again.stage.value as Stage.Locked).error)
            now += 3_600_000
            ShadowSystemClock.advanceBy(Duration.ofHours(1))
        }
        again.tryPassword("틀린 비밀번호".toCharArray())
        compose.waitUntil(5_000) { again.stage.value == Stage.Destroyed }
        // 잠금 밖에 둔 설정 파일도 함께 지운다.
        assertTrue(dir.toFile().list()!!.none { it.startsWith("me.") })
        assertTrue(PasswordKeys.mixed)
    }

    @Test
    fun debuggingBlocksEverything() {
        messenger = Messenger(FakePlatform(), scope)
        compose.setContent { App(messenger, debugging = true) }
        see("USB 디버깅을 꺼 주세요")
        compose.onAllNodesWithText("서버 초대 QR", substring = true).assertCountEquals(0)
        picture("30-debugging")
    }

    @Test
    fun rootedPhoneAsksFirst() {
        messenger = Messenger(FakePlatform(), scope)
        var rooted by mutableStateOf(true)
        var quit = false
        compose.setContent {
            CompositionLocalProvider(LocalScanner provides { }) { App(messenger, rooted = rooted, onAcceptRoot = { rooted = false }, onQuit = { quit = true }) }
        }
        see("안전하지 않을 수")
        picture("31-rooted")
        tap("앱 종료")
        compose.runOnIdle { assertTrue(quit) }
        tap("위험을 알고 열기")
        see("서버 초대 QR")
    }

    @Test
    fun removedAccountEndsTheProcess() {
        joinAndOpen()
        core.remove(core.members.list().single())
        compose.waitUntil(5_000) { exited }
        assertTrue(exitReason!!.contains("더는 받아 주지 않아요"))
    }

    @Test
    fun losingKeysWhileOpenTellsWhy() {
        joinAndOpen()
        loseServer()
        keysFailure = KeysGone()
        reachable = true
        compose.waitUntil(10_000) { exited }
        assertTrue(exitReason!!.contains("키를 쓸 수 없어요"))
    }

    /** 상대가 내 메시지의 번호를 그대로 붙여 보내도 화면이 죽지 않는다. */
    @Test
    fun repeatedMessageNumber() {
        joinAndOpen()
        meetFriend()
        tap("지우")
        field("메시지").performTextInput("내가 보낸 것")
        compose.onNodeWithContentDescription("보내기").performClick()
        see("받음")
        runBlocking {
            val contact = friend.contacts().single().id
            val id = friend.history(contact).last().id
            val transmit = Engine::class.java.declaredMethods.single { it.name == "transmit" }.apply { isAccessible = true }
            val kind = transmit.parameterTypes[1].enumConstants!!.single { it.toString() == "NORMAL" }
            val plain = ByteWriter().i64(System.currentTimeMillis()).raw("같은 번호".toByteArray()).done()
            suspendCoroutineUninterceptedOrReturn { c: Continuation<Any?> -> transmit.invoke(friend, contact, kind, id, plain, c) }
        }
        see("같은 번호")
        see("내가 보낸 것")
    }

    @Test
    fun readsBootState() {
        fun record(locked: Int, state: Int) = ByteArray(7) + byteArrayOf(0xBF.toByte(), 0x85.toByte(), 0x40, 76, 0x30, 74, 4, 32) + ByteArray(32) { 9 } +
            byteArrayOf(1, 1, locked.toByte(), 10, 1, state.toByte(), 4, 32) + ByteArray(32)
        assertFalse(DeviceCheck.isOpen(record(0xFF, 0)))
        assertFalse(DeviceCheck.isOpen(record(0xFF, 1)))
        assertTrue(DeviceCheck.isOpen(record(0, 0)))
        assertTrue(DeviceCheck.isOpen(record(0xFF, 2)))
        assertFalse(DeviceCheck.isOpen(ByteArray(80)))
        assertFalse(DeviceCheck.isOpen(null))
    }

    private fun friendRoom() = runBlocking { friend.rooms().single() }

    @Test
    fun invitedToRoom() {
        joinAndOpen()
        meetFriend()
        val room = runBlocking {
            friend.createRoom("산악회", "지우개", true).also { friend.inviteToRoom(it, friend.contacts().single().id) }
        }
        see("님이 보낸 방 초대")
        tap("산악회")
        see("초대했어요")
        field("방에서 쓸 내 이름").performTextInput("나무")
        picture("20-room-invite")
        tap("들어가기")
        compose.waitUntil(10_000) { friendRoom().members.singleOrNull()?.connected == true }
        runBlocking {
            friend.openRoom(room)
            friend.sendToRoom(room, "모두 안녕")
        }
        see("모두 안녕")
        // 내 연락처에 있는 사람은 방에서 쓰는 이름 옆에 내가 붙인 이름이 보인다.
        see("지우개 (지우)")
        field("메시지").performTextInput("반가워요")
        compose.onNodeWithContentDescription("보내기").performClick()
        compose.waitUntil(10_000) { runBlocking { friend.roomHistory(room).any { it.text == "반가워요" } } }
        picture("21-room")
        val me = friendRoom().members.single().id
        runBlocking { friend.muteInRoom(room, me, true) }
        see("채팅이 막혀 있어요")
        runBlocking { friend.muteInRoom(room, me, false) }
        gone("채팅이 막혀 있어요")
        runBlocking { friend.setVice(room, me, true) }
        tap("방 정보")
        see("사람 초대하기")
        see("방에서 나가기")
        picture("22-room-info")
        compose.onNodeWithContentDescription("뒤로").performClick()
        runBlocking { friend.removeFromRoom(room, me) }
        see("이 방에서 나왔어요")
        // 나온 방에는 내보낸 표시와 예전 글이 남아 있다.
        see("모두 안녕")
        tap("방 정보")
        tap("이 방 지우기")
        // 지운 뒤 앱을 잠근다고 미리 알린다.
        see("지운 뒤 앱을 잠가요")
        assertFalse(exited)
        tap("지우기")
        gone("산악회")
        see("지우")
        compose.waitUntil(5_000) { exited }
    }

    @Test
    fun removingOnlyWayToRoomAsksFirst() {
        joinAndOpen()
        meetFriend()
        runBlocking { friend.createRoom("산악회", "지우개", true).also { friend.inviteToRoom(it, friend.contacts().single().id) } }
        see("님이 보낸 방 초대")
        // 초대한 사람이 꺼져 있어서, 들어가도 방에서 아무와도 연결되지 않는다.
        friendOff = true
        runBlocking { friend.disconnect() }
        tap("산악회")
        field("방에서 쓸 내 이름").performTextInput("나무")
        tap("들어가기")
        see("방 정보")
        // 기록을 받기 전인 방은 나온 방이 아니다.
        see("초대한 사람과 연결되면 방에 들어가요")
        gone("이 방에서 나왔어요")
        compose.onNodeWithContentDescription("뒤로").performClick()
        see("들어가는 중")
        tap("지우")
        tap("상대 확인")
        // 안전 번호는 화면이 열린 뒤에 나와서 그 아래의 단추를 밀어낸다. 다 나온 뒤에 내려가서 누른다.
        see("전화로 비교했고 번호가 같아요")
        compose.onNodeWithText("상대 지우기").performScrollTo()
        compose.waitForIdle()
        compose.onNodeWithText("상대 지우기").performClick()
        see("지우님을 지울까요?")
        tap("지우기")
        see("이 연락처는 '산악회' 방으로 가는 유일한 길이에요")
        // 묻는 동안에는 아무것도 지우지 않았으므로 잠그지 않는다.
        see("지운 뒤 앱을 잠가요")
        assertFalse(exited)
        tap("지우고 방에서도 나가기")
        see("상대와 대화를 지웠어요")
        compose.waitUntil(5_000) { exited }
        gone("산악회")
        compose.onNodeWithText("지우").assertDoesNotExist()
    }

    @Test
    fun roomIAmToldIAmOutOfCanBeDeletedAndJoinedAgain() {
        joinAndOpen()
        meetFriend()
        val room = runBlocking { friend.createRoom("산악회", "지우개", true).also { friend.inviteToRoom(it, friend.contacts().single().id) } }
        see("님이 보낸 방 초대")
        friendOff = true
        runBlocking { friend.disconnect() }
        tap("산악회")
        field("방에서 쓸 내 이름").performTextInput("나무")
        tap("들어가기")
        see("방 정보")
        // 초대한 사람이 "당신은 이 방에 없다"고 알려 온 것과 같게 만든다. 그 쪽지가 오가는 것은 엔진의 시험이 본다.
        JdbcDb(dir.resolve("me.db"), durable = false).use { it.run("INSERT OR REPLACE INTO meta SELECT 'room-why-' || id, x'04' FROM room") }
        compose.onNodeWithContentDescription("뒤로").performClick()
        tap("산악회")
        tap("방 정보")
        see("내가 이 방에서 나가졌다고 알려 왔어요")
        see("이 방을 지운 뒤에 다시 초대받아야 해요")
        compose.onAllNodesWithText("이 방 지우기").onFirst().performScrollTo().performClick()
        see("이 방을 지울까요?")
        tap("지우기")
        gone("산악회")
        // 초대한 사람이 돌아와 예전 줄을 내보내고 다시 초대하면, 이번에는 받아들여져 연결된다.
        friendOff = false
        compose.waitUntil(10_000) { friend.connected }
        compose.waitUntil(10_000) { runBlocking { friend.sync(); friend.rooms().single().members.size == 1 } }
        runBlocking {
            friend.removeFromRoom(room, friend.rooms().single().members.single().id)
            friend.inviteToRoom(room, friend.contacts().single().id)
        }
        tap("산악회")
        field("방에서 쓸 내 이름").performTextInput("나무")
        tap("들어가기")
        compose.waitUntil(10_000) { friendRoom().members.singleOrNull()?.connected == true }
    }

    @Test
    fun ownRoomIsManaged() {
        joinAndOpen()
        meetFriend()
        compose.onNodeWithContentDescription("상대 추가").performClick()
        tap("방 만들기")
        field("방 이름").performTextInput("가족")
        field("방에서 쓸 내 이름").performTextInput("나무")
        tap("만들기")
        see("방 정보")
        tap("방 정보")
        see("나무 (나)")
        tap("사람 초대하기")
        tap("초대하기")
        compose.waitUntil(10_000) { runBlocking { friend.roomInvites().isNotEmpty() } }
        // 이미 초대한 상대는 다시 나오지 않는다.
        see("초대할 수 있는 상대가 없어요")
        runBlocking { friend.acceptRoomInvite(friend.roomInvites().single().id, "가족", "지우개") }
        compose.onNodeWithContentDescription("뒤로").performClick()
        see("지우개 (지우)")
        gone("연결하는 중")
        tap("지우개 (지우)")
        tap("채팅 막기")
        see("채팅 막힘")
        compose.waitUntil(10_000) { !friendRoom().canTalk }
        // 처음에는 부방장을 두지 않는 방이다. 방장이 켜야 올릴 수 있다.
        gone("부방장 수: 3명까지")
        compose.onAllNodes(isToggleable())[1].performScrollTo().performClick()
        see("부방장 수: 3명까지")
        tap("지우개 (지우)")
        tap("부방장으로 올리기")
        compose.waitUntil(10_000) { friendRoom().role == mailbox.core.RoomRole.VICE }
        // 부방장은 따로 막혀 있어도 쓸 수 있다.
        assertTrue(friendRoom().canTalk)
        picture("23-room-manage")
        tap("전체 채팅 막기")
        tap("지우개 (지우)")
        tap("내보내기")
        see("내보낼까요")
        tap("내보내기")
        gone("지우개 (지우)")
        see("사람 1명")
        compose.waitUntil(10_000) { !friendRoom().joined }
        compose.onNodeWithContentDescription("뒤로").performClick()
        // 내보낸 사람의 이름은 표시에 남는다.
        see("지우개 (지우)님이 나갔어요")
        compose.onNodeWithText("나간 사람", substring = true).assertDoesNotExist()
    }

    @Test
    fun deletingConversationLocks() {
        joinAndOpen()
        meetFriend()
        friendSends("지워질 글")
        tap("지우")
        see("지워질 글")
        tap("상대 확인")
        see("전화로 비교했고 번호가 같아요")
        compose.onNodeWithText("지난 대화 지우기").performScrollTo()
        compose.waitForIdle()
        compose.onNodeWithText("지난 대화 지우기").performClick()
        see("지난 대화를 지울까요?")
        see("지운 뒤 앱을 잠가요")
        assertFalse(exited)
        tap("지우기")
        compose.waitUntil(5_000) { exited }
        assertEquals(0, runBlocking { (messenger.stage.value as Stage.Open).session.view.value.messages.size })
    }

    @Test
    fun deletingBeforeDisappearingMessagesLocks() {
        joinAndOpen()
        meetFriend()
        friendSends("지워질 글")
        tap("지우")
        see("지워질 글")
        tap("상대 확인")
        compose.onNodeWithText("사라지는 메시지").assertExists()
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        see("'지우고 켜기'를 고르면 지운 뒤 앱을 잠가요")
        assertFalse(exited)
        tap("지우고 켜기")
        compose.waitUntil(5_000) { exited }
        // 설정이 저장된 뒤에 잠근다. 다시 열면 켜져 있다.
        assertTrue((messenger.stage.value as Stage.Open).session.view.value.people.single().contact.burn)
    }

    @Test
    fun keepingBeforeDisappearingMessagesDoesNotLock() {
        joinAndOpen()
        meetFriend()
        tap("지우")
        tap("상대 확인")
        compose.onAllNodes(isToggleable()).onFirst().performClick()
        tap("남겨 두고 켜기")
        compose.waitUntil(5_000) { (messenger.stage.value as Stage.Open).session.view.value.people.single().contact.burn }
        assertFalse(exited)
    }

    /**
     * 지우는 도중 [n]번째 요청의 답을 잃는다. 서버는 그 요청을 처리했다. 화면의 호출은 끊겼다고 끝나지만,
     * 다시 접속하면 엔진이 이어서 지운다. 그 뒤에 잠겨야 한다.
     */
    private fun cutWhile(n: Int, fault: LoopbackLink.Fault = LoopbackLink.Fault.AFTER, friendWrites: Boolean = false, delete: (Session) -> Unit): Session {
        val session = (messenger.stage.value as Stage.Open).session
        cutFault = fault
        cutDone = false
        cut.set(n)
        delete(session)
        // 끊기자마자 서버를 막아야, 다시 접속하기 전에 상대의 글이 먼저 와 있다.
        compose.waitUntil(5_000) { cutDone.also { if (it && friendWrites) reachable = false } }
        if (friendWrites) {
            Thread.sleep(800)
            friendSends("끊긴 사이에 온 글")
            reachable = true
        }
        return session
    }

    /** 끊긴 사이에 상대가 글을 보내면 지워진 대화가 그 글로 다시 생긴다. 그래도 옛 글이 지워졌으면 잠가야 한다. */
    @Test
    fun conversationDeleteCutLocksEvenIfFriendWrote() {
        val id = chatWithText()
        cutWhile(2, friendWrites = true) { it.deleteConversation(id) }
        compose.waitUntil(10_000) { exited }
    }

    @Test
    fun conversationDeleteCutAtThirdReplyLocksEvenIfFriendWrote() {
        val id = chatWithText()
        cutWhile(3, friendWrites = true) { it.deleteConversation(id) }
        compose.waitUntil(10_000) { exited }
    }

    @Test
    fun deleteAndTurnOnCutLocksEvenIfFriendWrote() {
        val id = chatWithText()
        val session = cutWhile(2, friendWrites = true) { it.setBurn(id, true, deleteFirst = true) }
        compose.waitUntil(10_000) { exited }
        assertTrue(runBlocking { engineOf(session).contacts().single().burn })
    }

    @Test
    fun contactDeleteCutLocksEvenIfFriendWrote() {
        val id = chatWithText()
        val session = cutWhile(2, friendWrites = true) { it.removeContact(id) }
        compose.waitUntil(10_000) { exited }
        assertEquals(0, runBlocking { engineOf(session).contacts().size })
    }

    /** 화면이 쓰는 엔진. 잠긴 뒤에 폰에 무엇이 남았는지 본다. */
    private fun engineOf(session: Session): Engine = Session::class.java.getDeclaredField("engine").also { it.isAccessible = true }.get(session) as Engine

    private fun chatWithText(): Long {
        joinAndOpen()
        meetFriend()
        friendSends("지워질 글")
        tap("지우")
        see("지워질 글")
        return (messenger.stage.value as Stage.Open).session.view.value.people.single().contact.id
    }

    @Test
    fun conversationDeleteCutAtSecondReplyLocks() {
        val id = chatWithText()
        cutWhile(2) { it.deleteConversation(id) }
        compose.waitUntil(10_000) { exited }
    }

    @Test
    fun deleteAndTurnOnCutLocks() {
        val id = chatWithText()
        val session = cutWhile(2) { it.setBurn(id, true, deleteFirst = true) }
        compose.waitUntil(10_000) { exited }
        // 대화만 지워지고 끊겼어도, 다시 접속해 설정까지 마친 뒤에 잠근다. 꺼진 줄 모르고 쓴 글이 저장되면 안 된다.
        assertTrue(runBlocking { engineOf(session).contacts().single().burn })
    }

    /**
     * 지우다 [n]째 답에서 끊기고, 다시 접속한 뒤 [m]째 요청이 또 닿지 못한다. 나머지를 못 했으면 [notice]를 먼저 보이고 닫은 뒤에 잠근다.
     * 바로 잠그면 그 말이 사라져, 다 된 줄 알고 계속 쓴다. 끊기는 때가 조금 다르면 나머지가 먼저 끝나기도 한다. 말없이 잠겼으면 [done]이어야 한다.
     * @return 창이 떴는지
     */
    private fun cutTwice(n: Int, m: Int, notice: String, done: (Session) -> Boolean, delete: (Session) -> Unit): Boolean {
        val session = (messenger.stage.value as Stage.Open).session
        cutFault = LoopbackLink.Fault.AFTER
        cutDone = false
        cutThen = m to LoopbackLink.Fault.BEFORE
        cut.set(n)
        delete(session)
        fun told() = compose.onAllNodesWithText(notice, substring = true).fetchSemanticsNodes().isNotEmpty()
        compose.waitUntil(15_000) { exited || told() }
        if (!told()) {
            assertTrue(done(session))
            return false
        }
        assertFalse(exited)
        assertFalse(done(session))
        // 닫기 전에는 잠그지 않는다.
        Thread.sleep(500)
        assertFalse(exited)
        tap("닫고 잠그기")
        compose.waitUntil(10_000) { exited }
        return true
    }

    @Test
    fun deleteAndTurnOnCutTwiceTellsBeforeLocking() {
        val id = chatWithText()
        // 설정은 요청 없이 먼저 저장되므로 여기서는 거의 늘 켜진 채 말없이 잠긴다.
        cutTwice(2, 1, "사라지는 메시지는 켜지 못했어요", { runBlocking { engineOf(it).contacts().single().burn } }) { it.setBurn(id, true, deleteFirst = true) }
    }

    @Test
    fun contactDeleteCutTwiceTellsBeforeLocking() {
        val id = chatWithText()
        assertTrue(cutTwice(3, 9, "상대는 지우지 못했어요", { runBlocking { engineOf(it).contacts().isEmpty() } }) { it.removeContact(id) })
    }

    @Test
    fun roomDeleteCutTwiceTellsBeforeLocking() {
        val fr = joinFriendsRoom()
        runBlocking {
            friend.openRoom(fr)
            friend.sendToRoom(fr, "방의 글")
        }
        see("방의 글")
        val room = (messenger.stage.value as Stage.Open).session.view.value.rooms.single().id
        assertTrue(cutTwice(4, 10, "방에서 나가지 못했어요", { runBlocking { engineOf(it).heldRooms() == 0 } }) { it.leaveRoom(room) })
    }

    @Test
    fun contactDeleteCutLocks() {
        val id = chatWithText()
        val session = cutWhile(3) { it.removeContact(id) }
        compose.waitUntil(10_000) { exited }
        // 대화만 지워지고 끊겼어도, 다시 접속해 연락처까지 지운 뒤에 잠근다.
        assertEquals(0, runBlocking { engineOf(session).contacts().size })
    }

    @Test
    fun roomDeleteCutAtSecondReplyLocks() = roomDeleteCut(2)

    /** 글은 보관함에서 지워졌지만 방의 줄은 폰에 남은 채로 끊긴다. 방의 수로는 알 수 없는 경우다. */
    @Test
    fun roomDeleteCutAfterTextsAreGoneLocks() = roomDeleteCut(4)

    private fun roomDeleteCut(n: Int) {
        val fr = joinFriendsRoom()
        runBlocking {
            friend.openRoom(fr)
            friend.sendToRoom(fr, "방의 글")
        }
        see("방의 글")
        val room = (messenger.stage.value as Stage.Open).session.view.value.rooms.single().id
        val session = cutWhile(n) { it.leaveRoom(room) }
        compose.waitUntil(10_000) { exited }
        assertEquals(0, runBlocking { engineOf(session).heldRooms() })
    }

    @Test
    fun deleteThatNeverReachedServerDoesNotLockAfterReconnect() {
        val id = chatWithText()
        // 첫 요청이 서버에 닿지 못했다. 지워진 것이 없다.
        val session = cutWhile(1, LoopbackLink.Fault.BEFORE) { it.deleteConversation(id) }
        compose.waitUntil(10_000) { session.view.value.online && session.view.value.messages.isNotEmpty() }
        Thread.sleep(1_000)
        assertFalse(exited)
        see("지워질 글")
    }

    @Test
    fun deletingThatDidNotFinishDoesNotLock() {
        joinFriendsRoom()
        val session = (messenger.stage.value as Stage.Open).session
        val room = session.view.value.rooms.single().id
        reachable = false
        links.forEach { it.close() }
        session.leaveRoom(room)
        see("연결이 끊겼어요. 다시 연결되면 한 번 더 해 주세요.")
        assertEquals(1, session.view.value.rooms.size)
        assertFalse(exited)
    }

    /** 친구가 만든 방 "산악회"에 "나무"로 들어간다. 돌려주는 것은 친구 폰에서의 방이다. */
    private fun joinFriendsRoom(): Long {
        joinAndOpen()
        meetFriend()
        val room = runBlocking {
            friend.createRoom("산악회", "지우개", true).also { friend.inviteToRoom(it, friend.contacts().single().id) }
        }
        tap("산악회")
        field("방에서 쓸 내 이름").performTextInput("나무")
        tap("들어가기")
        compose.waitUntil(10_000) { friendRoom().members.singleOrNull()?.connected == true }
        return room
    }

    @Test
    fun roomIsHandedToMe() {
        val room = joinFriendsRoom()
        runBlocking {
            friend.openRoom(room)
            friend.sendToRoom(room, "예전 방의 글")
        }
        see("예전 방의 글")
        runBlocking { friend.handOverRoom(room, friendRoom().members.single().id, false) }
        // 묻지 않고 일어난 일이라 눈에 띄게 알린다.
        see("방장이 되었어요")
        tap("확인")
        gone("방장이 되었어요")
        // 보고 있던 방이 닫히면 새 방으로 데려간다. 지난 글은 이전 방에 있다.
        gone("예전 방의 글")
        compose.waitUntil(10_000) { runBlocking { friend.rooms().any { it.previous != null } } }
        field("메시지").performTextInput("새 방의 글")
        compose.onNodeWithContentDescription("보내기").performClick()
        val moved = runBlocking { friend.rooms().single { it.previous != null }.id }
        compose.waitUntil(10_000) { runBlocking { friend.openRoom(moved); friend.roomHistory(moved).any { it.text == "새 방의 글" } } }
        tap("방 정보")
        see("방장 넘기기")
        tap("이전 방 보기")
        see("예전 방의 글")
        see("방장이 바뀌어 새 방으로 이어졌어요")
        picture("24-room-previous")
        compose.onNodeWithContentDescription("뒤로").performClick()
        compose.onNodeWithContentDescription("뒤로").performClick()
        compose.onNodeWithContentDescription("뒤로").performClick()
        // 목록에는 새 방 하나만 보인다.
        see("방 · 2명")
        gone("닫힌 방")
    }

    @Test
    fun ownerHandsOverAndLeaves() {
        joinAndOpen()
        meetFriend()
        compose.onNodeWithContentDescription("상대 추가").performClick()
        tap("방 만들기")
        field("방 이름").performTextInput("가족")
        field("방에서 쓸 내 이름").performTextInput("나무")
        tap("만들기")
        tap("방 정보")
        tap("사람 초대하기")
        tap("초대하기")
        compose.waitUntil(10_000) { runBlocking { friend.roomInvites().isNotEmpty() } }
        runBlocking { friend.acceptRoomInvite(friend.roomInvites().single().id, "가족", "지우개") }
        compose.onNodeWithContentDescription("뒤로").performClick()
        see("지우개 (지우)")
        gone("연결하는 중")
        tap("방에서 나가기")
        see("방장을 넘기고 나가기")
        see("넘기지 않고 방 없애기")
        // 같은 이름이 뒤의 명단에도 있다. 고르는 창의 것을 누른다.
        compose.onAllNodesWithText("지우개 (지우)").onLast().performClick()
        // 친구의 앱이 답하면 방이 닫히고 친구가 새 방의 방장이 된다. 내 폰에서는 방이 사라진다.
        compose.waitUntil(10_000) { runBlocking { friend.rooms().any { it.role == mailbox.core.RoomRole.OWNER && it.members.isEmpty() } } }
        gone("가족")
        // 넘기고 나간 방은 뒤에서 지워진다. 쓰는 중에 앱이 갑자기 닫히지 않는다.
        assertFalse(exited)
    }

    @Test
    fun newRoomForThoseLeft() {
        joinFriendsRoom()
        tap("방 정보")
        see("방장이 사라졌거나")
        tap("새 방 만들고 모두 초대하기")
        see("새 방을 만들까요?")
        tap("만들기")
        compose.waitUntil(10_000) { runBlocking { friend.roomInvites().isNotEmpty() } }
        val invite = runBlocking { friend.roomInvites().single() }
        assertTrue(invite.fromRoom != null && invite.withOwner)
        runBlocking { friend.acceptRoomInvite(invite.id, "산악회", "지우개") }
        // 내가 새 방의 방장이고, 예전 방도 그대로 있다.
        tap("방 정보")
        see("나무 (나)")
        see("지우개 (지우)")
        gone("연결하는 중")
        picture("25-room-renewed")
    }

    /**
     * 연결이 Session의 생성자가 끝나기 전에 맺어진다. 다른 스레드가 먼저 달린 것과 같다.
     * 생성자의 init보다 뒤에 만들어지는 것을 연결이 읽으면 연결하는 일이 죽고 "연결하는 중"에 멈췄다.
     */
    @Test
    fun linkBeforeConstructorEnds() {
        val early = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                val thread = Thread(block)
                thread.start()
                thread.join(300)
            }
        }
        val first = Messenger(FakePlatform(), scope, io = early)
        messenger = first
        first.readInvite(ServerInvite("test", core.invite()).encode())
        compose.waitUntil(5_000) { first.stage.value is Stage.NewPassword }
        first.setPassword(PASSWORD.toCharArray())
        compose.waitUntil(15_000) { (first.stage.value as? Stage.Open)?.session?.view?.value?.online == true }
        assertEquals(emptyList<Throwable>(), crashes)
    }
}
