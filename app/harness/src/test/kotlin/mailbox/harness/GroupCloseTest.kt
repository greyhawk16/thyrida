package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Db
import mailbox.core.NotAllowed
import mailbox.core.Room
import mailbox.core.RoomEvent
import mailbox.core.RoomRole
import mailbox.core.Step
import mailbox.core.group.Add
import mailbox.core.group.Close
import mailbox.core.group.Line
import mailbox.core.group.Pen
import mailbox.core.group.RecordFormat
import mailbox.core.group.Rules
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import java.util.concurrent.TimeUnit

/**
 * 방을 닫고 잇는다: 방장 넘기기, 방장 나가기, 방 없애기, 그리고 방장이 사라졌거나 방이 깨졌을 때의 새 방 만들기.
 * "고친 앱"은 GroupManageTest처럼 앱이 꺼진 동안 DB 파일을 직접 고쳐서 흉내 낸다.
 */
class GroupCloseTest {
    private val world = World(tempDir())
    private val a = Phone(world, "a")
    private val b = Phone(world, "b")
    private val c = Phone(world, "c")
    private val d = Phone(world, "d")
    private val phones = listOf(a, b, c, d)
    private var ra = 0L
    private var rb = 0L
    private var rc = 0L
    private var rd = 0L

    @AfterEach
    fun close() = world.close()

    /** a가 방을 만들고 b, c, d를 들인 데서 시작한다. */
    private fun started(body: suspend () -> Unit) = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, d)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(b)
        rc = admit(c)
        rd = admit(d)
        body()
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    private val offline = HashSet<Phone>()
    private suspend fun settle(rounds: Int = 6) = repeat(rounds) { phones.forEach { if (it !in offline) it.engine.sync() } }

    private suspend fun Phone.leave() {
        engine.disconnect()
        offline += this
    }

    private suspend fun Phone.back() {
        offline -= this
        connect()
    }

    private suspend fun admit(guest: Phone): Long {
        a.engine.inviteToRoom(ra, a.id(guest.name))
        guest.engine.sync()
        val mine = guest.engine.acceptRoomInvite(guest.engine.roomInvites().single().id, "방", guest.name.uppercase())
        settle()
        return mine
    }

    private suspend fun Phone.room(id: Long): Room = engine.rooms().single { it.id == id }
    private suspend fun Phone.who(room: Long, name: String): Long = room(room).members.single { it.name == name }.id
    private suspend fun Phone.next(room: Long): Long = room(room).next ?: throw AssertionError("$name: 새 방으로 옮기지 않았다")
    private suspend fun Phone.say(room: Long, text: String) {
        engine.openRoom(room)
        engine.sendToRoom(room, text)
    }

    /** 글은 "이름: 글", 표시는 "+이름"과 "-이름". 나간 사람의 이름은 명단에 없으므로 [names]로 준다. */
    private suspend fun Phone.lines(room: Long, names: Map<Long, String> = emptyMap()): List<String> {
        val known = names + room(room).members.associate { it.id to it.name }
        return fullRoom(room).map {
            val who = if (it.sender == 0L) "나" else known[it.sender] ?: "?"
            when (it.event) {
                RoomEvent.JOINED -> "+$who"
                RoomEvent.LEFT -> "-$who"
                null -> "$who: ${it.text}"
            }
        }
    }

    /** 글만. 들어옴과 나감의 표시는 뺀다. */
    private suspend fun Phone.texts(room: Long) = lines(room).filter { ": " in it }

    /** 오늘은 기록을 다시 청했다고 적어 둔다. 닫기만 받은 앱이 첫 기록을 바로 다시 청하지 못하게 한다. */
    private fun Phone.askedToday() = restart(offline = { db ->
        val today = ByteWriter().i64(TimeUnit.MILLISECONDS.toDays(world.now)).i64(1).done()
        for (id in db.query("SELECT id FROM contact WHERE room_member IS NOT NULL") { it.long(0) }) db.run("INSERT OR REPLACE INTO meta VALUES(?, ?)", "resync-$id", today)
    })

    /**
     * 새 방으로 옮긴 것을 되돌려, 닫기만 받고 새 방의 첫 기록은 받지 못한 앱으로 만든다.
     * 다른 사람들은 이미 보냈다고 적어 두었으므로 다시 보내지 않는다.
     */
    private fun Phone.unmove() = restart(offline = { db ->
        val made = db.query("SELECT id FROM room WHERE previous IS NOT NULL") { it.long(0) }.single()
        val old = db.query("SELECT previous FROM room WHERE id = ?", made) { it.long(0) }.single()
        for ((id, number) in db.query("SELECT id, number FROM room_member WHERE room = ?", made) { it.long(0) to it.blob(1) }) {
            val before = db.query("SELECT id FROM room_member WHERE room = ? AND number = ?", old, number) { it.long(0) }.single()
            db.run("UPDATE contact SET room_member = ? WHERE room_member = ?", before, id)
        }
        for (table in listOf("room_member", "room_record", "room_carry")) db.run("DELETE FROM $table WHERE room = ?", made)
        db.run("DELETE FROM room WHERE id = ?", made)
        db.run("DELETE FROM room_next")
        db.run("DELETE FROM meta WHERE k LIKE 'room-shown-$made'")
    })

    private suspend fun refused(body: suspend () -> Unit) {
        try {
            body()
        } catch (_: NotAllowed) {
            return
        }
        throw AssertionError("받아들여지지 않을 일을 했다")
    }

    private suspend fun Phone.hack(change: (Db) -> Unit) {
        restart(offline = change)
        connect()
    }

    /** 방의 연결 수. 옮겨도 새로 맺는 것이 없어야 한다. */
    private fun Phone.connections(): Int {
        var n = 0
        restart(offline = { db -> n = db.query("SELECT count(*) FROM contact WHERE room_member IS NOT NULL") { it.int(0) }.single() })
        return n
    }

    @Test
    @DisplayName("방장을 넘기면 방이 닫히고 모두 새 방으로 옮겨 간다. 연결은 그대로 쓰고, 부방장과 막힌 사람도 그대로다")
    fun handOver() = started {
        a.engine.setVice(ra, a.who(ra, "C"), true)
        a.engine.muteInRoom(ra, a.who(ra, "D"), true)
        a.say(ra, "예전 방의 글")
        settle()
        refused { a.engine.leaveRoom(ra) }
        refused { b.engine.handOverRoom(rb, b.who(rb, "C"), false) }

        a.engine.handOverRoom(ra, a.who(ra, "B"), false)
        // 다음 방장의 앱이 답하기 전에는 방이 그대로다.
        assertEquals(a.who(ra, "B"), a.room(ra).handingTo)
        assertFalse(a.room(ra).closed)
        a.say(ra, "넘기는 중에 쓴 글")
        settle()

        val olds = listOf(a to ra, b to rb, c to rc, d to rd)
        val news = olds.map { (p, r) -> p to p.next(r) }
        for ((p, r) in olds) {
            assertTrue(p.room(r).closed, p.name)
            assertFalse(p.room(r).canTalk, p.name)
            assertTrue(p.lines(r).any { "예전 방의 글" in it } && p.lines(r).any { "넘기는 중에 쓴 글" in it }, p.name)
        }
        for ((p, r) in news) {
            val room = p.room(r)
            assertEquals(setOf("A", "B", "C", "D") - p.name.uppercase(), room.members.map { it.name }.toSet(), p.name)
            assertTrue(room.members.all { it.connected }, p.name)
            assertEquals(if (p == b) RoomRole.OWNER else if (p == c) RoomRole.VICE else RoomRole.MEMBER, room.role, p.name)
            assertEquals(p == b, room.becameOwner, p.name)
            assertEquals(p != d, room.canTalk, p.name)
            assertFalse(room.forked)
            // 옮겨 온 사람들은 "들어옴"으로 표시하지 않는다.
            assertTrue(p.lines(r).isEmpty(), p.name)
        }
        assertNull(a.room(ra).handingTo)
        // 예전 방장은 새 방의 참여자다. 새 방장이 내보낼 수 있다.
        refused { a.engine.muteRoom(news[0].second, true) }
        a.say(news[0].second, "새 방의 글")
        c.say(news[2].second, "부방장의 글")
        settle()
        for ((p, r) in news) assertEquals(2, p.lines(r).size, p.name)
        assertEquals(listOf("A: 새 방의 글", "C: 부방장의 글"), d.lines(news[3].second))
        // 새로 맺은 연결이 없다.
        for (p in phones) assertEquals(3, p.connections(), p.name)
        phones.forEach { it.connect() }
        b.engine.dismissRoomNotice(news[1].second)
        assertFalse(b.room(news[1].second).becameOwner)
    }

    @Test
    @DisplayName("방장이 나가면 가장 오래된 부방장이 방장인 새 방으로 옮겨 가고, 나간 방장의 폰에서는 방이 지워진다")
    fun ownerLeaves() = started {
        a.engine.setVice(ra, a.who(ra, "C"), true)
        a.engine.setVice(ra, a.who(ra, "B"), true)
        settle()
        a.engine.handOverRoom(ra, a.who(ra, "C"), true)
        settle()
        assertTrue(a.engine.rooms().isEmpty())
        val news = listOf(b to b.next(rb), c to c.next(rc), d to d.next(rd))
        for ((p, r) in news) {
            assertEquals(setOf("B", "C", "D") - p.name.uppercase(), p.room(r).members.map { it.name }.toSet(), p.name)
            assertEquals(if (p == c) RoomRole.OWNER else if (p == b) RoomRole.VICE else RoomRole.MEMBER, p.room(r).role, p.name)
        }
        d.say(news[2].second, "방장이 나간 뒤")
        settle()
        assertEquals(listOf("D: 방장이 나간 뒤"), b.lines(news[0].second))
        assertEquals(0, a.connections())
        a.connect()
    }

    @Test
    @DisplayName("넘겨받을 사람이 답하지 않으면 방은 그대로이고, 다른 사람에게 넘길 수 있다")
    fun noAnswer() = started {
        b.leave()
        a.engine.handOverRoom(ra, a.who(ra, "B"), true)
        settle()
        assertFalse(a.room(ra).closed)
        assertTrue(a.room(ra).handingLeave)
        c.say(rc, "아직 그대로")
        settle()
        assertTrue(a.lines(ra).contains("C: 아직 그대로"))
        a.engine.handOverRoom(ra, a.who(ra, "C"), true)
        settle()
        assertTrue(a.engine.rooms().isEmpty())
        // 뒤늦게 온 b의 답은 쓰이지 않는다.
        b.back()
        settle()
        assertEquals(RoomRole.OWNER, c.room(c.next(rc)).role)
        assertEquals(RoomRole.MEMBER, b.room(b.next(rb)).role)
        assertEquals(setOf("C", "D"), b.room(b.next(rb)).members.map { it.name }.toSet())
    }

    @Test
    @DisplayName("닫기를 받았는데 새 첫 기록을 못 받은 앱은 멈추지 않는다. 방이 닫혔다고 보이고, 다시 청해서 받으면 옮겨 간다")
    fun closedWithoutNext() = started {
        a.engine.handOverRoom(ra, a.who(ra, "B"), false)
        settle()
        d.leave()
        d.unmove()
        d.askedToday()
        b.say(b.next(rb), "d가 옮기기 전에 쓴 글")
        d.back()
        link(d, c)
        settle()
        assertTrue(d.room(rd).closed)
        assertNull(d.room(rd).next)
        // 닫힌 방 말고는 그대로 쓴다.
        d.open("c")
        d.engine.send(d.id("c"), "1:1은 된다")
        c.engine.sync()
        c.open("d")
        assertEquals(listOf("1:1은 된다"), c.texts("d"))
        // 첫 기록이 없으면 기록을 처음부터 다시 청한다. 하루에 한 번이다.
        world.now += TimeUnit.DAYS.toMillis(1) + 1
        settle()
        val moved = d.next(rd)
        assertEquals(setOf("A", "B", "C"), d.room(moved).members.map { it.name }.toSet())
        // 옮기기 전에 온 새 방의 글은 우편함에 두었다가 받는다.
        assertEquals(listOf("B: d가 옮기기 전에 쓴 글"), d.lines(moved))
        d.say(moved, "옮긴 뒤")
        settle()
        assertTrue(a.lines(a.next(ra)).contains("D: 옮긴 뒤"))
    }

    @Test
    @DisplayName("물려 쓴 연결에 예전 방 번호로 늦게 온 글은 예전 방에 넣는다")
    fun lateText() = started {
        b.leave()
        c.say(rc, "닫히기 전에 쓴 글")
        a.engine.handOverRoom(ra, a.who(ra, "D"), false)
        settle()
        // b는 a에게서 닫기를 먼저 받아 옮기고, 그다음에 c의 연결에서 예전 방의 글을 받는다.
        b.back()
        settle()
        val moved = b.next(rb)
        assertEquals(1, b.room(rb).unread)
        assertEquals(0, b.room(moved).unread)
        assertEquals(listOf("C: 닫히기 전에 쓴 글"), b.texts(rb))
        assertTrue(b.lines(moved).isEmpty())
        c.say(c.next(rc), "새 방의 글")
        settle()
        assertEquals(listOf("C: 새 방의 글"), b.lines(moved))
        assertEquals(listOf("C: 닫히기 전에 쓴 글"), b.texts(rb))
    }

    @Test
    @DisplayName("닫힌 방에서 못 보낸 글은 옮긴 연결로 예전 방 번호를 달고 나간다")
    fun unsentTextFollows() = started {
        // c가 글을 보관함에 쓰고 아무에게도 보내기 전에 꺼졌다. 그사이 방이 닫힌다.
        c.onStep = { if (it == Step.SEND_STORED) throw Killed(it) }
        try {
            c.say(rc, "옮기기 전에 쓴 글")
            throw AssertionError("꺼지지 않았다")
        } catch (_: Killed) {
        }
        c.onStep = {}
        c.restart()
        offline += c
        a.engine.handOverRoom(ra, a.who(ra, "D"), false)
        settle()
        c.back()
        settle()
        assertEquals(listOf("나: 옮기기 전에 쓴 글"), c.texts(rc))
        for ((p, r) in listOf(a to ra, b to rb, d to rd)) {
            assertEquals(listOf("C: 옮기기 전에 쓴 글"), p.texts(r), p.name)
            assertTrue(p.lines(p.next(r)).isEmpty(), p.name)
        }
    }

    @Test
    @DisplayName("옮기는 도중 어디서 꺼져도 방 번호와 연결이 한 번에 바뀐다")
    fun killedWhileMoving() = started {
        b.leave()
        a.engine.handOverRoom(ra, a.who(ra, "C"), false)
        c.say(rc, "닫히기 전")
        settle()
        a.say(a.next(ra), "새 방의 글")
        settle()
        // b는 밀린 것을 받다가 여러 번 꺼진다. 꺼질 때마다 DB를 보면 옮기기 전이거나 옮긴 뒤다.
        offline -= b
        var kills = 0
        var seen = 0
        while (true) {
            var n = 0
            b.onStep = { if (++n > seen) throw Killed(it) }
            try {
                b.connect()
                b.engine.sync()
                break
            } catch (_: Killed) {
                kills++
                seen++
            }
            b.onStep = {}
            b.restart(offline = { db ->
                val rooms = db.query("SELECT id, previous FROM room ORDER BY id") { it.long(0) to (if (it.isNull(1)) null else it.long(1)) }
                val at = db.query("SELECT m.room, count(*) FROM contact c JOIN room_member m ON c.room_member = m.id GROUP BY m.room") { it.long(0) to it.int(1) }.toMap()
                if (rooms.size == 1) {
                    assertEquals(mapOf(rooms[0].first to 3), at, "옮기기 전인데 연결이 흩어졌다")
                } else {
                    assertEquals(2, rooms.size)
                    assertEquals(rooms[0].first, rooms[1].second)
                    assertEquals(mapOf(rooms[1].first to 3), at, "옮긴 뒤인데 연결이 예전 방에 남았다")
                }
            })
        }
        b.onStep = {}
        assertTrue(kills > 5, "죽인 횟수 $kills")
        settle()
        val moved = b.next(rb)
        assertEquals(listOf("C: 닫히기 전"), b.texts(rb))
        assertEquals(listOf("A: 새 방의 글"), b.lines(moved))
        b.say(moved, "살아났다")
        settle()
        assertTrue(d.lines(d.next(rd)).contains("B: 살아났다"))
    }

    @Test
    @DisplayName("부방장이 내보낸 것을 방장이 못 보고 닫으면, 부방장의 앱이 새 방에서 다시 내보내고 나감이 표시된다")
    fun viceRedoes() = started {
        a.engine.setVice(ra, a.who(ra, "B"), true)
        settle()
        // b가 접속하지 않은 채 d를 내보내고 전체를 막았다. 방장은 모르고 닫는다.
        b.engine.disconnect()
        b.engine.removeFromRoom(rb, b.who(rb, "D"))
        b.engine.muteRoom(rb, true)
        offline += b
        a.engine.handOverRoom(ra, a.who(ra, "C"), false)
        settle()
        assertEquals(setOf("B", "C", "D"), a.room(a.next(ra)).members.map { it.name }.toSet())
        val gone = mapOf(a.who(a.next(ra), "D") to "D")
        b.back()
        settle()
        for ((p, r) in listOf(a to a.next(ra), b to b.next(rb), c to c.next(rc))) {
            assertEquals(setOf("A", "B", "C") - p.name.uppercase(), p.room(r).members.map { it.name }.toSet(), p.name)
        }
        // 그때까지 d가 새 방에 있었다는 것이 보인다.
        assertEquals(listOf("-D"), a.lines(a.next(ra), gone))
        assertEquals(listOf("-D"), b.lines(b.next(rb), mapOf(0L to "나")).map { if (it.startsWith("-")) "-D" else it })
        assertTrue(a.room(a.next(ra)).allMuted)
        assertFalse(a.room(a.next(ra)).canTalk)
        assertFalse(d.room(d.next(rd)).joined)
    }

    @Test
    @DisplayName("부방장이 들인 사람을 방장이 못 보고 닫으면 새 방에는 없고, 부방장에게 다시 초대하라고 알린다")
    fun viceReinvites() = started {
        val e = Phone(world, "e")
        e.connect()
        link(b, e)
        a.engine.setVice(ra, a.who(ra, "B"), true)
        settle()
        b.engine.inviteToRoom(rb, b.id("e"))
        e.engine.sync()
        e.engine.acceptRoomInvite(e.engine.roomInvites().single().id, "방", "E")
        // b는 e를 들이는 기록을 쓰고 아무에게도 보내기 전에 꺼졌다. 방장은 모르고 넘긴다.
        b.onStep = { if (it == Step.ROOM_NOTE_APPLIED) throw Killed(it) }
        try {
            b.engine.sync()
            throw AssertionError("꺼지지 않았다")
        } catch (_: Killed) {
        }
        b.onStep = {}
        b.restart()
        offline += b
        a.engine.handOverRoom(ra, a.who(ra, "C"), false)
        settle()
        assertTrue(a.room(ra).closed)
        b.back()
        repeat(8) { (phones + e).forEach { it.engine.sync() } }
        // e는 예전 방에만 들어왔다. 방이 닫혔다고만 보인다.
        assertTrue(e.engine.rooms().single().closed)
        assertNull(e.engine.rooms().single().next)
        val moved = b.room(b.next(rb))
        assertEquals(setOf("A", "C", "D"), moved.members.map { it.name }.toSet())
        assertEquals(listOf("E"), moved.reinvite)
        b.engine.dismissRoomNotice(moved.id)
        assertTrue(b.room(moved.id).reinvite.isEmpty())
        e.engine.sync()
    }

    @Test
    @DisplayName("닫기가 둘이었으면 이미 옮긴 앱은 새 방에 경고를 보인다")
    fun twoCloses() = started {
        a.engine.handOverRoom(ra, a.who(ra, "B"), false)
        settle()
        assertFalse(c.room(c.next(rc)).forked)
        // 고친 앱: 방장이 같은 순번에 다른 닫기를 하나 더 써서 보낸다.
        a.hack { db ->
            val key = ECPrivateKey(db.query("SELECT my_key FROM room ORDER BY id LIMIT 1") { it.blob(0) }.single())
            val me = Id(key.getPublicKey().serialize())
            val room = db.query("SELECT min(id) FROM room") { it.long(0) }.single()
            val records = db.query("SELECT wire FROM room_record WHERE room = ?", room) { RecordFormat.open(it.blob(0)) }.filter { it.act !is Close }
            val wire = Pen.write(key, me, records, Rules.resolve(records)!!, Close(Id(ByteArray(32) { 7 })))
            db.run("INSERT INTO room_record VALUES(?, ?, ?)", room, RecordFormat.open(wire).hash.bytes, wire)
        }
        settle()
        for ((p, r) in listOf(b to rb, c to rc, d to rd)) {
            assertTrue(p.room(r).broken, p.name)
            assertTrue(p.room(p.next(r)).forked, p.name)
            // 새 방은 그대로 쓴다.
            assertTrue(p.room(p.next(r)).canTalk, p.name)
        }
    }

    @Test
    @DisplayName("오래 쉬었다 돌아온 앱은 하루 동안 옮기지 않는다")
    fun returnedAppWaits() = started {
        d.leave()
        world.now += TimeUnit.DAYS.toMillis(8)
        settle()
        a.engine.handOverRoom(ra, a.who(ra, "B"), false)
        settle()
        b.say(b.next(rb), "돌아오기 전의 글")
        d.back()
        settle()
        assertTrue(d.room(rd).closed)
        assertNull(d.room(rd).next)
        world.now += TimeUnit.DAYS.toMillis(1) + 1
        settle()
        assertEquals(listOf("B: 돌아오기 전의 글"), d.lines(d.next(rd)))
    }

    @Test
    @DisplayName("방장이 방을 없애면 남은 사람에게는 읽기 전용으로 남고, 방장의 폰에서는 지워진다")
    fun dissolve() = started {
        a.say(ra, "마지막 글")
        settle()
        refused { b.engine.dissolveRoom(rb) }
        a.engine.dissolveRoom(ra)
        settle()
        assertTrue(a.engine.rooms().isEmpty())
        for ((p, r) in listOf(b to rb, c to rc, d to rd)) {
            assertTrue(p.room(r).dissolved, p.name)
            assertFalse(p.room(r).canTalk, p.name)
            assertFalse(p.room(r).canInvite, p.name)
            assertEquals(listOf("A: 마지막 글"), p.texts(r))
        }
        b.engine.leaveRoom(rb)
        assertTrue(b.engine.rooms().isEmpty())
    }

    @Test
    @DisplayName("깨진 방에서 단추 한 번으로 남은 사람들을 새 방에 초대한다. 수락한 사람만 들어오고 예전 방에서 나가지는 않는다")
    fun renewBrokenRoom() = started {
        a.engine.muteInRoom(ra, a.who(ra, "C"), true)
        settle()
        a.hack { db ->
            db.run("DELETE FROM room_record WHERE rowid = (SELECT max(rowid) FROM room_record)")
            db.run("DELETE FROM room_known")
        }
        a.engine.muteInRoom(ra, a.who(ra, "D"), true)
        settle()
        assertTrue(c.room(rc).broken)

        // c와 d는 서로 연락처가 아니다. 초대는 깨진 방의 연결로 간다.
        val made = c.engine.renewRoom(rc)
        settle()
        for (p in listOf(a, b, d)) {
            val invite = p.engine.roomInvites().single()
            assertEquals(0L, invite.contact, p.name)
            assertEquals("C", p.room(invite.fromRoom!!).members.single { it.id == invite.fromMember }.name, p.name)
            assertTrue(invite.withOwner, p.name)
        }
        // 다시 눌러도 방이나 초대가 늘지 않는다.
        assertEquals(made, c.engine.renewRoom(rc))
        settle()
        assertEquals(1, d.engine.roomInvites().size)
        val nb = b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "새 모임", "B")
        val nd = d.engine.acceptRoomInvite(d.engine.roomInvites().single().id, "새 모임", "D")
        a.engine.declineRoomInvite(a.engine.roomInvites().single().id)
        settle(10)
        assertEquals(RoomRole.OWNER, c.room(made).role)
        assertEquals(setOf("B", "D"), c.room(made).members.map { it.name }.toSet())
        assertTrue(b.room(nb).members.all { it.connected } && d.room(nd).members.all { it.connected })
        b.say(nb, "새 방에서")
        settle()
        assertTrue(d.lines(nd).contains("B: 새 방에서"))
        assertTrue(c.lines(made).contains("B: 새 방에서"))
        // 예전 방은 그대로 남아 있다.
        assertTrue(d.room(rd).broken)
        assertEquals(2, d.engine.rooms().size)

        // 한 사람이 한 방에서 걸어 둘 수 있는 초대는 하나다. d가 새로 만들면 a에게는 d의 것 하나만 더 생긴다.
        d.engine.renewRoom(rd)
        d.engine.renewRoom(rd)
        settle()
        assertEquals(1, a.engine.roomInvites().size)
    }

    @Test
    @DisplayName("방장이 사라진 방에서도 새 방을 만들 수 있다")
    fun renewWithoutOwner() = started {
        a.leave()
        val made = b.engine.renewRoom(rb)
        settle()
        val invite = c.engine.roomInvites().single()
        assertTrue(invite.withOwner)
        val nc = c.engine.acceptRoomInvite(invite.id, "새 모임", "C")
        settle(10)
        assertEquals(listOf("C"), b.room(made).members.map { it.name })
        c.say(nc, "방장 없이")
        settle()
        assertEquals(listOf("+C", "C: 방장 없이"), b.lines(made))
        a.back()
    }

    @Test
    @DisplayName("새 방을 지우면 이어진 이전 방도 함께 지워지고, 이전 방만 지우면 새 방은 남는다")
    fun removeWithPrevious() = started {
        a.say(ra, "예전 글")
        a.engine.handOverRoom(ra, a.who(ra, "B"), false)
        settle()
        val nc = c.next(rc)
        // 이전 방만 지운다. 나가기 기록을 쓰지 않으므로 새 방에는 그대로 있다.
        c.engine.leaveRoom(rc)
        assertEquals(listOf(nc), c.engine.rooms().map { it.id })
        assertNull(c.room(nc).previous)
        settle()
        assertTrue(a.room(a.next(ra)).members.any { it.name == "C" })
        // 새 방에서 나가면 이전 방도 지워진다.
        d.engine.leaveRoom(d.next(rd))
        assertTrue(d.engine.rooms().isEmpty())
        settle()
        assertEquals(setOf("B", "C"), a.room(a.next(ra)).members.map { it.name }.toSet())
        c.say(nc, "남은 사람끼리")
        settle()
        assertTrue(b.lines(b.next(rb)).contains("C: 남은 사람끼리"))
    }

    @Test
    @DisplayName("닫힌 방에서 옮기지 못한 채 나간 사람은 새 방의 명단에서도 빠진다. 이전 방을 지운 폰도 같은 명단을 본다")
    fun leaveCarries() = started {
        a.engine.handOverRoom(ra, a.who(ra, "B"), false)
        settle()
        // c는 이전 방을 지웠다. d의 나가기는 새 방의 연결로 받아야 한다.
        c.engine.leaveRoom(rc)
        // d는 닫기만 받고 옮기지 못한 채 나간다.
        d.leave()
        d.unmove()
        d.askedToday()
        d.back()
        settle()
        assertNull(d.room(rd).next)
        d.engine.leaveRoom(rd)
        settle()
        for ((p, r) in listOf(a to a.next(ra), b to b.next(rb), c to c.engine.rooms().single().id)) {
            assertEquals(setOf("A", "B", "C") - p.name.uppercase(), p.room(r).members.map { it.name }.toSet(), p.name)
        }
    }
}
