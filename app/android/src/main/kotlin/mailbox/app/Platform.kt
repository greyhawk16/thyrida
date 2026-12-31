package mailbox.app

import android.content.Context
import android.os.Process
import mailbox.core.AtomicStateFile
import mailbox.core.Db
import mailbox.core.DeviceKeys
import mailbox.core.KtorLink
import mailbox.core.Link
import mailbox.core.LinkListener
import mailbox.core.PasswordHash
import mailbox.core.StateFile
import java.io.File

/** 화면 아래에서 쓰는 폰의 기능. PC 화면 시험에서는 다른 것으로 바꾼다. */
interface Platform {
    val keys: DeviceKeys
    val state: StateFile
    val hash: PasswordHash
    /** 사용자가 고른 언어. 고른 적이 없으면 null. */
    var language: String?

    /** 새 메시지 알림을 켰는지. 잠긴 동안에도 알아야 하므로 언어처럼 암호화하지 않은 파일에 둔다. */
    var alert: Boolean

    /**
     * 비밀번호 자판을 섞는지. 잠금 화면이 알아야 하므로 암호화하지 않은 작은 파일에 둔다. 적은 적이 없으면 섞는다.
     * 계정을 여는 데 쓰는 파일([state])에는 두지 않는다. 그 파일은 잘못 쓰면 계정을 잃는다.
     */
    var mixPasswordKeys: Boolean

    /** [alert]에 맞춰 알림을 기다리기 시작하거나 멈추고, 떠 있던 새 메시지 알림을 지운다. */
    fun updateAlert()
    fun openDatabase(key: ByteArray): Db
    fun deleteDatabase()

    /** [unverified]의 뜻은 [KtorLink.dial]에 있다. */
    suspend fun dial(url: String, listener: LinkListener, unverified: Boolean = false): Link

    /** 버리는 메모리를 먼저 지우는 장치가 켜졌는지. [Wipe.guard]를 본다. */
    val guarded: Boolean

    /** 메모리에 남은 열쇠와 대화를 덮어쓰고 앱을 끝낸다. [reason]이 있으면 까닭을 알리는 화면을 남긴다. */
    fun exit(reason: String? = null)
}

class AndroidPlatform(private val context: Context, override val guarded: Boolean = false) : Platform {
    private val dir = context.noBackupFilesDir
    private val database = File(dir, "phone.db")

    override val keys = KeystoreKeys()
    override val state = AtomicStateFile(File(dir, "lock"))
    override val hash = Argon2
    private val chosen = File(dir, "language")
    override var language: String?
        get() = chosen.takeIf { it.exists() }?.readText()
        set(tag) = if (tag == null) Unit.also { chosen.delete() } else chosen.writeText(tag)

    private val alertOn = File(dir, "alert")
    override var alert: Boolean
        get() = alertOn.exists()
        set(on) {
            if (on) alertOn.createNewFile() else alertOn.delete()
        }

    /** 끈 것만 파일로 남긴다. 파일이 없으면 켜진 것이다. */
    private val plainKeys = File(dir, "plain-password-keys")
    override var mixPasswordKeys: Boolean
        get() = !plainKeys.exists()
        set(on) {
            if (on) plainKeys.delete() else plainKeys.createNewFile()
        }

    override fun updateAlert() = AlertService.update(context, alert)

    /** 이 폰의 키와 데이터를 지운다. 순서는 [mailbox.core.Lock.wipe]와 같다. */
    fun wipe() {
        keys.destroy()
        deleteDatabase()
        state.delete()
        mixPasswordKeys = true
        alert = false
        updateAlert()
    }

    override fun openDatabase(key: ByteArray) = CipherDb(database, key)
    override fun deleteDatabase() = CipherDb.delete(database)
    override suspend fun dial(url: String, listener: LinkListener, unverified: Boolean) =
        KtorLink.dial(url, listener, unverified = unverified)
    override fun exit(reason: String?) = try {
        if (reason != null) context.startActivity(NoticeActivity.intent(context, reason))
        Wipe.wipeAndExit()
    } finally {
        Process.killProcess(Process.myPid())
    }
}
