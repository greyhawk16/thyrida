package mailbox.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Choreographer
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mailbox.app.ui.App
import mailbox.app.ui.LockingPage
import androidx.compose.ui.contentcapture.ContentCaptureManager as ComposeContentCapture

class MailboxApp : Application() {
    /** 화면을 돌려도 이어지도록 앱에 둔다. */
    val messenger by lazy { Messenger(platform, MainScope()) }
    private val platform by lazy { AndroidPlatform(this, guarded) }

    private var guarded = false

    override fun onCreate() {
        super.onCreate()
        // 알림 프로세스에는 지울 비밀이 없다.
        if (getProcessName() != packageName) return
        guarded = Wipe.guard() > 0
        if (!guarded) Log.w("mailbox", "memory guard is off")
        // 오류로 꺼질 때도 메모리를 지운다. 오류의 내용은 Android가 이 처리기보다 먼저 기록한다.
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> platform.exit() }
    }
}

class MainActivity : ComponentActivity() {
    private val messenger get() = (application as MailboxApp).messenger
    private val leave = Runnable { lock() }
    private val idle = Runnable { lock() }

    private var debugging by mutableStateOf(false)

    /** 사용자가 잠그기 단추를 눌러 잠그는 중인지. 그동안에는 내용 없는 화면만 그린다. */
    private var locking by mutableStateOf(false)
    private val lockNow = Runnable { messenger.lock() }

    /** 아직 모르면 null. 그동안 아무것도 그리지 않는다. */
    private var rooted by mutableStateOf<Boolean?>(null)
    private val settings = object : ContentObserver(timer) {
        override fun onChange(selfChange: Boolean) = checkDebugging()
    }

    /** 열어 둔 사이에 켜졌으면 잠근다. */
    private fun checkDebugging() {
        debugging = DeviceCheck.debugging(this)
        if (debugging && messenger.stage.value is Stage.Open) lock()
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = lock()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 캡처 허용은 잠금을 푼 뒤에 [OpenPages]가 정한다. 그래도 최근 앱 미리보기는 늘 막는다.
        Shield.set(window, on = true)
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
        for (name in DeviceCheck.DEBUGGING) contentResolver.registerContentObserver(Settings.Global.getUriFor(name), false, settings)
        lifecycleScope.launch { rooted = withContext(Dispatchers.IO) { DeviceCheck.rooted() } && !rootAccepted }
        setContent {
            if (locking) return@setContent LockingPage()
            val rooted = rooted ?: return@setContent
            App(
                messenger, debugging,
                { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                rooted, onAcceptRoot = { rootAccepted = true; this.rooted = false }, onQuit = ::lock, onDeleted = ::lock, onLock = ::lockByButton,
            )
        }
    }

    override fun onStart() {
        super.onStart()
        stay()
        // 화면이 새로 만들어지면 고른 것이 돌아오지 않는다. 그때도 잠그는 시간은 되돌린다.
        Picking.end(this)
        checkDebugging()
        onUserInteraction()
    }

    /** Android 13부터 사진 고르는 화면은 이 화면을 다 가리지 않는다. 그때는 [onStart]가 불리지 않고 돌아온다. */
    override fun onResume() {
        super.onResume()
        stay()
    }

    private fun stay() {
        shown?.let { timer.removeCallbacks(it.leave) }
        shown = this
    }

    /**
     * 그때는 [onStop]도 불리지 않으므로 여기서부터 센다. 고르는 중에 폰을 돌리면 새 화면은 고르는 중인지 모르므로 늘 건다.
     */
    override fun onPause() {
        super.onPause()
        if (!isChangingConfigurations && shown === this) lockIn(Picking.LONGEST_MS)
    }

    private fun lockIn(ms: Long) {
        timer.removeCallbacks(leave)
        timer.postDelayed(leave, ms)
    }

    /**
     * 뒤로 간 앱은 Android가 10초쯤 뒤에 얼리고, 언 앱에는 화면이 꺼졌다는 알림도 타이머도 오지 않는다.
     * 그러면 열쇠가 메모리에 남으므로 얼기 전에 잠근다.
     */
    override fun onStop() {
        super.onStop()
        // 다시 열면 새 화면이 먼저 나타난 뒤에 이 화면이 멈추기도 한다.
        // 고르는 중이면 [onPause]에서 건 것을 그대로 둔다.
        if (!isChangingConfigurations && shown === this && !(Picking.open && timer.hasCallbacks(leave))) lockIn(Picking.leaveMs)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        timer.removeCallbacks(idle)
        timer.postDelayed(idle, IDLE_MS)
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        contentResolver.unregisterContentObserver(settings)
        timer.removeCallbacks(idle)
        super.onDestroy()
    }

    private fun lock() {
        finishAndRemoveTask()
        messenger.lock()
    }

    /**
     * 사용자가 잠그기 단추를 눌렀다. 메모리를 덮는 동안에는 화면을 그리는 스레드도 서 있어서 마지막 화면이 굳은 채 보인다.
     * 그래서 덮기 전에 내용 없는 화면을 한 번 그린다. 굳은 동안 대화가 화면에 남아 있지 않게 하는 것이기도 하다.
     * 화면이 꺼지거나 앱을 떠나서 잠글 때는 그리지 않고 바로 덮는다([lock]). 그때가 폰을 빼앗기는 때다.
     */
    private fun lockByButton() {
        if (locking) return
        locking = true
        // 그리지 못해도 이 시간이 지나면 덮는다. 그리기 신호가 오지 않을 수 있으므로 시계로 잰다.
        timer.postDelayed(lockNow, LOCKING_MS)
        // 다음 프레임이 이 화면을 그린다. 그다음 프레임이 시작되면 덮는다. 그 프레임이 화면에 실제로 나갔는지는 기다리지 않는다. 그리는 스레드가 한 프레임 안에 끝내지 못하면 앞의 화면이 굳는다.
        Choreographer.getInstance().postFrameCallback { Choreographer.getInstance().postFrameCallback { lockNow.run() } }
    }

    private companion object {
        /** 앱이 켜져 있는 동안만 기억한다. 화면을 돌리면 [MainActivity]가 새로 만들어진다. */
        var rootAccepted = false

        /** 마지막으로 보인 화면. 뒤로 갔다가 다시 열면 화면이 새로 만들어지므로, 앞의 화면이 건 잠금 예약을 취소하는 데 쓴다. */
        var shown: MainActivity? = null
        val timer = Handler(Looper.getMainLooper())
        const val IDLE_MS = 5 * 60_000L

        /** 잠그는 중 화면을 그리려고 기다리는 가장 긴 시간. */
        const val LOCKING_MS = 100L
    }
}
