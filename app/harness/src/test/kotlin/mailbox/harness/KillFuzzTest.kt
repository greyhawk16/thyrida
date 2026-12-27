package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Invite
import mailbox.core.LinkLost
import mailbox.core.Message
import mailbox.core.BurnStopped
import mailbox.core.OutboxFull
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
 * 폰 세 대가 무작위로 대화하는 동안 앱, 서버, 연결을 아무 단계에서나 끊는다.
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
    var ciphertexts = 0

    operator fun plusAssign(o: Tally) {
        o.kills.forEach { (k, v) -> kills.merge(k, v, Int::plus) }
        serverKills += o.serverKills
        drops += o.drops
        normal += o.normal
        burn += o.burn
        burnReshown += o.burnReshown
        ciphertexts += o.ciphertexts
    }

    override fun toString() =
        "앱 강제 종료 ${kills.values.sum()}, 서버 강제 종료 $serverKills, 연결 끊김 $drops, " +
            "일반 메시지 $normal, burn $burn(다시 보인 것 $burnReshown), 검사한 암호문 $ciphertexts\n단계별 종료: $kills"
}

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

    /** 각자 지운 대화에 있던 말. 다시 나타나면 안 된다. */
    private val gone = phones.associateWith { HashSet<String>() }

    /** 지우라고 했지만 도중에 끊겨, 있어도 없어도 되는 말. */
    private val deleting = phones.associateWith { HashSet<String>() }

    init {
        for (p in phones) {
            p.onStep = { step ->
                if (faulty && rnd.nextInt(70) == 0) {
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
            in 0 until 35 -> online(p) { send(p, peer) }
            in 35 until 45 -> online(p) { sendPhoto(p, peer) }
            in 45 until 75 -> online(p) { p.engine.sync() }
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
        verify()
        verifyPhotos()
        removeOne()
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
