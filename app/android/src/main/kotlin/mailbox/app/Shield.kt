package mailbox.app

import android.os.Build
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 화면 캡처와 녹화, 최근 앱 미리보기를 막는다. 막는 설정은 여기서만 바꾼다.
 * Android 12에는 최근 앱 미리보기만 따로 끄는 길이 없다. 거기서 막기를 풀면 앱을 나갈 때마다 화면이 폰에 파일로 남으므로 풀 수 없게 한다.
 */
object Shield {
    val canLift = Build.VERSION.SDK_INT >= 33

    fun set(window: Window, on: Boolean) = window.setFlags(if (on || !canLift) FLAG_SECURE else 0, FLAG_SECURE)

    /** 지금 상태로 그린 그림이 화면에 나올 때까지 기다린다. 그 전에 풀거나 막을 화면을 보여 주면 녹화에 한두 장 찍힌다. */
    suspend fun untilDrawn(window: Window) {
        withFrameNanos { }
        withTimeoutOrNull(1_000) {
            suspendCancellableCoroutine { drawn ->
                val view = window.decorView
                view.viewTreeObserver.registerFrameCommitCallback { drawn.resume(Unit) }
                view.invalidate()
            }
        }
        // 넘긴 그림이 화면에 나오기까지 몇 프레임이 더 걸린다.
        delay(200)
    }
}
