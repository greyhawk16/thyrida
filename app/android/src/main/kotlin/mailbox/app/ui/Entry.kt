package mailbox.app.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import mailbox.app.Language
import mailbox.app.Session
import mailbox.app.Stage
import mailbox.app.View
import mailbox.app.tr
import mailbox.core.Passwords
import mailbox.protocol.ServerPhrase

/** 아직 어느 언어를 쓸지 모르므로 두 언어로 묻는다. */
@Composable
fun LanguagePage(onChoose: (Language) -> Unit) = FocusPage("Thyrida") {
    Note("한국어로는 ‘티리다’라고 읽어요.")
    Text("언어 · Language", style = MaterialTheme.typography.titleMedium)
    for (language in Language.entries) WideButton(language.label) { onChoose(language) }
}

@Composable
fun JoinPage(stage: Stage.Join, onLanguage: (Language) -> Unit, onInvite: (String) -> Unit, onPhrase: (ServerPhrase) -> Unit) = FocusPage(tr("서버 초대 QR을 비춰 주세요")) {
    LanguageChoice(onLanguage)
    ErrorNote(stage.error)
    Scanner(onInvite)
    BringQr(onInvite)
    val code = remember { TextFieldState() }
    var typing by remember { mutableStateOf(false) }
    if (typing) {
        // 코드에 든 한 번 쓰는 비밀이 좌표로 되살아나지 않게 자판을 섞은 채로 연다.
        PrivateTyping(code, latin = true, mixed = true) {
            OutlinedTextField(code, it.fillMaxWidth(), label = { Text(tr("초대 코드")) }, lineLimits = TextFieldLineLimits.SingleLine)
        }
        WideButton(tr("이 코드로 가입하기"), code.text.isNotBlank()) { onInvite(code.text.toString()) }
    } else {
        InlineButton(tr("코드를 직접 넣기")) { typing = true }
    }
    TypeServerPhrase(stage.busy, onPhrase)
    Note(
        tr("이 앱의 서버는 초대를 보낸 쪽에서 운영해요. 운영자는 대화 내용을 볼 수 없지만, 마음먹고 감시하면 누구와 언제 대화하는지 알 수 있어요. 지난 대화는 암호화되어 그 서버에 보관되고, 서버가 없어지면 함께 사라져요."),
    )
}

@Composable
private fun TypeServerPhrase(busy: Boolean, onPhrase: (ServerPhrase) -> Unit) {
    var typing by remember { mutableStateOf(false) }
    if (!typing) return InlineButton(tr("불러 준 문구로 가입하기")) { typing = true }
    val text = remember { TextFieldState() }
    val words = Passwords.normalize(text.text.toString()).split(" ").filter { it.isNotEmpty() }
    val phrase = remember(words) { ServerPhrase.parse(words.joinToString(" ")) }
    Column {
        // 한 번 치는 비밀이라 자판을 섞은 채로 연다.
        PrivateTyping(text, mixed = true) {
            OutlinedTextField(text, it.fillMaxWidth(), enabled = !busy, label = { Text(tr("문구 ({0}/{1})", words.size, ServerPhrase.WORDS)) })
        }
        WordChips(text)
        if (!busy) PastePhrase(text)
    }
    if (words.size >= ServerPhrase.WORDS && phrase == null) ErrorNote(tr("맞지 않는 단어가 있어요. 불러 준 사람에게 다시 확인해 주세요."))
    WideButton(if (busy) tr("서버를 찾는 중") else tr("이 문구로 가입하기"), phrase != null && !busy) { onPhrase(phrase!!) }
}

@Composable
fun NewPasswordPage(stage: Stage.NewPassword, onDone: (String) -> Unit) = FocusPage(tr("비밀번호를 정해 주세요")) {
    if (stage.invite == null) Note(tr("가입하다가 연결이 끊겼어요. 비밀번호를 다시 정하면 이어서 가입해요."))
    SuggestedPassword()
    Note(tr("잊으면 되찾을 방법이 없고, 10번 틀리면 모든 대화와 계정이 영구히 지워져요."))
    val typed = newPassword(tr("비밀번호"), !stage.busy)
    ErrorNote(stage.error)
    WideButton(if (stage.busy) tr("가입하는 중") else tr("가입하기"), !stage.busy && typed != null) { onDone(typed!!) }
}

@Composable
fun ChangePasswordPage(view: View, session: Session) = PageFrame(tr("비밀번호 바꾸기"), session::back) { padding ->
    Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
        val busy = view.changingPassword
        val current = remember { TextFieldState() }
        val focus = LocalFocusManager.current
        PasswordField(current, tr("지금 비밀번호"), !busy) { focus.moveFocus(FocusDirection.Down) }
        SuggestedPassword()
        Note(tr("잊으면 되찾을 방법이 없고, 10번 틀리면 모든 대화와 계정이 영구히 지워져요."))
        val next = newPassword(tr("새 비밀번호"), !busy)
        val unchanged = next != null && Passwords.normalize(next) == Passwords.normalize(current.text.toString())
        if (unchanged) ErrorNote(tr("지금 비밀번호와 같아요."))
        Note(tr("바꾸면 대화는 그대로 있고, 예전 비밀번호로는 열 수 없어요."))
        ErrorNote(view.passwordError)
        WideButton(if (busy) tr("바꾸는 중") else tr("바꾸기"), !busy && next != null && !unchanged && current.text.isNotBlank()) {
            session.changePassword(current.text.toString(), next!!)
        }
    }
}

@Composable
private fun SuggestedPassword() {
    // 단어를 종이에 적는 동안 화면이 꺼지면 앱이 끝나고 단어가 바뀐다.
    val screen = LocalView.current
    DisposableEffect(screen) {
        screen.keepScreenOn = true
        onDispose { screen.keepScreenOn = false }
    }
    var suggestion by remember { mutableStateOf(Passwords.suggest(Language.current.words)) }
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(tr("앱이 뽑은 비밀번호"), style = MaterialTheme.typography.labelLarge)
            Text(suggestion, Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.headlineSmall)
            InlineButton(tr("다른 단어 보기")) { suggestion = Passwords.suggest(Language.current.words) }
        }
    }
    Text(tr("이 단어들을 비밀번호로 쓰려면 외운 다음, 띄어쓰기까지 그대로 아래 두 칸에 입력하세요. 앱을 열 때마다 입력하게 돼요. 다른 비밀번호를 직접 정해도 돼요."))
}

/** 새 비밀번호를 두 번 받는다. 쓸 수 있고 둘이 같을 때만 돌려준다. */
@Composable
private fun newPassword(label: String, enabled: Boolean): String? {
    val first = remember { TextFieldState() }
    val second = remember { TextFieldState() }
    val typed = first.text.toString()
    val problem = if (typed.isEmpty()) null else Passwords.check(typed)
    val focus = LocalFocusManager.current
    PasswordField(first, label, enabled) { focus.moveFocus(FocusDirection.Down) }
    ErrorNote(problem?.let(::explain))
    PasswordField(second, tr("한 번 더"), enabled) { focus.clearFocus() }
    val same = Passwords.normalize(typed) == Passwords.normalize(second.text.toString())
    if (problem == null && typed.isNotEmpty() && second.text.length >= typed.length && !same) ErrorNote(tr("두 비밀번호가 달라요."))
    return typed.takeIf { it.isNotEmpty() && problem == null && same }
}

private fun explain(problem: Passwords.Problem) = when (problem) {
    Passwords.Problem.TOO_SHORT -> tr("{0}자 이상이어야 해요.", Passwords.MIN_LENGTH)
    Passwords.Problem.DIGITS_ONLY -> tr("숫자만으로는 정할 수 없어요.")
    Passwords.Problem.REPEATED -> tr("같은 글자가 너무 많아요.")
    Passwords.Problem.TOO_FEW_WORDS -> tr("서로 다른 단어가 {0}개 이상이어야 해요.", Passwords.WORDS)
    Passwords.Problem.COMMON -> tr("널리 알려진 비밀번호예요.")
}

@Composable
fun LockedPage(stage: Stage.Locked, onPassword: (String) -> Unit) = FocusPage(tr("잠겨 있어요")) {
    val password = remember { TextFieldState() }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(stage.waitUntil) {
        while (now < stage.waitUntil) {
            now = SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    val left = (stage.waitUntil - now + 999) / 1000
    val ready = !stage.busy && left <= 0 && password.text.isNotBlank()
    PasswordField(password, tr("비밀번호"), !stage.busy) { if (ready) onPassword(password.text.toString()) }
    ErrorNote(stage.error)
    if (left > 0) Note(tr("{0} 뒤에 다시 시도할 수 있어요.", duration(left)))
    WideButton(if (stage.busy) tr("여는 중") else tr("열기"), ready) { onPassword(password.text.toString()) }
}

/** 앱을 켤 때마다 묻는다. 허락한 것을 저장하지 않으므로 다른 사람이 몰래 루팅해도 다음에 켤 때 드러난다. */
@Composable
fun RootedPage(onAccept: () -> Unit, onQuit: () -> Unit) = FocusPage(tr("이 폰은 안전하지 않을 수 있어요")) {
    Text(tr("이 폰은 루팅됐거나 부트로더가 풀린 것 같아요. 다른 프로그램이 이 앱의 대화와 열쇠를 읽을 수 있어요."))
    Note(tr("직접 한 일이 아니라면 열지 말고 폰을 점검해 주세요."))
    WideButton(tr("앱 종료"), onClick = onQuit)
    InlineButton(tr("위험을 알고 열기"), danger = true, onClick = onAccept)
}

@Composable
fun DebuggingPage(onSettings: () -> Unit) = FocusPage(tr("USB 디버깅을 꺼 주세요")) {
    Text(tr("USB 디버깅이 켜져 있으면 연결된 컴퓨터가 화면의 대화를 읽거나 폰을 대신 누를 수 있어요. 그래서 꺼야 앱을 열 수 있어요."))
    Note(tr("무선 디버깅도 꺼 주세요. 새 메시지 알림은 그대로 와요."))
    WideButton(tr("개발자 옵션 열기"), onClick = onSettings)
}

private fun duration(seconds: Long) = if (seconds >= 60) tr("{0}분 {1}초", seconds / 60, seconds % 60) else tr("{0}초", seconds)

@Composable
fun DestroyedPage(onStartOver: () -> Unit) = FocusPage(tr("모두 지웠어요")) {
    Text(tr("비밀번호를 10번 틀려서 이 계정의 열쇠와 대화를 서버와 이 폰에서 영구히 지웠어요. 맞는 비밀번호로도 되돌릴 수 없어요."))
    Note(tr("다시 쓰려면 새 서버 초대를 받아 가입하고, 상대와도 다시 연결해야 해요."))
    WideButton(tr("새로 가입하기"), onClick = onStartOver)
}

@Composable
fun NotNowPage(reason: String, onRetry: () -> Unit) = FocusPage(tr("지금은 열 수 없어요")) {
    Text(reason)
    WideButton(tr("다시 시도"), onClick = onRetry)
}

@Composable
fun UnusablePage(reason: String, onWipe: () -> Unit) = FocusPage(tr("열 수 없어요")) {
    var asking by remember { mutableStateOf(false) }
    Text(reason)
    Note(tr("이 폰의 데이터는 아직 지우지 않았어요."))
    InlineButton(tr("이 폰의 데이터 지우기"), danger = true) { asking = true }
    if (asking) {
        Confirm(tr("이 폰의 데이터를 지울까요?"), tr("이 폰에 있는 열쇠와 연락처를 지워요. 되돌릴 수 없고, 서버가 정상으로 돌아와도 이전 대화는 열 수 없어요."), tr("지우기"), { asking = false }, onWipe)
    }
}

@Composable
private fun PasswordField(state: TextFieldState, label: String, enabled: Boolean, onDone: () -> Unit) {
    var visible by remember { mutableStateOf(false) }
    PrivateTyping(state, secret = true, onDone = onDone) {
        OutlinedSecureTextField(
            state, it.fillMaxWidth(), enabled = enabled, label = { Text(label) },
            textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
            trailingIcon = { TextButton({ visible = !visible }) { Text(if (visible) tr("숨기기") else tr("보기")) } },
            onKeyboardAction = { onDone() },
        )
    }
}

/** 입력하던 단어를 이어 줄 후보. 치던 글이 그대로 보이므로 비밀번호에는 쓰지 않는다. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WordChips(state: TextFieldState) {
    val text = state.text.toString()
    val words = remember(text) { Passwords.complete(text) }
    if (words.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (word in words) {
            SuggestionChip({ state.setTextAndPlaceCursorAtEnd(text.dropLast(text.substringAfterLast(' ').length) + word + " ") }, { Text(word) })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LanguageChoice(onChoose: (Language) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    for (language in Language.entries) FilterChip(language == Language.current, { onChoose(language) }, { Text(language.label) })
}
