package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Invite
import mailbox.core.LinkLost
import mailbox.core.Message
import mailbox.core.BurnStopped
import mailbox.core.NotAllowed
import mailbox.core.OutboxFull
import mailbox.core.RoomEvent
import mailbox.core.RoomRole
import mailbox.core.Status
import mailbox.core.Step
import mailbox.protocol.Id
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.EnumMap
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * 폰 세 대가 1:1로, 그리고 셋이 함께 있는 방에서 무작위로 대화하는 동안 앱, 서버, 연결을 아무 단계에서나 끊는다.
 * 끝나면 고장을 멈추고 모두 접속시킨 뒤 1a의 통과 기준을 확인한다.
 *
 * `./gradlew :app:harness:test --tests '*KillFuzz*' -Dfuzz.runs=5000 -Dfuzz.seed=1`
 */
class KillFuzzTest {
    @Test
    @DisplayName("모든 단계 사이에서 강제 종료해도 유실, 중복, 메시지 키 재사용이 없다")
    fun randomKills() {
        val runs = Integer.getInteger("fuzz.runs", 200)
        val first = Integer.getInteger("fuzz.seed", 1)
        val total = Tally()
        val failures = mutableListOf<String>()
        val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors())
        val stop = AtomicInteger()
        try {
            (first until first + runs).map { seed ->
                pool.submit(
                    Callable {
                        if (stop.get() >= 5) return@Callable
                        try {
                            val t = Scenario(seed).use { it.run() }
                            synchronized(total) { total += t }
                        } catch (e: Throwable) {
                            stop.incrementAndGet()
                            synchronized(failures) { failures += "seed $seed: ${e.stackTraceToString().lines().take(12).joinToString("\n")}" }
                        }
                    },
                )
            }.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
        println("${runs}회: $total")
        if (runs >= 200) {
            val never = Step.entries - total.kills.keys
            assertTrue(never.isEmpty(), "한 번도 죽여 보지 못한 단계: $never")
        }
    }
}

class Tally {
    val kills = EnumMap<Step, Int>(Step::class.java)
    var serverKills = 0
    var drops = 0
    var normal = 0
    var burn = 0
    var burnReshown = 0
    var room = 0
    var ciphertexts = 0

    operator fun plusAssign(o: Tally) {
        o.kills.forEach { (k, v) -> kills.merge(k, v, Int::plus) }
        serverKills += o.serverKills
        drops += o.drops
        normal += o.normal
        burn += o.burn
        burnReshown += o.burnReshown
        room += o.room
        ciphertexts += o.ciphertexts
    }

    override fun toString() =
        "앱 강제 종료 ${kills.values.sum()}, 서버 강제 종료 $serverKills, 연결 끊김 $drops, " +
            "일반 메시지 $normal, burn $burn(다시 보인 것 $burnReshown), 방의 글 $room, 검사한 암호문 $ciphertexts\n단계별 종료: $kills"
}

/** 방을 빼고, 한 판에 몇 번만 지나가는 단계. 대화 상대를 만들고 지울 때와 설정을 바꿀 때다. */
private val RARE = setOf(
    Step.CONTACT_REMOVED, Step.DELETE_WIPED, Step.DELETE_DONE, Step.PHOTOS_WIPED, Step.SETTING_PUT,
    Step.HELLO_ACCEPTED, Step.OFFER_ACCEPTED, Step.WELCOME_ACCEPTED, Step.DELETE_MARKED, Step.INVITE_SAVED,
    Step.SETTING_SAVED, Step.PARCEL_SENT,
)

/** 시드 하나로 정해지는 한 판. */
private class Scenario(seed: Int) : AutoCloseable {
    private val rnd = Random(seed)
    private val world = World(tempDir())
    private val tally = Tally()
    private val phones = listOf("a", "b", "c").map { Phone(world, it) }
    private var faulty = true
    private var seq = 0

    private class Sent(val from: Phone, val to: Phone, val text: String) {
        /** [Phone.engine]의 send가 돌아왔다. 이때부터 일반 메시지는 잃으면 안 된다. */
        var accepted = false
        var id: Id? = null

        /** 돌아온 뒤에 확인한 값. 그 전에 죽었으면 어느 쪽인지 모른다. */
        var burn: Boolean? = null

        /** 보낸 사람이 대화를 지웠다. 아직 안 나갔으면 나가지 않아도 된다. */
        var optional = false
    }

    private val sent = LinkedHashMap<String, Sent>()

    /** 보낸 사진. 열쇠는 사진의 내용이다. */
    private class SentPhoto(val from: Phone, val to: Phone) {
        var accepted = false
        var burn = false
        var optional = false
    }

    private val photos = LinkedHashMap<String, SentPhoto>()

    /** 방에 쓴 글. [to]는 쓸 때 보낸 사람이 알던 참여자다. 그 뒤에 들어온 사람은 받지 않아도 된다. */
    private class RoomSent(val from: Phone, val to: List<Phone>) {
        var accepted = false
    }

    private val roomSent = LinkedHashMap<String, RoomSent>()

    /** 각자 지운 대화에 있던 말. 다시 나타나면 안 된다. */
    private val gone = phones.associateWith { HashSet<String>() }

    /** 지우라고 했지만 도중에 끊겨, 있어도 없어도 되는 말. */
    private val deleting = phones.associateWith { HashSet<String>() }

    init {
        for (p in phones) {
            p.onStep = { step ->
                // 한 판에 몇 번만 지나가는 단계는 더 자주 죽인다. 그러지 않으면 200판에서 한 번도 못 죽이는 날이 있다.
                val rare = step in RARE || step.name.startsWith("ROOM_") && step != Step.ROOM_TEXT_MARKED
                if (faulty && rnd.nextInt(if (rare) 12 else 70) == 0) {
                    tally.kills.merge(step, 1, Int::plus)
                    throw Killed(step)
                }
            }
            p.fault = {
                if (!faulty || rnd.nextInt(90) != 0) {
                    LoopbackLink.Fault.NONE
                } else {
                    tally.drops++
                    if (rnd.nextBoolean()) LoopbackLink.Fault.BEFORE else LoopbackLink.Fault.AFTER
                }
            }
        }
        world.onServerStep = {
            if (faulty && rnd.nextInt(400) == 0) {
                tally.serverKills++
                throw ServerKilled()
            }
        }
    }

    override fun close() {
        phones.forEach { it.close() }
        world.close()
    }

    /** 고장을 만나면 고쳐 놓고 false. */
    private suspend fun attempt(p: Phone, body: suspend () -> Unit): Boolean {
        try {
            body()
            return true
        } catch (_: Killed) {
            p.restart(lingering = rnd.nextBoolean())
        } catch (_: LinkLost) {
            // 연결만 끊겼다. 다음 차례에 다시 접속한다.
        } catch (_: ServerKilled) {
            world.restartServer()
            // 앱이 보기에는 응답이 끊긴 것이다. 메모리는 그대로 이어진다.
            p.engine.disconnect()
        }
        return false
    }

    private suspend fun retry(p: Phone, body: suspend () -> Unit) {
        do { val done = attempt(p, body) } while (!done)
    }

    private suspend fun online(p: Phone, body: suspend () -> Unit) = attempt(p) {
        if (!p.engine.connected) p.connect()
        body()
    }

    suspend fun step() {
        val p = phones.random(rnd)
        val peer = (phones - p).random(rnd)
        world.now += rnd.nextLong(60_000)
        when (rnd.nextInt(100)) {
            in 0 until 25 -> online(p) { send(p, peer) }
            in 25 until 33 -> online(p) { sendPhoto(p, peer) }
            in 33 until 50 -> online(p) { sendToRoom(p) }
            in 50 until 58 -> attempt(p) { roomStep(p) }
            // 방에 들어오는 일도 고장이 나는 동안 끝나도록 자주 진행시킨다.
            in 58 until 75 -> online(p) {
                roomStep(p)
                p.engine.sync()
            }
            in 75 until 80 -> online(p) { p.contact(peer.name)?.let { p.engine.openConversation(it.id) } }
            in 80 until 84 -> p.contact(peer.name)?.let { p.engine.closeConversation(it.id) }
            in 84 until 89 -> online(p) {
                val c = p.contact(peer.name)?.takeIf { it.connected } ?: return@online
                if (rnd.nextBoolean()) p.engine.openConversation(c.id)
                p.engine.setBurn(c.id, rnd.nextBoolean())
            }
            in 89 until 91 -> online(p) { delete(p, peer) }
            91 -> online(p) { p.contact(peer.name)?.takeIf { it.connected }?.let { p.engine.setPhotoWeek(it.id, rnd.nextInt(4) == 0) } }
            in 92 until 95 -> p.engine.disconnect()
            in 95 until 97 -> p.restart(lingering = rnd.nextBoolean())
            else -> world.restartServer()
        }
    }

    private suspend fun send(p: Phone, peer: Phone) {
        val c = p.contact(peer.name)?.takeIf { it.connected } ?: return
        p.engine.openConversation(c.id)
        val size = when (rnd.nextInt(10)) {
            0 -> rnd.nextInt(4_000, 11_000)
            1, 2 -> rnd.nextInt(500, 4_000)
            else -> rnd.nextInt(1, 80)
        }
        val s = Sent(p, peer, "${p.name}${peer.name}#${seq++}|" + "x".repeat(size))
        sent[s.text] = s
        val id = try {
            p.engine.send(c.id, s.text)
        } catch (_: OutboxFull) {
            sent.remove(s.text)
            return
        } catch (_: BurnStopped) {
            // 보내지 않았으므로 어디에도 나타나면 안 된다.
            sent.remove(s.text)
            p.engine.confirmBurnStopped(c.id)
            return
        }
        s.accepted = true
        s.id = id
        s.burn = p.engine.burnMessages(c.id).any { it.id == id }
    }

    /** 방장은 방을 만들고 연결된 연락처를 들인다. 나머지는 초대가 와 있으면 받아들인다. 접속하지 않아도 된다. */
    private suspend fun roomStep(p: Phone) {
        val room = p.engine.rooms().firstOrNull()
        if (p === phones[0]) {
            if (room == null) {
                p.engine.createRoom("방", "A", true)
                return
            }
            val inside = room.members.map { it.name.lowercase() }
            p.engine.contacts().filter { it.connected && it.name !in inside }.forEach { p.engine.inviteToRoom(room.id, it.id) }
        }
        p.engine.roomInvites().firstOrNull()?.let { p.engine.acceptRoomInvite(it.id, "방", p.name.uppercase()) }
    }

    private suspend fun sendToRoom(p: Phone) {
        // 닫혀서 이어진 방에는 쓰지 못한다. 이어진 새 방에 쓴다.
        val room = p.engine.rooms().firstOrNull { it.joined && it.next == null } ?: return
        p.engine.openRoom(room.id)
        val to = room.members.map { m -> phones.single { it.name == m.name.lowercase() } }
        val text = "${p.name}*#${seq++}|" + "z".repeat(if (rnd.nextInt(10) == 0) rnd.nextInt(500, 3_000) else rnd.nextInt(1, 80))
        val s = RoomSent(p, to)
        roomSent[text] = s
        p.engine.sendToRoom(room.id, text)
        s.accepted = true
    }

    /** 셋이 모두 방에 들어와 서로 연결될 때까지 돌린다. 고장은 멈춘 뒤다. */
    private suspend fun settleRoom() {
        repeat(12) {
            for (p in phones) {
                roomStep(p)
                p.engine.sync()
                p.engine.rooms().forEach { p.engine.openRoom(it.id) }
            }
        }
    }

    private suspend fun verifyRoom() {
        val history = phones.associateWith { p ->
            // 방을 넘긴 뒤에는 닫힌 방과 이어진 방이 있다. 글은 두 방을 이어서 본다.
            val rooms = p.engine.rooms().sortedBy { it.id }
            val room = rooms.singleOrNull { it.next == null } ?: error("${p.name}: 방 ${rooms.size}개")
            check(rooms.size == if (closed) 2 else 1) { "${p.name}: 방 ${rooms.size}개" }
            check(rooms.all { it === room || it.closed && it.next == room.id }) { "${p.name}: 닫힌 방이 새 방으로 이어지지 않음" }
            check(room.joined) { "${p.name}: 방에 들어가지 못함" }
            check(room.members.map { it.name }.sorted() == (phones - p).map { it.name.uppercase() }) { "${p.name}: 명단 ${room.members.map { it.name }}" }
            check(room.members.all { it.connected }) { "${p.name}: 연결 안 된 참여자 ${room.members.filter { !it.connected }.map { it.name }}" }
            check(p.engine.roomInvites().isEmpty()) { "${p.name}: 답하지 않은 방 초대" }
            val names = rooms.flatMap { it.members }.associate { it.id to it.name.lowercase() }
            val all = rooms.flatMap { p.fullRoom(it.id) }
            // 들어옴의 표시는 사람마다 한 번만 남는다. 표시하다가 죽어도 그렇다.
            val joined = all.filter { it.event == RoomEvent.JOINED }.map { it.sender }
            check(joined.size == joined.toSet().size && all.none { it.event == RoomEvent.LEFT }) { "${p.name}: 들어옴과 나감의 표시가 맞지 않음" }
            all.filter { it.event == null }.map { (if (it.sender == 0L) p.name else names.getValue(it.sender)) to it }
        }
        for (p in phones) {
            val all = history.getValue(p)
            val twice = all.groupBy { it.second.text }.filterValues { it.size > 1 }.keys
            check(twice.isEmpty()) { "${p.name}: 방에서 중복 ${twice.map(::label)}" }
            check(all.none { it.second.missingBefore }) { "${p.name}: 방에서 받지 못한 글이 있다고 나옴" }
            for ((name, t) in all) check(label(t.text).startsWith("$name*")) { "${p.name}: ${label(t.text)}를 $name 이 썼다고 나옴" }
            for (q in phones - p) {
                val order = all.filter { it.first == q.name }.map { number(it.second.text) }
                check(order == order.sorted()) { "방 ${q.name}->${p.name} 순서 뒤바뀜 $order" }
            }
            // 방의 글은 1:1 대화에 나오지 않는다.
            for (q in phones - p) check(p.fullHistory(q.name).none { it.text in roomSent }) { "${p.name}: 방의 글이 1:1에 나옴" }
        }
        for ((text, s) in roomSent) {
            val mine = history.getValue(s.from).find { it.second.text == text }
            // 보내는 도중에 끊긴 것은 보관함에 있을 때만 가야 한다.
            if (!s.accepted && mine == null) continue
            check(mine != null) { "${label(text)}: 쓴 사람의 방에 없음" }
            check(mine.second.status == Status.SENT) { "${label(text)}: 쓴 쪽 상태 ${mine.second.status}" }
            for (q in s.to) check(history.getValue(q).any { it.second.text == text }) { "${label(text)}: ${q.name}에게 유실" }
        }
    }

    /** 방이 닫혀 새 방으로 이어졌다. */
    private var closed = false

    private suspend fun act(p: Phone, body: suspend () -> Unit) {
        // 기록을 쓴 뒤에 죽었으면 다시 할 때는 이미 된 일이라 거절된다.
        do {
            val done = online(p) {
                try {
                    body()
                } catch (_: NotAllowed) {
                }
            }
        } while (!done)
    }

    private suspend fun until(what: String, done: suspend () -> Boolean) {
        repeat(200) {
            var ok = false
            // 묻는 것만으로는 죽지 않는다. 그래도 접속이 끊겨 있을 수 있어 attempt로 감싼다.
            attempt(phones[0]) { ok = done() }
            if (ok) return
            for (p in phones) online(p) { p.engine.sync() }
            // 서버가 다시 켜지면 다른 폰의 연결은 죽은 것인데, 보낼 것이 없는 폰은 그것을 알 길이 없다. 진짜 앱은 소켓이 끊겨서 안다.
            if (it % 10 == 9) phones.forEach { p -> p.engine.disconnect() }
        }
        val state = ArrayList<String>()
        for (p in phones) state += "${p.name}: " + p.engine.rooms().map { r -> "${r.joined} ${r.role} ${r.closed} ${r.members.map { it.name + if (it.connected) "" else "(끊김)" }}" }
        error("방: $what 이(가) 끝나지 않음. $state")
    }

    /** 지금 쓰는 방. 닫혀서 이어진 방이 있으면 이어진 쪽이다. */
    private suspend fun Phone.room() = engine.rooms().single { it.next == null }
    private suspend fun Phone.who(name: String) = room().members.single { it.name == name }.id

    /**
     * 방장 a가 고장 속에서 방을 b에게 넘긴다. 도중에 죽어도 모두 새 방으로 옮겨 가야 하고, 옮기는 동안 쓴 글을 잃거나 두 번 받으면 안 된다.
     * 연결은 물려 쓴다. 새로 맺는 것이 없다.
     */
    private suspend fun closeRoom() {
        val (a, b, _) = phones
        faulty = true
        act(a) { a.engine.rooms().singleOrNull()?.let { r -> a.engine.handOverRoom(r.id, r.members.single { it.name == "B" }.id, false) } }
        repeat(rnd.nextInt(2, 8)) { phones.random(rnd).let { p -> attempt(p) { sendToRoom(p) } } }
        until("넘기기") { phones.all { p -> p.engine.rooms().any { it.previous != null } } }
        repeat(rnd.nextInt(2, 8)) { phones.random(rnd).let { p -> attempt(p) { sendToRoom(p) } } }
        faulty = false
        closed = true
        phones.forEach { it.restart(); it.connect() }
        repeat(6) { phones.forEach { p -> p.engine.sync(); p.engine.rooms().forEach { p.engine.openRoom(it.id) } } }
        check(b.room().role == RoomRole.OWNER && a.room().role == RoomRole.MEMBER) { "넘긴 뒤의 역할이 다름" }
        verifyRoom()
    }

    /**
     * 방을 관리하는 일을 고장 속에서 한다: 방장(넘겨받은 b)이 a를 부방장으로 올리고, a가 c를 막고 내보낸 뒤 나간다.
     * 도중에 죽어도 끝까지 가야 하고, 나감의 표시는 한 번씩만 남아야 한다.
     */
    private suspend fun manageRoom() {
        val (v, o, c) = phones
        val room = o.room().id
        val texts = o.fullRoom(room).filter { it.event == null }.map { it.text }
        faulty = true
        act(o) { o.engine.setVice(room, o.who("A"), true) }
        until("부방장") { v.room().role == RoomRole.VICE }
        act(v) { v.engine.muteInRoom(v.room().id, v.who("C"), true) }
        act(v) { v.room().let { r -> r.members.find { it.name == "C" }?.let { v.engine.removeFromRoom(r.id, it.id) } } }
        until("내보내기") { o.room().members.none { it.name == "C" } }
        // 새 방에서 나가면 이어진 이전 방도 함께 지워진다.
        while (v.engine.rooms().isNotEmpty()) online(v) { v.engine.rooms().firstOrNull { it.next == null }?.let { v.engine.leaveRoom(it.id) } }
        until("나가기") { o.room().members.isEmpty() && !c.room().joined }
        faulty = false
        phones.forEach { it.restart(); it.connect() }
        repeat(4) { phones.forEach { it.engine.sync() } }
        check(v.engine.rooms().isEmpty()) { "나간 방이 돌아옴" }
        check(!c.room().joined) { "내보낸 사람이 방에 있음" }
        val after = o.fullRoom(room)
        check(after.filter { it.event == null }.map { it.text } == texts) { "방 관리 뒤에 방의 글이 달라짐" }
        check(after.count { it.event == RoomEvent.LEFT } == 2) { "나감 표시 ${after.count { it.event == RoomEvent.LEFT }}개" }
        check(after.none { it.event == RoomEvent.JOINED }) { "옮겨 온 방에 들어옴 표시 ${after.count { it.event == RoomEvent.JOINED }}개" }
        for (p in phones) check(p.undecryptable == 0) { "${p.name}: 방 관리 뒤에 풀지 못한 메시지" }
    }

    private suspend fun sendPhoto(p: Phone, peer: Phone) {
        val c = p.contact(peer.name)?.takeIf { it.connected } ?: return
        p.engine.openConversation(c.id)
        val name = "photo${seq++}"
        val content = (name + "|" + "y".repeat(rnd.nextInt(1, 150_000))).toByteArray()
        val s = SentPhoto(p, peer)
        photos[name] = s
        val id = try {
            p.engine.send(p.engine.uploadPhoto(c.id, name.toByteArray(), content, 100, 100))
        } catch (_: OutboxFull) {
            photos.remove(name)
            return
        } catch (_: BurnStopped) {
            photos.remove(name)
            p.engine.confirmBurnStopped(c.id)
            return
        }
        s.accepted = true
        s.burn = p.engine.burnMessages(c.id).any { it.id == id }
    }

    /** 이 사진의 이름. 지워졌으면 null이고, 다른 사진의 내용이 섞이면 실패한다. */
    private suspend fun Phone.photoName(m: Message): String? {
        val photo = engine.photo(m, full = true) ?: return null
        val name = photo.preview.decodeToString()
        val full = photo.full!!.decodeToString()
        check(full.startsWith("$name|") && full.drop(name.length + 1).all { it == 'y' }) { "사진이 깨짐 $name" }
        check(engine.photo(m, full = false)!!.preview.decodeToString() == name)
        return name
    }

    private suspend fun verifyPhotos() {
        val found = phones.associateWith { p -> (phones - p).associateWith { q -> p.fullHistory(q.name).filter { it.attachment != null } } }
        for ((name, s) in photos) {
            if (!s.accepted || s.burn || s.optional) continue
            val got = found.getValue(s.to).getValue(s.from).filter { !it.outgoing }.mapNotNull { s.to.photoName(it) }.count { it == name }
            val mine = found.getValue(s.from).getValue(s.to).filter { it.outgoing }.mapNotNull { s.from.photoName(it) }.count { it == name }
            check(got == 1 && mine == 1) { "$name: 받은 쪽 $got, 보낸 쪽 $mine" }
        }
        // 어느 사진도 다른 사람과의 대화에 나타나지 않는다.
        for ((p, chats) in found) for ((q, messages) in chats) for (m in messages) {
            val s = photos[p.photoName(m) ?: continue] ?: continue
            check(if (m.outgoing) s.from == p && s.to == q else s.from == q && s.to == p) { "다른 대화의 사진" }
        }
    }

    private suspend fun delete(p: Phone, peer: Phone) {
        val c = p.contact(peer.name) ?: return
        do { val more = p.engine.loadOlder() } while (more)
        val visible = p.engine.history(c.id).filter { it.attachment == null }.map { it.text }
        photos.values.filter { setOf(it.from, it.to) == setOf(p, peer) }.forEach { it.optional = true }
        sent.values.filter { it.from == p && it.to == peer }.forEach { it.optional = true }
        deleting.getValue(p) += visible
        p.engine.deleteConversation(c.id)
        gone.getValue(p) += visible
    }

    fun run(): Tally = runBlocking {
        for ((i, a) in phones.withIndex()) {
            for (b in phones.drop(i + 1)) {
                val (host, guest) = if (rnd.nextBoolean()) a to b else b to a
                lateinit var invite: Invite
                retry(host) { invite = host.engine.createInvite(guest.name) }
                retry(guest) { guest.engine.acceptInvite(invite, host.name) }
            }
        }
        repeat(rnd.nextInt(60, 260)) { step() }
        settle()
        settleRoom()
        verify()
        verifyPhotos()
        verifyRoom()
        closeRoom()
        manageRoom()
        removeOne()
        tally.room = roomSent.size
        tally.normal = sent.values.count { it.burn == false }
        tally.burn = sent.values.count { it.burn == true }
        tally.ciphertexts = world.keys.count
        tally
    }

    /** 한 상대를 지우는 동안 죽여도 끝까지 지워지고, 다른 상대와의 대화는 그대로다. */
    private suspend fun removeOne() {
        val (p, peer, other) = phones.shuffled(rnd)
        val before = p.fullHistory(other.name).map { it.text }
        val id = p.id(peer.name)
        faulty = true
        while (p.contact(peer.name) != null) online(p) { p.engine.removeContact(id) }
        faulty = false
        p.restart()
        p.connect()
        check(p.engine.contacts().map { it.name } == listOf(other.name)) { "wrong contact removed" }
        check(p.engine.conversations().none { it.contact == id }) { "removed conversation is back" }
        check(p.fullHistory(other.name).map { it.text } == before) { "other conversation changed" }
    }

    private suspend fun settle() {
        faulty = false
        world.restartServer()
        phones.forEach { it.restart(); it.connect() }
        repeat(4) {
            for (p in phones) {
                p.engine.sync()
                p.engine.contacts().forEach { p.engine.openConversation(it.id) }
            }
        }
    }

    private suspend fun verify() {
        for (p in phones) {
            check(p.undecryptable == 0) { "${p.name}: 풀지 못한 메시지 ${p.undecryptable}" }
            check(p.conflicts == 0) { "${p.name}: 초대 충돌" }
            val contacts = p.engine.contacts()
            check(contacts.map { it.name }.sorted() == (phones - p).map { it.name }) { "${p.name}: 연락처 ${contacts.map { it.name }}" }
            for (c in contacts) {
                check(c.connected) { "${p.name}-${c.name} 연결 안 됨" }
                check(!c.burnPending) { "${p.name}-${c.name} 설정 미확인" }
                val other = phones.single { it.name == c.name }
                check(other.contact(p.name)!!.burn == c.burn) { "${p.name}-${c.name} 설정이 서로 다름" }
            }
        }
        val history = phones.associateWith { p -> (phones - p).associateWith { q -> p.fullHistory(q.name) } }
        for (p in phones) {
            val all = history.getValue(p).values.flatten().filter { it.attachment == null }
            val twice = all.groupBy { it.text }.filterValues { it.size > 1 }.keys
            check(twice.isEmpty()) { "${p.name}: 중복 ${twice.map(::label)}" }
            val back = all.map { it.text }.filter { it in gone.getValue(p) }
            check(back.isEmpty()) { "${p.name}: 지운 말이 되살아남 ${back.map(::label)}" }
            for ((q, messages) in history.getValue(p)) {
                val order = messages.filter { !it.outgoing && it.attachment == null }.map { number(it.text) }
                check(order == order.sorted()) { "${q.name}->${p.name} 순서 뒤바뀜 $order" }
            }
        }
        for (s in sent.values) {
            val got = history.getValue(s.to).getValue(s.from).any { it.text == s.text && !it.outgoing }
            val mine = history.getValue(s.from).getValue(s.to).find { it.text == s.text && it.outgoing }
            val shown = s.to.shownBurns.count { it.text == s.text }
            if (shown > 0) {
                check(!got && mine == null) { "${label(s.text)}: burn이 보관함에 남음" }
                if (shown > 1) tally.burnReshown++
            }
            when (s.burn) {
                true -> {
                    check(!got && mine == null) { "${label(s.text)}: burn이 보관함에 남음" }
                    val delivered = s.from.statuses[s.id]?.let { it == Status.SENT || it == Status.DELIVERED } == true
                    if (delivered) check(shown > 0) { "${label(s.text)}: 전송한 burn을 상대가 보지 못함" }
                }
                false -> {
                    check(shown == 0) { "${label(s.text)}: 일반 메시지가 burn으로 도착" }
                    check(got || s.text in deleting.getValue(s.to) || s.optional) { "${label(s.text)}: 유실" }
                    if (!s.optional) check(mine?.status == Status.DELIVERED) { "${label(s.text)}: 보낸 쪽 상태 ${mine?.status}" }
                }
                // 보내는 도중에 끊긴 것. 보낸 쪽 보관함에 있다면 상대에게도 가야 한다.
                null -> if (mine != null) {
                    check(got || s.text in deleting.getValue(s.to)) { "${label(s.text)}: 보관함에는 있는데 도착하지 않음" }
                    check(mine.status == Status.DELIVERED) { "${label(s.text)}: 보낸 쪽 상태 ${mine.status}" }
                }
            }
        }
    }

    private fun label(text: String) = text.substringBefore('|')
    private fun number(text: String) = label(text).substringAfter('#').toInt()
}
