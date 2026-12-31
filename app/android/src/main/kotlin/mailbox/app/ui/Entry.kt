package mailbox.app.ui

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import mailbox.app.Language
import mailbox.app.PasswordKeys
import mailbox.app.Session
import mailbox.app.Stage
import mailbox.app.View
import mailbox.app.tr
import mailbox.core.Hangul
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
        PrivateTyping(code, latin = true, mixEach = true) {
            OutlinedTextField(code, it.fillMaxWidth(), label = { Text(tr("초대 코드")) }, lineLimits = TextFieldLineLimits.SingleLine)
        }
        Note(tr("이 코드를 폰에 남기지 않으려면 자판 섞기를 켜세요."))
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
        PrivateTyping(text, mixEach = true) {
            OutlinedTextField(text, it.fillMaxWidth(), enabled = !busy, label = { Text(tr("문구 ({0}/{1})", words.size, ServerPhrase.WORDS)) })
        }
        WordChips(text)
        if (!busy) PastePhrase(text)
        MixHint()
    }
    if (words.size >= ServerPhrase.WORDS && phrase == null) ErrorNote(tr("맞지 않는 단어가 있어요. 불러 준 사람에게 다시 확인해 주세요."))
    WideButton(if (busy) tr("서버를 찾는 중") else tr("이 문구로 가입하기"), phrase != null && !busy) { onPhrase(phrase!!) }
}

@Composable
fun NewPasswordPage(stage: Stage.NewPassword, onMixKeys: (Boolean) -> Unit, onDone: (CharArray) -> Unit) = FocusPage(tr("비밀번호를 정해 주세요")) {
    if (stage.invite == null) Note(tr("가입하다가 연결이 끊겼어요. 비밀번호를 다시 정하면 이어서 가입해요."))
    val digits = suggestedPassword()
    Note(tr("잊으면 되찾을 방법이 없고, 10번 틀리면 모든 대화와 계정이 영구히 지워져요."))
    val typed = newPassword(tr("비밀번호"), !stage.busy, digits)
    // 누르는 즉시 위의 두 칸에 적용된다.
    PasswordKeysChoice(onMixKeys)
    ErrorNote(stage.error)
    val busy = if (stage.busy) tr("가입하는 중") else null
    SubmitPassword(busy ?: tr("가입하기"), busy ?: tr("문질러서 정하기"), !stage.busy && typed.filled, typed.first, typed.second) {
        // 가입하다 연결이 끊기면 같은 비밀번호로 다시 누를 수 있게 두 칸을 그대로 둔다. 가입이 끝나 이 화면이 사라질 때 덮는다.
        if (typed.check()) onDone(typed.first.copy())
    }
}

@Composable
fun ChangePasswordPage(view: View, session: Session) = PageFrame(tr("비밀번호 바꾸기"), session::back) { padding ->
    Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(24.dp), Arrangement.spacedBy(16.dp)) {
        val busy = view.changingPassword
        val current = remember { Secret() }
        val focus = LocalFocusManager.current
        PasswordField(current, tr("지금 비밀번호"), !busy, digits = PasswordKeys.digits) { focus.moveFocus(FocusDirection.Down) }
        val digits = suggestedPassword()
        Note(tr("잊으면 되찾을 방법이 없고, 10번 틀리면 모든 대화와 계정이 영구히 지워져요."))
        val next = newPassword(tr("새 비밀번호"), !busy, digits)
        // 글쇠마다 견주지 않는다. 견줄 때마다 문자열이 생긴다. 단추를 누를 때 한 번 본다.
        var unchanged by remember { mutableStateOf(false) }
        LaunchedEffect(current.length, next.first.length) { unchanged = false }
        if (unchanged) ErrorNote(tr("지금 비밀번호와 같아요."))
        Note(tr("바꾸면 대화는 그대로 있고, 예전 비밀번호로는 열 수 없어요."))
        ErrorNote(view.passwordError)
        val changing = if (busy) tr("바꾸는 중") else null
        SubmitPassword(changing ?: tr("바꾸기"), changing ?: tr("문질러서 바꾸기"), !busy && next.filled && !current.blank, current, next.first, next.second) {
            if (next.check()) {
                unchanged = same(current, next.first)
                // 지금 비밀번호가 틀리면 그 칸만 빈다. 새 비밀번호 두 칸은 바꾸고 나서 이 화면이 사라질 때 덮는다.
                // 섞인 자판에서 새 비밀번호를 두 번 다시 치게 하지 않는다.
                if (!unchanged) session.changePassword(current.take(), next.first.copy())
            }
        }
    }
}

/**
 * 앱이 뽑은 비밀번호를 보여 준다. 단어로 받을지 숫자로 받을지 고르게 하고, 숫자를 골랐으면 true를 돌려준다.
 * 그러면 아래의 두 칸이 숫자판으로 열린다.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun suggestedPassword(): Boolean {
    // 단어를 종이에 적는 동안 화면이 꺼지면 앱이 끝나고 단어가 바뀐다.
    val screen = LocalView.current
    DisposableEffect(screen) {
        screen.keepScreenOn = true
        onDispose { screen.keepScreenOn = false }
    }
    var digits by remember { mutableStateOf(false) }
    // 숫자를 보다가 돌아와도 외우던 단어가 그대로 있게, 숫자를 고르기 전에 뽑아 둔다.
    var suggestion by remember { mutableStateOf(Passwords.suggest(Language.current.words)) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(!digits, { digits = false }, { Text(tr("단어로")) })
        FilterChip(digits, { digits = true }, { Text(tr("숫자로")) })
    }
    if (digits) {
        SuggestedDigits()
        return true
    }
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(tr("앱이 뽑은 비밀번호"), style = MaterialTheme.typography.labelLarge)
            Text(suggestion, Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.headlineSmall)
            InlineButton(tr("다른 단어 보기")) { suggestion = Passwords.suggest(Language.current.words) }
        }
    }
    Text(tr("이 단어들을 비밀번호로 쓰려면 외운 다음, 띄어쓰기까지 그대로 아래 두 칸에 입력하세요. 앱을 열 때마다 입력하게 돼요. 다른 비밀번호를 직접 정해도 돼요."))
    // 비밀번호 자판은 띄어쓰기 뒤에만 판을 바꾼다. 띄어쓰기 없는 비밀번호는 통째로 한 판에서 쳐진다.
    Note(tr("직접 정할 때는 띄어쓰기를 넣어야 자판 섞기가 제대로 들어요. 제안된 단어를 쓰면 돼요."))
    return false
}

/** 앱이 뽑은 숫자. 자릿수는 사용자가 고르고, 처음에는 가장 긴 [Passwords.SUGGESTED_DIGITS]자리다. */
@Composable
private fun SuggestedDigits() {
    var length by remember { mutableStateOf(Passwords.SUGGESTED_DIGITS) }
    var suggestion by remember { mutableStateOf(Passwords.suggestDigits(length)) }
    fun draw(next: Int) {
        length = next
        suggestion = Passwords.suggestDigits(next)
    }
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(tr("앱이 뽑은 비밀번호"), style = MaterialTheme.typography.labelLarge)
            // 읽기 쉽게 네 자리씩 띄어 보여 준다. 띄어쓰기는 비밀번호에 들어가지 않는다.
            Text(suggestion.chunked(4).joinToString(" "), Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ draw(length - 1) }, enabled = length > Passwords.MIN_DIGITS) { Text(tr("짧게")) }
                Text(tr("{0}자리", length))
                TextButton({ draw(length + 1) }, enabled = length < Passwords.SUGGESTED_DIGITS) { Text(tr("길게")) }
            }
            InlineButton(tr("다른 숫자 보기")) { draw(length) }
        }
    }
    Text(tr("이 숫자를 비밀번호로 쓰려면 외운 다음, 띄어쓰기 없이 아래 두 칸에 입력하세요. 앱을 열 때마다 입력하게 돼요. 다른 숫자를 직접 정해도 돼요."))
    Note(tr("숫자 비밀번호는 치기 쉬워요. 짧은 숫자는 폰을 뺏겨 분석당하면 풀릴 수 있어요. 14자리나 단어 4개가 훨씬 강해요."))
    Note(tr("아는 사람이 맞힐 수 있는 숫자(전화번호, 기념일)는 10번 안에 풀려요."))
}

/**
 * 비밀번호 자판을 섞을지 고른다. 가입하며 비밀번호를 정하는 화면과 설정에 둔다.
 * 섞인 자판은 치기 힘들고, 틀리면 10번 가운데 하나를 쓴다. 끄면 누른 자리가 곧 글자다. 사용자가 고른다.
 */
@Composable
fun PasswordKeysChoice(onChange: (Boolean) -> Unit) =
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr("비밀번호 자판 섞기"), style = MaterialTheme.typography.titleMedium)
            Note(tr("켜면 글자 자리가 바뀌어 치기 느려져요. 끄면 누른 자리가 폰에 남아 비밀번호가 드러날 수 있어요. 문질러서 열기는 이것을 줄일 뿐이에요. 비밀번호의 숫자는 이 설정과 상관없이 늘 섞여요."))
        }
        // 화면을 읽어 주는 기능이 어느 스위치인지 말하게 한다.
        val title = tr("비밀번호 자판 섞기")
        Switch(PasswordKeys.mixed, onChange, Modifier.semantics { contentDescription = title })
    }

/** 새 비밀번호를 받는 두 칸과 마지막으로 검사한 결과. */
private class NewPassword {
    val first = Secret()
    val second = Secret()
    var problem by mutableStateOf<Passwords.Problem?>(null)
    var differ by mutableStateOf(false)

    val filled get() = first.length > 0 && second.length > 0

    /** 첫 칸을 떠날 때. */
    fun checkFirst() {
        problem = if (first.length == 0) null else first.read(Passwords::check)
    }

    /** 둘째 칸을 떠날 때. 첫 칸이 쓸 수 없는 비밀번호면 그것부터 고쳐야 하므로 견주지 않는다. */
    fun checkSecond() {
        differ = problem == null && filled && !same(first, second)
    }

    /** 단추를 누를 때. 쓸 수 있고 둘이 같으면 true. */
    fun check(): Boolean {
        checkFirst()
        checkSecond()
        return filled && problem == null && !differ
    }
}

/** 문자열이 있어야 하는 검사에 쓴다. 문자열은 덮을 수 없으므로 글쇠마다 부르지 않는다. */
private fun <T> Secret.read(use: (String) -> T): T {
    val chars = copy()
    try {
        return use(String(chars))
    } finally {
        chars.fill(Hangul.NONE)
    }
}

/** 정규화한 뒤에 견준다. 날 배열로 견주면 앞뒤 공백에서 판정이 달라진다. */
private fun same(a: Secret, b: Secret): Boolean = a.read(Passwords::normalize) == b.read(Passwords::normalize)

/**
 * 새 비밀번호를 두 번 받는다. 쓸 수 있는지와 둘이 같은지는 칸을 떠날 때와 단추를 누를 때만 본다([NewPassword.check]).
 * 글쇠마다 보면 그때마다 그때까지 친 글이 문자열로 생긴다.
 */
@Composable
private fun newPassword(label: String, enabled: Boolean, digits: Boolean): NewPassword {
    val typed = remember { NewPassword() }
    val focus = LocalFocusManager.current
    // 고쳐 치기 시작하면 지난 검사의 결과를 거둔다.
    LaunchedEffect(typed.first.length) { typed.problem = null }
    LaunchedEffect(typed.first.length, typed.second.length) { typed.differ = false }
    PasswordField(typed.first, label, enabled, typed::checkFirst, digits) { focus.moveFocus(FocusDirection.Down) }
    ErrorNote(typed.problem?.let(::explain))
    PasswordField(typed.second, tr("한 번 더"), enabled, typed::checkSecond, digits) { focus.clearFocus() }
    if (typed.differ) ErrorNote(tr("두 비밀번호가 달라요."))
    return typed
}

private fun explain(problem: Passwords.Problem) = when (problem) {
    Passwords.Problem.TOO_SHORT -> tr("{0}자 이상이어야 해요.", Passwords.MIN_LENGTH)
    Passwords.Problem.DIGITS_ONLY -> tr("숫자 비밀번호에는 띄어쓰기를 넣을 수 없어요.")
    Passwords.Problem.TOO_FEW_DIGITS -> tr("숫자만이면 {0}자리 이상이어야 해요.", Passwords.MIN_DIGITS)
    Passwords.Problem.FEW_DIFFERENT_DIGITS -> tr("서로 다른 숫자가 4개 이상 들어 있어야 해요.")
    Passwords.Problem.GUESSABLE_DIGITS -> tr("맞히기 쉬운 숫자예요. 차례로 이어지거나 같은 토막이 되풀이돼요.")
    Passwords.Problem.DATE_DIGITS -> tr("날짜로 읽히는 숫자예요. 생일이나 기념일은 아는 사람이 맞히기 쉬워요.")
    Passwords.Problem.COMMON_DIGITS -> tr("많은 사람이 쓰는 숫자예요.")
    Passwords.Problem.REPEATED -> tr("같은 글자가 너무 많아요.")
    Passwords.Problem.TOO_FEW_WORDS -> tr("서로 다른 단어가 {0}개 이상이어야 해요.", Passwords.WORDS)
    Passwords.Problem.COMMON -> tr("널리 알려진 비밀번호예요.")
}

@Composable
fun LockedPage(stage: Stage.Locked, onPassword: (CharArray) -> Unit) = FocusPage(tr("잠겨 있어요")) {
    val password = remember { Secret() }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(stage.waitUntil) {
        while (now < stage.waitUntil) {
            now = SystemClock.elapsedRealtime()
            delay(500)
        }
    }
    val left = (stage.waitUntil - now + 999) / 1000
    val ready = !stage.busy && left <= 0 && !password.blank
    // 넘기면 칸이 빈다. 틀렸으면 처음부터 다시 친다.
    // 다시 그려지기 전에 두 번 눌리면 둘째에는 칸이 비어 있다. 누른 때의 칸을 본다.
    val open = { if (ready && !password.blank) onPassword(password.take()) }
    // 문질러야 넘기는 동안에는 자판의 완료와 밖의 키보드의 엔터가 넘기지 않고 자판만 닫는다. 넘기면 문지르기를 건너뛰게 된다.
    val focus = LocalFocusManager.current
    PasswordField(password, tr("비밀번호"), !stage.busy, digits = PasswordKeys.digits, onDone = if (rubbing()) ({ focus.clearFocus() }) else open)
    ErrorNote(stage.error)
    if (left > 0) Note(tr("{0} 뒤에 다시 시도할 수 있어요.", duration(left)))
    val opening = if (stage.busy) tr("여는 중") else null
    SubmitPassword(opening ?: tr("열기"), opening ?: tr("문질러서 열기"), ready, password, onSubmit = open)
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

/**
 * 비밀번호 칸. 글 칸에는 점만 있고 글자는 [secret]에 있다. [onLeave]는 칸을 떠날 때 부른다. [digits]이면 자판이 숫자판으로 열린다.
 * 화면에서 사라지면 넘기지 않은 글자를 덮는다.
 */
@Composable
internal fun PasswordField(secret: Secret, label: String, enabled: Boolean, onLeave: () -> Unit = {}, digits: Boolean = false, onDone: () -> Unit) {
    var visible by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    DisposableEffect(secret) { onDispose { secret.clear() } }
    PrivateTyping(secret.dots, secret = secret, digits = digits, onDone = onDone) {
        OutlinedTextField(
            secret.dots,
            it.fillMaxWidth().onFocusChanged { now ->
                if (focused && !now.isFocused) onLeave()
                focused = now.isFocused
            },
            enabled = enabled, label = { Text(label) },
            // 커서를 옮기거나 선택하는 것도 사용자의 변경이어서 여기서 버려진다. 점만 있는 칸은 끝에만 넣고 끝에서만 지운다.
            inputTransformation = secret.guard,
            outputTransformation = if (visible) secret.reveal else null,
            lineLimits = TextFieldLineLimits.SingleLine,
            trailingIcon = { TextButton({ visible = !visible }) { Text(if (visible) tr("숨기기") else tr("보기")) } },
            supportingText = { Text(tr("보기를 누르면 비밀번호가 메모리에 더 오래 남을 수 있어요.")) },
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
