package mailbox.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.delete
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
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
import mailbox.app.PasswordKeys
import mailbox.app.tr
import mailbox.core.Hangul
import java.security.SecureRandom

/**
 * 앱 안의 키보드. 폰의 키보드 앱으로 친 글은 이 앱이 끝난 뒤에도 그 앱의 메모리에 남고, 이 앱이 지울 수 없다.
 * 글자를 추천하거나 배우지 않고, 누른 글자를 따로 크게 보여 주지도 않는다.
 */
class KeyboardHost {
    /** 지금 글을 받는 칸. 없으면 키보드를 감춘다. */
    internal var target by mutableStateOf<Target?>(null)
        private set
    internal var layer by mutableStateOf(Layer.HANGUL)
        private set
    internal var shift by mutableStateOf(false)

    /** 기호에서 돌아갈 글자판. */
    internal var letters by mutableStateOf(Layer.HANGUL)
        private set

    /** 마지막에 낱자를 친 자리. 커서를 옮겼으면 앞 글자와 이어 붙이지 않는다. */
    private var composing: Pair<TextFieldState, Int>? = null

    /**
     * 자판 섞기. Android는 누른 화면 좌표를 앱 밖의 메모리에 남기고 앱은 그것을 지울 수 없다.
     * 글쇠의 자리가 늘 같으면 그 좌표가 곧 친 글이므로 글쇠의 자리를 섞는다. 언제 다시 섞는지는 칸이 정한다([each]).
     * 켠 상태는 어디에도 적지 않는다. 칸을 옮기거나 키보드를 닫으면 꺼진다.
     */
    internal var mixed by mutableStateOf(false)
        private set

    /** 판이 바뀔 때마다 는다. 글쇠는 그려질 때의 값을 들고 있다가 누를 때 넘긴다. */
    internal var board by mutableStateOf(0)
        private set

    /** 비밀번호 칸에 글자가 들어갈 때마다 는다. 화면이 이것을 보고 자판의 바탕을 잠깐 바꾼다. 버려진 누름에는 늘지 않는다. */
    internal var entered by mutableStateOf(0)
        private set

    /** 섞은 직후에는 잠깐 글쇠를 받지 않는다. 같은 글자를 두 번 치려고 같은 자리를 이어 누르면 다른 글자가 들어가기 때문이다. */
    internal var resting by mutableStateOf(false)
        private set

    /** 사용자가 글을 치거나, 지우거나, 자판 섞기를 켜고 끄거나, 칸을 옮길 때마다 는다. 보내기를 누른 뒤에 그런 일이 있었는지 본다. */
    internal var touched = 0
        private set

    /** 글자판마다의 지금 판. 자리마다 어느 글쇠가 오는지 적는다. 지난 판은 두지 않고 이 배열에 덮어쓴다. */
    private val orders = Layer.entries.map { IntArray(it.cells.length) }
    private val random = SecureRandom()

    /**
     * 비밀번호 칸의 숫자 글쇠는 설정의 스위치와 상관없이 늘 섞는다. 숫자는 글쇠가 열 개뿐이라 자리가 곧 값이고,
     * 숫자만으로 된 비밀번호는 좌표 몇 개로 다 드러난다. 스위치가 꺼져 있을 때 쓰는 판이 이 둘이다.
     * 앞의 것은 숫자판, 뒤의 것은 기호판 첫 줄이다. 열 때, 칸이 바뀌거나 비워질 때에만 새로 섞고 판을 오가는 것으로는 바꾸지 않는다.
     * 어느 판을 먼저 여는지 적어 둔 파일([PasswordKeys.digits])과는 상관없다.
     */
    private val digitOrders = List(2) { IntArray(DIGITS.length) }

    /** 비밀번호 칸인데 판 전체를 섞지 않는 동안. 이때는 숫자 글쇠만 섞여 있다. */
    internal val digitsMixed get() = !mixed && target?.secret != null

    private fun mixDigits() {
        for (order in digitOrders) {
            for (i in order.indices) order[i] = i
            for (i in order.lastIndex downTo 1) {
                val j = random.nextInt(i + 1)
                val kept = order[i]
                order[i] = order[j]
                order[j] = kept
            }
        }
        resting = true
        board++
    }

    private fun digits(pad: Boolean): String {
        val order = digitOrders[if (pad) 0 else 1]
        return String(CharArray(order.size) { DIGITS[order[it]] })
    }

    /**
     * [secret]은 비밀번호 칸이다. 사용자가 설정에서 끄지 않았으면 섞고, 띄어쓰기를 넣은 뒤에 판을 바꾼다. 한 단어는 한 판에서 친다.
     * [each]는 단어 목록에서 뽑은 문구처럼 한 번 섞은 판으로는 지켜지지 않는 값을 넣는 칸이다. 글쇠를 넣을 때마다 다시 섞는다.
     * 나머지 칸은 켤 때 한 번만 섞는다.
     */
    internal class Target(
        val state: TextFieldState,
        val limit: Int,
        val multiline: Boolean,
        val secret: Secret? = null,
        val each: Boolean = false,
        val digits: Boolean = false,
        val onDone: () -> Unit,
    )

    /**
     * 글자나 띄어쓰기를 넣을 때마다 다시 섞는지. 아니면 켤 때 한 번 섞은 판을 켜져 있는 동안 쓴다.
     * 한 번 섞은 판에서는 같은 글자가 늘 같은 자리라, 무작위 값이 아닌 글은 좌표의 무늬로 풀린다.
     */
    internal val each get() = target?.each == true

    /**
     * 글쇠가 자기 줄을 떠나지 않고 줄 안에서만 섞이는지. 대화나 이름처럼 켤 때 한 번 섞는 보통 칸이 그렇다.
     * 판 전체를 섞으면 글쇠마다 서른 자리에서 글자를 찾아야 해서, 실제 폰에서 한글 열 자에 1분이 넘게 걸렸다.
     * 줄 안에서만 섞으면 일곱에서 열 자리에서 찾는다. 대신 누른 자리가 남으면 어느 줄의 글쇠인지는 드러난다.
     * 띄어쓰기는 아랫줄의 제자리에 있다. 글쇠마다 섞는 칸([each])과 비밀번호 칸은 그대로 판 전체를 섞는다([spaceFixed]).
     */
    internal val inRows get() = !each && target?.secret == null

    /**
     * [next]에 글을 받는다. 비밀번호 칸은 사용자가 설정에서 끄지 않았으면 섞고, 나머지 칸은 꺼진 채로 연다.
     * 비밀번호 칸은 열 때마다, 다른 비밀번호 칸으로 옮길 때마다 새 판이다. 틀려서 칸이 비워질 때도 판을 바꾼다.
     */
    internal fun focus(next: Target?) {
        touched++
        target?.secret?.onWipe = null
        target = next
        next?.secret?.onWipe = { if (target === next) mixPassword() }
        if (next?.secret != null) mixPassword() else {
            mix(false)
            digitOrders.forEach { it.fill(0) }
            resting = false
        }
    }

    /** 비밀번호 칸의 새 판. 스위치가 켜져 있으면 판 전체를, 꺼져 있으면 숫자 글쇠만 섞는다. */
    private fun mixPassword() {
        if (PasswordKeys.mixed) mix(true) else {
            mix(false)
            mixDigits()
        }
    }

    /**
     * 비밀번호 자판 섞기를 켜거나 껐다. 비밀번호 칸에 자판이 열려 있으면 바로 따른다.
     * 가입하며 비밀번호를 정하는 화면에서는 스위치를 누르는 즉시 두 칸에 적용된다.
     */
    internal fun passwordKeys(mixed: Boolean) {
        if (target?.secret != null && mixed != this.mixed) mixPassword()
    }

    /** 비밀번호 칸에서는 띄어쓰기를 섞지 않는다. 자리가 바뀌면 찾기 힘들고, 계획의 계산은 처음부터 그 자리가 알려진 것으로 잡았다. */
    internal val spaceFixed get() = target?.secret != null


    /** 비밀번호 칸에서는 자판 위의 단추로 끌 수 없다. 설정에서 끈 사람만 섞지 않는다([PasswordKeys]). */
    internal fun mix(on: Boolean) {
        if (!on && (!mixed || (target?.secret != null && PasswordKeys.mixed))) return
        mixed = on
        if (on) {
            // 글자판마다 판을 하나씩 만든다. 한 번 섞는 칸은 켜져 있는 동안 이 판들을 쓴다.
            Layer.entries.forEach(::shuffle)
            resting = true
        } else {
            orders.forEach { it.fill(0) }
            resting = false
        }
        board++
    }

    /** 사용자가 단추로 켜고 끈다. */
    internal fun switch(on: Boolean) {
        touched++
        mix(on)
    }

    /**
     * 보낸 글이 저장되어 칸이 비워졌을 때 부른다. [mark]는 보내기를 누를 때의 [touched]다.
     * 그 뒤에 사용자가 다시 켰거나 새로 치기 시작했으면 건드리지 않는다. 보내지 못해 글이 남았을 때는 부르지 않으므로 켜진 채다.
     */
    internal fun sent(mark: Int) {
        if (mark == touched) mix(false)
    }

    /**
     * [row]째 줄의 글쇠가 섞은 직후라 잠깐 눌리지 않는지. 판 전체를 섞었으면 모든 줄이고,
     * 숫자만 섞었으면 숫자가 있는 줄(숫자판의 줄들, 기호판의 첫 줄)뿐이다. 제자리인 글자는 바로 받는다.
     */
    internal fun rests(row: Int) = resting && (mixed || (digitsMixed && (layer == Layer.DIGITS || (layer == Layer.SYMBOLS && row == 0))))

    /** 섞은 뒤 [SETTLE]이 지나면 화면이 부른다. */
    internal fun settle(at: Int) {
        if (at == board) resting = false
    }

    private fun shuffle(of: Layer) {
        val order = orders[of.ordinal]
        for (i in order.indices) order[i] = i
        if (inRows) {
            // 줄마다 따로 섞는다. 마지막 칸인 띄어쓰기는 건드리지 않는다.
            var from = 0
            for (row in of.rows) {
                shuffle(order, from, from + row.length)
                from += row.length
            }
        } else {
            // 띄어쓰기는 마지막 칸이다. 비밀번호 칸에서는 그 칸을 빼고 섞는다.
            shuffle(order, 0, if (spaceFixed) order.size - 1 else order.size)
        }
    }

    /** [order]의 [from]부터 [until] 앞까지를 그 안에서만 섞는다. */
    private fun shuffle(order: IntArray, from: Int, until: Int) {
        for (i in until - 1 downTo from + 1) {
            val j = from + random.nextInt(i - from + 1)
            val kept = order[i]
            order[i] = order[j]
            order[j] = kept
        }
    }

    /** 지금 글자판을 다시 섞고, 새 판이 그려질 때까지 잠깐 글쇠를 받지 않는다. */
    private fun reshuffle() {
        shuffle(layer)
        resting = true
        board++
    }

    /**
     * 지금 글자판의 글쇠. 윗글자는 아랫글자와 같은 자리에 온다.
     * 판 전체를 섞는 동안에는 띄어쓰기도 글쇠 하나로 들어 있다. 줄 안에서만 섞으면 줄의 길이가 보통 배열과 같고 띄어쓰기는 들어 있지 않다.
     */
    internal val rows: List<String>
        get() {
            if (!mixed) {
                val plain = if (shift) layer.shifted else layer.rows
                if (target?.secret == null) return plain
                board
                // 숫자만 섞는다. 기호판의 첫 줄은 윗글자에서도 같은 숫자 줄이라 같은 판을 쓴다.
                return when (layer) {
                    Layer.DIGITS -> digits(pad = true).let { listOf(it.substring(0, plain[0].length), it.substring(plain[0].length), "") }
                    Layer.SYMBOLS -> listOf(digits(pad = false)) + plain.drop(1)
                    else -> plain
                }
            }
            board
            val cells = if (shift) layer.shiftedCells else layer.cells
            val order = orders[layer.ordinal]
            if (spaceFixed || inRows) {
                // 띄어쓰기는 아랫줄의 제자리에 있다. 글자 글쇠만 섞어 보통 배열의 줄 길이대로 놓는다.
                val all = String(CharArray(order.size - 1) { cells[order[it]] })
                val first = layer.rows[0].length
                val second = first + layer.rows[1].length
                return listOf(all.substring(0, first), all.substring(first, second), all.substring(second))
            }
            val all = String(CharArray(order.size) { cells[order[it]] })
            return listOf(all.take(WIDE), all.drop(WIDE).take(WIDE), all.drop(2 * WIDE))
        }

    internal fun show(next: Layer) {
        layer = next
        if (next == Layer.HANGUL || next == Layer.LATIN) letters = next
        shift = false
        // 섞는 동안에는 글자판이 바뀌면 글쇠의 그림이 통째로 바뀐다. 옛 그림을 보고 누른 글쇠는 버린다.
        if (mixed) if (each) reshuffle() else board++
        else if (digitsMixed) board++
    }

    /**
     * 빨리 치면 윗글자나 글자판이 바뀐 화면을 그리기 전에 다음 글쇠를 누르므로, 그려진 글자가 아니라 자리로 넣는다.
     * [drawn]은 글쇠가 그려질 때의 판이다. 그 뒤에 판이 바뀌었으면 눌린 자리의 글자가 보인 글자와 다르므로 아무것도 넣지 않는다.
     * 빠진 글자는 칸에서 보이지만 틀린 글자는 보이지 않을 수 있다.
     */
    internal fun type(row: Int, at: Int, drawn: Int = board) {
        if (drawn != board || rests(row)) return
        val c = rows[row].getOrNull(at) ?: return
        type(c)
        if (mixed && each) reshuffle()
    }

    /**
     * 아랫줄의 띄어쓰기 글쇠. 자리가 정해져 있어 판이 바뀐 직후에 눌러도 다른 글자가 들어가지 않으므로 쉬는 동안에도 받는다.
     * 비밀번호 칸은 띄어쓰기 뒤에 세 글자판을 함께 새로 섞는다. 단어 안에서는 판이 그대로라 같은 글자를 이어 쳐도 버려지지 않는다.
     * 글자 수를 세어 섞지는 않는다. 판이 바뀐 횟수가 비밀번호 길이의 단서가 된다.
     */
    internal fun space() {
        type(' ')
        if (mixed && target?.secret != null) mix(true)
    }

    internal fun type(c: Char) {
        val state = target?.state ?: return
        touched++
        val limit = target!!.limit
        val secret = target!!.secret
        // 비밀번호는 글 칸에 넣지 않는다. 글 칸은 글이 바뀔 때마다 그때까지의 글을 새 문자열로 만든다.
        if (secret != null) {
            // 칸이 가득 차서 들어가지 않은 것은 세지 않는다.
            if (secret.type(c)) entered++
        } else state.edit {
            val from = selection.min
            val joins = selection.collapsed && from > 0 && composing == state to from && Hangul.isJamo(c)
            val start = if (joins) from - 1 else from
            val text = if (joins) Hangul.add(charAt(start), c) else c.toString()
            if (length - (selection.max - start) + text.length > limit) return@edit
            replace(start, selection.max, text)
            selection = TextRange(start + text.length)
            composing = if (Hangul.isJamo(c)) state to start + text.length else null
        }
        // 섞는 동안에는 윗글자가 풀려 글쇠의 그림이 바뀔 때도 판 번호를 올린다. 옛 그림을 보고 누른 글쇠가 아랫글자를 넣지 않게 한다.
        if (shift && mixed) board++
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
        touched++
        target!!.secret?.let { return it.erase() }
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

    /** 숫자 비밀번호를 치는 판. 글쇠가 열 개뿐이라 섞여 있어도 찾기 쉽다. 비밀번호 칸에서만 쓴다. */
    DIGITS(listOf("12345", "67890", ""), listOf("12345", "67890", "")),
    ;

    /** 섞을 때 한 묶음이 되는 글쇠. 띄어쓰기의 자리가 정해져 있으면 낱말의 길이가 좌표로 드러난다. */
    val cells = rows.joinToString("") + ' '
    val shiftedCells = shifted.joinToString("") + ' '
}

/** 섞은 판의 첫 두 줄에 놓는 글쇠 수. 나머지는 셋째 줄에 놓는다. */
private const val WIDE = 10
private const val DIGITS = "1234567890"

/** 비밀번호 칸에 글자가 들어갔다는 바탕 표시가 켜져 있는 시간. */
private const val ENTERED = 120

/** 섞은 뒤 글쇠를 받지 않는 시간. */
private const val SETTLE = 250L

private val LocalKeyboard = staticCompositionLocalOf { KeyboardHost() }

/**
 * 비밀번호 칸 하나에 친 글자. 글 칸([dots])에는 글자 수만큼 점만 넣고, 글자는 이 배열 하나에만 둔다.
 *
 * 글 칸은 글이 바뀔 때마다 그때까지의 글을 새 문자열로 만들고, 자바의 문자열은 앱이 덮을 수 없다.
 * 잠근 뒤의 메모리에서 비밀번호가 "한 글자씩 길어진 글들"로 나온 까닭이다. 배열은 덮을 수 있다.
 * 배열은 한 번만 받는다. 늘릴 때마다 새로 받으면 옛 배열이 그 한 글자씩 길어진 사본이 된다.
 * 사본이 0이 되는 것은 아니다. 메모리 정리가 배열을 옮길 수 있고, 열쇠를 만들 때는 문자열이 생긴다. 남을 확률을 줄일 뿐이다.
 */
class Secret {
    private val chars = CharArray(LIMIT)

    /** 한글을 모을 때 쓰는 두 칸. 쓰고 나면 덮는다. */
    private val joined = CharArray(2)

    var length by mutableIntStateOf(0)
        private set

    /** 마지막에 넣은 것이 낱자였는지. 그 뒤에 지웠거나 다른 것을 넣었으면 앞 글자에 이어 붙이지 않는다. */
    private var composing = false

    /** 배열을 덮고 칸을 비울 때 부른다. 자판이 판을 바꾼다. 틀린 비밀번호를 다시 칠 때 같은 판에서 치지 않게 한다. */
    internal var onWipe: (() -> Unit)? = null

    /** 칸에 그리는 점. 글자는 들어가지 않는다. */
    val dots = TextFieldState()

    /**
     * 앱 안의 키보드를 거치지 않은 변경을 버린다. 붙여넣기, 블루투스 키보드, 접근성 서비스의 글 넣기는 진짜 글자를 글 칸에 넣는다.
     * 커서를 옮기거나 글을 선택하는 것도 버린다.
     * 키보드가 넣는 점은 사용자의 편집이 아니어서 여기를 지나지 않는다.
     */
    val guard = InputTransformation { revertAllChanges() }

    /** 글자가 바뀔 때마다 올린다. 한글을 모을 때는 점의 수가 그대로여서, 이것을 읽어야 "보기"가 다시 그린다. */
    private var version by mutableIntStateOf(0)

    /** "보기"를 눌렀을 때만 쓴다. 이때는 문자열이 생긴다. */
    val reveal = OutputTransformation {
        version
        replace(0, length, String(chars, 0, this@Secret.length))
    }

    val blank get() = (0 until length).all { chars[it].isWhitespace() }

    /** 끝에만 넣는다. 한글은 배열의 마지막 글자를 보고 모아 배열에 바로 쓴다. 가득 차서 넣지 못했으면 false다. */
    internal fun type(c: Char): Boolean {
        val joins = composing && length > 0 && Hangul.isJamo(c)
        val start = if (joins) length - 1 else length
        val n = if (joins) Hangul.add(chars[start], c, joined) else 1.also { joined[0] = c }
        val fits = start + n <= LIMIT
        if (fits) {
            for (i in 0 until n) chars[start + i] = joined[i]
            length = start + n
            composing = Hangul.isJamo(c)
        }
        joined.fill(Hangul.NONE)
        version++
        show()
        return fits
    }

    /** 끝에서만 지운다. */
    internal fun erase() {
        if (length == 0) return
        val left = if (composing) Hangul.cut(chars[length - 1]) else Hangul.NONE
        if (left != Hangul.NONE) {
            chars[length - 1] = left
        } else {
            // 이모지처럼 두 칸을 쓰는 글자는 한 번에 지운다.
            val from = if (length > 1 && chars[length - 1].isLowSurrogate()) length - 2 else length - 1
            chars.fill(Hangul.NONE, from, length)
            length = from
            composing = false
        }
        version++
        show()
    }

    /** 점의 수를 글자 수에 맞추고 커서를 끝에 둔다. */
    internal fun show() {
        val n = length
        if (dots.text.length == n && dots.selection == TextRange(n)) return
        dots.edit {
            while (this.length < n) append('•')
            if (this.length > n) delete(n, this.length)
            selection = TextRange(n)
        }
    }

    /** 배열을 덮고 칸을 비운다. 화면이 사라질 때, 넘기지 않은 글자가 남지 않게 부른다. */
    fun clear() {
        chars.fill(Hangul.NONE)
        joined.fill(Hangul.NONE)
        length = 0
        composing = false
        show()
        onWipe?.invoke()
    }

    /** 검사하거나 견줄 때 쓰는, 길이가 꼭 맞는 사본. 부른 쪽이 쓰고 나서 덮는다. */
    fun copy(): CharArray = chars.copyOf(length)

    /**
     * 친 글자를 넘기고 칸을 비운다. 넘기는 것은 길이가 꼭 맞는 사본 하나다. 받은 쪽이 열쇠를 다 만든 뒤에 덮는다.
     * 넘기자마자 덮으면 안 된다. 열쇠는 다른 스레드가 나중에 만들어서, 0으로 찬 비밀번호가 서버로 가거나 그것으로 가입된다.
     */
    fun take(): CharArray = copy().also { clear() }

    companion object {
        /** 비밀번호 칸에 들어가는 글자 수. 이보다 긴 비밀번호는 칠 수 없다. */
        const val LIMIT = 256
    }
}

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
 * 글을 보내면 자판 섞기를 끈다. 보내기를 누를 때 [mark]를 받아 두고, 글이 저장되어 칸을 비운 뒤에 [sent]에 넘긴다.
 * 보낸 답은 다른 스레드에서 늦게 올 수 있으므로 화면 스레드로 옮겨서 끄고, 그사이 사용자가 자판을 만졌으면 그대로 둔다.
 */
class Mixing internal constructor(private val host: KeyboardHost, private val scope: CoroutineScope) {
    fun mark() = host.touched

    fun sent(mark: Int) {
        scope.launch { host.sent(mark) }
    }
}

@Composable
fun rememberMixing(): Mixing {
    val host = LocalKeyboard.current
    val scope = rememberCoroutineScope()
    return remember(host, scope) { Mixing(host, scope) }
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
    secret: Secret? = null,
    mixEach: Boolean = false,
    digits: Boolean = false,
    onDone: (() -> Unit)? = null,
    field: @Composable (Modifier) -> Unit,
) {
    if (system) return field(Modifier.hidden(null))
    val host = LocalKeyboard.current
    val focus = LocalFocusManager.current
    val done by rememberUpdatedState(onDone ?: { focus.clearFocus() })
    val mine = remember(state, limit, multiline, secret, mixEach, digits) { KeyboardHost.Target(state, limit, multiline, secret, mixEach, digits) { done() } }
    var focused by remember { mutableStateOf(false) }
    fun open() {
        host.show(if (latin || Language.current != Language.KOREAN) Layer.LATIN else Layer.HANGUL)
        // 글자판을 먼저 정해 두어야 숫자판에서 돌아갈 곳이 있다.
        if (mine.digits) host.show(Layer.DIGITS)
        host.focus(mine)
    }
    DisposableEffect(mine) {
        // 칸에 포커스가 있는 채로 받는 것이 바뀌면(단어에서 숫자로) 포커스가 다시 오지 않는다. 새것으로 자판을 다시 연다.
        if (focused && host.target !== mine) open()
        onDispose { if (host.target === mine) host.focus(null) }
    }
    InterceptPlatformTextInput({ _, _ -> awaitCancellation() }) {
        field(
            Modifier.hidden(state.takeIf { secret != null }).onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) open() else if (host.target === mine) host.focus(null)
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
    // 섞는 동안에는 자판의 색이 다르다. 누른 글쇠와 윗글자의 색(primaryContainer)과도 달라야 한다.
    Modifier.fillMaxWidth().boardColor(host)
        .navigationBarsPadding().padding(bottom = gestureGap()).padding(horizontal = 4.dp, vertical = 6.dp),
    Arrangement.spacedBy(6.dp),
) {
    val mixed = host.mixed
    val rows = host.rows
    val drawn = host.board
    // 비밀번호 칸에서는 글자를 넣는 글쇠를 눌러도 그 글쇠의 색이 바뀌지 않는다. 지우기나 판 바꾸기처럼 자리가 정해진 글쇠는 바뀐다.
    val quiet = target.secret != null
    val resting = (mixed || host.digitsMixed) && host.resting
    val rests = List(3) { host.rests(it) }
    LaunchedEffect(drawn, resting) {
        if (resting) {
            delay(SETTLE)
            host.settle(drawn)
        }
    }
    // 비밀번호 칸에는 단추가 없다. 섞을지는 설정에서 고른다. 스위치를 누르면 열려 있는 자판이 바로 따른다.
    val passwords = PasswordKeys.mixed
    LaunchedEffect(passwords) { host.passwordKeys(passwords) }
    if (target.secret == null) MixSwitch(mixed, host.each) { host.switch(!mixed) }
    else if (host.layer == Layer.DIGITS) MixNote(tr("숫자판이에요. 열 때마다 자리가 바뀌어요."), whole = mixed)
    else if (mixed) MixNote(tr("비밀번호 자판이에요. 띄어쓰기를 누르면 자리가 바뀌어요."))
    else if (host.layer == Layer.SYMBOLS) MixNote(tr("비밀번호의 숫자는 늘 자리가 섞여 있어요."), whole = false)
    if (host.layer == Layer.DIGITS) return@Column DigitKeys(host, target, rows, rests[0], drawn)
    KeyRow {
        rows[0].forEachIndexed { at, c -> Letter(c, rests[0], quiet) { host.type(0, at, drawn) } }
    }
    KeyRow(inset = rows[1].length < WIDE) {
        rows[1].forEachIndexed { at, c -> Letter(c, rests[1], quiet) { host.type(1, at, drawn) } }
    }
    KeyRow {
        Key(if (host.layer == Layer.SYMBOLS) (if (host.shift) "2/2" else "1/2") else "⇧", 1.5f, tr("윗글자"), strong = host.shift) { host.shift = !host.shift }
        rows[2].forEachIndexed { at, c -> Letter(c, rests[2], quiet) { host.type(2, at, drawn) } }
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
        // 비밀번호 칸에는 숫자판으로 가는 글쇠를 늘 둔다. 기록된 판이 실제 비밀번호와 어긋나도 갈 수 있어야 한다.
        if (target.secret != null) Key("123", 1.2f, tr("숫자판")) { host.show(Layer.DIGITS) }
        Key(",", quiet = quiet) { host.type(',') }
        // 판 전체를 섞는 동안에는 띄어쓰기가 위의 글쇠들 사이에 있다. 비밀번호 칸과 줄 안에서만 섞는 칸에서는 제자리다.
        if (!mixed || host.spaceFixed || host.inRows) Key(tr("띄어쓰기"), if (target.secret != null) 2.2f else 3f) { host.space() }
        Key(".", quiet = quiet) { host.type('.') }
        Key("?", quiet = quiet) { host.type('?') }
        if (target.multiline) Key(tr("줄바꿈"), 1.5f) { host.type('\n') } else Key(tr("완료"), 1.5f) { target.onDone() }
    }
}

/**
 * 비밀번호 칸에 글자가 들어간 직후에 자판의 바탕을 잠깐 다른 색으로 덮는다.
 * 누른 글쇠의 색을 바꾸지 않는 대신이다. 어느 글쇠든 똑같아서 옆에서 봐도 어느 글쇠인지 알 수 없다.
 * 한글은 낱자가 모여 점의 수가 그대로인 누름이 많아 점만으로는 눌렸는지 알 수 없다.
 * 이어서 빨리 치면 표시가 하나로 붙어 보이므로 번갈아 두 색을 쓴다. 진동과 소리는 쓰지 않는다. 그 기록은 앱 밖에 남는다.
 *
 * 자판이 열린 뒤에 들어간 글자에만 켠다. 센 수는 자판이 닫혀도 그대로여서, 그것만 보면 다른 칸의 자판을 열 때도 켜진다.
 * 켜 두는 시간은 화면을 그리는 시각으로 잰다. 애니메이션으로 재면 애니메이션을 끈 폰에서 한 장만 켜진다.
 * 그릴 때만 읽으므로 표시가 켜져 있는 동안 자판을 다시 짜지 않는다.
 */
@Composable
private fun Modifier.boardColor(host: KeyboardHost): Modifier {
    val board = if (host.mixed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer
    return background(board).entered(host, board)
}

@Composable
private fun Modifier.entered(host: KeyboardHost, board: Color): Modifier {
    val count = host.entered
    val opened = remember { count }
    var lit by remember { mutableStateOf(false) }
    LaunchedEffect(count) {
        if (count == opened) return@LaunchedEffect
        try {
            lit = true
            val since = withFrameNanos { it }
            do {
                val now = withFrameNanos { it }
            } while (now - since < ENTERED * 1_000_000L)
        } finally {
            lit = false
        }
    }
    val (even, odd) = enteredColors(board)
    val color = if (count % 2 == 0) even else odd
    return drawBehind { if (lit) drawRect(color) }
}

/**
 * 바탕 [board] 위에 덮는 두 색. 바탕이 어두우면 밝은 둘, 밝으면 어두운 둘을 쓴다. 붉은색은 쓰지 않는다. 빨리 치면 깜빡임이 잦다.
 * 자판의 바탕은 넷이다(섞은 판과 섞지 않은 판, 밝은 테마와 어두운 테마). 어느 바탕에서도 두 색 모두 명암비가 3을 넘는다.
 */
internal fun enteredColors(board: Color): Pair<Color, Color> =
    if (board.luminance() < 0.18f) Color.White to Color(0xFFFFC107) else Color.Black to Color(0xFF0D47A1)

/** 숫자 열 개를 두 줄에 크게 놓는다. 글자판으로 가는 글쇠, 지우기, 완료는 자리가 정해져 있다. */
@Composable
private fun DigitKeys(host: KeyboardHost, target: KeyboardHost.Target, rows: List<String>, resting: Boolean, drawn: Int) {
    val quiet = true
    for (row in 0..1) KeyRow {
        rows[row].forEachIndexed { at, c -> Letter(c, resting, quiet) { host.type(row, at, drawn) } }
    }
    KeyRow {
        Key(if (host.letters == Layer.LATIN) "ABC" else "가", 1.5f, tr("글자판")) { host.show(host.letters) }
        Key("⌫", 1.5f, tr("지우기"), repeats = true) { host.erase() }
        Key(tr("완료"), 1.5f) { target.onDone() }
    }
}

/** 자판 섞기를 켜고 끈다. 켜져 있으면 자판의 색이 바뀌고 위에 한 줄이 나온다. 꺼진 줄 모르고 치는 쪽이 더 나쁘기 때문이다. */
@Composable
private fun MixSwitch(on: Boolean, each: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.End), Alignment.CenterVertically,
) {
    val colors = MaterialTheme.colorScheme
    // 화면이 낮을 때 글 칸을 덜 가리게 안내와 단추를 한 줄에 둔다.
    // 한 번 섞은 판에서 아는 글자를 치면 그 자리가 드러난다. 그래서 비밀만 치고 끄라고 한다.
    if (on) MixNote(
        if (each) tr("자판을 섞는 중이에요. 글쇠를 누를 때마다 자리가 바뀌어요. 켜기 전에 친 글에는 소용없어요.")
        else tr("자판을 섞었어요. 비밀만 치고 끄세요. 코드나 숫자 같은 값을 칠 때만 켜세요. 어느 줄의 글쇠인지는 남아요. 켜기 전에 친 글에는 소용없어요."),
        Modifier.weight(1f),
    )
    Box(
        Modifier.height(32.dp).clip(RoundedCornerShape(8.dp)).background(if (on) colors.primaryContainer else colors.surface)
            .toggleable(on, role = Role.Switch, onValueChange = onChange).padding(horizontal = 12.dp),
        Alignment.Center,
    ) { Text(tr("자판 섞기"), color = if (on) colors.onPrimaryContainer else colors.onSurface, style = MaterialTheme.typography.labelMedium, maxLines = 1) }
}

@Composable
private fun MixNote(text: String, modifier: Modifier = Modifier, whole: Boolean = true) =
    Text(
        text, modifier.padding(horizontal = 4.dp),
        // 판 전체를 섞는 동안에는 자판의 바탕색이 다르다. 숫자만 섞을 때는 보통 바탕이다.
        if (whole) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer,
        style = MaterialTheme.typography.labelMedium,
    )

/** 글자판의 글쇠 하나. 섞은 판에서는 띄어쓰기도 여기에 온다. */
@Composable
private fun RowScope.Letter(c: Char, resting: Boolean, quiet: Boolean, onPress: () -> Unit) =
    if (c == ' ') Key("", description = tr("띄어쓰기"), faded = resting, space = true, quiet = quiet, onPress = onPress)
    else Key("$c", faded = resting, quiet = quiet, onPress = onPress)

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
    faded: Boolean = false,
    space: Boolean = false,
    quiet: Boolean = false,
    onPress: () -> Unit,
) {
    val press by rememberUpdatedState(onPress)
    val scope = rememberCoroutineScope()
    var down by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.weight(weight).height(46.dp).clip(RoundedCornerShape(8.dp))
            // [quiet]이면 눌러도 색이 그대로다. 비밀번호를 칠 때 옆에서 어느 글쇠인지 보지 못하게 한다.
            .background(if ((down && !quiet) || strong) colors.primaryContainer else colors.surface)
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
    ) {
        val ink = if (faded) colors.onSurface.copy(alpha = 0.25f) else colors.onSurface
        // 띄어쓰기는 글자가 없으므로 받침 모양으로 그린다.
        if (space) Canvas(Modifier.size(16.dp, 6.dp)) {
            val line = 1.5.dp.toPx()
            drawLine(ink, Offset(0f, 0f), Offset(0f, size.height), line)
            drawLine(ink, Offset(0f, size.height), Offset(size.width, size.height), line)
            drawLine(ink, Offset(size.width, size.height), Offset(size.width, 0f), line)
        }
        else Text(label, color = ink, style = if (label.length > 1) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}
