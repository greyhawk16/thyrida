package mailbox.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Path

class GateTest {
    @TempDir
    lateinit var dir: Path

    private fun open(s: Socket) = try {
        s.soTimeout = 100
        s.getInputStream().read() >= 0
    } catch (_: SocketTimeoutException) {
        true
    } catch (_: IOException) {
        false
    }

    @Test
    @DisplayName("증명하지 않은 연결은 주소마다 몇 개만 받고, 시간이 지나면 끊는다")
    fun strangersAreLimited() {
        val port = ServerSocket(0).use { it.localPort }
        val core = Core(dir, capacity = 8, parcelCapacity = 64, fill = false)
        val server = startServer(core, port, gate = Gate(perAddress = 5, seconds = 2)).start(wait = false)
        try {
            val first = List(12) { Socket("127.0.0.1", port) }
            Thread.sleep(300)
            assertEquals(5, first.count(::open))
            Thread.sleep(2_500)
            assertEquals(0, first.count(::open))
            // 끊긴 자리는 다시 쓸 수 있다.
            val again = List(5) { Socket("127.0.0.1", port) }
            Thread.sleep(300)
            assertEquals(5, again.count(::open))
            (first + again).forEach { it.close() }
        } finally {
            server.stop(0, 0)
            core.close()
        }
    }
}
