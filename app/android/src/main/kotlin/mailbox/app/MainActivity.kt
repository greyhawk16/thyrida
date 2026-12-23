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
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import kotlinx.coroutines.MainScope
import mailbox.app.ui.App

class MailboxApp : Application() {
    /** 화면을 돌려도 이어지도록 앱에 둔다. */
    val messenger by lazy { Messenger(AndroidPlatform(this), MainScope()) }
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
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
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
        if (messenger.stage.value is Stage.Open) finishAndRemoveTask()
        messenger.lock()
    }

    private companion object {
        const val LEAVE_MS = 5_000L
        const val IDLE_MS = 5 * 60_000L
    }
}
