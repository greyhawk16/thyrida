package mailbox.server

import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import mailbox.protocol.Request
import mailbox.protocol.ServerAddress
import mailbox.protocol.ServerInvite
import mailbox.protocol.WATCH_PING
import mailbox.protocol.Wire
import java.io.PrintStream
import kotlin.io.path.Path
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

/** 연결마다 메모리에서만 재는 전송 속도 제한. 넘으면 끊지 않고 천천히 받는다. */
private class Throttle(private val perSecond: Double, private val burst: Double) {
    private var tokens = burst
    private var last = System.nanoTime()

    suspend fun take() {
        val now = System.nanoTime()
        tokens = minOf(burst, tokens + (now - last) / 1e9 * perSecond) - 1
        last = now
        if (tokens < 0) delay((-tokens / perSecond * 1000).toLong())
    }
}

/** [tls]가 없으면 이 컴퓨터 안에서만 접속할 수 있다. 시험에서만 쓴다. */
fun startServer(core: Core, port: Int, tls: Tls? = null): EmbeddedServer<*, *> = embeddedServer(Netty, configure = {
    if (tls == null) {
        connector {
            host = "127.0.0.1"
            this.port = port
        }
    } else {
        sslConnector(tls.store, Tls.ALIAS, { Tls.PASSWORD }, { Tls.PASSWORD }) {
            host = "0.0.0.0"
            this.port = port
            enabledProtocols = listOf("TLSv1.3")
        }
    }
}) {
    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 20.seconds
        maxFrameSize = Limits.FRAME_MAX.toLong()
    }
    launch(Dispatchers.IO) {
        while (isActive) {
            core.housekeeping()
            delay(10.seconds)
        }
    }
    routing {
        webSocket("/v1") {
            // 받는 쪽이 너무 느려 넘치면 끊는다. 알림만 버리면 앱이 새 메시지를 모르고 지나간다.
            val out = Channel<ByteArray>(256)
            val session = core.connect(
                push = { p -> out.trySend(Wire.encode(p)).onFailure { out.close() } },
                kick = { out.close() },
            )
            val writer = launch {
                for (frame in out) send(Frame.Binary(true, frame))
                close()
            }
            val throttle = Throttle(perSecond = 100.0, burst = 500.0)
            try {
                session.start()
                for (frame in incoming) {
                    if (frame !is Frame.Binary) break
                    val (seq, req) = Wire.decodeRequest(frame.readBytes())
                    if (seq == 0) break
                    throttle.take()
                    val res = withContext(Dispatchers.IO) { session.handle(req) }
                    // 잠긴 폰은 내내 연결해 두므로, 확인을 뜸하게 해 배터리를 아낀다.
                    if (req is Request.Watch) pingIntervalMillis = WATCH_PING.inWholeMilliseconds
                    out.trySend(Wire.encode(seq, res)).onFailure { break }
                }
            } catch (_: MalformedException) {
                // 연결만 끊는다. 내용은 기록하지 않는다.
            } finally {
                session.close()
                writer.cancel()
            }
        }
    }
}

private const val USAGE = """사용법:
  server run <데이터 폴더> <포트>
  server invite <데이터 폴더> <IP[:포트]>    24시간 동안 한 번 쓸 수 있는 초대를 만든다"""

fun main(args: Array<String>) {
    val (command, dir, target) = if (args.size == 3) args else usage()
    when (command) {
        "run" -> startServer(Core(Path(dir)), target.toIntOrNull() ?: usage(), Tls.open(Path(dir))).start(wait = true)
        "invite" -> {
            val code = ServerInvite(ServerAddress("wss://$target/v1", Tls.open(Path(dir)).fingerprint).toString(), createInvite(Path(dir), System.currentTimeMillis())).encode()
            // 언어 설정이 없는 터미널에서도 QR이 깨지지 않게 한다.
            PrintStream(System.out, true, Charsets.UTF_8).println(terminalQr(code) + "\n" + code)
        }
        else -> usage()
    }
}

private fun usage(): Nothing {
    System.err.println(USAGE)
    exitProcess(2)
}
