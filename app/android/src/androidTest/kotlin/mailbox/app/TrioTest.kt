package mailbox.app

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mailbox.core.Access
import mailbox.core.AtomicStateFile
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.KtorLink
import mailbox.core.LinkListener
import mailbox.core.Lock
import mailbox.core.Phrase
import mailbox.core.Status
import mailbox.core.UnlockResult
import mailbox.protocol.Id
import mailbox.protocol.ServerInvite
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * 기기 세 대에서 동시에 돌려 서로 대화시킨다. `trio-test.sh`가 기기마다 번호를 정해 준다.
 * 중간에 한 번씩 잠갔다가 열고, 그동안 온 메시지까지 빠짐없이 한 번씩만 왔는지 확인한다.
 */
@RunWith(AndroidJUnit4::class)
class TrioTest {
    private val args: Bundle = InstrumentationRegistry.getArguments()
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "trio")

    private object Quiet : LinkListener {
        override fun onNewMail(mailbox: Id) = Unit
        override fun onClosed() = Unit
    }

    @Test
    fun threeDevicesTalk() {
        val me = args.getString("device")?.toInt()
        assumeTrue("trio-test.sh로만 돌린다", me != null)
        dir.deleteRecursively()
        dir.mkdirs()
        val keys = KeystoreKeys("trio")
        try {
            runBlocking(Dispatchers.Default) { withTimeout(5.minutes) { talk(me!!, keys) } }
        } finally {
            keys.destroy()
            dir.deleteRecursively()
        }
    }

    private suspend fun talk(me: Int, keys: KeystoreKeys) {
        val db = File(dir, "db")
        val lock = Lock(keys, AtomicStateFile(File(dir, "lock")), Argon2, { CipherDb.delete(db) }) { KtorLink.dial(it, Quiet) }
        lock.join(ServerInvite.decode(args.getString("invite")!!), PASSWORD.toCharArray())
        // 문구 n은 기기 n과 그다음 기기가 쓴다. 앞 기기가 초대한다.
        val phrases = args.getString("phrases")!!.split(",").map { Phrase.parse(it.replace('_', ' '))!! }
        val others = listOf((me + 1) % 3, (me + 2) % 3)

        opened(lock, db) { engine ->
            engine.createInvite("${others[0]}", phrases[me], phrases[me].invite(Argon2))
            engine.acceptInvite(phrases[others[1]].invite(Argon2), "${others[1]}")
            while (engine.contacts().count { it.connected } < 2) delay(200)
            sendAll(engine, me, 0 until HALF)
        }
        opened(lock, db) { engine ->
            sendAll(engine, me, HALF until 2 * HALF)
            for (other in others) {
                val id = engine.contacts().single { it.name == "$other" }.id
                val expected = List(2 * HALF) { "$other>$me #$it" }
                while (engine.history(id).count { !it.outgoing } < expected.size) delay(200)
                assertEquals(expected, engine.history(id).filter { !it.outgoing }.map { it.text })
                while (engine.history(id).any { it.outgoing && it.status != Status.DELIVERED }) delay(200)
            }
            // 상대가 보낸 마지막 "받음"까지 처리할 틈을 준다.
            delay(5_000)
        }
    }

    private suspend fun opened(lock: Lock, db: File, body: suspend (Engine) -> Unit) = coroutineScope {
        val access: Access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
        access.databaseKey.use { CipherDb(db, it) }.use {
            val engine = Engine(it, access, object : EngineEvents {})
            val running = launch(Dispatchers.Default) { engine.run { l -> KtorLink.dial(access.url, l) } }
            while (!engine.connected) delay(50)
            body(engine)
            running.cancelAndJoin()
            engine.disconnect()
        }
        access.forget()
    }

    private suspend fun sendAll(engine: Engine, me: Int, numbers: IntRange) {
        val contacts = engine.contacts()
        for (n in numbers) for (c in contacts) {
            engine.openConversation(c.id)
            engine.send(c.id, "$me>${c.name} #$n")
        }
    }

    private companion object {
        const val PASSWORD = "시험용 비밀번호 1234"
        const val HALF = 15
    }
}
