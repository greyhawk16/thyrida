package mailbox.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import mailbox.core.AccessRefused
import mailbox.core.KtorLink
import mailbox.core.Link
import mailbox.core.LinkListener
import mailbox.core.LinkLost
import mailbox.core.Lock
import mailbox.protocol.Id
import mailbox.protocol.Request
import mailbox.protocol.WATCH_PING
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * 잠긴 동안 새 메시지가 왔는지만 듣는다. 서버는 있다는 것만 알려 주므로 누가 무엇을 보냈는지 이쪽도 모른다.
 * 앱을 잠가도 끝나지 않게 별도 프로세스에서 돈다.
 */
class AlertService : Service() {
    private val scope = MainScope()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (link == null) stayAwake()
            wake.trySend(Unit)
        }
    }

    private val platform by lazy { AndroidPlatform(this) }

    /**
     * 화면이 꺼진 폰은 잠깐 깨었다가 곧 다시 잠들고, 그러면 앱 안의 시계와 하던 일도 멈춘다.
     * 붙들어 두지 않으면 몇 초면 될 재연결이 몇 분씩 걸린다.
     */
    private val awake by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mailbox:alert").apply { setReferenceCounted(false) }
    }

    private fun stayAwake() = awake.acquire(AWAKE_MS)

    /** 연결 표시에 적을 글. 언어가 바뀌면 다시 부른다. */
    private var text = { tr("서버에 연결하는 중") }
    @Volatile
    private var link: Link? = null
    private var known = false
    private var closed = CompletableDeferred<Unit>()

    /** 폰 설정에서 숨긴 알림은 Android가 버린다. 다시 허용해도 되살려 주지 않으므로 그때 새로 띄운다. */
    private val allowedAgain = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID) == MESSAGE) return
            if (!intent.getBooleanExtra(NotificationManager.EXTRA_BLOCKED_STATE, false)) say(text)
        }
    }

    /** 앱을 한 번 열어 달라고 알렸다. [CHECK_MS]마다 다시 연결하므로, 열 때까지 한 번만 알린다. */
    private var asked = false

    /** 마지막으로 띄운 새 메시지의 표시. 다시 연결할 때 서버가 같은 것을 또 알려도 띄우지 않는다. */
    @Volatile
    private var shown: Id? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        followLanguage()
        startForeground(STATUS_ID, status())
        val unblocked = IntentFilter(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
        unblocked.addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
        registerReceiver(allowedAgain, unblocked, RECEIVER_NOT_EXPORTED)
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        val lock = Lock(platform.keys, platform.state, platform.hash, platform::deleteDatabase) { KtorLink.dial(it, Listener(closed), WATCH_PING) }
        scope.launch { listen(lock) }
    }

    /** 언어는 앱의 프로세스에서 바꾸므로 여기서는 파일을 다시 읽어야 안다. 이미 있는 알림 종류는 이름만 바뀐다. */
    private fun followLanguage() {
        Language.current = Language.of(platform.language)
        notifications.createNotificationChannel(NotificationChannel(STATUS, tr("연결 표시"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        notifications.createNotificationChannel(NotificationChannel(MESSAGE, tr("새 메시지"), NotificationManager.IMPORTANCE_HIGH))
    }

    /** 앱을 열거나 언어를 바꿨을 때와 [CHECK_MS]마다 불린다. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val before = Language.current
        followLanguage()
        // 바뀌지 않았는데 다시 띄우면 밀어서 지운 연결 표시가 되살아난다.
        if (Language.current != before) say(text)
        // 폰이 잠들면 앱 안의 시계도 멈춰 끊긴 것을 모를 수 있으므로 알람으로 깨어나 확인한다.
        getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + CHECK_MS, alarm(this),
        )
        stayAwake()
        scope.launch {
            check()
            // 끊겨 있으면 다시 연결한 뒤에 놓는다.
            if (link?.isOpen == true) awake.release()
        }
        return START_STICKY
    }

    private suspend fun check() {
        val link = link
        if (link == null) {
            wake.trySend(Unit)
            return
        }
        // 앱을 열어 서버가 지켜볼 것을 알게 됐으면 다시 맺어 확인한다.
        if (!known) return link.close()
        try {
            // 이 연결로는 아무것도 요청할 수 없어 거절이 온다. 답이 온다는 것만 확인한다.
            withContext(Dispatchers.IO) { link.request(Request.VaultHead) }
        } catch (_: LinkLost) {
            link.close()
        }
    }

    private suspend fun listen(lock: Lock) {
        var wait = FIRST_WAIT
        while (true) {
            closed = CompletableDeferred()
            var since = Long.MAX_VALUE
            try {
                val watching = withContext(Dispatchers.IO) { lock.watch() }
                link = watching.link
                known = watching.known
                since = SystemClock.elapsedRealtime()
                val reopen = { tr("앱을 한 번 열면 새 메시지를 알려 드려요") }
                say(if (known) ({ tr("새 메시지를 기다리고 있어요") }) else reopen)
                // 연결 표시를 숨겼으면 알림이 멈춘 것을 달리 알 수 없다.
                val hidden = notifications.getNotificationChannel(STATUS).importance == NotificationManager.IMPORTANCE_NONE
                if (!known && hidden && !asked) notifications.notify(MESSAGE_ID, build(MESSAGE, reopen()).setAutoCancel(true).build())
                asked = !known && (asked || hidden)
                awake.release()
                closed.await()
            } catch (_: AccessRefused) {
                // 가입하지 않았거나 서버가 내보냈다. 자세한 것은 앱을 열면 보여 준다.
                return stopSelf()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 서버에 닿지 못했거나 보안 칩이 잠시 답하지 않는다. 아래에서 기다렸다가 다시 한다.
            } finally {
                link?.close()
                link = null
            }
            say { tr("서버에 다시 연결하는 중") }
            // 붙자마자 끊는 서버나 망에 계속 매달려 폰을 깨워 두지 않게, 한동안 이어졌을 때만 처음부터 센다.
            // 잠깐이라도 붙었으면 서버는 살아 있으므로 1분 넘게 기다리지는 않는다.
            val lasted = SystemClock.elapsedRealtime() - since
            if (lasted >= 60_000) wait = FIRST_WAIT else if (lasted >= 0) wait = minOf(wait, 1.minutes)
            // 서버나 네트워크가 오래 죽어 있으면 깨어 기다리지 않는다.
            if (wait >= 1.minutes) awake.release()
            withTimeoutOrNull(wait) { wake.receive() }
            wait = (wait * 2).coerceAtMost(LONGEST_WAIT)
        }
    }

    private inner class Listener(private val closed: CompletableDeferred<Unit>) : LinkListener {
        override fun onNewMail(mailbox: Id) = Unit

        override fun onClosed() {
            // 스스로 끊은 연결이나 끝난 서비스 때문에 깨어 있지 않게 한다.
            if (link != null) stayAwake()
            closed.complete(Unit)
        }

        override fun onAlert(token: Id) {
            if (token == shown) return
            shown = token
            // 이미 떠 있으면 다시 울리지 않는다. 몇 개가 언제 왔는지 폰에 덜 남는다.
            if (notifications.activeNotifications.any { it.id == MESSAGE_ID }) return
            notifications.notify(MESSAGE_ID, build(MESSAGE, tr("새 메시지가 있어요")).setAutoCancel(true).build())
        }
    }

    private fun say(text: () -> String) {
        this.text = text
        notifications.notify(STATUS_ID, status())
    }

    private fun status() = build(STATUS, text()).setOngoing(true).build()

    private fun build(channel: String, text: String): Notification.Builder = Notification.Builder(this, channel)
        .setGroup(channel) // Android가 둘을 묶으면 지운 뒤에도 빈 묶음이 남는다.
        .setSmallIcon(R.drawable.ic_alert)
        .setContentTitle(text)
        .setShowWhen(channel == MESSAGE)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))

    override fun onDestroy() {
        getSystemService(AlarmManager::class.java).cancel(alarm(this))
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        unregisterReceiver(allowedAgain)
        scope.cancel()
        link.also { link = null }?.close()
        awake.release()
        super.onDestroy()
    }

    companion object {
        private const val STATUS = "status"
        private const val MESSAGE = "message"
        private const val STATUS_ID = 1
        private const val MESSAGE_ID = 2
        private const val CHECK_MS = 15 * 60_000L
        private const val AWAKE_MS = 60_000L
        private val FIRST_WAIT = 5.seconds
        private val LONGEST_WAIT = 15.minutes

        private fun alarm(context: Context) =
            PendingIntent.getForegroundService(context, 0, Intent(context, AlertService::class.java), PendingIntent.FLAG_IMMUTABLE)

        /** 늘 떠 있는 연결 표시만 숨기는 폰 설정 화면. 앱이 스스로 숨길 수는 없다. */
        fun statusSettings(context: Context) = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, STATUS)
            // 앱과 같은 작업에 열리면 5초 뒤 앱이 잠길 때 함께 닫힌다.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        fun update(context: Context, on: Boolean) {
            context.getSystemService(NotificationManager::class.java).cancel(MESSAGE_ID)
            val service = Intent(context, AlertService::class.java)
            if (!on) {
                context.stopService(service)
                return
            }
            try {
                context.startForegroundService(service)
            } catch (_: IllegalStateException) {
                // 그 사이 앱이 뒤로 갔다. 다음에 열 때 시작한다.
            }
        }
    }
}

/** 폰을 다시 켜거나 앱을 새로 설치한 뒤에도 알림을 이어서 기다린다. */
class AlertStarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (AndroidPlatform(context).alert) AlertService.update(context, on = true)
    }
}
