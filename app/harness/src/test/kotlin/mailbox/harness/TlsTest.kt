package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.AccessRefused
import mailbox.core.KtorLink
import mailbox.core.Lock
import mailbox.core.LinkLost
import mailbox.core.UnlockResult
import mailbox.core.meet
import mailbox.protocol.ServerAddress
import mailbox.protocol.ServerInvite
import mailbox.protocol.ServerPhrase
import mailbox.protocol.Words
import mailbox.protocol.hex
import mailbox.server.Admin
import mailbox.server.createInvite
import mailbox.server.listMembers
import mailbox.server.Core
import mailbox.server.Tls
import mailbox.server.startServer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
        Core(home, capacity = 8, parcelCapacity = 64, fill = false).use { core ->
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

    @Test
    @DisplayName("불러 준 문구로 서버를 찾고, 인증서를 바꿔치기한 서버나 틀린 문구에는 비밀을 주지 않는다")
    fun phrase() = runBlocking {
        val home = dir.resolve("server")
        val tls = Tls.open(home)
        val phrase = ServerPhrase.random("127.0.0.1")!!
        assertEquals("wss://127.0.0.1/v1", ServerPhrase.parse(phrase.words(Words.KOREAN).joinToString(" "))!!.url)
        assertArrayEquals(phrase.secret(), ServerPhrase.parse(phrase.words(Words.ENGLISH).joinToString(" "))!!.secret())
        createInvite(home, System.currentTimeMillis(), phrase.secret())
        suspend fun dial(port: Int) = KtorLink.dial("wss://127.0.0.1:$port/v1", NoListener, unverified = true)
        // 가운데에 끼어든 서버. 자기 인증서로 받아 진짜 서버의 증명을 구할 수 있어도 지문이 다르다.
        val fake = Tls.open(dir.resolve("fake"))
        Core(home, fingerprint = tls.fingerprint, capacity = 8, parcelCapacity = 64, fill = false).use { core ->
            val running = listOf(startServer(core, PORT, tls).start(), startServer(core, PORT + 1, fake).start())
            val admin = Admin.listen(core, home)
            try {
                assertThrows(AccessRefused::class.java) { runBlocking { meet(ServerPhrase.random("127.0.0.1")!!) { dial(PORT) } } }
                assertThrows(AccessRefused::class.java) { runBlocking { meet(phrase) { dial(PORT + 1) } } }
                val invite = meet(phrase) { dial(PORT) }
                assertArrayEquals(tls.fingerprint, ServerAddress.parse(invite.url).fingerprint)
                val lock = testLock(dir, "me") { KtorLink.dial(it.replace("/v1", ":$PORT/v1"), NoListener) }
                lock.join(invite, PASSWORD.toCharArray())
                assertThrows(AccessRefused::class.java) { runBlocking { meet(phrase) { dial(PORT) } } }

                // 관리 명령은 다른 프로세스에서 온다.
                val me = listMembers(home).single()
                assertEquals(me, Admin.parse(me.bytes.hex().chunked(4).joinToString(" ")))
                assertTrue(Admin.remove(home, me))
                assertFalse(Admin.remove(home, me))
                assertEquals(UnlockResult.Missing, lock.unlock(PASSWORD.toCharArray()))
            } finally {
                admin.close()
                running.forEach { it.stop(0, 500) }
            }
        }
    }

    private companion object {
        const val PORT = 18095
    }
}
