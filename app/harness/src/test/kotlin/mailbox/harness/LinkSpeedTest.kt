package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.KtorLink
import mailbox.core.UnlockResult
import mailbox.protocol.Id
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.ServerInvite
import mailbox.protocol.SlotData
import mailbox.server.Core
import mailbox.server.startServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import kotlin.random.Random

/** 실제 소켓으로 오갈 때만 드러나는 것을 본다. */
class LinkSpeedTest {
    @Test
    @DisplayName("보관함 쓰기처럼 큰 요청이 소켓에서 묵지 않는다")
    fun largeRequestIsNotHeldBack() = runBlocking {
        val dir = tempDir()
        val port = ServerSocket(0).use { it.localPort }
        val core = Core(dir.resolve("server"), capacity = 4, parcelCapacity = 64, fill = false)
        val server = startServer(core, port).start()
        try {
            val lock = testLock(dir, "p") { KtorLink.dial(it, NoListener) }
            lock.join(ServerInvite("ws://127.0.0.1:$port/v1", core.invite()), PASSWORD.toCharArray())
            val access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
            val link = KtorLink.dial(access.url, NoListener)
            Engine(JdbcDb(dir.resolve("p.db"), durable = false), access, object : EngineEvents {}).connect(link)
            var tag = (link.request(Request.GroupVault(Request.VaultHead)) as Response.Vault).tag
            suspend fun write(slot: Int) {
                val next = Id(Random.nextBytes(16))
                val slots = listOf(0, slot).map { SlotData(it, Random.nextBytes(4096)) }
                assertEquals(Response.Ok, link.request(Request.GroupVault(Request.VaultWrite(tag, next, slots))))
                tag = next
            }
            repeat(20) { write(it + 1) }
            val began = System.nanoTime()
            repeat(50) { write(it + 1) }
            val each = (System.nanoTime() - began) / 50 / 1e6
            println("8 KB 보관함 쓰기: 하나에 %.1f ms".format(each))
            // 모아 보내게 두면 두 번에 나뉜 요청의 뒤쪽이 앞쪽의 확인을 기다려 하나에 40 ms를 넘는다. 바로 보내면 몇 ms다.
            assertTrue(each < 25, "하나에 $each ms")
            link.close()
        } finally {
            server.stop(0, 0)
            core.close()
            dir.toFile().deleteRecursively()
        }
    }
}
