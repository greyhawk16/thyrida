package mailbox.harness

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.KtorLink
import mailbox.core.Link
import mailbox.core.LinkListener
import mailbox.core.UnlockResult
import mailbox.protocol.Id
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.ServerAddress
import mailbox.protocol.ServerInvite
import mailbox.protocol.SlotData
import mailbox.server.Tls
import mailbox.server.createInvite
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.io.path.Path
import kotlin.random.Random
import kotlin.system.exitProcess

/**
 * 돌고 있는 서버 하나에 [CROWD]명이 접속해 20명 방 여러 개에서 글을 쓸 때, 글이 방의 모두에게 닿는 시간을 잰다.
 * 서버가 하는 일만 본다. 암호화는 하지 않고, 앱이 보내는 것과 같은 요청을 같은 순서로 보낸다.
 * 쓰는 앱은 그룹 보관함에 두 칸을 쓰고 봉투 19개를 이어서 넣는다. 받는 앱은 봉투를 꺼내 보관함에 두 칸을 쓰고 지운다.
 *
 * 인자는 서버 데이터 폴더, 서버의 `IP:포트`, 조건마다 잴 시간(초), 방의 수, 그리고 한 방에서 글이 나오는 간격(밀리초)들이다.
 * 방이 5개를 넘으면 한 사람이 여러 방에 든다. `infra/load-test.sh`가 부른다.
 */
fun main(args: Array<String>): Unit = runBlocking(Dispatchers.Default) {
    val (data, host) = args
    val seconds = args[2].toLong()
    val rooms = args[3].toInt()
    val gaps = args.drop(4).map { it.toLong() }
    val dir = Files.createTempDirectory("rooms")
    val url = ServerAddress("wss://$host/v1", Tls.open(Path(data)).fingerprint).toString()
    val times = ConcurrentLinkedQueue<Double>()
    // 방 r에는 r * 20번째 사람부터 20명이 든다. 우편함은 (방, 받는 사람, 보내는 사람)마다 하나다.
    val seats = List(rooms) { r -> List(ROOM) { (r * ROOM + it) % CROWD } }
    val boxes = HashMap<Triple<Int, Int, Int>, Id>()
    for ((r, members) in seats.withIndex()) for (to in members) for (from in members) if (to != from) boxes[Triple(r, to, from)] = Id(Random.nextBytes(32))

    // 서버는 한 주소에서 아직 증명하지 않은 연결을 20개까지만 받는다.
    val gate = Semaphore(10)
    val people = List(CROWD) { i ->
        async {
            gate.withPermit {
                val lock = testLock(dir, "p$i") { KtorLink.dial(it, NoListener) }
                lock.join(ServerInvite(url, createInvite(Path(data), System.currentTimeMillis())), PASSWORD.toCharArray())
                val access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
                val wake = Channel<Id>(Channel.UNLIMITED)
                val link = KtorLink.dial(access.url, object : LinkListener {
                    override fun onNewMail(mailbox: Id) { wake.trySend(mailbox) }
                    override fun onClosed() = Unit
                })
                // 기기와 비밀번호의 증명은 엔진이 한다. 그 뒤로 이 연결은 여기서만 쓴다.
                Engine(JdbcDb(dir.resolve("p$i.db"), durable = false), access, object : EngineEvents {}).connect(link)
                check(link.request(Request.Listen(boxes.filterKeys { it.second == i }.values.toList())) == Response.Ok)
                val tag = (link.request(Request.GroupVault(Request.VaultHead)) as Response.Vault).tag
                Guest(link, wake, tag)
            }
        }
    }.awaitAll()

    for (p in people) launch {
        for (box in p.wake) {
            val mails = (p.link.request(Request.Fetch(box, emptyList())) as Response.Mails).mails
            for (mail in mails) {
                p.store()
                val at = ByteBuffer.wrap(mail.body).long
                if (at != 0L) times += (System.nanoTime() - at) / 1e6
                check(p.link.request(Request.Delete(box, mail.id)) == Response.Ok)
            }
        }
    }

    suspend fun say(room: Int, measured: Boolean) {
        val from = seats[room].random()
        val body = Random.nextBytes(TEXT).also { ByteBuffer.wrap(it).putLong(if (measured) System.nanoTime() else 0) }
        people[from].store()
        val puts = seats[room].filter { it != from }.map { Request.Put(boxes.getValue(Triple(room, it, from)), 7, body, true) }
        check(people[from].link.requestAll(puts).all { it == Response.Ok })
    }
    // 서버와 JVM을 데운다.
    repeat(40) { say(it % rooms, false); delay(30) }
    delay(1_500)
    println("방 준비: %d명, 20명 방 %d개, 한 사람이 듣는 우편함 %d개".format(CROWD, rooms, boxes.size / CROWD))
    delay(2_000) // 부르는 쪽이 이 줄을 보고 서버의 CPU를 묶는다.

    for (gap in gaps) {
        times.clear()
        val end = System.nanoTime() + seconds * 1_000_000_000
        var sent = 0
        val jobs = mutableListOf<Job>()
        // 방마다 따로, 평균 간격이 gap이 되게 쓴다.
        val writers = List(rooms) { r ->
            launch {
                delay(Random.nextLong(gap))
                while (System.nanoTime() < end) {
                    synchronized(jobs) {
                        jobs += launch { say(r, true) }
                        sent++
                    }
                    delay(Random.nextLong(gap / 2, gap * 3 / 2 + 1))
                }
            }
        }
        writers.joinAll()
        val expected = sent * (ROOM - 1)
        withTimeoutOrNull(15_000) {
            jobs.joinAll()
            while (times.size < expected) delay(50)
        }
        val sorted = times.sorted()
        fun at(part: Double) = if (sorted.isEmpty()) -1.0 else sorted[((sorted.size - 1) * part).toInt()]
        println(
            "방 %d개, 방마다 %.1f초에 글 하나(서버 전체로 1초에 %.1f개): 글 %d개, 닿은 것 %d/%d, 절반 %.0f ms, 95%% %.0f ms, 최대 %.0f ms"
                .format(rooms, gap / 1000.0, rooms * 1000.0 / gap, sent, sorted.size, expected, at(.5), at(.95), at(1.0)),
        )
        if (sorted.size < expected) {
            println("밀려서 다 닿지 못했다. 여기서 멈춘다.")
            break
        }
    }
    dir.toFile().deleteRecursively()
    exitProcess(0)
}

private const val CROWD = 100
private const val ROOM = 20

/** 짧은 글 하나의 봉투 크기쯤. */
private const val TEXT = 1024

private class Guest(val link: Link, val wake: Channel<Id>, private var tag: Id) {
    private val writing = Mutex()
    private var slot = 1

    /** 그룹 보관함에 목차와 글 한 칸을 쓴다. */
    suspend fun store() = writing.withLock {
        val next = Id(Random.nextBytes(16))
        slot = slot % 2_000 + 1
        val write = Request.VaultWrite(tag, next, listOf(0, slot).map { SlotData(it, Random.nextBytes(4096)) })
        check(link.request(Request.GroupVault(write)) == Response.Ok)
        tag = next
    }
}
