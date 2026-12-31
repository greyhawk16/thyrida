package mailbox.app.ui

import android.view.MotionEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.RequestDisallowInterceptTouchEvent
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import mailbox.app.PasswordKeys
import mailbox.app.tr

/*
 * 문질러서 여는 막대. 실험이다.
 *
 * 비밀번호를 친 터치 좌표는 앱 밖(커널의 입력 버퍼)에 남고 앱이 지울 수 없다. 그 버퍼는 크기가 정해진 고리여서
 * 새 터치가 들어오면 옛것이 덮인다. 비밀번호를 넘기기 전에 화면을 문지르게 해서 비밀번호의 좌표를 밀어낸다.
 * 가상 폰에서만 확인했다. 실제 폰에서 좌표가 남지 않거나 몇 초 안에 밀어낼 수 없으면 뺀다.
 * 뺄 때는 이 파일을 지우고, [SubmitPassword]를 부르는 세 곳을 WideButton으로, [rubbing]을 읽는 한 곳을 되돌리고,
 * 설정의 [RubChoice]와 [PasswordKeys.rub]를 지운다.
 */

/** 문지른 양을 센다. 좌표는 앞 점 하나만 견주려고 들고 있고, 모으지 않는다. */
internal class Rub {
    var events by mutableIntStateOf(0)
        private set

    private var x = Float.NaN
    private var y = Float.NaN
    private var time = -1L

    /** 다 찼으면 true. 그때 처음으로 돌아가므로 한 번만 true다. 손을 뗐다 대도 이어서 센다. */
    fun add(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 새로 댄 손가락은 두 축을 모두 적는다.
                x = Float.NaN
                y = Float.NaN
                point(event.x, event.y, event.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.historySize) point(event.getHistoricalX(i), event.getHistoricalY(i), event.getHistoricalEventTime(i))
                // 묶여 온 것의 마지막 점은 안드로이드가 화면 주기에 맞춰 만들어 넣은 것일 수 있다. 커널에는 없는 점이다.
                if (event.historySize == 0) point(event.x, event.y, event.eventTime)
            }
        }
        if (events < FULL) return false
        events = 0
        return true
    }

    /**
     * 커널 버퍼는 점이 아니라 이벤트의 수로 찬다. 점 하나는 바뀐 축마다 하나, 끝 표시 하나를 쓴다.
     * 가로로만 밀면 둘, 비스듬히 밀면 셋이다. 자리와 시각이 앞 점과 같으면 커널에 새로 쌓인 것이 없다.
     */
    private fun point(x: Float, y: Float, time: Long) {
        if (x == this.x && y == this.y && time == this.time) return
        events += 1 + (if (x != this.x) 1 else 0) + (if (y != this.y) 1 else 0)
        this.x = x
        this.y = y
        this.time = time
    }

    companion object {
        /**
         * 채워야 하는 이벤트의 수. 가상 폰의 버퍼로 어림한 1,024개의 두 배다. 가로로만 밀면 1,024점, 비스듬히 밀면 683점이다.
         * 실제 폰의 버퍼는 모른다. 포렌식 측정으로 맞춘다.
         */
        const val FULL = 2048
    }
}

/**
 * 막대를 쓰는지. 쓰는 조건은 여기 한 곳에 둔다.
 * 터치 탐색(화면을 더듬어 읽어 주는 접근성 서비스)이 켜져 있으면 쓰지 않는다. 문지르는 몸짓을 그 서비스가 가져가서 열 수 없게 된다.
 */
@Composable
internal fun rubbing(): Boolean {
    val manager = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    var exploring by remember { mutableStateOf(manager.isTouchExplorationEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { exploring = it }
        manager.addTouchExplorationStateChangeListener(listener)
        exploring = manager.isTouchExplorationEnabled
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return PasswordKeys.rub && !exploring
}

/**
 * 비밀번호를 넘기는 단추. 문지르기를 켰으면 막대다. [fields]의 글이 바뀌면 막대는 처음부터다.
 * [enabled]가 아니면(틀린 뒤 기다리는 동안, 넘기는 중, 빈 칸) 막대가 차지 않는다.
 */
@Composable
internal fun SubmitPassword(label: String, rubLabel: String, enabled: Boolean, vararg fields: Secret, onSubmit: () -> Unit) {
    if (rubbing()) RubBar(rubLabel, enabled, fields.sumOf { it.version }, onSubmit) else WideButton(label, enabled, onSubmit)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RubBar(label: String, enabled: Boolean, typed: Int, onFull: () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    val rub = remember(typed) { Rub() }
    val counting by rememberUpdatedState(rub)
    val on by rememberUpdatedState(enabled)
    val full by rememberUpdatedState(onFull)
    val view = LocalView.current
    // 세 화면 모두 세로로 미는 화면 안에 있다. 위아래로 크게 문지르면 그 화면이 몸짓을 가져가 막대가 멈춘다. 가져가지 못하게 한다.
    val keep = remember { RequestDisallowInterceptTouchEvent() }
    val filled = rub.events.toFloat() / Rub.FULL
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(28.dp)).background(colors.surfaceVariant)
            // 화면 가장자리에서 시작한 문지르기는 뒤로 가기 몸짓이 가져가 누름만 오고 움직임이 오지 않는다. 막대 자리에서는 그 몸짓을 뺀다.
            .systemGestureExclusion()
            .semantics(mergeDescendants = true) {
                progressBarRangeInfo = ProgressBarRangeInfo(filled, 0f..1f)
                // 문지를 수 없는 사람(스위치 제어, 음성 제어)이 갇히지 않게 접근성 서비스의 누르기는 바로 넘긴다.
                // 화면을 손가락으로 누르는 것은 아래에서 다 가져가므로 이 길로 오지 않는다.
                if (enabled) onClick { full(); true } else disabled()
            }
            .pointerInteropFilter(keep) { event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    keep(true)
                    // 묶지 않고 받는다. 묶여 오면 화면 주기에 맞춰 만들어진 점이 섞인다. 마우스는 요청이 듣지 않아 묶여 온다.
                    view.requestUnbufferedDispatch(event)
                }
                if (on && counting.add(event)) full()
                true
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().fillMaxWidth(filled).background(colors.primary.copy(alpha = 0.4f)))
        Text(label, color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f), style = MaterialTheme.typography.labelLarge)
    }
    // 없어진다고 쓰지 않는다. 시스템 프로세스에 한두 개가 남을 수 있고, 실제 폰에서는 재지 못했다.
    Note(tr("문지르면 폰에 남는 비밀번호 터치 기록이 줄어요."))
}

/** 설정에 둔다. 자판 섞기를 끄면 함께 켜지고 켜면 함께 꺼지지만, 그 뒤에 따로 바꿀 수 있다. */
@Composable
fun RubChoice(onChange: (Boolean) -> Unit) =
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(tr("문질러서 열기"), style = MaterialTheme.typography.titleMedium)
            Note(tr("비밀번호를 친 뒤 문질러야 열려요. 폰에 남는 터치 기록이 줄지만 없어지지는 않아요. 자판 섞기를 대신하지 못해요."))
        }
        val title = tr("문질러서 열기")
        Switch(PasswordKeys.rub, onChange, Modifier.semantics { contentDescription = title })
    }
