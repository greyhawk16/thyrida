package mailbox.harness

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mailbox.core.Access
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.Invite
import mailbox.core.KtorLink
import mailbox.core.RoomText
import mailbox.core.UnlockResult
import mailbox.core.group.Line
import mailbox.core.group.MuteAll
import mailbox.core.group.RecordFormat
import mailbox.core.group.Rules
import mailbox.protocol.Id
import mailbox.protocol.ServerInvite
import mailbox.server.Core
import mailbox.server.startServer
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes

/**
 * 폰 한 대가 가장 큰 방에서 얼마나 걸리는지 잴 때, 나머지 19명과 서버 노릇을 한다. `app/android/speed-test.sh`가 띄운다.
 * 인자: 데이터 폴더, 포트, 준비가 끝나면 초대를 적을 파일. 그 파일에는 서버 초대, 큰 방의 방장과 연결할 초대,
 * 기록이 가득 찬 방의 방장과 연결할 초대가 한 줄씩 들어간다. 폰이 연결되면 두 방에 초대한다.
 */
fun main(args: Array<String>): Unit = runBlocking(Dispatchers.Default) {
    val (dirArg, port, ready) = args
    val dir = Path(dirArg).also { it.createDirectories() }
    val core = Core(dir.resolve("server"), capacity = Rules.MAX_CAP + 4, parcelCapacity = 64, fill = false)
    startServer(core, port.toInt()).start()
    val url = "ws://127.0.0.1:$port/v1"
    suspend fun member(name: String) = Robot(this, dir, name).also { it.join(ServerInvite(url, core.invite())) }

    // 폰이 스무 번째로 들어올 방.
    val people = List(Rules.MAX_CAP - 1) { member("p$it") }
    val owner = people.first()
    val room = owner.engine.createRoom(BIG_ROOM, "P0", true)
    for ((n, guest) in people.withIndex().drop(1)) {
        guest.engine.acceptInvite(owner.engine.createInvite(guest.name), "p0")
        val contact = until { owner.engine.contacts().find { it.name == guest.name && it.connected } }
        owner.engine.inviteToRoom(room, contact.id)
        val offer = until { guest.engine.roomInvites().firstOrNull() }
        guest.engine.acceptRoomInvite(offer.id, BIG_ROOM, guest.name.uppercase())
        until { guest.engine.rooms().singleOrNull()?.takeIf { r -> r.members.count { it.connected } == n } }
    }

    // 방장 줄이 끝까지 찬 방. 앱이 썼을 것과 같은 기록을 미리 넣는다. 마지막 기록은 부방장 수를 바꾸는 것이다.
    val elder = member("old")
    val oldRoom = elder.engine.createRoom(OLD_ROOM, "OLD", false)
    elder.offline { db ->
        val key = ECPrivateKey(db.query("SELECT my_key FROM room") { it.blob(0) }.single())
        val me = Id(key.getPublicKey().serialize())
        val state = Rules.resolve(db.query("SELECT wire FROM room_record") { RecordFormat.open(it.blob(0)) })!!
        var last = state.chain.last().hash
        db.tx {
            for (seq in state.chain.size until Rules.MAX_OWNER - 2) {
                val wire = RecordFormat.write(key, state.chain.first().hash, Line.OWNER, me, seq, last, emptyList(), MuteAll(seq % 2 == 1))
                last = RecordFormat.open(wire).hash
                db.run("INSERT INTO room_record VALUES((SELECT id FROM room), ?, ?)", last.bytes, wire)
            }
        }
    }
    elder.engine.setViceLimit(oldRoom, OLD_ROOM_VICES)

    for ((host, id) in listOf(owner to room, elder to oldRoom)) launch {
        val phone = until(60.minutes) { host.engine.contacts().find { it.name == PHONE && it.connected } }
        host.engine.inviteToRoom(id, phone.id)
    }
    // 폰이 청하면 저마다 열 개씩 쓴다. 폰은 그동안 잠겨 있다.
    val sent = Channel<Unit>(Channel.UNLIMITED)
    for (p in people) launch {
        for (ask in p.asked) {
            val mine = p.engine.rooms().single().id
            p.engine.openRoom(mine)
            repeat(BACKLOG_EACH) { p.engine.sendToRoom(mine, "${p.name}의 밀린 글 $it") }
            sent.send(Unit)
        }
    }
    // 모두 다 보내면 옆 포트를 연다. 폰은 이 포트가 열린 뒤에 잠금을 푼다. 그래야 잰 값에 19명이 쓰는 시간이 섞이지 않는다.
    launch(Dispatchers.IO) {
        repeat(people.size) { sent.receive() }
        ServerSocket(port.toInt() + 1).use { while (true) it.accept().close() }
    }
    Path(ready).writeText(
        listOf(ServerInvite(url, core.invite()).encode(), owner.engine.createInvite(PHONE).encode(), elder.engine.createInvite(PHONE).encode()).joinToString("\n") + "\n",
    )
}

const val BIG_ROOM = "큰 방"
const val OLD_ROOM = "오래된 방"
const val OLD_ROOM_VICES = 3
const val PHONE = "폰"
const val BACKLOG_ASK = "밀린 글을 보내 줘"
const val BACKLOG_EACH = 10

/** 19명이 밀린 글을 다 보낼 때까지 기다린다. [server]는 서버 초대다. */
suspend fun allSent(server: String) {
    val port = URI(ServerInvite.decode(server).url).port + 1
    until { runCatching { Socket("127.0.0.1", port).close() }.isSuccess.takeIf { it } }
}

private suspend fun <T : Any> until(limit: kotlin.time.Duration = 3.minutes, what: suspend () -> T?): T = withTimeout(limit) {
    var found = what()
    while (found == null) {
        delay(50)
        found = what()
    }
    found
}

/** 컴퓨터에서 도는 참여자 하나. */
private class Robot(private val scope: CoroutineScope, private val dir: Path, val name: String) : EngineEvents {
    private val lock = testLock(dir, name) { KtorLink.dial(it, NoListener) }
    private lateinit var access: Access
    private lateinit var db: JdbcDb
    private lateinit var running: Job
    lateinit var engine: Engine
        private set
    val asked = Channel<Unit>(Channel.UNLIMITED)

    suspend fun join(invite: ServerInvite) {
        lock.join(invite, PASSWORD.toCharArray())
        access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
        start()
    }

    private suspend fun start() {
        db = JdbcDb(dir.resolve("$name.db"), durable = false)
        engine = Engine(db, access, this)
        running = scope.launch { engine.run { KtorLink.dial(access.url, it) } }
        until { engine.connected.takeIf { it } }
    }

    /** 앱을 끄고 DB 파일을 고친 뒤 다시 켠다. */
    suspend fun offline(change: (JdbcDb) -> Unit) {
        running.cancelAndJoin()
        engine.disconnect()
        change(db)
        db.close()
        start()
    }

    override fun onRoomMessage(message: RoomText) {
        if (message.sender != 0L && message.text == BACKLOG_ASK) asked.trySend(Unit)
    }
}

/**
 * 폰 대신 컴퓨터에서 같은 순서로 재 본다. 폰의 값과 견줄 기준이 된다. 인자: 데이터 폴더, [main]이 적은 초대 파일.
 * 폰에서 하는 것은 `SpeedTest`(app/android)이고 순서가 같아야 한다.
 */
object SpeedProbe {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking(Dispatchers.Default) {
        val (dirArg, ready) = args
        val dir = Path(dirArg).also { it.createDirectories() }
        val (server, big, old) = Path(ready).readLines()
        val lock = testLock(dir, "phone") { KtorLink.dial(it, NoListener) }
        lock.join(ServerInvite.decode(server), PASSWORD.toCharArray())
        fun report(what: String, since: Long) = println("측정: $what: ${(System.nanoTime() - since) / 1_000_000} ms")

        suspend fun opened(body: suspend (Engine, Long) -> Unit) {
            val t = System.nanoTime()
            val access = (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
            report("잠금 풀기(비밀번호 확인)", t)
            val db = JdbcDb(dir.resolve("phone.db"))
            val engine = Engine(db, access, object : EngineEvents {})
            val running = launch { engine.run { KtorLink.dial(access.url, it) } }
            until { engine.connected.takeIf { it } }
            // 접속하면서 하는 맞추기가 끝나야 돌아온다.
            engine.sync()
            report("잠금 풀기부터 밀린 것을 다 받기까지", t)
            body(engine, t)
            running.cancelAndJoin()
            engine.disconnect()
            db.close()
        }

        var room = 0L
        opened { engine, _ ->
            engine.acceptInvite(Invite.decode(big), "방장")
            engine.acceptInvite(Invite.decode(old), "옛 방장")
            val offer = until { engine.roomInvites().find { it.room == BIG_ROOM } }
            var t = System.nanoTime()
            room = engine.acceptRoomInvite(offer.id, BIG_ROOM, PHONE)
            until { engine.rooms().single { it.id == room }.takeIf { r -> r.members.count { it.connected } == Rules.MAX_CAP - 1 } }
            report("20명 방에 들어가 19명 모두와 연결", t)
            engine.openRoom(room)
            val took = List(21) {
                t = System.nanoTime()
                engine.sendToRoom(room, "폰이 쓴 글 $it")
                System.nanoTime() - t
            }.sorted()
            println("측정: 19명에게 글 하나 보내기: 가운데 ${took[10] / 1_000_000} ms, 가장 긴 것 ${took.last() / 1_000_000} ms")
            engine.sendToRoom(room, BACKLOG_ASK)
        }
        allSent(server)
        opened { engine, unlocked ->
            val expected = (Rules.MAX_CAP - 1) * BACKLOG_EACH
            engine.openRoom(room)
            until {
                do { val more = engine.loadOlderInRooms() } while (more)
                engine.roomHistory(room).count { it.sender != 0L && it.event == null }.takeIf { it >= expected }
            }
            report("잠금 풀기부터 밀린 글 ${expected}개가 방에 보이기까지", unlocked)
            val offer = until { engine.roomInvites().find { it.room == OLD_ROOM } }
            val t = System.nanoTime()
            val joined = engine.acceptRoomInvite(offer.id, OLD_ROOM, PHONE)
            until { engine.rooms().single { it.id == joined }.takeIf { it.viceLimit == OLD_ROOM_VICES } }
            report("기록 4,000개인 방에 들어가 기록을 모두 받기", t)
        }
        println("측정: 아래 둘은 기록 4,000개인 방이 있을 때다")
        opened { engine, unlocked ->
            engine.rooms()
            report("잠금 풀기부터 방 목록이 나오기까지", unlocked)
        }
        exitProcess(0)
    }
}
