package mailbox.harness

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.KtorLink
import mailbox.core.Message
import mailbox.core.UnlockResult
import mailbox.protocol.ServerAddress
import mailbox.protocol.ServerInvite
import mailbox.server.Tls
import mailbox.server.createInvite
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.Path
import kotlin.random.Random
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

/**
 * 돌고 있는 서버 하나에 [CROWD]명이 함께 접속해 둘씩 대화할 때 메시지가 닿는 시간을 잰다.
 * 인자는 서버 데이터 폴더, 서버의 `IP:포트`, 대화할 시간(초), 한 사람이 말하는 평균 간격(초)이다. `infra/load-test.sh`가 부른다.
 */
fun main(args: Array<String>): Unit = runBlocking(Dispatchers.Default) {
    val (server, host, seconds, every) = args
    val everyMs = every.toLong() * 1_000
    val dir = Files.createTempDirectory("crowd")
    val url = ServerAddress("wss://$host/v1", Tls.open(Path(server)).fingerprint).toString()
    val times = ConcurrentLinkedQueue<Double>()
    val sent = AtomicInteger()
    val began = System.nanoTime()
    val scope = this
    // 서버는 한 주소에서 아직 증명하지 않은 연결을 20개까지만 받는다. 여기서는 100명이 모두 같은 주소다.
    val gate = Semaphore(10)
    val people = List(CROWD) { n -> async { gate.withPermit { scope.arrive(dir, "p$n", Path(server), url, times) } } }.awaitAll()
    println("가입과 첫 잠금 해제: %d명, %.1f초".format(CROWD, since(began) / 1000))

    val pairs = people.chunked(2)
    pairs.map { (a, b) -> async { a.engine.acceptInvite(b.engine.createInvite("상대"), "상대") } }.awaitAll()
    val contacts = people.map { p -> async { p.engine.connectedContact() } }.awaitAll()
    println("둘씩 연결: %.1f초".format(since(began) / 1000))
    delay(2.seconds) // 부르는 쪽이 이 줄을 보고 서버의 CPU를 묶는다.

    val end = System.nanoTime() + seconds.toLong() * 1_000_000_000
    people.zip(contacts).map { (p, contact) ->
        launch {
            p.engine.openConversation(contact)
            delay(Random.nextLong(everyMs))
            while (System.nanoTime() < end) {
                p.engine.send(contact, "${System.nanoTime()} ${"가".repeat(Random.nextInt(1, 80))}")
                sent.incrementAndGet()
                delay(Random.nextLong(everyMs * 2))
            }
        }
    }.forEach { it.join() }
    delay(5.seconds)
    val sorted = times.sorted()
    fun at(part: Double) = sorted[((sorted.size - 1) * part).toInt()]
    println("보낸 것 %d, 받은 것 %d. 닿는 시간(밀리초): 절반 %.0f, 95%% %.0f, 99%% %.0f, 최대 %.0f".format(sent.get(), sorted.size, at(0.5), at(0.95), at(0.99), sorted.last()))
    people.forEach { it.running.cancel() }
    coroutineContext.cancelChildren()
    dir.toFile().deleteRecursively()
    check(sorted.size == sent.get()) { "닿지 않은 메시지가 있다" }
    exitProcess(0)
}

private const val CROWD = 100

private fun since(start: Long) = (System.nanoTime() - start) / 1e6

private class Visitor(val engine: Engine, val running: Job)

private suspend fun CoroutineScope.arrive(dir: Path, name: String, server: Path, url: String, times: ConcurrentLinkedQueue<Double>): Visitor {
    val lock = testLock(dir, name) { KtorLink.dial(it, NoListener) }
    lock.join(ServerInvite(url, createInvite(server, System.currentTimeMillis())), PASSWORD.toCharArray())
    val access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
    val events = object : EngineEvents {
        override fun onMessage(message: Message) {
            if (!message.outgoing) times += since(message.text.substringBefore(' ').toLong())
        }
    }
    val engine = Engine(JdbcDb(dir.resolve("$name.db"), durable = false), access, events)
    val running = launch { engine.run { KtorLink.dial(access.url, it) } }
    while (!engine.connected) delay(20)
    return Visitor(engine, running)
}

private suspend fun Engine.connectedContact(): Long {
    while (true) {
        contacts().singleOrNull()?.takeIf { it.connected }?.let { return it.id }
        delay(20)
    }
}
