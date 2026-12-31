package mailbox.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import mailbox.app.Language
import mailbox.app.Messenger
import mailbox.app.Page
import mailbox.app.Session
import mailbox.app.Shield
import mailbox.app.Stage
import mailbox.app.View
import mailbox.app.tr

@Composable
fun App(
    messenger: Messenger, debugging: Boolean = false, onDebugSettings: () -> Unit = {},
    rooted: Boolean = false, onAcceptRoot: () -> Unit = {}, onQuit: () -> Unit = {},
    /** 지운 뒤에 앱을 잠그는 길. 화면이 꺼질 때 쓰는 것과 같은 것을 준다. */
    onDeleted: () -> Unit = messenger::lock,
    /** 사용자가 잠그기 단추를 눌렀을 때의 길. 화면은 잠그는 중이라는 화면을 먼저 그리고 잠근다. 빠뜨리지 못하게 기본값을 두지 않는다. */
    onLock: () -> Unit,
) = AppTheme {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { KeyboardArea {
        val stage by messenger.stage.collectAsState()
        // 뒤에 나오는 경고도 고른 언어로 보여 주도록 가장 먼저 묻는다.
        if (stage == Stage.ChooseLanguage) return@KeyboardArea LanguagePage(messenger::setLanguage)
        if (debugging) return@KeyboardArea DebuggingPage(onDebugSettings)
        if (rooted) return@KeyboardArea RootedPage(onAcceptRoot, onQuit)
        when (val s = stage) {
            Stage.Loading, Stage.ChooseLanguage -> Unit
            is Stage.Join -> JoinPage(s, messenger::setLanguage, messenger::readInvite, messenger::readPhrase)
            is Stage.NewPassword -> NewPasswordPage(s, messenger::setPasswordKeysMixed, messenger::setPassword)
            is Stage.Locked -> LockedPage(s, messenger::tryPassword)
            is Stage.Open -> OpenPages(s.session, onLock, onDeleted, messenger::setLanguage)
            Stage.Destroyed -> DestroyedPage(messenger::startOver)
            is Stage.NotNow -> NotNowPage(s.reason, messenger::start)
            is Stage.Unusable -> UnusablePage(s.reason, messenger::wipe)
        }
    } }
}

/** 잠그기 단추를 누른 뒤 메모리를 덮는 동안 보이는 화면. 대화도 이름도 없다. */
@Composable
fun LockingPage() = AppTheme {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize(), Alignment.Center) { Text(tr("잠그는 중이에요")) }
    }
}

@Composable
fun NoticePage(reason: String, onWipe: () -> Unit) = AppTheme {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { UnusablePage(reason, onWipe) }
}

/** 허용했어도 비밀번호를 넣는 화면과 사라지는 메시지는 막는다. */
private fun View.mayCapture() = capture && when (val page = page) {
    Page.ChangePassword -> false
    is Page.Chat -> person(page.contact)?.contact?.burn == false && messages.none { it.burn }
    else -> true
}

@Composable
private fun OpenPages(session: Session, onLock: () -> Unit, onDeleted: () -> Unit, onLanguage: (Language) -> Unit) {
    val view by session.view.collectAsState()
    val activity = LocalActivity.current
    val open = view.mayCapture()
    // 막기를 걸거나 풀어도 화면에 적용되기까지 몇 프레임이 걸린다. 그 사이의 그림이 녹화에 찍히지 않게 한다.
    // 막을 화면은 막기가 적용된 뒤에 보여 주고, 막기는 막던 화면이 사라진 뒤에 푼다.
    var lifted by remember { mutableStateOf(false) }
    if (!open) SideEffect { activity?.let { Shield.set(it.window, on = true) } }
    LaunchedEffect(activity, open) {
        // 막기가 적용되기 전에 돌아왔으면 막을 화면은 그려진 적이 없으므로 기다리지 않고 푼다.
        if (activity == null || !open && !lifted) return@LaunchedEffect
        if (open != lifted) Shield.untilDrawn(activity.window)
        if (open) Shield.set(activity.window, on = false)
        lifted = open
    }
    val hidden = lifted && !open
    DisposableEffect(activity) { onDispose { activity?.let { Shield.set(it.window, on = true) } } }
    BackHandler(enabled = view.pages.size > 1, onBack = session::back)
    // 지운 뒤에는 앱을 잠근다. 화면이 꺼질 때와 같은 길이다. 지운 글이 메모리에 남을 확률을 줄인다.
    LaunchedEffect(view.lockNow) { if (view.lockNow) onDeleted() }
    // 지운 뒤의 나머지를 못 했으면 그 말을 읽고 닫은 뒤에 잠근다. 어떻게 닫아도 잠근다.
    view.lockNotice?.let { LockNotice(it, session::lockAfterNotice) }
    // 쓰던 글을 잃지 않게 화면은 두고 그리지만 않는다.
    Box(Modifier.fillMaxSize().drawWithContent { if (!hidden) drawContent() }) {
        when (val page = view.page) {
            Page.People -> PeoplePage(view, session, onLock)
            is Page.Chat -> ChatPage(view, session, page.contact)
            is Page.Person -> PersonPage(view, session, page.contact)
            Page.NewInvite -> NewInvitePage(session)
            is Page.ShowInvite -> ShowInvitePage(view, session, page.id)
            Page.ScanInvite -> ScanInvitePage(session)
            is Page.TypePhrase -> TypePhrasePage(session, page.name)
            is Page.Verify -> VerifyPage(view, session, page.contact)
            Page.ChangePassword -> ChangePasswordPage(view, session)
            Page.Settings -> SettingsPage(view, session, onLock, onLanguage)
            Page.NewRoom -> NewRoomPage(session)
            is Page.RoomChat -> RoomChatPage(view, session, page.room)
            is Page.RoomInfo -> RoomInfoPage(view, session, page.room)
            is Page.RoomAdd -> RoomAddPage(view, session, page.room)
            is Page.RoomOffer -> RoomOfferPage(view, session, page.id)
        }
        view.notice?.let { text ->
            LaunchedEffect(text) {
                delay(8_000)
                session.notify(null)
            }
            Snackbar(
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp),
                action = { TextButton({ session.notify(null) }) { Text(tr("닫기")) } },
            ) { Text(text) }
        }
        // 끊기면 원격으로 잠겼는지 알 수 없으므로 대화를 가린다.
        if (!view.online) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Centered {
                    CircularProgressIndicator()
                    Text(if (view.loaded) tr("연결이 끊겨서 대화를 가렸어요") else tr("연결하는 중"))
                    Note(tr("30초 안에 연결되지 않으면 앱을 잠가요."))
                }
            }
        }
    }
}
