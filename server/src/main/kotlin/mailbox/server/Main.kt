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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mailbox.protocol.Limits
import mailbox.protocol.MalformedException
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.ServerAddress
import mailbox.protocol.ServerInvite
import mailbox.protocol.WATCH_PING
import mailbox.protocol.WATCH_PONG
import mailbox.protocol.ServerPhrase
import mailbox.protocol.Wire
import mailbox.protocol.Words
import mailbox.protocol.hex
import org.sqlite.SQLiteException
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import java.util.logging.Level
import java.util.logging.LogManager
import java.util.logging.Logger
import kotlin.io.path.Path
import kotlin.system.exitProcess
import kotlin.time.Duration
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

/** 5분 동안 한 번도 되지 않으면 다시 켜야 풀리는 문제로 본다. */
internal const val HOUSEKEEPING_TRIES = 30

/**
 * [work]를 [every]마다 되풀이한다. 한 번 실패했다고 멈추면 만료된 봉투와 지운 흔적이 디스크에 남는다.
 * 잇달아 [HOUSEKEEPING_TRIES]번 실패하면 [stuck]을 부른다.
 */
internal suspend fun keepHouse(work: () -> Unit, every: Duration, stuck: () -> Unit) {
    var failures = 0
    while (true) {
        try {
            work()
            failures = 0
        } catch (e: Throwable) {
            failures++
            // 메시지에는 경로나 값이 들어 있을 수 있어 종류만 남긴다. 같은 실패로 로그를 채우지 않는다.
            if (failures == 1) System.err.println("Housekeeping failed: ${(e as? SQLiteException)?.resultCode ?: e.javaClass.simpleName}")
            if (failures % HOUSEKEEPING_TRIES == 0) stuck()
        }
        delay(every)
    }
}

/** [tls]가 없으면 이 컴퓨터 안에서만 접속할 수 있다. 시험에서만 쓴다. */
fun startServer(core: Core, port: Int, tls: Tls? = null, gate: Gate = Gate(), stuck: () -> Unit = {}): EmbeddedServer<*, *> = embeddedServer(Netty, configure = {
    configureBootstrap = { handler(gate) }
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
        maxFrameSize = Limits.FRAME_LOCKED.toLong()
    }
    launch(Dispatchers.IO) { keepHouse(core::housekeeping, 10.seconds, stuck) }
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
                    if (res is Response.Unlocked) maxFrameSize = Limits.FRAME_MAX.toLong()
                    if (res is Response.Unlocked || (req is Request.Watch && res != Response.Refused)) {
                        gate.trust(call.request.local.remoteAddress, call.request.local.remotePort)
                    }
                    // 잠긴 폰은 내내 연결해 두므로, 확인을 뜸하게 해 배터리를 아낀다.
                    // 자는 폰은 답을 늦게 보내기도 하므로 오래 기다린다.
                    if (req is Request.Watch) {
                        timeoutMillis = WATCH_PONG.inWholeMilliseconds
                        pingIntervalMillis = WATCH_PING.inWholeMilliseconds
                    }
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

/** 데이터 폴더의 형식 때문에 켜지 않을 때의 종료 값. */
internal const val EXIT_FORMAT = 3

private const val USAGE = """Usage:
  server run <data folder> <port>
  server invite <data folder> <IP[:port]>        Create an invite that works once, within 24 hours
  server members <data folder>                   List member numbers
  server remove <data folder> <member number>    Remove a member and erase their key share and vault"""

fun main(args: Array<String>) {
    // 언어 설정이 없는 터미널에서도 QR과 한글이 깨지지 않게 한다.
    val out = PrintStream(System.out, true, Charsets.UTF_8)
    val dir = Path(args.getOrNull(1) ?: usage())
    val target = args.drop(2).joinToString(" ")
    when (args[0]) {
        "run" -> run(dir, target.toIntOrNull() ?: usage())
        "invite" -> invite(dir, target.ifEmpty { usage() }, out)
        "members" -> listMembers(dir).forEach { out.println(it.bytes.hex().chunked(4).joinToString(" ")) }
        "remove" -> {
            val removed = try {
                Admin.remove(dir, Admin.parse(target) ?: usage())
            } catch (_: IOException) {
                System.err.println("The server is not running. Start it and try again.")
                exitProcess(1)
            }
            out.println(if (removed) "Removed. This cannot be undone." else "No such member.")
            if (!removed) exitProcess(1)
        }
        else -> usage()
    }
}

private fun run(dir: Path, port: Int) {
    // Netty는 slf4j-nop을 쓰지 않고 이쪽으로 남긴다. TLS 연결에 실패한 상대의 IP가 로그 파일에 남지 않게 끈다.
    LogManager.getLogManager().reset()
    Logger.getLogger("").level = Level.OFF
    // 새 버전이 형식을 바꾼 폴더를 예전 버전이 열면 데이터가 깨진다. 무엇도 열기 전에 본다.
    when (val format = openFormat(dir)) {
        FormatResult.Ready -> {}
        FormatResult.Newer -> {
            System.err.println("The data folder was written by a newer version of the server. This version will not open it.")
            exitProcess(EXIT_FORMAT)
        }
        is FormatResult.Stuck -> {
            // 어느 단계인지만 적는다. 데이터의 내용은 적지 않는다.
            System.err.println("Could not finish converting the data folder to storage format ${format.to}. The server will not accept connections.")
            exitProcess(EXIT_FORMAT)
        }
    }
    val tls = Tls.open(dir)
    val releases = Releases().also { it.start() }
    // 이미지를 만들 때 Dockerfile이 넣는다.
    val core = Core(dir, fingerprint = tls.fingerprint, version = System.getenv("MAILBOX_VERSION").orEmpty(), newestApp = { releases.newest })
    Admin.listen(core, dir)
    // Docker가 다시 켠다.
    startServer(core, port, tls) {
        System.err.println("Housekeeping keeps failing. Restarting.")
        Runtime.getRuntime().halt(1)
    }.start(wait = true)
}

private fun invite(dir: Path, host: String, out: PrintStream) {
    // 문구에는 포트를 담을 자리가 없어 443번을 쓰는 서버에서만 만든다. QR과 문구는 같은 초대라 둘 중 하나만 쓸 수 있다.
    val phrase = ServerPhrase.random(host)
    val address = ServerAddress("wss://$host/v1", Tls.open(dir).fingerprint).toString()
    val secret = phrase?.secret() ?: randomBytes(Limits.INVITE_SECRET)
    val code = ServerInvite(address, createInvite(dir, System.currentTimeMillis(), secret)).encode()
    out.println(terminalQr(code) + "\n" + code)
    if (phrase != null) for (words in Words.entries) out.println("\n" + phrase.words(words).chunked(3).joinToString("\n") { it.joinToString(" ") })
}

private fun usage(): Nothing {
    System.err.println(USAGE)
    exitProcess(2)
}
