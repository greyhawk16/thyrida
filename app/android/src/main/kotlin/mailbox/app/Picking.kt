package mailbox.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * 사진이나 파일을 고르는 다른 앱의 화면이 떠 있는 동안 켜 둔다.
 * 뒤로 간 앱은 Android가 얼려서 잠그는 타이머도 돌지 않는다. 그래서 고르는 시간을 주려면 얼지 않게 붙들어야 한다.
 */
class Picking : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, tr("사진과 파일 고르기"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_alert).setContentTitle(tr("고르는 동안 앱을 열어 두고 있어요"))
            .setVisibility(Notification.VISIBILITY_PUBLIC).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE) else startForeground(ID, notification)
        // 그 사이 이미 골랐다. 띄우기 전에 멈추면 Android가 앱을 끝내므로 띄운 뒤에 멈춘다.
        if (!open) stopSelf()
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) = stopSelf()

    companion object {
        private const val CHANNEL = "picking"
        private const val ID = 3
        const val LONGEST_MS = 60_000L

        /** 앱을 떠난 뒤 잠그기까지 기다릴 시간. */
        val leaveMs get() = if (open) LONGEST_MS else 5_000L

        @Volatile
        var open = false
            private set

        /** 고르는 화면을 띄우기 직전에 부른다. 켜지 못하면 고르는 동안에도 평소처럼 5초 뒤에 잠근다. */
        fun begin(context: Context) {
            try {
                context.startForegroundService(Intent(context, Picking::class.java))
                open = true
            } catch (_: IllegalStateException) {
                // 앱이 이미 뒤로 갔다.
            }
        }

        /** 고르고 돌아왔을 때 부른다. 여러 번 불러도 된다. */
        fun end(context: Context) {
            if (!open) return
            open = false
            // 아직 뜨지 않은 서비스를 멈추면 Android가 앱을 끝낸다. 뜬 뒤에 스스로 멈추게 한 번 더 부른다.
            try {
                context.startService(Intent(context, Picking::class.java))
            } catch (_: IllegalStateException) {
                context.stopService(Intent(context, Picking::class.java))
            }
        }
    }
}
