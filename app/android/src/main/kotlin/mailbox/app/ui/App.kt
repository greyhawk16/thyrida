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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
            is Stage.NewPassword -> NewPasswordPage(s, messenger::setPassword)
            is Stage.Locked -> LockedPage(s, messenger::tryPassword)
            is Stage.Open -> OpenPages(s.session, messenger::lock, messenger::setLanguage)
            Stage.Destroyed -> DestroyedPage(messenger::startOver)
            is Stage.NotNow -> NotNowPage(s.reason, messenger::start)
            is Stage.Unusable -> UnusablePage(s.reason, messenger::wipe)
        }
    } }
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
private fun OpenPages(session: Session, onLock: () -> Unit, onLanguage: (Language) -> Unit) {
    val view by session.view.collectAsState()
    val activity = LocalActivity.current
    val open = view.mayCapture()
    // 막는 것은 새 화면이 그려지기 전에 하고, 푸는 것은 막혀 있던 화면이 다 사라진 뒤에 한다.
    if (!open) SideEffect { activity?.let { Shield.set(it.window, on = true) } }
    LaunchedEffect(activity, open) {
        if (open && activity != null) {
            Shield.untilDrawn(activity.window)
            Shield.set(activity.window, on = false)
        }
    }
    DisposableEffect(activity) { onDispose { activity?.let { Shield.set(it.window, on = true) } } }
    BackHandler(enabled = view.pages.size > 1, onBack = session::back)
    Box(Modifier.fillMaxSize()) {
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
