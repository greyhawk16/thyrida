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
            // 처음 켜는 서버는 사진 자리 3 GB를 채운 뒤에야 접속을 받는다. 느린 디스크에서는 30초를 넘기므로
            // msgctl이 기다리는 240초까지 기다린다. 이 시험이 보는 것은 켜지는 속도가 아니라 로그에 남는 것이다.
            val refused = (1..2400).any {
                server.isAlive && runCatching {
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
