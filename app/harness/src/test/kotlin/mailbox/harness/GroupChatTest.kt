package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Room
import mailbox.core.RoomRole
import mailbox.core.Status
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/** 방을 만들고, 사람을 들이고, 글을 주고받는다. 폰 넷이 실제 서버 코드와 엔진으로 돈다. */
class GroupChatTest {
    private val world = World(tempDir())
    private val a = Phone(world, "a")
    private val b = Phone(world, "b")
    private val c = Phone(world, "c")
    private val d = Phone(world, "d")
    private val phones = listOf(a, b, c, d)

    @AfterEach
    fun close() = world.close()

    /** a만 나머지 셋의 연락처다. 나머지는 서로 모른다. */
    private fun started(body: suspend () -> Unit) = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, d)) link(a, p)
        body()
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    private suspend fun settle(rounds: Int = 6) = repeat(rounds) { phones.forEach { it.engine.sync() } }

    /** [host]가 연락처 [guest]를 방에 들인다. 돌려주는 것은 손님 폰에서의 방 번호다. */
    private suspend fun admit(host: Phone, room: Long, guest: Phone): Long {
        host.engine.inviteToRoom(room, host.id(guest.name))
        guest.engine.sync()
        val invite = guest.engine.roomInvites().single()
        val mine = guest.engine.acceptRoomInvite(invite.id, "${guest.name}의 방 이름", guest.name.uppercase())
        settle()
        return mine
    }

    private suspend fun Phone.room(id: Long): Room = engine.rooms().single { it.id == id }
    private suspend fun Phone.say(room: Long, text: String) {
        engine.openRoom(room)
        engine.sendToRoom(room, text)
    }

    /** 방의 글. 들어옴과 나감의 표시는 뺀다. 그것은 GroupManageTest가 본다. */
    private suspend fun Phone.texts(room: Long) = fullRoom(room).filter { it.event == null }

    /** 이 폰의 방에 보이는 글을 "보낸 사람 이름: 글"로. 내 글은 이름이 "나"다. */
    private suspend fun Phone.lines(room: Long): List<String> {
        val names = room(room).members.associate { it.id to it.name }
        return texts(room).map { "${if (it.sender == 0L) "나" else names.getValue(it.sender)}: ${it.text}" }
    }

    @Test
    @DisplayName("초대받은 사람이 들어오면 서로 모르던 참여자끼리도 연결되고, 글은 모두에게 한 번씩 간다")
    fun joinAndTalk() = started {
        val ra = a.engine.createRoom("모임", "A", true)
        assertTrue(a.room(ra).let { it.joined && it.role == RoomRole.OWNER && it.canInvite && it.members.isEmpty() })
        val rb = admit(a, ra, b)
        assertEquals(1, b.roomInvites)
        assertTrue(b.engine.roomInvites().isEmpty())
        assertEquals(listOf("A" to true), b.room(rb).members.map { it.name to it.connected })
        assertTrue(b.room(rb).let { it.joined && it.role == RoomRole.MEMBER && !it.canInvite })
        val rc = admit(a, ra, c)
        val rd = admit(a, ra, d)
        // b, c, d는 서로 연락처가 아니다. 들어온 사람이 만든 초대를 a가 나눠 줘서 연결됐다.
        for ((p, r) in listOf(a to ra, b to rb, c to rc, d to rd)) {
            val room = p.room(r)
            assertEquals((listOf("A", "B", "C", "D") - p.name.uppercase()).toSet(), room.members.map { it.name }.toSet(), p.name)
            assertTrue(room.members.all { it.connected }, "${p.name}: ${room.members.filter { !it.connected }.map { it.name }}")
            assertEquals(listOf("A"), (room.members.filter { it.role == RoomRole.OWNER }.map { it.name } + listOfNotNull("A".takeIf { room.role == RoomRole.OWNER })))
        }
        // 방의 연결은 연락처 목록이나 초대 목록에 나오지 않는다.
        assertEquals(listOf("a"), b.engine.contacts().map { it.name })
        assertTrue(phones.all { it.engine.pendingInvites().isEmpty() })

        b.say(rb, "b가 씀")
        assertEquals(Status.SENT, b.texts(rb).single().status)
        d.say(rd, "d가 씀")
        settle(2)
        assertEquals(listOf("B: b가 씀", "D: d가 씀"), a.lines(ra))
        assertEquals(listOf("나: b가 씀", "D: d가 씀"), b.lines(rb))
        assertEquals(listOf("B: b가 씀", "D: d가 씀"), c.lines(rc))
        assertEquals(listOf("B: b가 씀", "나: d가 씀"), d.lines(rd))
        assertTrue(phones.all { p -> p.engine.rooms().single().let { r -> p.texts(r.id).none { it.missingBefore } } })
        // 한 번 더 받아 와도 늘지 않는다.
        phones.forEach { it.restart(); it.connect() }
        settle(2)
        assertEquals(listOf("B: b가 씀", "D: d가 씀"), c.lines(rc))
        // 1:1 대화에는 섞이지 않는다.
        assertTrue(a.fullHistory("b").isEmpty())
    }

    @Test
    @DisplayName("늦게 들어온 사람은 그 뒤의 글만 본다. 접속하지 않은 사람의 몫은 기다렸다가 간다")
    fun lateJoinerAndOffline() = started {
        val ra = a.engine.createRoom("모임", "A", true)
        val rb = admit(a, ra, b)
        a.say(ra, "둘만 있을 때")
        settle(2)
        val rc = admit(a, ra, c)
        c.engine.disconnect()
        b.say(rb, "c가 없을 때")
        assertEquals(Status.SENT, b.texts(rb).single { it.sender == 0L }.status)
        a.engine.sync()
        assertEquals(listOf("나: 둘만 있을 때", "B: c가 없을 때"), a.lines(ra))
        c.connect()
        settle(2)
        assertEquals(listOf("B: c가 없을 때"), c.lines(rc))
        assertEquals(1, c.room(rc).let { r -> c.roomMessages.count { it.room == r.id } })
    }

    @Test
    @DisplayName("아직 연결하지 못한 사람에게 쓴 글은 연결된 뒤에 간다")
    fun waitsForConnection() = started {
        val ra = a.engine.createRoom("모임", "A", true)
        val rb = admit(a, ra, b)
        // c가 들어오는 동안 b는 꺼져 있어서 c와 연결하지 못했다.
        b.engine.disconnect()
        a.engine.inviteToRoom(ra, a.id("c"))
        c.engine.sync()
        val rc = c.engine.acceptRoomInvite(c.engine.roomInvites().single().id, "방", "C")
        repeat(4) { listOf(a, c, d).forEach { it.engine.sync() } }
        assertEquals(listOf("A" to true, "B" to false), c.room(rc).members.map { it.name to it.connected }.sortedBy { it.first })
        c.say(rc, "b는 아직")
        assertEquals(Status.SENDING, c.texts(rc).single().status)
        a.engine.sync()
        assertEquals(listOf("C: b는 아직"), a.lines(ra))
        b.connect()
        settle()
        assertEquals(listOf("C: b는 아직"), b.lines(rb))
        assertEquals(Status.SENT, c.texts(rc).single().status)
        assertEquals(Status.SENT, c.roomStatuses.values.single())
    }

    @Test
    @DisplayName("한 방이 하루에 받을 양을 넘겨도 다른 방과 1:1 대화는 멈추지 않고, 다음 날 나머지를 순서대로 받는다")
    fun dailyLimitHoldsOnlyThatRoom() = started {
        val busy = a.engine.createRoom("시끄러운 방", "A", true)
        val quiet = a.engine.createRoom("조용한 방", "A", true)
        val busyB = admit(a, busy, b)
        val quietB = admit(a, quiet, b)
        val busyC = admit(a, busy, c)
        val big = "가".repeat(3_600)
        // 한 사람의 몫은 64KB다. 약 11KB짜리를 12개 보내면 절반쯤에서 멈춘다.
        repeat(12) { b.say(busyB, "$it$big") }
        a.engine.sync()
        val got = a.texts(busy).size
        assertTrue(got in 5..7, "받은 수 $got")
        assertTrue(a.room(busy).held)
        assertFalse(a.room(quiet).held)
        // 같은 방의 다른 사람, 다른 방, 1:1은 그대로 온다.
        c.say(busyC, "c의 글")
        b.say(quietB, "조용한 방의 글")
        b.open("a")
        b.engine.send(b.id("a"), "일대일")
        a.engine.sync()
        assertEquals("c의 글", a.texts(busy).last().text)
        assertEquals(listOf("조용한 방의 글"), a.texts(quiet).map { it.text })
        assertEquals(listOf("일대일"), a.fullHistory("b").map { it.text })
        assertEquals(got + 1, a.texts(busy).size)
        // 멈춘 동안에는 그 사람에게 보내지 않는다. 받지 못한 글의 키를 잃지 않기 위해서다.
        a.say(busy, "a의 답")
        b.engine.sync()
        c.engine.sync()
        assertEquals(1, c.texts(busyC).count { it.text == "a의 답" })
        assertTrue(b.texts(busyB).none { it.text == "a의 답" })
        assertEquals(Status.SENDING, a.texts(busy).single { it.sender == 0L }.status)

        world.now += TimeUnit.DAYS.toMillis(1)
        settle(2)
        assertFalse(a.room(busy).held)
        val fromB = a.texts(busy).filter { it.text.endsWith(big) }
        assertEquals((0 until 12).map { "$it" }, fromB.map { it.text.removeSuffix(big) })
        assertTrue(fromB.none { it.missingBefore })
        assertEquals(1, b.texts(busyB).count { it.text == "a의 답" })
        assertEquals(Status.SENT, a.texts(busy).single { it.sender == 0L }.status)
    }

    @Test
    @DisplayName("방 전체가 하루에 받을 양을 넘기면 그 방은 멈추고 다른 방은 계속 받는다")
    fun roomLimit() = started {
        val busy = a.engine.createRoom("시끄러운 방", "A", true)
        val quiet = a.engine.createRoom("조용한 방", "A", true)
        val rooms = listOf(b, c, d).associateWith { admit(a, busy, it) }
        val quietB = admit(a, quiet, b)
        val big = "나".repeat(3_600)
        // 사람마다 50KB쯤 보낸다. 넷이면 한 사람의 몫(64KB) 안이지만 a가 받는 쪽에서는 방의 몫(256KB)에 못 미친다. 여섯 바퀴를 돌려 넘긴다.
        repeat(6) { day ->
            for ((p, r) in rooms) repeat(5) { p.say(r, "$day-$it$big") }
        }
        a.engine.sync()
        assertTrue(a.room(busy).held)
        val first = a.texts(busy).size
        assertTrue(first < 90 && first * 11_000 >= 180_000, "받은 수 $first")
        b.say(quietB, "여기는 된다")
        a.engine.sync()
        assertEquals(listOf("여기는 된다"), a.texts(quiet).map { it.text })
        var days = 0
        while (a.texts(busy).size < 90 && days++ < 6) {
            world.now += TimeUnit.DAYS.toMillis(1)
            settle(1)
        }
        assertEquals(90, a.texts(busy).size)
        assertTrue(a.texts(busy).none { it.missingBefore })
    }

    @Test
    @DisplayName("초대를 받지 못한 짝은 번호가 큰 쪽이 초대를 새로 만들고, 둘과 연결된 사람이 전해 준다")
    fun repairsMissingPair() = started {
        val ra = a.engine.createRoom("모임", "A", true)
        val rb = admit(a, ra, b)
        // c가 만든 초대를 a가 b에게 전하기 전에 잃어버렸다.
        a.engine.inviteToRoom(ra, a.id("c"))
        c.engine.sync()
        val rc = c.engine.acceptRoomInvite(c.engine.roomInvites().single().id, "방", "C")
        b.engine.disconnect()
        a.engine.disconnect()
        a.restart { db -> db.run("CREATE TRIGGER lose AFTER INSERT ON room_intro BEGIN DELETE FROM room_intro; END") }
        a.connect()
        repeat(3) { listOf(a, c).forEach { it.engine.sync() } }
        a.restart { db -> db.run("DROP TRIGGER lose") }
        a.connect()
        b.connect()
        settle()
        assertEquals(listOf("A" to true, "C" to false), b.room(rb).members.map { it.name to it.connected }.sortedBy { it.first })
        assertEquals(listOf("A" to true, "B" to false), c.room(rc).members.map { it.name to it.connected }.sortedBy { it.first })
        // 한 시간은 초대가 뒤따라오는지 기다린다.
        world.now += TimeUnit.MINUTES.toMillis(50)
        settle()
        assertFalse(b.room(rb).members.single { it.name == "C" }.connected)
        world.now += TimeUnit.MINUTES.toMillis(20)
        settle(8)
        // b의 번호가 크면 b가 바로 만든다. c의 번호가 크면 c는 자기가 만든 초대가 아직 남아 있어 그것이 끝나는 7일 뒤에 만든다.
        val soon = b.room(rb).members.all { it.connected }
        if (!soon) {
            world.now += TimeUnit.DAYS.toMillis(6)
            b.say(rb, "c에게는 아직")
            world.now += TimeUnit.DAYS.toMillis(1)
            settle(8)
        } else {
            b.say(rb, "c에게는 아직")
            settle(2)
        }
        assertTrue(b.room(rb).members.all { it.connected })
        assertTrue(c.room(rc).members.all { it.connected })
        assertEquals(listOf("B: c에게는 아직"), c.lines(rc))
        println("repairsMissingPair: ${if (soon) "한 시간 뒤" else "7일 뒤"}")
        assertTrue(phones.all { it.engine.pendingInvites().isEmpty() })
    }

    @Test
    @DisplayName("명단에 없는 신원 키로는 방의 초대를 쓸 수 없다")
    fun strangerCannotUseRoomInvite() = started {
        val ra = a.engine.createRoom("모임", "A", true)
        val rb = admit(a, ra, b)
        // b가 아는 c의 명함을 바꿔, c가 명단에 없는 사람처럼 인사하게 만든다. b는 a에게서 c의 초대를 받아 손님으로 가므로
        // 반대로 c 쪽 명단에서 b의 신원 키를 바꾼다. c는 b의 인사를 받아 주지 않아야 한다.
        a.engine.inviteToRoom(ra, a.id("c"))
        c.engine.sync()
        val rc = c.engine.acceptRoomInvite(c.engine.roomInvites().single().id, "방", "C")
        b.engine.disconnect()
        repeat(4) { listOf(a, c).forEach { it.engine.sync() } }
        c.engine.disconnect()
        c.restart { db -> db.run("UPDATE room_member SET identity = randomblob(33) WHERE name = 'B'") }
        c.connect()
        b.connect()
        settle()
        assertFalse(c.room(rc).members.single { it.name == "B" }.connected)
        assertFalse(b.room(rb).members.single { it.name == "C" }.connected)
        assertTrue(c.room(rc).members.single { it.name == "A" }.connected)
    }

    @Test
    @DisplayName("7일 동안 접속하지 않아 우편함에서 사라진 글이 있으면, 그 사람의 다음 글에 받지 못한 글이 있다고 표시한다")
    fun marksMissing() = started {
        val ra = a.engine.createRoom("모임", "A", true)
        val rb = admit(a, ra, b)
        val rc = admit(a, ra, c)
        a.say(ra, "하나")
        settle(2)
        b.engine.disconnect()
        a.say(ra, "둘")
        a.say(ra, "셋")
        c.engine.sync()
        world.now += TimeUnit.DAYS.toMillis(8)
        world.core.housekeeping()
        b.connect()
        a.say(ra, "넷")
        a.say(ra, "다섯")
        settle(2)
        assertEquals(listOf("하나" to false, "넷" to true, "다섯" to false), b.texts(rb).map { it.text to it.missingBefore })
        assertEquals(listOf("하나", "둘", "셋", "넷", "다섯").map { it to false }, c.texts(rc).map { it.text to it.missingBefore })
        assertEquals(listOf(false, true, false), b.roomMessages.map { it.missingBefore })
    }

    @Test
    @DisplayName("기록에 적힌 것과 다른 명함은 받아들이지 않는다")
    fun forgedCardIsIgnored() = started {
        val ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, c)
        // a가 c의 이름을 바꿔서 b에게 전한다. c를 들인 기록에는 진짜 명함의 해시가 있다.
        a.engine.disconnect()
        a.restart { db -> db.run("UPDATE room_member SET name = '가짜' WHERE name = 'C'") }
        a.connect()
        val rb = admit(a, ra, b)
        assertEquals(listOf("A"), b.room(rb).members.map { it.name })
        b.say(rb, "c의 명함을 모른다")
        settle(2)
        assertEquals(listOf("B: c의 명함을 모른다"), a.lines(ra))
    }

    @Test
    @DisplayName("다른 방의 연결로 온 글은 버린다")
    fun textForAnotherRoomIsDropped() = runBlocking {
        phones.forEach { it.connect() }
        link(a, b)
        val one = a.engine.createRoom("하나", "A", true)
        val two = a.engine.createRoom("둘", "A", true)
        val oneB = admit(a, one, b)
        admit(a, two, b)
        // b가 두 방의 연결을 바꿔 쓴다. "하나"에 쓴 글이 a에게는 "둘"의 연결로 온다.
        b.engine.disconnect()
        b.restart { db ->
            val ids = db.query("SELECT id FROM contact WHERE room_member IS NOT NULL ORDER BY id") { it.long(0) }
            val members = db.query("SELECT room_member FROM contact WHERE room_member IS NOT NULL ORDER BY id") { it.long(0) }
            db.run("UPDATE contact SET room_member = ? WHERE id = ?", members[1], ids[0])
            db.run("UPDATE contact SET room_member = ? WHERE id = ?", members[0], ids[1])
        }
        b.connect()
        b.say(oneB, "방을 속인 글")
        a.engine.sync()
        assertTrue(a.texts(one).isEmpty() && a.texts(two).isEmpty())
        // 글과 함께 온 기록도 방이 달라서 버린다.
        assertTrue(a.undecryptable >= 1)
    }

    @Test
    @DisplayName("초대를 거절하면 방이 생기지 않고, 받지 않은 사람은 들어오지 못한다")
    fun decline() = started {
        val ra = a.engine.createRoom("모임", "A", true)
        a.engine.inviteToRoom(ra, a.id("b"))
        b.engine.sync()
        b.engine.declineRoomInvite(b.engine.roomInvites().single().id)
        settle(2)
        assertTrue(b.engine.rooms().isEmpty() && b.engine.roomInvites().isEmpty())
        assertTrue(a.room(ra).members.isEmpty())
    }
}
