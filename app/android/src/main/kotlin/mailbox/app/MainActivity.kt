package mailbox.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.ExperimentalComposeUiApi
import kotlinx.coroutines.MainScope
import mailbox.app.ui.App
import androidx.compose.ui.contentcapture.ContentCaptureManager as ComposeContentCapture

class MailboxApp : Application() {
    /** 화면을 돌려도 이어지도록 앱에 둔다. */
    val messenger by lazy { Messenger(platform, MainScope()) }
    private val platform by lazy { AndroidPlatform(this) }

    override fun onCreate() {
        super.onCreate()
        // 알림 프로세스에는 지울 비밀이 없다.
        if (getProcessName() != packageName) return
        if (Wipe.guard() == 0) Log.w("mailbox", "memory guard is off")
        // 오류로 꺼질 때도 메모리를 지운다. 오류의 내용은 Android가 이 처리기보다 먼저 기록한다.
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> platform.exit() }
    }
}

class MainActivity : ComponentActivity() {
    private val messenger get() = (application as MailboxApp).messenger
    private val timer = Handler(Looper.getMainLooper())
    private val leave = Runnable { lock() }
    private val idle = Runnable { lock() }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = lock()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 캡처, 화면 녹화, 최근 앱 미리보기를 막는다.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        window.decorView.apply {
            // 자동 완성 앱과 화면 내용을 모으는 시스템 서비스에 글을 넘기지 않는다.
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            // 장애를 돕는 용도로 등록되지 않은 접근성 앱은 화면의 글을 읽지 못한다.
            if (Build.VERSION.SDK_INT >= 34) setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        }
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        // Compose는 위의 설정을 보지 않고 화면의 글을 직접 넘기므로 따로 끈다.
        @OptIn(ExperimentalComposeUiApi::class)
        ComposeContentCapture.isEnabled = false
        enableEdgeToEdge()
        setContent { App(messenger) }
    }

    override fun onStart() {
        super.onStart()
        timer.removeCallbacks(leave)
        onUserInteraction()
    }

    /**
     * 뒤로 간 앱은 Android가 10초쯤 뒤에 얼리고, 언 앱에는 화면이 꺼졌다는 알림도 타이머도 오지 않는다.
     * 그러면 열쇠가 메모리에 남으므로 얼기 전에 잠근다.
     */
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) timer.postDelayed(leave, LEAVE_MS)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        timer.removeCallbacks(idle)
        timer.postDelayed(idle, IDLE_MS)
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        timer.removeCallbacks(idle)
        super.onDestroy()
    }

    private fun lock() {
        finishAndRemoveTask()
        messenger.lock()
    }

    private companion object {
        const val LEAVE_MS = 5_000L
        const val IDLE_MS = 5 * 60_000L
    }
}
