package mailbox.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import mailbox.app.ui.NoticePage

/** 서버가 받아 주지 않아 앱이 스스로 끝난 까닭을 보여 준다. 대화와 열쇠가 있던 프로세스는 이미 끝났다. */
class NoticeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val platform = AndroidPlatform(this)
        Language.current = Language.of(platform.language)
        enableEdgeToEdge()
        setContent {
            NoticePage(intent.getStringExtra(REASON).orEmpty()) {
                platform.wipe()
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
        }
    }

    companion object {
        private const val REASON = "reason"

        fun intent(context: Context, reason: String): Intent = Intent(context, NoticeActivity::class.java)
            .putExtra(REASON, reason).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }
}
