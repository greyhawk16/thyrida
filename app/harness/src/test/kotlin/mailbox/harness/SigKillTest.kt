package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.protocol.ServerAddress
import mailbox.protocol.ServerInvite
import mailbox.core.UnlockResult
import mailbox.protocol.unhex
import mailbox.server.Core
import mailbox.server.Tls
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.File
import java.net.ServerSocket
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.random.Random

/** 앱 두 개와 서버를 실제 프로세스로 띄우고 kill -9로 죽인다. 소켓과 WebSocket도 실제로 쓴다. */
class SigKillTest {
    private val dir = tempDir()

    private fun start(main: String, vararg args: String): Process {
        // libsignal이 네이티브 파일을 임시 폴더에 풀어 놓는데, 죽으면 지우지 못한다.
        val tmp = dir.resolve("tmp").also { it.toFile().pruneOldest(); it.createDirectories() }
        return ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-Xmx256m", "-XX:TieredStopAtLevel=1", "-Djava.io.tmpdir=$tmp",
            "-cp", System.getProperty("java.class.path"), main, *args,
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(dir.resolve("log").toFile())).start()
    }

    /** 살아 있는 프로세스가 쓰는 최근 것은 남긴다. */
    private fun File.pruneOldest() {
        listFiles()?.sortedByDescending { it.lastModified() }?.drop(8)?.forEach { it.deleteRecursively() }
    }

    @Test
    @DisplayName("프로세스를 kill -9로 되풀이해 죽여도 유실, 중복, 메시지 키 재사용이 없다")
    fun kill9() {
        val seconds = Integer.getInteger("sigkill.seconds", 40)
        val rnd = Random(System.nanoTime())
        val port = ServerSocket(0).use { it.localPort }
        val server = dir.resolve("server")
        val names = listOf("a", "b")
        Core(server, capacity = 8, parcelCapacity = 64, fill = false).use { core -> runBlocking {
            for (n in names) {
                val invite = ServerInvite(ServerAddress("wss://127.0.0.1:$port/v1", Tls.open(server).fingerprint).toString(), core.invite())
                testLock(dir, n) { LoopbackLink(core, NoListener) }.join(invite, PASSWORD.toCharArray())
            }
        } }
        val launch = listOf(
            { start("mailbox.server.MainKt", "run", server.toString(), port.toString()) },
            { start("mailbox.harness.BotKt", dir.toString(), "a", "b") },
            { start("mailbox.harness.BotKt", dir.toString(), "b", "a") },
        )
        val running = launch.map { it() }.toMutableList()
        val kills = IntArray(3)
        try {
            val end = System.nanoTime() + seconds * 1_000_000_000L
            Thread.sleep(2_500)
            while (System.nanoTime() < end) {
                // 대부분은 메시지가 오가는 중에, 나머지는 막 켜지는 중에 죽인다.
                // 시간으로만 정하면 PC가 바쁠 때 켜지기도 전에 죽이는 일만 되풀이된다.
                if (rnd.nextInt(4) != 0) awaitProgress()
                Thread.sleep(rnd.nextLong(50, 1_000))
                val i = rnd.nextInt(3)
                assertTrue(running[i].isAlive, { "저절로 죽음: " + dir.resolve("log").readText().takeLast(3_000) })
                running[i].destroyForcibly().waitFor()
                kills[i]++
                running[i] = launch[i]()
            }
        } finally {
            running.forEach { it.destroyForcibly().waitFor() }
        }
        verify(server, names, kills)
        dir.toFile().deleteRecursively()
    }

    private fun accepted() = listOf("a", "b").sumOf { n ->
        dir.resolve("$n.ledger").toFile().takeIf { it.exists() }?.readLines()?.count { it.startsWith("OK ") } ?: 0
    }

    private fun awaitProgress() {
        val before = accepted()
        val limit = System.nanoTime() + 20_000_000_000L
        while (accepted() == before && System.nanoTime() < limit) Thread.sleep(20)
    }

    private fun verify(server: Path, names: List<String>, kills: IntArray) = runBlocking {
        val keys = KeyLedger()
        val ledgers = names.associateWith { dir.resolve("$it.ledger").readLines() }
        // 두 앱은 서로 다른 래칫 키를 쓰므로 장부 하나로 함께 검사한다.
        ledgers.values.flatten().filter { it.startsWith("KEY ") }.forEach { line ->
            // 죽으면서 반만 적힌 줄은 나가기 전에 적은 것이라 검사할 필요가 없다.
            runCatching { line.removePrefix("KEY ").unhex() }.getOrNull()?.let { bytes ->
                runCatching { KeyLedger.describe(bytes) }.onSuccess { keys.record(bytes) }
            }
        }
        Core(server, capacity = 8, parcelCapacity = 64, fill = false).use { core ->
            var undecryptable = 0
            val events = object : EngineEvents {
                override fun onUndecryptable(contact: Long) { undecryptable++ }
            }
            val engines = names.associateWith { n ->
                val open = testLock(dir, n) { LoopbackLink(core, NoListener) }.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked
                Engine(JdbcDb(dir.resolve("$n.db")), open.access, events)
            }
            engines.values.forEach { it.connect(LoopbackLink(core, it)) }
            repeat(6) { engines.values.forEach { it.sync() } }
            assertEquals(0, undecryptable)
            var accepted = 0
            var inRoom = 0
            var moved = 0
            for (from in names) {
                val to = names.single { it != from }
                val engine = engines.getValue(to)
                do { val more = engine.loadOlder() } while (more)
                val got = engine.history(engine.contacts().single().id).filter { !it.outgoing }.map { it.text.substringAfter('#').toInt() }
                assertEquals(got.distinct(), got, "$from->$to 중복")
                assertEquals(got.sorted(), got, "$from->$to 순서")
                val ok = ledgers.getValue(from).filter { it.startsWith("OK ") }.map { it.removePrefix("OK ").toInt() }
                assertEquals(emptyList<Int>(), ok - got.toSet(), "$from->$to 유실")
                val tried = ledgers.getValue(from).filter { it.startsWith("TRY ") }.map { it.removePrefix("TRY ").toInt() }.toSet()
                assertEquals(emptyList<Int>(), got - tried, "$from->$to 보내지 않은 것")
                accepted += ok.size

                // 둘이 함께 있는 방도 같은 기준으로 본다.
                // 방장을 넘길 때마다 방이 닫히고 새 방으로 이어진다. 이어진 순서대로 모두 읽는다.
                val rooms = engine.rooms()
                val line = generateSequence(rooms.single { it.previous == null }) { r -> rooms.find { it.previous == r.id } }.toList()
                assertEquals(rooms.size, line.size, "$to: 이어지지 않은 방이 있다")
                val room = line.last()
                assertTrue(room.joined && room.members.single().connected, "$to: 방에 들어가지 못함")
                assertTrue(!room.closed && !room.forked, "$to: 마지막 방이 닫혔거나 깨짐")
                val all = line.flatMap { r ->
                    engine.openRoom(r.id)
                    do { val more = engine.loadOlderInRooms() } while (more)
                    engine.roomHistory(r.id)
                }
                moved = maxOf(moved, line.size - 1)
                // 들어옴의 표시는 죽었다 살아나도, 방을 옮겨도 한 번만 남는다.
                assertTrue(all.count { it.event != null } <= 1, "$to: 방의 표시 ${all.count { it.event != null }}개")
                val texts = all.filter { it.sender != 0L && it.event == null }
                assertTrue(texts.none { it.missingBefore }, "$from->$to 방에서 받지 못한 글이 있다고 나옴")
                val gotInRoom = texts.map { it.text.substringAfter("*#").toInt() }
                assertEquals(gotInRoom.distinct(), gotInRoom, "$from->$to 방 중복")
                assertEquals(gotInRoom.sorted(), gotInRoom, "$from->$to 방 순서")
                val okInRoom = ledgers.getValue(from).filter { it.startsWith("GOK ") }.map { it.removePrefix("GOK ").toInt() }
                assertEquals(emptyList<Int>(), okInRoom - gotInRoom.toSet(), "$from->$to 방 유실")
                val triedInRoom = ledgers.getValue(from).filter { it.startsWith("GTRY ") }.map { it.removePrefix("GTRY ").toInt() }.toSet()
                assertEquals(emptyList<Int>(), gotInRoom - triedInRoom, "$from->$to 방에 쓰지 않은 것")
                inRoom += okInRoom.size
            }
            assertTrue(accepted > 50, "주고받은 메시지가 너무 적다: $accepted")
            assertTrue(inRoom > 30, "방에 쓴 글이 너무 적다: $inRoom")
            assertTrue(moved >= 1, "방장을 넘겨 옮긴 적이 없다")
            println("kill -9: 서버 ${kills[0]}, 앱 ${kills[1]} + ${kills[2]}. 메시지 $accepted, 방의 글 $inRoom, 옮긴 방 $moved, 검사한 암호문 ${keys.count}")
        }
    }
}
