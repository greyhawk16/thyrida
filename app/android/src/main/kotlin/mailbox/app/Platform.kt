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
    fun openDatabase(key: ByteArray): Db
    fun deleteDatabase()
    suspend fun dial(url: String, listener: LinkListener): Link

    /** 메모리에 남은 열쇠와 대화를 덮어쓰고 앱을 끝낸다. */
    fun exit()
}

class AndroidPlatform(context: Context) : Platform {
    private val dir = context.noBackupFilesDir
    private val database = File(dir, "phone.db")

    override val keys = KeystoreKeys()
    override val state = AtomicStateFile(File(dir, "lock"))
    override val hash = Argon2
    override fun openDatabase(key: ByteArray) = CipherDb(database, key)
    override fun deleteDatabase() = CipherDb.delete(database)
    override suspend fun dial(url: String, listener: LinkListener) = KtorLink.dial(url, listener)
    override fun exit() = try {
        Wipe.wipeAndExit()
    } finally {
        Process.killProcess(Process.myPid())
    }
}
