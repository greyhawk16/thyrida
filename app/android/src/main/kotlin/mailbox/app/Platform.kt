package mailbox.app

import android.content.Context
import android.content.pm.PackageManager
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

    /** 비밀번호를 친 뒤 막대를 문질러야 넘기는지. [mixPasswordKeys]와 같은 파일에 둔다. 적은 적이 없으면 문지르지 않는다. */
    var rubToOpen: Boolean

    /**
     * 비밀번호가 숫자만인지. 잠금 화면이 숫자판으로 열리게 [mixPasswordKeys]와 같은 파일에 둔다. 길이는 적지 않는다.
     * 폰을 분석하는 사람은 비밀번호가 숫자라는 것을 알게 된다.
     */
    var digitPassword: Boolean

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

    // 별도 칩이 있다고 알리는 폰에서만 그 칩을 청한다.
    override val keys = KeystoreKeys(strongBox = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE))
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

    private val passwordKeys = PasswordKeysFile(File(dir, "password-keys"))
    override var mixPasswordKeys by passwordKeys::mixed
    override var rubToOpen by passwordKeys::rub
    override var digitPassword by passwordKeys::digits

    override fun updateAlert() = AlertService.update(context, alert)

    /** 이 폰의 키와 데이터를 지운다. 순서는 [mailbox.core.Lock.wipe]와 같다. */
    fun wipe() {
        keys.destroy()
        deleteDatabase()
        state.delete()
        mixPasswordKeys = true
        rubToOpen = false
        digitPassword = false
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

/**
 * 비밀번호 자판을 섞는지, 문질러서 여는지, 비밀번호가 숫자만인지를 적는 작은 파일. 암호화하지 않는다.
 * 처음 값(섞음, 문지르지 않음, 숫자만이 아님)과 다를 때만 파일이 있다. 파일이 없거나 읽을 수 없으면 처음 값이다.
 * 글자 하나다. 1은 섞지 않음, 2는 문지름, 4는 숫자 비밀번호이고, 겹치면 더한다.
 */
class PasswordKeysFile(private val file: File) {
    private var bits: Int
        get() = runCatching { file.readText().toInt() }.getOrNull()?.takeIf { it in 1..7 } ?: 0
        set(bits) {
            if (bits == 0) {
                file.delete()
            } else {
                // 쓰다 꺼져도 반만 쓴 파일이 남지 않게 한다. 저장할 자리가 없어 못 쓰면 옛 값 그대로다. 화면은 파일을 다시 읽어 그린다.
                val next = File(file.path + ".new")
                runCatching {
                    next.writeText(bits.toString())
                    next.renameTo(file)
                }
            }
        }

    var mixed: Boolean
        get() = bits and 1 == 0
        set(on) {
            bits = (bits and 6) or (if (on) 0 else 1)
        }

    var rub: Boolean
        get() = bits and 2 != 0
        set(on) {
            bits = (bits and 5) or (if (on) 2 else 0)
        }

    var digits: Boolean
        get() = bits and 4 != 0
        set(on) {
            bits = (bits and 3) or (if (on) 4 else 0)
        }
}
