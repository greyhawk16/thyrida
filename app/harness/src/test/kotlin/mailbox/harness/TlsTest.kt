package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.KtorLink
import mailbox.core.Lock
import mailbox.core.LinkLost
import mailbox.core.UnlockResult
import mailbox.protocol.ServerAddress
import mailbox.protocol.ServerInvite
import mailbox.server.Core
import mailbox.server.Tls
import mailbox.server.startServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class TlsTest {
    @TempDir
    lateinit var dir: Path

    @Test
    @DisplayName("지문이 맞는 서버에만 접속하고, 서버를 다시 켜도 인증서가 그대로다")
    fun pinned() = runBlocking {
        val home = dir.resolve("server")
        val tls = Tls.open(home)
        assertArrayEquals(tls.fingerprint, Tls.open(home).fingerprint)
        Core(home).use { core ->
            val running = startServer(core, PORT, tls).start()
            try {
                val url = "wss://127.0.0.1:$PORT/v1"
                val address = ServerAddress(url, tls.fingerprint).toString()
                val lock: Lock = testLock(dir, "me") { KtorLink.dial(it, NoListener) }
                lock.join(ServerInvite(address, core.invite()), PASSWORD.toCharArray())
                assertTrue(lock.unlock(PASSWORD.toCharArray()) is UnlockResult.Unlocked)

                val other = Tls.open(dir.resolve("other")).fingerprint
                for (wrong in listOf(ServerAddress(url, other).toString(), url)) {
                    assertThrows(LinkLost::class.java) { runBlocking { KtorLink.dial(wrong, NoListener) } }
                }
            } finally {
                running.stop(0, 500)
            }
        }
    }

    private companion object {
        const val PORT = 18095
    }
}
