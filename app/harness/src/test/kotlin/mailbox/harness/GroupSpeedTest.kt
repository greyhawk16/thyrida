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
import org.junit.jupiter.api.RepeatedTest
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

    private fun Phone.count(sql: String): Long = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { db -> db.query(sql) { it.long(0) }.single() }

    /** 이 앱이 서버에서 듣는 우편함의 수: 연락처, 방의 연결, 끝나지 않은 초대. 서버는 400개까지 들어 준다. */
    private fun Phone.listens(): Long = count("SELECT (SELECT count(*) FROM contact) + (SELECT count(*) FROM invite WHERE state != 'DONE')")

    /** 연결되지 않은 참여자에게 주려고 새로 만든 초대. */
    private fun Phone.made(): Long = count("SELECT count(*) FROM invite WHERE room_member IS NOT NULL AND state = 'OFFERED'")

    private fun Phone.links(): Long = count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL AND mailbox IS NOT NULL")

    /** 방의 연결로 받은 양. 받을 때마다 는다. */
    private fun Phone.received(): String = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { db ->
        db.query("SELECT k, hex(v) FROM meta WHERE k LIKE 'sync-%' ORDER BY k") { it.text(0) + "=" + it.text(1) }.joinToString()
    }

    @Test
    @DisplayName("20명이 모두 연결된 방을 이으면 옮겼다는 알림만 한 번씩 오가고, 초대를 새로 만들지 않는다")
    fun twentyPeopleContinued() = runBlocking {
        val people = Rules.MAX_CAP
        val a = Phone(world, "p0")
        val guests = List(people - 1) { Phone(world, "p${it + 1}") }
        val phones = listOf(a) + guests
        phones.forEach { it.connect() }
        val ra = a.engine.createRoom("큰 방", "P0", true)
        val joined = ArrayList<Phone>().apply { add(a) }
        for (g in guests) {
            link(a, g)
            a.engine.inviteToRoom(ra, a.id(g.name))
            g.engine.sync()
            g.engine.acceptRoomInvite(g.engine.roomInvites().single().id, "큰 방", g.name.uppercase())
            joined += g
            repeat(3) { joined.forEach { it.engine.sync() } }
        }
        repeat(3) { phones.forEach { it.engine.sync() } }
        for (p in phones) assertEquals(people - 1L, p.links(), p.name)
        println("20명 방, 잇기 전: 듣는 우편함 가장 많은 앱 ${phones.maxOf { it.listens() }}개, 쓰이지 않은 초대 가장 많은 앱 ${phones.maxOf { it.count("SELECT count(*) FROM invite WHERE room_member IS NULL AND room IS NOT NULL AND state = 'OFFERED'") }}개")

        val frames = phones.sumOf { it.wire.frames }
        val t = System.nanoTime()
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "P1" }.id, false)
        repeat(4) { phones.forEach { it.engine.sync() } }
        println("20명 방 잇기: ${ms(t)} ms, 오간 것 ${(phones.sumOf { it.wire.frames } - frames) / 2}쌍")
        for (p in phones) {
            assertEquals(1L, p.count("SELECT count(*) FROM room WHERE previous IS NOT NULL"), "${p.name}: 옮기지 않았다")
            assertEquals(people - 1L, p.links(), p.name)
            // 옮겼다는 것을 연결마다 한 번 알렸고, 모두에게서 들었다.
            assertEquals(people - 1L, p.count("SELECT count(*) FROM meta WHERE k LIKE 'room-told-%'"), "${p.name}: 알린 연결")
            assertEquals(people - 1L, p.count("SELECT count(*) FROM meta WHERE k LIKE 'room-here-%'"), "${p.name}: 알림을 받은 연결")
        }
        // 그 뒤로는 방의 연결로 오가는 것이 없다.
        val before = phones.map { it.received() }
        repeat(3) { phones.forEach { it.engine.sync() } }
        assertEquals(before, phones.map { it.received() }, "알림이 되풀이된다")
        // 한 시간 뒤에도 초대를 새로 만들지 않는다. 모두 이미 연결돼 있다.
        world.now += 70 * 60_000L
        repeat(2) { phones.forEach { it.engine.sync() } }
        assertEquals(0L, phones.sumOf { it.made() })
        println("20명 방, 이은 뒤: 듣는 우편함 가장 많은 앱 ${phones.maxOf { it.listens() }}개")
        assertTrue(phones.maxOf { it.listens() } <= 400)
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    /** 참여자를 방 번호가 작은 순서로 늘어놓고, 저마다 누구와 연결되지 않았는지와 쓰이지 않은 초대를 누구에게 차례로 맡겼는지 적는다. */
    private fun layout(phones: List<Phone>): String {
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        val rows = phones.map { p ->
            JdbcDb(world.dir.resolve("${p.name}.db"), durable = false).use { db ->
                val me = hex(ECPrivateKey(db.query("SELECT my_key FROM room ORDER BY id DESC LIMIT 1") { it.blob(0) }.single()).getPublicKey().serialize())
                val apart = db.query(
                    "SELECT name FROM room_member WHERE room = (SELECT max(id) FROM room) AND id NOT IN (SELECT room_member FROM contact WHERE room_member IS NOT NULL AND mailbox IS NOT NULL)",
                ) { it.text(0) }
                val asked = db.query(
                    "SELECT (SELECT name FROM room_member WHERE id = i.room_member), m.v FROM invite i JOIN meta m ON m.k = 'invite-relays-' || i.id WHERE i.state = 'OFFERED'",
                ) { it.text(0) to it.blob(1) }.map { (to, v) -> to to List((v.size - 8) / 33) { n -> hex(v.copyOfRange(8 + n * 33, 41 + n * 33)) } }
                Triple(p.name, me, apart to asked)
            }
        }.sortedBy { it.second }
        val names = rows.associate { it.second to it.first }
        return rows.joinToString("\n", "번호가 작은 순서:\n") { (name, _, rest) ->
            "$name 연결 안 됨 ${rest.first}, 맡긴 것 ${rest.second.map { (to, via) -> "$to <- ${via.map { names[it] ?: "?" }}" }}"
        }
    }

    @RepeatedTest(3)
    @DisplayName("20명 방에서 서로 연결되지 않은 사람이 많은 채로 이어도, 한 앱이 만드는 초대는 19개를 넘지 않고 모두 이어진다")
    fun twentyPeopleApart() = runBlocking {
        val people = Rules.MAX_CAP
        val a = Phone(world, "p0")
        val guests = List(people - 1) { Phone(world, "p${it + 1}") }
        val phones = listOf(a) + guests
        phones.forEach { it.connect() }
        val ra = a.engine.createRoom("큰 방", "P0", true)
        val joined = ArrayList<Phone>().apply { add(a) }
        // 먼저 열 명이 들어와 서로 연결된다. 그 가운데 다섯이 꺼진 동안 부방장이 열 명을 더 들인다.
        // 꺼졌던 사람은 돌아와서 방장의 닫기를 부방장이 건넨 소개보다 먼저 받을 수 있고, 그러면 그 소개를 쓰지 못한다.
        val asleep = guests.subList(4, 9)
        val vice = guests[0]
        var rv = 0L
        for ((i, g) in guests.withIndex()) {
            if (i == 9) {
                a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "P1" }.id, true)
                repeat(2) { joined.forEach { it.engine.sync() } }
                rv = vice.engine.rooms().single().id
                asleep.forEach { it.engine.disconnect() }
            }
            val host = if (i < 9) a else vice
            link(host, g)
            host.engine.inviteToRoom(if (i < 9) ra else rv, host.id(g.name))
            g.engine.sync()
            g.engine.acceptRoomInvite(g.engine.roomInvites().single().id, "큰 방", g.name.uppercase())
            joined += g
            repeat(3) { joined.forEach { if (i < 9 || it !in asleep) it.engine.sync() } }
        }
        val awake = phones - asleep.toSet()
        repeat(3) { awake.forEach { it.engine.sync() } }
        val t = System.nanoTime()
        val frames = phones.sumOf { it.wire.frames }
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "P2" }.id, false)
        repeat(4) { awake.forEach { it.engine.sync() } }
        asleep.forEach { it.connect() }
        repeat(4) { phones.forEach { it.engine.sync() } }
        val apart = phones.sumOf { people - 1 - it.links() } / 2
        println("20명 방, 꺼졌던 다섯이 돌아온 직후: 연결되지 않은 짝 ${apart}개")
        // 번호가 큰 쪽이 옮긴 지 한 시간 뒤에 초대를 만든다. 맡긴 사람이 전하지 못한 것은 한 시간 뒤에 다른 사람에게 맡긴다.
        var most = 0L
        repeat(4) {
            world.now += 70 * 60_000L
            repeat(4) { phones.forEach { p -> p.engine.sync() } }
            most = maxOf(most, phones.maxOf { p -> p.made() })
            val left = phones.sumOf { p -> people - 1 - p.links() } / 2
            println("20명 방, ${(it + 1) * 70}분 뒤 남은 짝: ${left}개")
            // 받을 사람을 들인 사람에게 먼저 맡기므로 처음 맡긴 것이 닿는다. 3시간 안에 모두 이어져야 한다.
            if (it >= 1 && left != 0L) {
                // 방 번호는 그때그때 만든 키라서 같은 판을 다시 만들 수 없다. 다시 따져 볼 수 있게 적어 둔다.
                println(layout(phones))
                assertEquals(0L, left, "${(it + 1) * 70}분 뒤에도 연결되지 않은 짝이 남았다")
            }
        }
        println("20명 방, 다시 잇기: ${ms(t)} ms, 오간 것 ${(phones.sumOf { it.wire.frames } - frames) / 2}쌍, 한 앱이 한꺼번에 만든 초대 가장 많을 때 ${most}개, 듣는 우편함 가장 많은 앱 ${phones.maxOf { it.listens() }}개")
        assertTrue(most <= people - 1L, "한 앱이 만든 초대: $most")
        assertTrue(phones.maxOf { it.listens() } <= 400)
        println("20명 방, 4시간 40분 뒤에도 연결되지 않은 짝: ${phones.sumOf { people - 1 - it.links() } / 2}개")
        for (p in phones) assertEquals(people - 1L, p.links(), "${p.name}: 연결되지 않은 사람이 남았다")
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    /**
     * 19명이 있는 방에 한 사람이 들어온다. [away]명은 그동안 꺼져 있다가 나중에 켠다.
     * 들어온 사람이 켜져 있는 모두와 연결될 때까지 모두가 차례로 한 번씩 접속하는 것을 한 바퀴로 센다.
     */
    private fun joinTwentieth(away: Int) = runBlocking {
        val people = Rules.MAX_CAP
        val a = Phone(world, "p0")
        val guests = List(people - 1) { Phone(world, "p${it + 1}") }
        val phones = listOf(a) + guests
        phones.forEach { it.connect() }
        val ra = a.engine.createRoom("큰 방", "P0", true)
        val inside = ArrayList<Phone>().apply { add(a) }
        for (g in guests.dropLast(1)) {
            link(a, g)
            a.engine.inviteToRoom(ra, a.id(g.name))
            g.engine.sync()
            g.engine.acceptRoomInvite(g.engine.roomInvites().single().id, "큰 방", g.name.uppercase())
            inside += g
            repeat(4) { inside.forEach { it.engine.sync() } }
        }
        repeat(3) { inside.forEach { it.engine.sync() } }
        for (p in inside) assertEquals(people - 2L, p.links(), p.name)
        val last = guests.last()
        val asleep = guests.subList(1, 1 + away)
        asleep.forEach { it.engine.disconnect() }
        val awake = phones - asleep.toSet()
        link(a, last)
        val t = System.nanoTime()
        val frames = phones.sumOf { it.wire.frames }
        var most = 0L
        var rounds = 0
        a.engine.inviteToRoom(ra, a.id(last.name))
        last.engine.sync()
        last.engine.acceptRoomInvite(last.engine.roomInvites().single().id, "큰 방", last.name.uppercase())
        while (last.links() < people - 1L - away && rounds < 20) {
            awake.forEach { it.engine.sync() }
            most = maxOf(most, phones.maxOf { it.listens() })
            rounds++
        }
        assertEquals(people - 1L - away, last.links(), "켜져 있는 사람 모두와 연결되지 않았다")
        println("20명 방 들어오기(꺼진 사람 ${away}명): ${ms(t)} ms, ${rounds}바퀴, 오간 것 ${(phones.sumOf { it.wire.frames } - frames) / 2}쌍, 듣는 우편함 가장 많은 앱 ${most}개")
        if (away > 0) {
            asleep.forEach { it.connect() }
            var more = 0
            while (last.links() < people - 1L && more < 20) {
                phones.forEach { it.engine.sync() }
                most = maxOf(most, phones.maxOf { it.listens() })
                more++
            }
            assertEquals(people - 1L, last.links(), "돌아온 사람과 연결되지 않았다")
            println("20명 방 들어오기(꺼진 사람 ${away}명): 돌아온 뒤 ${more}바퀴, 듣는 우편함 가장 많은 앱 ${most}개")
        }
        assertTrue(most <= 360L, "듣는 우편함: $most")
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    @Test
    @DisplayName("모두 켜진 20명 방에 들어오면 몇 바퀴 안에 19명과 연결되고, 듣는 우편함은 들어오기 상한을 넘지 않는다")
    fun joinTwentiethAllAwake() = joinTwentieth(0)

    @Test
    @DisplayName("반이 꺼진 20명 방에 들어와도 켜진 사람과 먼저 연결되고, 나머지는 돌아온 뒤 연결된다")
    fun joinTwentiethHalfAway() = joinTwentieth(9)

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
