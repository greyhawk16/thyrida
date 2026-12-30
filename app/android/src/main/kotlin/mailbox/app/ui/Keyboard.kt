package mailbox.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.inputText
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mailbox.app.Language
import mailbox.app.tr
import mailbox.core.Hangul

/**
 * 앱 안의 키보드. 폰의 키보드 앱으로 친 글은 이 앱이 끝난 뒤에도 그 앱의 메모리에 남고, 이 앱이 지울 수 없다.
 * 글자를 추천하거나 배우지 않고, 누른 글자를 따로 크게 보여 주지도 않는다.
 */
class KeyboardHost {
    /** 지금 글을 받는 칸. 없으면 키보드를 감춘다. */
    internal var target by mutableStateOf<Target?>(null)
    internal var layer by mutableStateOf(Layer.HANGUL)
        private set
    internal var shift by mutableStateOf(false)

    /** 기호에서 돌아갈 글자판. */
    internal var letters by mutableStateOf(Layer.HANGUL)
        private set

    /** 마지막에 낱자를 친 자리. 커서를 옮겼으면 앞 글자와 이어 붙이지 않는다. */
    private var composing: Pair<TextFieldState, Int>? = null

    internal class Target(val state: TextFieldState, val limit: Int, val multiline: Boolean, val onDone: () -> Unit)

    /** 지금 글자판의 글쇠. */
    internal val rows get() = if (shift) layer.shifted else layer.rows

    internal fun show(next: Layer) {
        layer = next
        if (next != Layer.SYMBOLS) letters = next
        shift = false
    }

    /** 빨리 치면 윗글자나 글자판이 바뀐 화면을 그리기 전에 다음 글쇠를 누르므로, 그려진 글자가 아니라 자리로 넣는다. */
    internal fun type(row: Int, at: Int) {
        rows[row].getOrNull(at)?.let(::type)
    }

    internal fun type(c: Char) {
        val state = target?.state ?: return
        val limit = target!!.limit
        state.edit {
            val from = selection.min
            val joins = selection.collapsed && from > 0 && composing == state to from && Hangul.isJamo(c)
            val start = if (joins) from - 1 else from
            val text = if (joins) Hangul.add(charAt(start), c) else c.toString()
            if (length - (selection.max - start) + text.length > limit) return@edit
            replace(start, selection.max, text)
            selection = TextRange(start + text.length)
            composing = if (Hangul.isJamo(c)) state to start + text.length else null
        }
        shift = false
    }

    /** 보내기를 눌렀다. 보낸 글의 끝 글자에 다음 낱자를 이어 붙이지 않는다. 붙으면 답이 왔을 때 보낸 글을 가려낼 수 없다. */
    internal fun pressedSend(state: TextFieldState) {
        if (composing?.first === state) composing = null
    }

    /** 보낸 글을 칸에서 지우고, 낱자를 이어 붙일 자리도 지운 만큼 당긴다. 화면 스레드에서 부른다. */
    internal fun clearSent(state: TextFieldState, sent: String) {
        val before = state.text.length
        state.clearSent(sent)
        val cut = before - state.text.length
        val (at, where) = composing ?: return
        if (at === state && cut > 0) composing = if (where > cut) state to where - cut else null
    }

    internal fun erase() {
        val state = target?.state ?: return
        state.edit {
            val to = selection.max
            if (!selection.collapsed) {
                replace(selection.min, to, "")
                composing = null
            } else if (to > 0) {
                val left = if (composing == state to to) Hangul.remove(charAt(to - 1)) else ""
                // 이모지처럼 두 칸을 쓰는 글자는 한 번에 지운다.
                val from = if (to > 1 && charAt(to - 1).isLowSurrogate()) to - 2 else to - 1
                replace(from, to, left)
                selection = TextRange(from + left.length)
                composing = if (left.isEmpty()) null else state to from + left.length
            }
        }
    }
}

internal enum class Layer(val rows: List<String>, val shifted: List<String>) {
    HANGUL(listOf("ㅂㅈㄷㄱㅅㅛㅕㅑㅐㅔ", "ㅁㄴㅇㄹㅎㅗㅓㅏㅣ", "ㅋㅌㅊㅍㅠㅜㅡ"), listOf("ㅃㅉㄸㄲㅆㅛㅕㅑㅒㅖ", "ㅁㄴㅇㄹㅎㅗㅓㅏㅣ", "ㅋㅌㅊㅍㅠㅜㅡ")),
    LATIN(listOf("qwertyuiop", "asdfghjkl", "zxcvbnm"), listOf("QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM")),
    SYMBOLS(listOf("1234567890", "@#%&*-+=/\"", "!~':;()"), listOf("1234567890", "₩$€^<>[]{}", "_\\|`·…♡")),
}

private val LocalKeyboard = staticCompositionLocalOf { KeyboardHost() }

/** 글을 보내는 칸이 보내기를 누른 때와 답이 온 때를 키보드에 알린다. */
class Sending internal constructor(private val host: KeyboardHost, private val scope: CoroutineScope, private val state: TextFieldState) {
    fun pressed() = host.pressedSend(state)

    /** 답은 다른 스레드에서 온다. 칸은 글쇠와 같은 화면 스레드에서만 고친다. [then]은 지운 다음에 부른다. */
    fun stored(sent: String, then: () -> Unit) {
        scope.launch {
            host.clearSent(state, sent)
            then()
        }
    }
}

@Composable
fun rememberSending(state: TextFieldState): Sending {
    val host = LocalKeyboard.current
    val scope = rememberCoroutineScope()
    return remember(host, scope, state) { Sending(host, scope, state) }
}

/** 글을 치는 칸이 있는 화면을 감싼다. 칸을 누르면 아래에 키보드가 나온다. */
@Composable
fun KeyboardArea(content: @Composable () -> Unit) {
    val host = remember { KeyboardHost() }
    val focus = LocalFocusManager.current
    CompositionLocalProvider(LocalKeyboard provides host) {
        Column {
            val open = host.target != null
            Box(Modifier.weight(1f).then(if (open) Modifier.consumeWindowInsets(WindowInsets.navigationBars) else Modifier)) {
                content()
                // 열 때 등록해야 화면의 뒤로 가기보다 먼저 불린다.
                if (open) BackHandler { focus.clearFocus() }
            }
            host.target?.let { Keyboard(host, it) }
        }
    }
}

/**
 * [field]에 치는 글을 앱 안의 키보드로 받고, 폰의 키보드 앱은 부르지 않는다.
 * [field]는 받은 Modifier를 글 칸에 붙여야 한다. [system]이면 폰의 키보드를 쓴다.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun PrivateTyping(
    state: TextFieldState,
    limit: Int = Int.MAX_VALUE,
    multiline: Boolean = false,
    latin: Boolean = false,
    system: Boolean = false,
    secret: Boolean = false,
    onDone: (() -> Unit)? = null,
    field: @Composable (Modifier) -> Unit,
) {
    if (system) return field(Modifier.hidden(null))
    val host = LocalKeyboard.current
    val focus = LocalFocusManager.current
    val done by rememberUpdatedState(onDone ?: { focus.clearFocus() })
    val mine = remember(state, limit, multiline) { KeyboardHost.Target(state, limit, multiline) { done() } }
    DisposableEffect(mine) { onDispose { if (host.target === mine) host.target = null } }
    InterceptPlatformTextInput({ _, _ -> awaitCancellation() }) {
        field(
            Modifier.hidden(state.takeIf { secret }).onFocusChanged {
                if (it.isFocused) {
                    host.show(if (latin || Language.current != Language.KOREAN) Layer.LATIN else Layer.HANGUL)
                    host.target = mine
                } else if (host.target === mine) {
                    host.target = null
                }
            },
        )
    }
}

/**
 * 치는 글을 다른 프로세스에 넘기지 않는다. Compose는 화면의 설정과 상관없이 글 칸이 바뀔 때마다 자동 완성 기능에 알리고,
 * 그 글은 이 앱이 끝난 뒤에도 system_server에 남는다. [secret]은 접근성 정보에도 가려서 내보낸다.
 */
private fun Modifier.hidden(secret: TextFieldState?) = semantics {
    contentDataType = ContentDataType.None
    if (secret != null) {
        val masked = AnnotatedString("•".repeat(secret.text.length))
        inputText = masked
        editableText = masked
    }
}

/**
 * 쓸어서 홈으로 가는 폰은 화면 맨 아래 32dp쯤에서 시작한 터치를 기다렸다가, 바로 다음에 위쪽을 누르면 쓸어 올린 것으로 보고 가져간다.
 * 폰이 알려 주는 영역은 그보다 좁거나 0이라, 맨 아랫줄이 겹치지 않게 직접 띄운다. 아래에 버튼이 있는 폰은 띄우지 않는다.
 */
@Composable
private fun gestureGap(): Dp {
    val density = LocalDensity.current
    if (WindowInsets.tappableElement.getBottom(density) > 0) return 0.dp
    return (GESTURE_ZONE - with(density) { WindowInsets.navigationBars.getBottom(density).toDp() }).coerceAtLeast(0.dp)
}

private val GESTURE_ZONE = 36.dp

@Composable
private fun Keyboard(host: KeyboardHost, target: KeyboardHost.Target) = Column(
    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.secondaryContainer).navigationBarsPadding().padding(bottom = gestureGap())
        .padding(horizontal = 4.dp, vertical = 6.dp),
    Arrangement.spacedBy(6.dp),
) {
    val rows = host.rows
    KeyRow {
        rows[0].forEachIndexed { at, c -> Key("$c") { host.type(0, at) } }
    }
    KeyRow(inset = rows[1].length < 10) {
        rows[1].forEachIndexed { at, c -> Key("$c") { host.type(1, at) } }
    }
    KeyRow {
        Key(if (host.layer == Layer.SYMBOLS) (if (host.shift) "2/2" else "1/2") else "⇧", 1.5f, tr("윗글자"), strong = host.shift) { host.shift = !host.shift }
        rows[2].forEachIndexed { at, c -> Key("$c") { host.type(2, at) } }
        Key("⌫", 1.5f, tr("지우기"), repeats = true) { host.erase() }
    }
    KeyRow {
        val symbols = host.layer == Layer.SYMBOLS
        Key(if (!symbols) "!12" else if (host.letters == Layer.LATIN) "ABC" else "가", 1.5f, tr("기호와 숫자")) {
            host.show(if (host.layer == Layer.SYMBOLS) host.letters else Layer.SYMBOLS)
        }
        Key("한/영", 1.5f) {
            host.show(if (host.layer == Layer.SYMBOLS) host.letters else if (host.layer == Layer.HANGUL) Layer.LATIN else Layer.HANGUL)
        }
        Key(",") { host.type(',') }
        Key(tr("띄어쓰기"), 3f) { host.type(' ') }
        Key(".") { host.type('.') }
        Key("?") { host.type('?') }
        if (target.multiline) Key(tr("줄바꿈"), 1.5f) { host.type('\n') } else Key(tr("완료"), 1.5f) { target.onDone() }
    }
}

@Composable
private fun KeyRow(inset: Boolean = false, keys: @Composable RowScope.() -> Unit) =
    Row(Modifier.fillMaxWidth().padding(horizontal = if (inset) 16.dp else 0.dp), Arrangement.spacedBy(4.dp), content = keys)

@Composable
private fun RowScope.Key(
    label: String,
    weight: Float = 1f,
    description: String = label,
    strong: Boolean = false,
    repeats: Boolean = false,
    onPress: () -> Unit,
) {
    val press by rememberUpdatedState(onPress)
    val scope = rememberCoroutineScope()
    var down by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.weight(weight).height(46.dp).clip(RoundedCornerShape(8.dp))
            .background(if (down || strong) colors.primaryContainer else colors.surface)
            .semantics {
                role = Role.Button
                contentDescription = description
                onClick { press(); true }
            }
            // 빨리 치면 앞 손가락을 떼기 전에 다음 글자를 누르므로, 누르는 순간에 넣는다.
            .pointerInput(repeats) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    down = true
                    press()
                    val holding = if (!repeats) null else scope.launch {
                        delay(400)
                        while (true) {
                            press()
                            delay(50)
                        }
                    }
                    waitForUpOrCancellation()
                    holding?.cancel()
                    down = false
                }
            },
        Alignment.Center,
    ) { Text(label, color = colors.onSurface, style = if (label.length > 1) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleMedium, maxLines = 1) }
}
