package mailbox.server

import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.readText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LogTest {
    /** 진짜 프로세스로 돌려야 라이브러리마다 다른 로그 출력까지 볼 수 있다. */
    @Test
    fun failedHandshakesLeaveNoTrace() {
        val dir = Files.createTempDirectory("log")
        val port = ServerSocket(0).use { it.localPort }
        val log = dir.resolve("log")
        val java = Path(System.getProperty("java.home"), "bin", "java").toString()
        val server = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "mailbox.server.MainKt", "run", "$dir/data", "$port")
            .apply { environment().keys.removeAll { it.endsWith("JAVA_OPTIONS") || it == "JAVA_TOOL_OPTIONS" } }
            .redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            val refused = (1..300).any {
                runCatching {
                    Socket("127.0.0.1", port).use { s ->
                        s.soTimeout = 5_000
                        s.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray())
                        s.getInputStream().readAllBytes()
                    }
                }.onFailure { Thread.sleep(100) }.isSuccess
            }
            assertTrue(refused)
            Thread.sleep(500)
        } finally {
            server.destroy()
            server.waitFor(10, TimeUnit.SECONDS)
        }
        assertEquals("", log.readText())
        dir.toFile().deleteRecursively()
    }
}
