package mailbox.app

import android.app.Activity
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import mailbox.core.Access
import mailbox.core.AtomicStateFile
import mailbox.core.DeviceKeys
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.KtorLink
import mailbox.core.Link
import mailbox.core.LinkListener
import mailbox.core.Lock
import mailbox.core.PasswordChange
import mailbox.core.UnlockResult
import mailbox.protocol.Id
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.ServerInvite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 칩 안의 키를 쓰는 잠금이 앱이 죽거나 폰을 껐다 켜도 이어지는지 본다. 프로세스를 넘나들므로 `phase`를 바꿔 가며 여러 번 부른다.
 * first: 가입, 열기, 비밀번호 바꾸기, 예전 계산과 시간 견주기. before/after: 가입 요청을 보내기 직전, 답을 받은 직후에 앱을 죽인다.
 * resume: 죽은 가입을 잇는다. again: 첫 계정을 새 비밀번호로 연다(폰을 껐다 켠 뒤에도 부른다). clean: 키와 파일을 지운다.
 */
@RunWith(AndroidJUnit4::class)
class ChipLockTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val dir = File(instrumentation.targetContext.noBackupFilesDir, "chip-lock")

    private object Quiet : LinkListener {
        override fun onNewMail(mailbox: Id) = Unit
        override fun onClosed() = Unit
    }

    private inner class Phone(private val name: String, old: Boolean = false, private val die: String? = null) {
        private val real = KeystoreKeys("chip-$name")
        private val keys = if (old) object : DeviceKeys by real {
            override fun createAgreement() = false
        } else real
        val db = File(dir, "$name.db")
        val lock = Lock(keys, AtomicStateFile(File(dir, "$name.lock")), Argon2, { CipherDb.delete(db) }) { url -> Dying(KtorLink.dial(url, Quiet)) }

        suspend fun open(password: String): Access = lock.unlock(password.toCharArray()).let {
            assertTrue("$name: ${it::class.java.simpleName}", it is UnlockResult.Unlocked)
            (it as UnlockResult.Unlocked).access
        }

        fun destroy() = real.destroy()

        private inner class Dying(private val link: Link) : Link by link {
            override suspend fun request(req: Request): Response {
                val join = req is Request.Join
                if (join && die == "before") Process.killProcess(Process.myPid())
                val res = link.request(req)
                if (join && die == "after") Process.killProcess(Process.myPid())
                return res
            }
        }
    }

    private fun report(line: String) =
        instrumentation.sendStatus(Activity.RESULT_FIRST_USER, Bundle().apply { putString("result", line) })

    private fun invite(at: Int) = ServerInvite.decode(args.getString("invites")!!.split(",")[at])

    private inline fun time(times: Int, body: () -> Unit): String {
        val ms = List(times) {
            val start = System.nanoTime()
            body()
            (System.nanoTime() - start) / 1e6
        }.sorted()
        return "중앙값 %.0f ms, 최소 %.0f, 최대 %.0f (%d번)".format(ms[times / 2], ms.first(), ms.last(), times)
    }

    @Test
    fun step() = runBlocking {
        val phase = args.getString("phase")
        assumeTrue("손으로만 돌린다", phase != null)
        when (phase) {
            "first" -> first()
            "before", "after" -> {
                Phone(phase, die = phase).lock.join(invite(if (phase == "before") 2 else 3), FIRST.toCharArray())
                error("죽지 않았다")
            }
            "resume" -> for (name in listOf("before", "after")) {
                val phone = Phone(name)
                report("$name: 죽은 뒤의 상태 ${phone.lock.state()}, version ${phone.lock.version()}")
                assertEquals(Lock.State.JOINING, phone.lock.state())
                phone.lock.resumeJoin(FIRST.toCharArray())
                phone.open(FIRST)
                report("$name: 이어서 가입하고 열림, version ${phone.lock.version()}")
            }
            "again" -> {
                val phone = Phone("new")
                report("다시 켠 프로세스에서 새 비밀번호로 열기 (version ${phone.lock.version()}): " + time(5) { phone.open(SECOND) })
            }
            "clean" -> {
                for (name in listOf("new", "old", "before", "after")) Phone(name).destroy()
                dir.deleteRecursively()
                report("지움")
            }
            else -> error("모르는 단계 $phase")
        }
    }

    private suspend fun first() {
        dir.deleteRecursively()
        dir.mkdirs()
        val new = Phone("new")
        val old = Phone("old", old = true)
        new.lock.join(invite(0), FIRST.toCharArray())
        old.lock.join(invite(1), FIRST.toCharArray())
        report("가입한 계산 방법: 그대로 version ${new.lock.version()}, 키 합의를 끈 쪽 version ${old.lock.version()}")
        // 번갈아 재서 폰이 느려지거나 빨라지는 것이 한쪽에만 들어가지 않게 한다.
        repeat(2) {
            report("version ${new.lock.version()} 열기: " + time(10) { new.open(FIRST) })
            report("version ${old.lock.version()} 열기: " + time(10) { old.open(FIRST) })
        }
        val access = new.open(FIRST)
        val key = access.databaseKey.use { it.copyOf() }
        access.databaseKey.use { CipherDb(new.db, it) }.use { db ->
            val engine = Engine(db, access, object : EngineEvents {})
            engine.connect(KtorLink.dial(access.url, engine))
            assertEquals(PasswordChange.CHANGED, engine.changePassword(FIRST.toCharArray(), SECOND.toCharArray()))
            engine.disconnect()
        }
        assertTrue("옛 비밀번호로 열렸다", new.lock.unlock(FIRST.toCharArray()) is UnlockResult.Wrong)
        assertTrue("데이터베이스 열쇠가 바뀌었다", new.open(SECOND).databaseKey.use { it.contentEquals(key) })
        report("비밀번호 바꾸기: 새 비밀번호로 열리고 옛 비밀번호로는 열리지 않음, version ${new.lock.version()}")
    }

    private companion object {
        const val FIRST = "처음에 정한 시험 비밀번호"
        const val SECOND = "새로 정한 시험 비밀번호"
    }
}
