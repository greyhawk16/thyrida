package mailbox.harness

import mailbox.core.Contact
import mailbox.core.Access
import mailbox.core.AtomicStateFile
import mailbox.core.Db
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.Message
import mailbox.core.Probe
import mailbox.core.RoomText
import mailbox.core.Status
import mailbox.protocol.ServerInvite
import mailbox.core.StateFile
import mailbox.core.Step
import mailbox.core.UnlockResult
import mailbox.protocol.Id
import mailbox.protocol.hex
import mailbox.server.Core
import mailbox.server.DestroyStep
import mailbox.server.VaultStep
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.exists

/** 앱 프로세스가 죽었다. Error라서 엔진이 잡아 뒷정리를 할 수 없다. */
class Killed(val step: Step) : Error("killed at $step")

/** 서버가 보관함을 쓰다가 죽었다. */
class ServerKilled : Error("server killed")

fun tempDir(): Path {
    val shm = Path("/dev/shm")
    return if (shm.exists()) Files.createTempDirectory(shm, "mailbox") else Files.createTempDirectory("mailbox")
}

/** 나간 암호문마다 (래칫 키, 순번)이 처음인지 확인한다. 같은 쌍이 다른 암호문에 다시 나오면 메시지 키 재사용이다. */
class KeyLedger {
    private val seen = HashMap<String, String>()
    val count: Int get() = seen.size

    @Synchronized
    fun record(payload: ByteArray) {
        val (key, hash) = describe(payload)
        val before = seen.put(key, hash)
        check(before == null || before == hash) { "message key reused: $key" }
    }

    companion object {
        fun describe(payload: ByteArray): Pair<String, String> {
            val body = payload.copyOfRange(1, payload.size)
            val m = if (payload[0].toInt() == CiphertextMessage.PREKEY_TYPE) PreKeySignalMessage(body).whisperMessage else SignalMessage(body)
            val hash = MessageDigest.getInstance("SHA-256").digest(m.serialize()).hex()
            return "${m.senderRatchetKey.serialize().hex()}:${m.counter}" to hash
        }
    }
}

const val SERVER_VERSION = "0.1.12"

/** [chip]이 false면 폰들이 키 합의를 칩 안에서 하지 못한다. 그런 폰은 예전 계산(잠금 version 2)으로 가입한다. */
class World(val dir: Path, val chip: Boolean = true) : AutoCloseable {
    var now = TimeUnit.DAYS.toMillis(20_000)
    var onDestroyStep: (DestroyStep) -> Unit = {}
    var onServerStep: (VaultStep) -> Unit = {}
    val keys = KeyLedger()

    /** 서버가 아는 가장 새 앱 버전. */
    var newestApp = ""
    var core = open()
        private set

    private fun open() = Core(dir.resolve("server"), { now }, { onServerStep(it) }, { onDestroyStep(it) }, capacity = 20, parcelCapacity = 4096, fill = false, version = SERVER_VERSION, newestApp = { newestApp })

    fun restartServer() {
        core.close()
        core = open()
    }

    override fun close() {
        core.close()
        dir.toFile().deleteRecursively()
    }
}

/** 폰 한 대. [restart]는 메모리를 모두 버리고 DB 파일만으로 다시 시작한다. */
class Phone(val world: World, val name: String, file: StateFile = AtomicStateFile(world.dir.resolve("$name.lock").toFile())) : EngineEvents, Probe {
    private val path = world.dir.resolve("$name.db")
    var fault: () -> LoopbackLink.Fault = { LoopbackLink.Fault.NONE }
    val lock = testLock(world.dir, name, SoftKeys(world.dir.resolve("$name.keys"), world.chip), file) { LoopbackLink(world.core, NoListener) { fault() } }

    val access: Access = runBlocking {
        lock.join(ServerInvite("test", world.core.invite()), PASSWORD.toCharArray())
        (lock.unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
    }
    val member: Id get() = access.member

    // 가입할 때 남은 DB를 지우므로 그 뒤에 연다.
    private var db = JdbcDb(path, durable = false)
    private var link: LoopbackLink? = null

    /** 지금 쓰는 연결. 오간 양을 볼 때 쓴다. */
    val wire: LoopbackLink get() = link!!

    /** 연결을 버릴 때 불린다. */
    var onLinkEnd: (LoopbackLink) -> Unit = {}
    var onStep: (Step) -> Unit = {}
    val shownBurns = mutableListOf<Message>()
    val statuses = HashMap<Id, Status>()
    var undecryptable = 0
    var conflicts = 0
    val settled = mutableListOf<Boolean>()
    var burnWaiting = 0
    val roomStatuses = HashMap<Id, Status>()
    val roomMessages = mutableListOf<RoomText>()
    var roomInvites = 0

    var engine = build()
        private set

    private fun build() = Engine(db, access, this, { world.now }, this)

    suspend fun connect() {
        val l = LoopbackLink(world.core, engine) { fault() }
        link = l
        engine.connect(l)
    }

    /** [lingering]이면 서버가 옛 연결이 끊긴 것을 아직 모른다. */
    /** 회차를 많이 돌릴 때 파일이 쌓이지 않게 한다. */
    fun close() = db.close()

    /** [offline]은 앱이 꺼져 있는 동안 DB 파일에 할 일이다. */
    fun restart(lingering: Boolean = false, offline: ((Db) -> Unit)? = null) {
        link?.let(onLinkEnd)
        if (!lingering) link?.close()
        db.close()
        if (offline != null) JdbcDb(path, durable = false).use(offline)
        db = JdbcDb(path, durable = false)
        engine = build()
    }

    override fun at(step: Step) = onStep(step)
    override fun sending(ciphertext: ByteArray) = world.keys.record(ciphertext)
    override fun onBurnMessage(message: Message) { shownBurns += message }
    override fun onStatus(contact: Long, message: Id, status: Status) { statuses[message] = status }
    override fun onUndecryptable(contact: Long) { undecryptable++ }
    override fun onInviteConflict(contact: Long) { conflicts++ }
    override fun onPasswordSettled(changed: Boolean) { settled += changed }
    override fun onBurnWaiting(contact: Long) { burnWaiting++ }
    override fun onRoomStatus(room: Long, message: Id, status: Status) { roomStatuses[message] = status }
    override fun onRoomInvite() { roomInvites++ }
    override fun onRoomUndecryptable(room: Long, member: Long) { undecryptable++ }
    override fun onRoomMessage(message: RoomText) { roomMessages += message }

    /** 방을 열고 보관함에 있는 글을 모두 받아 온다. */
    suspend fun fullRoom(room: Long): List<RoomText> {
        engine.openRoom(room)
        do { val more = engine.loadOlderInRooms() } while (more)
        return engine.roomHistory(room)
    }

    suspend fun contact(peer: String): Contact? = engine.contacts().find { it.name == peer }
    suspend fun id(peer: String): Long = contact(peer)!!.id

    suspend fun fullHistory(peer: String): List<Message> {
        do { val more = engine.loadOlder() } while (more)
        return engine.history(id(peer))
    }

    suspend fun open(peer: String) = engine.openConversation(id(peer))
    suspend fun texts(peer: String) = engine.history(id(peer)).map { it.text }
}

suspend fun link(a: Phone, b: Phone) {
    b.engine.acceptInvite(a.engine.createInvite(b.name), a.name)
    a.engine.sync()
    b.engine.sync()
    check(a.contact(b.name)!!.connected && b.contact(a.name)!!.connected)
}
