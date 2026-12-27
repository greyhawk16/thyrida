package mailbox.app

import android.os.Build
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE

/**
 * 화면 캡처와 녹화, 최근 앱 미리보기를 막는다. 막는 설정은 여기서만 바꾼다.
 * Android 12에는 최근 앱 미리보기만 따로 끄는 길이 없다. 거기서 막기를 풀면 앱을 나갈 때마다 화면이 폰에 파일로 남으므로 풀 수 없게 한다.
 */
object Shield {
    val canLift = Build.VERSION.SDK_INT >= 33

    fun set(window: Window, on: Boolean) = window.setFlags(if (on || !canLift) FLAG_SECURE else 0, FLAG_SECURE)
}
