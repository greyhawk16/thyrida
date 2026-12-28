package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.group.Line
import mailbox.core.group.Mute
import mailbox.core.group.RecordFormat
import mailbox.core.group.Rules
import mailbox.protocol.Id
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.signal.libsignal.protocol.ecc.ECPrivateKey

/**
 * 가장 큰 방에서 걸리는 시간을 잰다. 시간은 컴퓨터마다 달라 적기만 하고, 오간 횟수만 기준으로 본다.
 * 폰에서 걸리는 시간은 `app/android/speed-test.sh`로 잰다.
 */
class GroupSpeedTest {
    private val world = World(tempDir())

    @AfterEach
    fun close() = world.close()

    private fun ms(since: Long) = (System.nanoTime() - since) / 1_000_000

    /** Android의 스레드는 스택이 1 MB쯤이다. 그 절반만 주어, 기록 수만큼 깊이 들어가는 계산이 있으면 여기서 넘치게 한다. */
    private fun onSmallStack(body: suspend () -> Unit) {
        var failed: Throwable? = null
        val thread = Thread(null, {
            try {
                runBlocking { body() }
            } catch (e: Throwable) {
                failed = e
            }
        }, "small-stack", 512L * 1024)
        thread.start()
        thread.join()
        failed?.let { throw it }
    }

    private suspend fun Phone.say(room: Long, text: String) {
        engine.openRoom(room)
        engine.sendToRoom(room, text)
    }

    @Test
    @DisplayName("20명 방: 글 하나는 19명에게 한꺼번에 나가고, 접속할 때 우편함도 한꺼번에 확인한다")
    fun twentyPeople() = runBlocking {
        val people = Rules.MAX_CAP
        val a = Phone(world, "p0")
        val guests = List(people - 1) { Phone(world, "p${it + 1}") }
        val phones = listOf(a) + guests
        phones.forEach { it.connect() }
        var t = System.nanoTime()
        val ra = a.engine.createRoom("큰 방", "P0", true)
        val rooms = HashMap<Phone, Long>().apply { put(a, ra) }
        for (g in guests) {
            link(a, g)
            a.engine.inviteToRoom(ra, a.id(g.name))
            g.engine.sync()
            rooms[g] = g.engine.acceptRoomInvite(g.engine.roomInvites().single().id, "큰 방", g.name.uppercase())
            // 기존 참여자, 새 참여자, 기존 참여자 순서로 한 번씩 열어야 서로 연결된다.
            repeat(3) { rooms.keys.forEach { it.engine.sync() } }
        }
        repeat(3) { phones.forEach { it.engine.sync() } }
        for (p in phones) {
            val room = p.engine.rooms().single()
            assertEquals(people - 1, room.members.count { it.connected }, p.name)
        }
        println("20명 방 만들기: ${ms(t)} ms")

        // 글 하나. 받는 사람마다 암호화하고 세션을 저장한 뒤 봉투 19개를 이어서 보낸다.
        val b = guests[4]
        val rb = rooms.getValue(b)
        b.engine.openRoom(rb)
        val took = List(21) {
            val frames = b.wire.frames
            t = System.nanoTime()
            b.engine.sendToRoom(rb, "글 $it")
            val time = System.nanoTime() - t
            // 요청과 답을 한 쌍으로 센다. 보관함에 쓰는 것과 봉투 19개다.
            assertTrue(b.wire.frames - frames <= 2L * (people - 1 + 4), "글 하나에 오간 것: ${b.wire.frames - frames}")
            time
        }.sorted()
        assertEquals(people - 1, b.wire.batch)
        println("19명에게 글 하나 보내기: 가운데 ${took[10] / 1_000_000.0} ms, 가장 긴 것 ${took.last() / 1_000_000.0} ms")
        repeat(2) { phones.forEach { it.engine.sync() } }
        for (p in phones - b) assertEquals(21, p.fullRoom(rooms.getValue(p)).count { it.event == null }, p.name)

        // 잠금 풀기 뒤의 첫 맞추기. 빈 우편함 19개를 한 번에 확인한다.
        val c = guests[9]
        c.restart()
        t = System.nanoTime()
        c.connect()
        println("받을 것이 없을 때 접속: ${ms(t)} ms, 오간 것 ${c.wire.frames / 2}쌍")
        // 방의 연결 19개와 연락처 하나다.
        assertEquals(people, c.wire.batch)

        // 밀린 글. 한 사람이 없는 동안 나머지가 열 개씩 쓴다.
        c.engine.disconnect()
        for (p in phones - c) repeat(10) { p.say(rooms.getValue(p), "${p.name}의 글 $it") }
        t = System.nanoTime()
        c.connect()
        c.engine.sync()
        val got = c.fullRoom(rooms.getValue(c)).count { it.event == null }
        println("밀린 글 ${(people - 1) * 10}개 받기: ${ms(t)} ms")
        assertEquals(21 + (people - 1) * 10, got)
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("기록이 가득 찬 방: 방장 줄 4,000개를 계산하고, 새로 들어온 사람에게 모두 보낸다")
    fun fullRecords() = onSmallStack {
        val a = Phone(world, "a")
        val b = Phone(world, "b")
        val c = Phone(world, "c")
        listOf(a, b, c).forEach { it.connect() }
        link(a, b)
        link(a, c)
        val ra = a.engine.createRoom("오래된 방", "A", true)
        a.engine.inviteToRoom(ra, a.id("b"))
        b.engine.sync()
        val rb = b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "오래된 방", "B")
        repeat(3) { listOf(a, b).forEach { it.engine.sync() } }
        // 방장 줄을 끝까지 채운다. 앱이 썼을 것과 같은 기록이다.
        a.restart(offline = { db ->
            val key = ECPrivateKey(db.query("SELECT my_key FROM room") { it.blob(0) }.single())
            val me = Id(key.getPublicKey().serialize())
            val target = db.query("SELECT number FROM room_member") { Id(it.blob(0)) }.single()
            val state = Rules.resolve(db.query("SELECT wire FROM room_record") { RecordFormat.open(it.blob(0)) })!!
            var last = state.chain.last().hash
            db.tx {
                for (seq in state.chain.size until Rules.MAX_OWNER - 1) {
                    val wire = RecordFormat.write(key, state.chain.first().hash, Line.OWNER, me, seq, last, emptyList(), Mute(target, seq % 2 == 0))
                    last = RecordFormat.open(wire).hash
                    db.run("INSERT INTO room_record VALUES((SELECT id FROM room), ?, ?)", last.bytes, wire)
                }
            }
        })
        var t = System.nanoTime()
        a.connect()
        assertTrue(a.engine.rooms().single().renewSoon)
        println("기록 4,000개인 방을 열기(서명 확인과 계산): ${ms(t)} ms")

        t = System.nanoTime()
        repeat(4) { listOf(a, b).forEach { it.engine.sync() } }
        println("있던 사람이 밀린 기록 약 4,000개 받기: ${ms(t)} ms, 받은 쪽에서 오간 바이트 ${b.wire.traffic}")
        assertTrue(b.engine.rooms().single { it.id == rb }.members.single().let { it.connected })

        // 새로 들어온 사람은 처음부터 모두 받는다.
        t = System.nanoTime()
        a.engine.inviteToRoom(ra, a.id("c"))
        c.engine.sync()
        val before = c.wire.traffic
        c.engine.acceptRoomInvite(c.engine.roomInvites().single().id, "오래된 방", "C")
        repeat(4) { listOf(a, c, b).forEach { it.engine.sync() } }
        println("새로 들어온 사람이 기록 4,000개 받기: ${ms(t)} ms, 받은 쪽에서 오간 바이트 ${c.wire.traffic - before}")
        assertEquals(2, c.engine.rooms().single().members.count { it.connected })
        // 마지막 기록까지 계산한 결과가 같다. 막힌 사람은 b다.
        assertEquals(!b.engine.rooms().single { it.id == rb }.canTalk, c.engine.rooms().single().members.single { it.name == "B" }.muted)
        assertTrue(c.engine.rooms().single().canTalk && !c.engine.rooms().single().broken)
    }
}
