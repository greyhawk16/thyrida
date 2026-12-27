package mailbox.harness

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mailbox.core.Engine
import mailbox.core.EngineEvents
import mailbox.core.KtorLink
import mailbox.core.Link
import mailbox.core.Status
import mailbox.core.UnlockResult
import mailbox.protocol.Limits
import mailbox.protocol.Request
import mailbox.protocol.Response
import mailbox.protocol.ServerInvite
import mailbox.protocol.hex
import mailbox.server.Core
import mailbox.server.startServer
import org.signal.libsignal.protocol.IdentityKeyPair
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeLines

/**
 * `volume-check.sh`가 부른다. 실제 앱의 엔진 세 개가 소켓으로 접속해 대화하고, 서버 볼륨에서 찾을 값을 목록에 적는다.
 * `talk`는 a가 b, c와 대화하고, `delete`는 a가 b와의 대화를 지운다.
 *
 * - `live`: 지금 보관함에 있어야 하는 칸. 검색이 제대로 되는지 보는 데 쓴다
 * - `dead`: a의 보관함에서 덮어써 없어져야 하는 칸
 * - `text`, `identity`, `ip`: 서버에 한 번도 저장되지 않아야 하는 대화 원문, 신원 키, 접속 IP
 * - `envelope`, `mailbox`: 전달하고 지운 봉투와 그 우편함 번호
 * - `parcel`: 전달했거나 기한이 지난 사진과 파일의 조각, 그 번호
 * - `photo`: a가 자기 자리에 남긴 사진. 대화를 지우면 없어져야 한다
 */
fun main(args: Array<String>) = runBlocking(Dispatchers.Default) {
    val (step, server, phones, list) = args
    val dir = Files.createDirectories(Path(phones))
    val url = "ws://127.0.0.1:$PORT/v1"
    Core(Path(server), capacity = 3, parcelCapacity = 64).use { core ->
        val running = startServer(core, PORT).start()
        if (step == "talk") talk(dir, url, core) else delete(dir)
        running.stop(500, 1_000)
        // 쓴 초대의 제안은 기한까지 남겨 두므로 기한이 지난 것으로 친다.
        core.mailboxes.expire(Long.MAX_VALUE)
        core.parcels.expire(Long.MAX_VALUE)
        core.housekeeping()
    }
    report(dir, Path(list))
}

private const val PORT = 18083

/** 지나간 요청에서 서버에 저장된 값을 적어 둔다. */
private class Recorder(private val link: Link, private val log: MutableList<String>) : Link by link {
    override suspend fun request(req: Request) = link.request(req).also {
        when (req) {
            is Request.VaultWrite -> req.slots.forEach { log += "slot ${it.slot} ${sample(it.data)}" }
            is Request.Put -> {
                log += "envelope ${sample(req.body)}"
                log += "mailbox ${req.mailbox.bytes.hex()}"
            }
            is Request.ParcelOpen -> log += "parcel ${req.parcel.bytes.hex()}"
            is Request.ParcelWrite -> log += "parcel ${sample(req.data)}"
            is Request.PhotoRead -> log += "photo ${sample((it as Response.Chunk).data)}"
            else -> Unit
        }
    }

    private fun sample(data: ByteArray) = data.copyOfRange(100, 132).hex()
}

private suspend fun talk(dir: Path, url: String, core: Core) {
    for (name in NAMES) lock(dir, name).join(ServerInvite(url, core.invite()), PASSWORD.toCharArray())
    opened(dir, "a") { a ->
        opened(dir, "b") { b ->
            opened(dir, "c") { c ->
                for ((name, friend) in listOf("b" to b, "c" to c)) {
                    friend.acceptInvite(a.createInvite(name), "a")
                    val here = a.connectedTo(name)
                    val there = friend.connectedTo("a")
                    a.openConversation(here)
                    friend.openConversation(there)
                    repeat(40) {
                        a.send(here, "$TEXT a가 $name 에게 $it")
                        friend.send(there, "$TEXT $name 가 a에게 $it")
                    }
                    val picture = ByteArray(200_000) { it.toByte() }
                    a.send(a.uploadPhoto(here, ByteArray(100), picture, 100, 100))
                    friend.send(friend.uploadPhoto(there, ByteArray(100), picture, 100, 100))
                    a.send(a.uploadFile(here, "받지 않은 파일", picture))
                    while (a.history(here).any { it.outgoing && it.status != Status.DELIVERED }) delay(50)
                    while (friend.history(there).any { it.outgoing && it.status != Status.DELIVERED }) delay(50)
                    if (name == "b") {
                        a.closeConversation(here)
                        val photos = a.history(here).filter { it.attachment?.stays == true }
                        check(photos.size == 2 && photos.all { a.photo(it, full = true)!!.full!!.contentEquals(picture) })
                    }
                }
            }
        }
    }
}

private suspend fun delete(dir: Path) = opened(dir, "a") { a -> a.deleteConversation(a.connectedTo("b")) }

private suspend fun Engine.connectedTo(name: String): Long {
    while (true) {
        contacts().find { it.name == name && it.connected }?.let { return it.id }
        delay(20)
    }
}

private fun lock(dir: Path, name: String) = testLock(dir, name) { KtorLink.dial(it, NoListener) }

private suspend fun opened(dir: Path, name: String, body: suspend (Engine) -> Unit) = coroutineScope {
    val access = (lock(dir, name).unlock(PASSWORD.toCharArray()) as UnlockResult.Unlocked).access
    val log = Collections.synchronizedList(mutableListOf<String>())
    JdbcDb(dir.resolve("$name.db")).use { db ->
        val engine = Engine(db, access, object : EngineEvents {})
        val running = launch { engine.run { Recorder(KtorLink.dial(access.url, it), log) } }
        while (!engine.connected) delay(20)
        body(engine)
        running.cancelAndJoin()
        engine.disconnect()
    }
    val path = dir.resolve("$name.log")
    path.writeLines((if (path.exists()) path.readLines() else emptyList()) + log)
    access.forget()
}

private fun report(dir: Path, list: Path) {
    val out = mutableListOf<String>()
    dir.resolve("a.log").readLines().filter { it.startsWith("photo ") }.forEach { out += it }
    val written = dir.resolve("a.log").readLines().filter { it.startsWith("slot ") }.map { it.split(" ") }
    val last = written.associate { (_, slot, data) -> slot to data }
    last.values.forEach { out += "live $it" }
    written.map { it[2] }.filter { it != last.getValue(written.first { w -> w[2] == it }[1]) }.takeLast(300).forEach { out += "dead $it" }
    for (name in NAMES) {
        dir.resolve("$name.log").readLines().filter { it.startsWith("envelope ") }.shuffled().take(100).forEach { out += it }
        dir.resolve("$name.log").readLines().filter { it.startsWith("mailbox ") }.distinct().forEach { out += it }
        dir.resolve("$name.log").readLines().filter { it.startsWith("parcel ") }.forEach { out += it }
        val identity = JdbcDb(dir.resolve("$name.db")).use { db ->
            db.query("SELECT v FROM meta WHERE k = 'identity'") { IdentityKeyPair(it.blob(0)) }.single()
        }
        out += "identity ${identity.publicKey.serialize().drop(1).toByteArray().hex()}"
        out += "identity ${identity.privateKey.serialize().hex()}"
    }
    out += "text ${TEXT.toByteArray().hex()}"
    out += "text ${TEXT.toByteArray(Charsets.UTF_16LE).hex()}"
    out += "ip ${"127.0.0.1".toByteArray().hex()}"
    list.writeLines(out)
}

private val NAMES = listOf("a", "b", "c")
private const val TEXT = "우산을 두고 온 고래"
