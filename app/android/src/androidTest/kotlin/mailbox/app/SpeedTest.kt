package mailbox.app

import android.app.Instrumentation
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
import mailbox.core.AtomicStateFile
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.Invite
import mailbox.core.KtorLink
import mailbox.core.LinkListener
import mailbox.core.Lock
import mailbox.core.UnlockResult
import mailbox.protocol.Id
import mailbox.protocol.ServerInvite
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.Socket
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * 가장 큰 방에서 이 기기가 얼마나 걸리는지 잰다. 나머지 19명과 서버는 컴퓨터에서 돈다(`SpeedTrial.kt`). `speed-test.sh`로만 돌린다.
 * 순서는 컴퓨터에서 같은 것을 재는 `SpeedProbe`와 같다. 이 앱이 만든 키와 파일만 만들고 지운다.
 */
@RunWith(AndroidJUnit4::class)
class SpeedTest {
    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args: Bundle = InstrumentationRegistry.getArguments()
    private val dir = File(instrumentation.targetContext.noBackupFilesDir, "speed")

    private object Quiet : LinkListener {
        override fun onNewMail(mailbox: Id) = Unit
        override fun onClosed() = Unit
    }

    /** 스크립트가 "측정:"으로 시작하는 줄을 모아 보여 준다. */
    private fun say(line: String) = instrumentation.sendStatus(0, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n측정: $line\n") })
    private fun report(what: String, since: Long) = say("$what: ${(System.nanoTime() - since) / 1_000_000} ms")

    private suspend fun <T : Any> until(limit: Duration = 5.minutes, what: suspend () -> T?): T = withTimeout(limit) {
        var found = what()
        while (found == null) {
            delay(50)
            found = what()
        }
        found
    }

    @Test
    fun twentyPeopleRoom() {
        val server = args.getString("server")
        assumeTrue("speed-test.sh로만 돌린다", server != null)
        dir.deleteRecursively()
        dir.mkdirs()
        val keys = KeystoreKeys("speed")
        keys.destroy()
        try {
            runBlocking(Dispatchers.Default) { withTimeout(20.minutes) { measure(keys, server!!, args.getString("big")!!, args.getString("old")!!) } }
        } finally {
            keys.destroy()
            dir.deleteRecursively()
        }
    }

    private suspend fun measure(keys: KeystoreKeys, server: String, big: String, old: String) {
        val db = File(dir, "db")
        val lock = Lock(keys, AtomicStateFile(File(dir, "lock")), Argon2, { CipherDb.delete(db) }) { KtorLink.dial(it, Quiet) }
        lock.join(ServerInvite.decode(server), PASSWORD.toCharArray())

        suspend fun opened(body: suspend (Engine, Long) -> Unit) = coroutineScope {
            val t = System.nanoTime()
            val access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
            report("잠금 풀기(비밀번호 확인)", t)
            access.databaseKey.use { CipherDb(db, it) }.use {
                val engine = Engine(it, access, object : EngineEvents {})
                val running = launch { engine.run { l -> KtorLink.dial(access.url, l) } }
                until { engine.connected.takeIf { on -> on } }
                // 접속하면서 하는 맞추기가 끝나야 돌아온다.
                engine.sync()
                report("잠금 풀기부터 밀린 것을 다 받기까지", t)
                body(engine, t)
                running.cancelAndJoin()
                engine.disconnect()
            }
            access.forget()
        }

        var room = 0L
        opened { engine, _ ->
            engine.acceptInvite(Invite.decode(big), "방장")
            engine.acceptInvite(Invite.decode(old), "옛 방장")
            val offer = until { engine.roomInvites().find { it.room == BIG_ROOM } }
            var t = System.nanoTime()
            room = engine.acceptRoomInvite(offer.id, BIG_ROOM, PHONE)
            until { engine.rooms().single { it.id == room }.takeIf { r -> r.members.count { it.connected } == PEOPLE - 1 } }
            report("20명 방에 들어가 19명 모두와 연결", t)
            engine.openRoom(room)
            val took = List(21) {
                t = System.nanoTime()
                engine.sendToRoom(room, "폰이 쓴 글 $it")
                System.nanoTime() - t
            }.sorted()
            say("19명에게 글 하나 보내기: 가운데 ${took[10] / 1_000_000} ms, 가장 긴 것 ${took.last() / 1_000_000} ms")
            engine.sendToRoom(room, BACKLOG_ASK)
        }
        // 19명이 다 보내면 컴퓨터가 옆 포트를 연다. 그때까지 폰은 잠겨 있다.
        val sent = URI(ServerInvite.decode(server).url).port + 1
        until { runCatching { Socket("127.0.0.1", sent).close() }.isSuccess.takeIf { it } }
        opened { engine, unlocked ->
            val expected = (PEOPLE - 1) * BACKLOG_EACH
            engine.openRoom(room)
            until {
                do { val more = engine.loadOlderInRooms() } while (more)
                engine.roomHistory(room).count { it.sender != 0L && it.event == null }.takeIf { it >= expected }
            }
            report("잠금 풀기부터 밀린 글 ${expected}개가 방에 보이기까지", unlocked)
            val offer = until { engine.roomInvites().find { it.room == OLD_ROOM } }
            val t = System.nanoTime()
            val joined = engine.acceptRoomInvite(offer.id, OLD_ROOM, PHONE)
            until { engine.rooms().single { it.id == joined }.takeIf { it.viceLimit == OLD_ROOM_VICES } }
            report("기록 4,000개인 방에 들어가 기록을 모두 받기", t)
        }
        say("아래 둘은 기록 4,000개인 방이 있을 때다")
        opened { engine, unlocked ->
            engine.rooms()
            report("잠금 풀기부터 방 목록이 나오기까지", unlocked)
        }
    }

    /** 컴퓨터 쪽(`SpeedTrial.kt`)의 값과 같아야 한다. */
    private companion object {
        const val PASSWORD = "시험용 비밀번호 1234"
        const val PEOPLE = 20
        const val BIG_ROOM = "큰 방"
        const val OLD_ROOM = "오래된 방"
        const val OLD_ROOM_VICES = 3
        const val PHONE = "폰"
        const val BACKLOG_ASK = "밀린 글을 보내 줘"
        const val BACKLOG_EACH = 10
    }
}
