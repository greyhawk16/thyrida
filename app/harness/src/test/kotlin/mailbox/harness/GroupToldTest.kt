package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Db
import mailbox.core.LinkLost
import mailbox.core.NotTold
import mailbox.core.RoomEvent
import mailbox.core.RoomWhy
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Request
import mailbox.protocol.Response
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import org.signal.libsignal.protocol.kdf.HKDF
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readBytes

/**
 * 방에 막 들어온 사람에게는 방으로 가는 길이 자기를 들인 사람 하나뿐이다. 그 길이 끊겼을 때 들인 사람이 1대1 대화로 까닭을 알리는 것,
 * 들인 사람이 방을 나가거나 지우기 전에 미리 알리는 것, 연락처를 지우기 전에 보여 줄 것, 그리고 끊긴 사람이 다시 들어오는 길.
 */
class GroupToldTest {
    private val world = World(tempDir())
    private val a = Phone(world, "a")
    private val b = Phone(world, "b")
    private val c = Phone(world, "c")
    private val d = Phone(world, "d")
    private val phones = listOf(a, b, c, d)
    private val offline = HashSet<Phone>()
    private var ra = 0L

    @AfterEach
    fun close() = world.close()

    private suspend fun settle(rounds: Int = 6) = repeat(rounds) { phones.forEach { if (it !in offline) it.engine.sync() } }

    private suspend fun pass(time: Long, unit: TimeUnit) {
        world.now += unit.toMillis(time)
        settle(8)
    }

    private suspend fun Phone.leave() {
        engine.disconnect()
        offline += this
    }

    private suspend fun Phone.back() {
        offline -= this
        connect()
    }

    private suspend fun Phone.hack(change: (Db) -> Unit) {
        restart(offline = change)
        connect()
    }

    private fun <T> Phone.rows(sql: String, read: (mailbox.core.Row) -> T): List<T> = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { it.query(sql, row = read) }
    private fun Phone.count(sql: String): Long = rows(sql) { it.long(0) }.single()
    private fun Phone.links(): Long = count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL AND mailbox IS NOT NULL")
    private fun Phone.moved(): Long = count("SELECT count(*) FROM room WHERE previous IS NOT NULL")
    private fun Phone.top(): Long = count("SELECT max(id) FROM room")
    private suspend fun Phone.room(id: Long) = engine.rooms().single { it.id == id }
    private suspend fun Phone.who(room: Long, name: String): Long = room(room).members.single { it.name == name }.id
    private suspend fun Phone.why(): RoomWhy = room(top()).why

    /** 들인 사람이 알려 온 까닭을 적어 둔 수. 화면에 띄우는지와 상관없이 센다. */
    private fun Phone.whys(): Long = count("SELECT count(*) FROM meta WHERE k LIKE 'room-why-%'")
    private fun Phone.number(): ByteArray = rows("SELECT number FROM room ORDER BY id LIMIT 1") { it.blob(0) }.single()

    private suspend fun admit(host: Phone, room: Long, guest: Phone): Long {
        host.engine.inviteToRoom(room, host.id(guest.name))
        guest.engine.sync()
        return guest.engine.acceptRoomInvite(guest.engine.roomInvites().first().id, "방", guest.name.uppercase()).also { settle() }
    }

    /** 초대의 비밀에서 나오는, 만든 쪽이 인사를 받는 우편함. */
    private fun toHost(secret: ByteArray) = Id(HKDF.deriveSecrets(secret, "mailbox-invite-v1".toByteArray(), 128).copyOfRange(32, 64))

    /** 서버에서 우편함 [box]에 든 것을 모두 꺼내 지운다. 보관 기간이 지나 사라진 것과 같다. */
    private suspend fun lose(box: Id) {
        val x = Phone(world, "x${world.now}${box.bytes[0]}")
        x.connect()
        x.wire.request(Request.Listen(listOf(box)))
        val mails = (x.wire.request(Request.Fetch(box, emptyList())) as Response.Mails).mails
        for (m in mails) x.wire.request(Request.Delete(box, m.id))
        x.engine.disconnect()
    }

    /** [host]가 b를 방에 들였지만 b와의 첫 인사는 서버에서 사라졌다. b는 방의 기록도 연결도 없다. */
    private suspend fun strandB(host: Phone, room: Long) {
        host.engine.inviteToRoom(room, host.id("b"))
        b.engine.sync()
        b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        b.engine.sync()
        host.engine.sync()
        lose(toHost(b.rows("SELECT secret FROM invite WHERE state != 'DONE' AND room_member IS NOT NULL") { it.blob(0) }.single()))
        settle()
        assertEquals(0L, b.links())
        assertFalse(b.room(b.top()).joined)
    }

    /** 방장 a가 c를 들이고 b도 들였지만 b는 끊겼다. */
    private suspend fun lost() {
        listOf(a, b, c).forEach { it.connect() }
        offline += d
        for (p in listOf(b, c)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, c)
        strandB(a, ra)
    }

    /** 방장 c가 a를 들여 부방장으로 삼고, a가 b를 들였지만 b는 끊겼다. */
    private suspend fun lostByVice() {
        listOf(a, b, c).forEach { it.connect() }
        offline += d
        link(c, a)
        link(a, b)
        val rc = c.engine.createRoom("모임", "C", true)
        admit(c, rc, a)
        c.engine.setVice(rc, c.who(rc, "A"), true)
        settle()
        ra = a.top()
        strandB(a, ra)
    }

    /** b의 초대가 7일째에 끝나 b가 다시 보내고, 그 뒤 몇 시간이 지난다. */
    private suspend fun resent(days: Int = 7) {
        repeat(days) { pass(1, TimeUnit.DAYS) }
        repeat(3) { pass(70, TimeUnit.MINUTES) }
    }

    /** 고친 앱이 보내는 방 상태 쪽지. 8은 방의 쪽지 가운데 "방 상태", 12는 방의 쪽지라는 종류다. */
    private suspend fun stateNote(from: Phone, to: Phone, room: ByteArray, reason: Int) {
        val contact = from.id(to.name)
        from.hack { db -> db.run("INSERT INTO note(id, contact, kind, plain) VALUES(randomblob(16), ?, ?, ?)", contact, 12L, ByteWriter().u8(8).raw(room).u8(reason).done()) }
        repeat(2) { listOf(from, to).forEach { it.engine.sync() } }
    }

    /** 고친 앱이 보내는 "다시 연결해 달라". 7은 그 쪽지의 번호다. */
    private suspend fun retryNote(from: Phone, to: Phone, fill: Int) {
        val contact = from.id(to.name)
        val room = from.number()
        from.hack { db ->
            db.run("INSERT INTO note(id, contact, kind, plain) VALUES(randomblob(16), ?, ?, ?)", contact, 12L, ByteWriter().u8(7).raw(room).raw(ByteArray(32) { fill.toByte() }).i64(world.now).done())
        }
        repeat(2) { listOf(from, to).forEach { it.engine.sync() } }
    }

    /** DB 파일과 그 옆의 WAL, 색인 파일을 통째로 읽는다. */
    private fun Phone.disk(): String = listOf("", "-wal", "-shm").map { world.dir.resolve("$name.db$it") }.filter { it.exists() }
        .joinToString("") { String(it.readBytes(), Charsets.ISO_8859_1) }

    /** 방 번호를 8바이트씩 자른 조각 가운데 이 폰의 파일에 남은 수. 앱이 켜져 있을 때와 끈 뒤를 모두 본다. */
    private suspend fun Phone.traces(number: ByteArray): Int {
        val pieces = (0..number.size - 8 step 8).map { String(number.copyOfRange(it, it + 8), Charsets.ISO_8859_1) }
        val running = disk()
        restart(offline = {})
        val stopped = disk()
        connect()
        return pieces.count { it in running || it in stopped }
    }

    // 1. 들어줄 수 없을 때의 쪽지

    @RepeatedTest(2)
    @DisplayName("방이 이어졌는데 들인 사람은 새 방에 없으면, 들어온 사람은 새 방으로 옮긴 뒤 그 까닭을 본다. 방의 상태는 바뀌지 않는다")
    fun inviterAbsent() = runBlocking {
        lost()
        pass(3, TimeUnit.DAYS)
        a.engine.handOverRoom(ra, a.who(ra, "C"), true)
        settle(8)
        assertEquals(0L, b.moved())
        assertEquals(0L, b.whys())
        resent(4)
        assertEquals(1L, b.moved(), "새 방으로 옮기지 않았다")
        val room = b.room(b.top())
        assertEquals(RoomWhy.INVITER_ABSENT, room.why)
        assertTrue(room.joined && !room.closed && !room.dissolved && !room.broken)
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("들인 사람이 새 방의 명단에 있으면 그 쪽지는 나가지 않는다")
    fun inviterPresent() = runBlocking {
        lost()
        pass(3, TimeUnit.DAYS)
        a.engine.handOverRoom(ra, a.who(ra, "C"), false)
        settle(8)
        resent(4)
        assertEquals(1L, b.moved())
        assertEquals(0L, b.whys())
        assertEquals(RoomWhy.NONE, b.why())
    }

    @Test
    @DisplayName("들인 사람이 아닌 연락처가 보낸 쪽지, 모르는 방 번호, 모르는 까닭 번호는 버린다")
    fun noteChecked() = runBlocking {
        lost()
        link(b, c)
        val number = b.number()
        stateNote(c, b, number, 3)
        assertEquals(0L, b.whys(), "들인 사람이 아닌 연락처의 것을 받았다")
        stateNote(a, b, ByteArray(number.size) { 9 }, 3)
        assertEquals(0L, b.whys(), "모르는 방의 것을 받았다")
        for (reason in listOf(0, 5, 255)) stateNote(a, b, number, reason)
        assertEquals(0L, b.whys(), "모르는 까닭을 받았다")
        assertEquals(RoomWhy.NONE, b.why())
        stateNote(a, b, number, 3)
        assertEquals(RoomWhy.INVITER_GONE, b.why())
        assertFalse(b.room(b.top()).joined)
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("들어온 방이 깨졌으면 방을 더 쓸 수 없다고 알리고, 연결해서 기록으로도 알린다")
    fun brokenFirst() = runBlocking {
        lost()
        a.engine.muteInRoom(ra, a.who(ra, "C"), true)
        settle()
        // 고친 앱: 방장이 방금 쓴 기록을 지우고 같은 순번에 다른 기록을 쓴다.
        a.hack { db ->
            db.run("DELETE FROM room_record WHERE rowid = (SELECT max(rowid) FROM room_record)")
            db.run("DELETE FROM room_known")
        }
        a.engine.muteRoom(ra, true)
        a.engine.openRoom(ra)
        a.engine.sendToRoom(ra, "깨진 줄 모르고 쓴 글")
        settle()
        assertTrue(a.room(ra).broken)
        assertEquals(0L, b.whys())
        resent()
        assertEquals(1L, b.whys(), "까닭을 받지 못했다")
        // 깨진 방에서도 다시 온 초대는 받는다. 그 연결로 기록이 가서 들어온 사람도 방이 깨진 것을 기록으로 안다.
        assertEquals(1L, b.links())
        assertTrue(b.room(b.top()).broken)
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("까닭은 내가 들인 사람의 청에만, 하루에 한 번만 알린다")
    fun noteLimited() = runBlocking {
        lostByVice()
        link(b, c)
        val sent = "SELECT count(*) FROM note WHERE hex(substr(plain, 1, 1)) = '08'"
        // 방장 c가 방을 없앤다. a의 폰에는 없어진 방이 남아 있다.
        c.engine.dissolveRoom(c.top(), anyway = true)
        settle()
        assertTrue(a.room(ra).dissolved)
        assertEquals(0L, b.whys())
        // 고친 앱: b가 자기를 들이지 않은 c에게 청한다. c는 답하지 않는다.
        suspend fun ask(to: Phone, fill: Int) {
            val contact = b.id(to.name)
            val room = b.number()
            b.hack { db ->
                db.run("INSERT INTO note(id, contact, kind, plain) VALUES(randomblob(16), ?, ?, ?)", contact, 12L, ByteWriter().u8(7).raw(room).raw(ByteArray(32) { fill.toByte() }).i64(world.now).done())
            }
            b.engine.sync()
            to.engine.sync()
        }
        ask(c, 1)
        assertEquals(0L, c.count(sent), "들이지 않은 사람의 청에 답했다")
        ask(a, 2)
        assertEquals(1L, a.count(sent))
        settle()
        assertEquals(RoomWhy.UNUSABLE, b.why())
        assertEquals(0L, a.count(sent))
        // 같은 날 다시 청하면 답하지 않는다.
        ask(a, 3)
        assertEquals(0L, a.count(sent), "하루에 두 번 답했다")
        world.now += TimeUnit.HOURS.toMillis(25)
        ask(a, 4)
        assertEquals(1L, a.count(sent))
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    // 2. 나가거나 지울 때 미리 알림

    @Test
    @DisplayName("들인 사람이 방을 나가면 아직 연결되지 않은 사람에게 알린다. 그 사람 앞으로 된 초대 줄과 연결 줄이 없어도 알린다. 연결된 사람에게는 보내지 않는다")
    fun toldOnLeave() = runBlocking {
        lostByVice()
        val number = a.number()
        b.leave()
        repeat(8) { pass(1, TimeUnit.DAYS) }
        // a의 폰에 b 앞으로 된 초대 줄과 연결 줄이 하나도 없어도 알린다. 누구를 들였는지는 방의 기록으로 안다.
        a.hack { db ->
            db.run("DELETE FROM invite")
            db.run("DELETE FROM session WHERE contact IN (SELECT id FROM contact WHERE room_member IN (SELECT id FROM room_member WHERE name = 'B'))")
            db.run("DELETE FROM contact WHERE room_member IN (SELECT id FROM room_member WHERE name = 'B')")
        }
        a.engine.leaveRoom(ra)
        assertEquals(0L, a.count("SELECT count(*) FROM room"))
        assertEquals(0L, a.count("SELECT count(*) FROM note"))
        assertEquals(0, a.traces(number), "지운 방의 번호가 파일에 남았다")
        b.back()
        settle()
        assertEquals(RoomWhy.INVITER_GONE, b.why())
        assertEquals(0L, c.whys())
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("방장이 방을 없애면 아직 연결되지 않은 사람에게 알린다. 이미 내보낸 사람에게는 방에 없다는 것만 알린다")
    fun toldOnDissolve() = runBlocking {
        lost()
        link(a, d.also { offline -= it; it.connect() })
        a.engine.inviteToRoom(ra, a.id("d"))
        d.engine.sync()
        d.engine.acceptRoomInvite(d.engine.roomInvites().single().id, "방", "D")
        d.engine.sync()
        a.engine.sync()
        lose(toHost(d.rows("SELECT secret FROM invite WHERE state != 'DONE' AND room_member IS NOT NULL") { it.blob(0) }.single()))
        settle()
        a.engine.removeFromRoom(ra, a.who(ra, "D"))
        settle()
        val number = a.number()
        a.engine.dissolveRoom(ra)
        settle()
        assertEquals(RoomWhy.INVITER_GONE, b.why())
        assertEquals(RoomWhy.OUT, d.why())
        assertEquals(0L, c.whys())
        // 알리지 못한 사람이 있으면 방을 7일 뒤에 지운다. 그사이 b가 초대를 다시 보내면 방을 더 쓸 수 없다고 답한다.
        repeat(8) { pass(1, TimeUnit.DAYS) }
        assertTrue(b.why() in listOf(RoomWhy.INVITER_GONE, RoomWhy.UNUSABLE))
        assertEquals(RoomWhy.OUT, d.why())
        assertEquals(0L, a.count("SELECT count(*) FROM room"))
        assertEquals(0, a.traces(number), "지운 방의 번호가 파일에 남았다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("새 방에는 남은 채 닫힌 예전 방만 지울 때도 알린다")
    fun toldOnDroppingOld() = runBlocking {
        lost()
        a.engine.handOverRoom(ra, a.who(ra, "C"), false)
        settle(8)
        assertEquals(1L, a.moved())
        a.engine.leaveRoom(ra)
        assertEquals(1L, a.count("SELECT count(*) FROM room"))
        settle()
        assertEquals(RoomWhy.INVITER_GONE, b.why())
        assertEquals(0L, c.whys())
    }

    @Test
    @DisplayName("알리지 못했으면 지우지 않고 묻는다. 그래도 하겠다고 하면 지우고, 폰에 방의 번호가 남지 않는다")
    fun notToldAsks() = runBlocking {
        lost()
        val number = a.number()
        a.leave()
        val asked = try {
            a.engine.dissolveRoom(ra)
            null
        } catch (e: NotTold) {
            e.names
        }
        assertEquals(listOf("B"), asked)
        assertFalse(a.room(ra).dissolved)
        a.engine.dissolveRoom(ra, anyway = true)
        a.back()
        settle()
        assertEquals(0L, b.whys())
        repeat(8) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, a.count("SELECT count(*) FROM room"))
        assertEquals(0, a.traces(number), "지운 방의 번호가 파일에 남았다")
    }

    @Test
    @DisplayName("안내가 떠 있어도 들어온 사람은 초대를 다시 보내고, 실제로 연결되면 안내가 사라진다")
    fun clearedWhenLinked() = runBlocking {
        lost()
        assertTrue(a.engine.tellContact(a.id("b")))
        settle()
        assertEquals(RoomWhy.INVITER_GONE, b.why())
        resent()
        assertEquals(2L, b.links())
        assertEquals(RoomWhy.NONE, b.why())
    }

    // 3. 연락처를 지우기 전에 알림

    @Test
    @DisplayName("연락처를 지우기 전에, 그 연락처가 유일한 길인 방과 내가 들였는데 아직 연결되지 않은 방을 알려 준다")
    fun contactRooms() = runBlocking {
        lost()
        link(b, c)
        val mine = b.engine.contactRooms(b.id("a"))
        assertEquals(listOf(b.top()), mine.only.map { it.id })
        assertEquals(emptyList<Long>(), mine.pending.map { it.id })
        val theirs = a.engine.contactRooms(a.id("b"))
        assertEquals(emptyList<Long>(), theirs.only.map { it.id })
        assertEquals(listOf(ra), theirs.pending.map { it.id })
        // 기대는 방이 없는 연락처.
        for (rooms in listOf(a.engine.contactRooms(a.id("c")), b.engine.contactRooms(b.id("c")))) {
            assertEquals(0, rooms.only.size + rooms.pending.size)
        }
        // 들인 쪽이 지울 때: 서버가 쪽지를 받은 뒤에 지운다.
        assertTrue(a.engine.tellContact(a.id("b")))
        a.engine.removeContact(a.id("b"))
        settle()
        assertEquals(RoomWhy.INVITER_GONE, b.why())
        // 들어온 쪽이 "지우고 방에서도 나가기"를 고른다.
        b.engine.leaveRoom(b.top())
        b.engine.removeContact(b.id("a"))
        assertEquals(0L, b.count("SELECT count(*) FROM room"))
        assertEquals(1L, b.count("SELECT count(*) FROM contact"))
    }

    @Test
    @DisplayName("들인 사람과 방에서 이미 연결돼 있으면 유일한 길이라고 하지 않는다. 연락처를 지워도 방의 연결은 남는다")
    fun linkedIsNotOnlyWay() = runBlocking {
        listOf(a, b).forEach { it.connect() }
        offline += listOf(c, d)
        link(a, b)
        ra = a.engine.createRoom("모임", "A", true)
        val rb = admit(a, ra, b)
        settle()
        assertEquals(1L, b.links())
        assertEquals(0, b.engine.contactRooms(b.id("a")).only.size)
        b.engine.removeContact(b.id("a"))
        settle()
        a.engine.openRoom(ra)
        a.engine.sendToRoom(ra, "지운 뒤 a의 글")
        b.engine.openRoom(rb)
        b.engine.sendToRoom(rb, "지운 뒤 b의 글")
        settle()
        assertEquals(1, b.roomMessages.count { it.text == "지운 뒤 a의 글" })
        assertEquals(1, a.roomMessages.count { it.text == "지운 뒤 b의 글" })
    }

    /** 이미 방에 있는 c에게 a가 그 방의 초대를 [times]번 보낸다. 고친 앱이거나, 끊긴 사람을 다시 부를 때와 같다. */
    private suspend fun inviteAgain(times: Int) {
        val n = c.number()
        a.hack { db ->
            repeat(times) {
                db.run(
                    "INSERT INTO note(id, contact, kind, plain) SELECT randomblob(16), id, 12, ? FROM contact WHERE name = 'c'",
                    ByteWriter().u8(1).raw(n).u16(1).raw(ByteArray(33) { 5 }).blob("A".toByteArray()).blob("모임".toByteArray()).done(),
                )
            }
        }
        repeat(3) { a.engine.sync() }
        a.leave()
        repeat(3) { c.engine.sync() }
    }

    private fun Phone.held(n: ByteArray) = count("SELECT count(*) FROM note WHERE instr(plain, x'" + n.joinToString("") { "%02X".format(it) } + "') > 0")

    @Test
    @DisplayName("상대가 받아 가지 않은 쪽지가 있어도, 방을 지우면 그 방의 번호가 폰에 남지 않는다")
    fun queuedNotesGoWithRoom() = runBlocking {
        lost()
        val n = c.number()
        inviteAgain(1)
        assertEquals(1L, c.held(n))
        c.engine.leaveRoom(c.top())
        assertEquals(0L, c.held(n))
        assertEquals(0, c.traces(n), "지운 방의 번호가 파일에 남았다")
    }

    @Test
    @DisplayName("같은 초대를 연달아 보내도 거절 쪽지는 하나만 쌓인다")
    fun declineOnce() = runBlocking {
        lost()
        inviteAgain(50)
        assertEquals(1L, c.held(c.number()))
        assertEquals(0, c.undecryptable)
    }

    @Test
    @DisplayName("연결이 끊겨 알리지 못하면 연락처를 지우기 전에 그렇게 알려 준다")
    fun contactNotTold() = runBlocking {
        lost()
        a.leave()
        val failed = try {
            a.engine.tellContact(a.id("b"))
            false
        } catch (_: LinkLost) {
            true
        }
        assertTrue(failed)
        assertEquals(0L, a.count("SELECT count(*) FROM note"))
    }

    // 4. 다시 들어오는 길

    @RepeatedTest(2)
    @DisplayName("끊긴 사람이 방을 나가고, 방장이 내보낸 뒤 다시 초대하면 방장과도 다른 사람과도 연결된다")
    fun wayBack() = runBlocking {
        lost()
        pass(1, TimeUnit.DAYS)
        // 연결이 없으므로 방은 그 자리에서 지워진다.
        b.engine.leaveRoom(b.top())
        assertEquals(0L, b.count("SELECT count(*) FROM room"))
        a.engine.removeFromRoom(ra, a.who(ra, "B"))
        settle()
        a.engine.inviteToRoom(ra, a.id("b"))
        settle()
        b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        settle(8)
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        // 방장 쪽에 b의 줄이 둘이다. 예전 줄에 남은 것이 새 연결을 막지 않는다.
        assertEquals(2L, a.count("SELECT count(*) FROM room_member WHERE name = 'B'"))
        assertTrue(b.room(b.top()).joined)
        assertEquals(2L, b.links(), "방장과 다른 사람 둘 다와 연결되지 않았다")
        val toB = "SELECT count(*) FROM contact WHERE mailbox IS NOT NULL AND room_member IN (SELECT id FROM room_member WHERE name = 'B')"
        assertEquals(1L, a.count(toB))
        assertEquals(1L, c.count(toB))
        b.engine.openRoom(b.top())
        b.engine.sendToRoom(b.top(), "돌아왔다")
        settle()
        for (p in listOf(a, c)) assertEquals(1, p.roomMessages.count { it.text == "돌아왔다" })
        // 다시 들어온 사람에게는 예전 번호로 "방에 없다"고 알리지 않는다.
        assertEquals(emptyList<Long>(), a.engine.contactRooms(a.id("b")).pending.map { it.id })
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    @Test
    @DisplayName("끊긴 사람이 방을 나가기 전에 새 초대가 먼저 오면 거절을 돌려주어, 나간 뒤에 방장이 바로 다시 초대할 수 있다")
    fun inviteFirst() = runBlocking {
        lost()
        a.engine.removeFromRoom(ra, a.who(ra, "B"))
        settle()
        a.engine.inviteToRoom(ra, a.id("b"))
        assertFalse(a.id("b") in a.engine.roomCandidates(ra))
        settle()
        assertEquals(0, b.engine.roomInvites().size)
        assertTrue(a.id("b") in a.engine.roomCandidates(ra), "7일 동안 다시 초대하지 못한다")
        b.engine.leaveRoom(b.top())
        a.engine.inviteToRoom(ra, a.id("b"))
        settle()
        b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        settle(8)
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        assertTrue(b.room(b.top()).joined)
        assertEquals(2L, b.links())
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    // 5. 연결되기 전에 내보내진 사람

    /** "당신은 이 방에 없다" 쪽지 가운데 아직 상대가 받았다고 답하지 않은 것. */
    private val outNotes = "SELECT count(*) FROM note WHERE hex(substr(plain, 1, 1)) = '08' AND hex(substr(plain, -1)) = '04'"
    private val toB = "SELECT count(*) FROM contact WHERE room_member IN (SELECT id FROM room_member WHERE name = 'B')"
    private val inviteToB = "SELECT count(*) FROM invite WHERE room_member IN (SELECT id FROM room_member WHERE name = 'B')"

    /** b가 받은 까닭을 지운다. 같은 쪽지가 또 오는지 보려는 것이다. */
    private suspend fun forget() = b.hack { db -> db.run("DELETE FROM meta WHERE k LIKE 'room-why-%'") }

    /** b에게는 방의 기록이 하나도 없고, a에게는 b 앞으로 된 연결도 초대 줄도 없다. */
    private fun nothingGiven() {
        assertEquals(0L, b.count("SELECT count(*) FROM room_record"), "내보내진 사람에게 방의 기록이 갔다")
        assertEquals(0L, b.links())
        assertEquals(0L, a.count(toB), "내보내진 사람 앞으로 연결이 생겼다")
        assertEquals(0L, a.count(inviteToB), "내보내진 사람 앞으로 초대 줄이 생겼다")
    }

    @RepeatedTest(2)
    @DisplayName("들인 사람이 연결되기 전에 내보내면 바로 한 번 알리고, 8일 뒤 다시 온 초대에도 같은 말로 답한다. 기록도 연결도 주지 않는다")
    fun removedIsTold() = runBlocking {
        lost()
        a.engine.removeFromRoom(ra, a.who(ra, "B"))
        assertEquals(1L, a.count(outNotes))
        settle()
        assertEquals(RoomWhy.OUT, b.why())
        assertEquals(0L, a.count("SELECT count(*) FROM note"))
        nothingGiven()
        // 한 번만이다. 같은 기록을 다시 받거나 방을 다시 보내도 또 나가지 않는다.
        forget()
        a.restart(offline = {})
        a.connect()
        a.engine.openRoom(ra)
        a.engine.sendToRoom(ra, "남은 사람끼리")
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        assertEquals(0L, b.whys(), "내보낸 것을 두 번 알렸다")
        resent(8)
        assertEquals(RoomWhy.OUT, b.why(), "다시 온 초대에 답하지 않았다")
        assertFalse(b.room(b.top()).joined)
        nothingGiven()
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("들인 사람의 인사가 서버에 남아 있어도, 내보내진 사람은 돌아와서 방에 없다는 안내를 본다")
    fun removedWhileGreetingWaits() = runBlocking {
        listOf(a, b, c).forEach { it.connect() }
        offline += d
        for (p in listOf(b, c)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, c)
        // b가 받아들이고 꺼진 사이에 a가 b를 들이고 인사를 보낸 뒤 내보낸다.
        a.engine.inviteToRoom(ra, a.id("b"))
        b.engine.sync()
        b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        b.engine.sync()
        b.leave()
        repeat(2) { a.engine.sync() }
        a.engine.removeFromRoom(ra, a.who(ra, "B"))
        settle()
        b.back()
        settle()
        // b는 인사를 받아 자기 쪽 연결이 생겼지만 기록은 오지 않는다.
        assertEquals(0L, b.count("SELECT count(*) FROM room_record"))
        assertEquals(RoomWhy.OUT, b.why())
        resent(8)
        assertEquals(RoomWhy.OUT, b.why())
        assertFalse(b.room(b.top()).joined)
    }

    @Test
    @DisplayName("방장이 내보낸 것을 들인 사람의 폰이 받은 때 알린다. 내보낸 방장은 알리지 않는다")
    fun removedByOtherIsTold() = runBlocking {
        lostByVice()
        link(b, c)
        val rc = c.top()
        c.engine.removeFromRoom(rc, c.who(rc, "B"))
        assertEquals(0L, c.count(outNotes), "들이지 않은 사람이 알렸다")
        assertEquals(0L, b.whys())
        settle()
        assertEquals(RoomWhy.OUT, b.why())
        assertEquals(0L, c.count("SELECT count(*) FROM note"))
        forget()
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        assertEquals(0L, b.whys(), "내보낸 것을 두 번 알렸다")
        nothingGiven()
    }

    @Test
    @DisplayName("연결된 사람을 내보낼 때와 연락처에서 지운 사람을 내보낼 때는 쪽지가 나가지 않는다")
    fun removedNotTold() = runBlocking {
        listOf(a, b, c).forEach { it.connect() }
        offline += d
        for (p in listOf(b, c)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, b)
        a.engine.removeFromRoom(ra, a.who(ra, "B"))
        assertEquals(0L, a.count(outNotes), "기록으로 아는 사람에게 쪽지를 보냈다")
        settle()
        assertEquals(0L, b.whys())
        // c는 들였지만 끊겼고, 그 뒤 연락처에서 지웠다.
        a.engine.inviteToRoom(ra, a.id("c"))
        c.engine.sync()
        c.engine.acceptRoomInvite(c.engine.roomInvites().single().id, "방", "C")
        c.engine.sync()
        a.engine.sync()
        lose(toHost(c.rows("SELECT secret FROM invite WHERE state != 'DONE' AND room_member IS NOT NULL") { it.blob(0) }.single()))
        settle()
        a.engine.tellContact(a.id("c"))
        a.engine.removeContact(a.id("c"))
        settle()
        val before = c.why()
        a.engine.removeFromRoom(ra, a.who(ra, "C"))
        assertEquals(0L, a.count("SELECT count(*) FROM note"), "연락처가 아닌 사람에게 쪽지를 줄 세웠다")
        settle()
        assertEquals(before, c.why())
    }

    @Test
    @DisplayName("내보내진 뒤 다른 사람의 초대로 다른 번호를 받아 다시 들어온 사람이 초대를 다시 보내면 방에 없다고 답하지 않는다")
    fun rejoinedNotTold() = runBlocking {
        lostByVice()
        link(b, c)
        val rc = c.top()
        // b가 끊긴 방을 지운다. 방장 c가 예전 줄을 내보낸 뒤 다시 초대해 b는 다른 번호로 들어온다.
        b.engine.leaveRoom(b.top())
        c.engine.removeFromRoom(rc, c.who(rc, "B"))
        settle()
        admit(c, rc, b)
        settle(8)
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        assertTrue(b.room(b.top()).joined)
        assertEquals(2L, a.count("SELECT count(*) FROM room_member WHERE name = 'B'"))
        assertEquals(0L, a.count("SELECT count(*) FROM note"))
        // 고친 앱: 지금 참여자인 b가 예전에 자기를 들였던 a에게 다시 연결해 달라고 한다.
        retryNote(b, a, 5)
        assertEquals(0L, a.count(outNotes), "지금 참여자에게 방에 없다고 답했다")
        settle()
        assertEquals(0L, b.whys())
        assertTrue(b.room(b.top()).joined)
    }

    @Test
    @DisplayName("다시 온 초대에는 하루에 한 번만, 내가 들였던 사람에게만 답한다")
    fun removedAnsweredOnceADay() = runBlocking {
        lost()
        link(a, d.also { offline -= it; it.connect() })
        a.engine.removeFromRoom(ra, a.who(ra, "B"))
        settle()
        forget()
        retryNote(b, a, 1)
        settle()
        assertEquals(RoomWhy.OUT, b.why())
        forget()
        retryNote(b, a, 2)
        settle()
        assertEquals(0L, b.whys(), "하루에 두 번 답했다")
        world.now += TimeUnit.HOURS.toMillis(25)
        retryNote(b, a, 3)
        settle()
        assertEquals(RoomWhy.OUT, b.why())
        // 답한 것이 b 앞의 줄을 남기는 표시를 건드리지 않는다.
        assertEquals(0L, a.count("SELECT count(*) FROM meta WHERE k LIKE 'room-retried-%'"))
        // 고친 앱: 그 방에 들여진 적이 없는 연락처 d와, 방에 있지만 내가 내보낸 적 없는 c가 방 번호를 알아내 청한다.
        val number = a.number()
        for ((i, p) in listOf(d, c).withIndex()) {
            val contact = p.id("a")
            p.hack { db ->
                db.run("INSERT INTO note(id, contact, kind, plain) VALUES(randomblob(16), ?, ?, ?)", contact, 12L, ByteWriter().u8(7).raw(number).raw(ByteArray(32) { (9 + i).toByte() }).i64(world.now).done())
            }
            repeat(2) { listOf(p, a).forEach { it.engine.sync() } }
            assertEquals(0L, a.count(outNotes), "들인 적 없는 ${p.name}에게 답했다")
        }
        nothingGiven()
    }

    @Test
    @DisplayName("내보내진 뒤 방이 없어졌어도 다시 온 초대에는 방에 없다고만 답한다. 방이 어떻게 됐는지는 알리지 않는다")
    fun removedThenDissolved() = runBlocking {
        lostByVice()
        val rc = c.top()
        c.engine.removeFromRoom(rc, c.who(rc, "B"))
        settle()
        c.engine.dissolveRoom(rc, anyway = true)
        settle()
        assertTrue(a.room(ra).dissolved)
        forget()
        retryNote(b, a, 1)
        settle()
        assertEquals(RoomWhy.OUT, b.why())
        nothingGiven()
    }

    @Test
    @DisplayName("들인 사람 자신이 내보내진 뒤에는 연결하지 않고 더 연결해 줄 수 없다고만 답한다")
    fun removedInviterDoesNotConnect() = runBlocking {
        lostByVice()
        val rc = c.top()
        c.engine.removeFromRoom(rc, c.who(rc, "A"))
        settle()
        assertEquals(0L, b.whys())
        // a는 b가 아직 참여자인 줄 안다. b 앞으로 만들어 둔 초대 줄은 그대로 있고, 맺어진 연결은 없다.
        val linked = "$toB AND mailbox IS NOT NULL"
        val rows = a.count(toB) to a.count(inviteToB)
        assertEquals(0L, a.count(linked))
        resent(8)
        assertEquals(RoomWhy.INVITER_GONE, b.why())
        assertFalse(b.room(b.top()).joined)
        assertEquals(0L, b.count("SELECT count(*) FROM room_record"), "내보내진 사람의 기록과 명함이 갔다")
        assertEquals(0L, b.links())
        assertEquals(0L, a.count(linked), "내보내진 뒤에 연결했다")
        assertEquals(rows, a.count(toB) to a.count(inviteToB))
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("들인 사람이 이어 만든 방에서 내보내졌어도 연결하지 않고 더 연결해 줄 수 없다고만 답한다")
    fun removedInNextRoomDoesNotConnect() = runBlocking {
        lostByVice()
        val rc = c.top()
        // 방이 a에게, 다시 c에게 넘어간 뒤 c가 a를 내보낸다. a는 첫 방의 명단에는 그대로 있다.
        c.engine.handOverRoom(rc, c.who(rc, "A"), false)
        settle(8)
        a.engine.handOverRoom(a.top(), a.who(a.top(), "C"), false)
        settle(8)
        c.engine.removeFromRoom(c.top(), c.who(c.top(), "A"))
        settle(8)
        assertFalse(a.room(a.top()).joined)
        assertEquals(0L, b.whys())
        resent(8)
        assertEquals(1L, b.whys(), "까닭을 받지 못했다")
        assertEquals(0L, b.links(), "내보내진 뒤에 연결했다")
        assertEquals(0L, b.count("SELECT count(*) FROM room_record"))
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    /** 방이 두 번 넘어간 뒤 방장 c가 이어진 방에서 b를 내보내고, [aToo]면 a도 내보낸다. 그 뒤 b가 다시 보낸다. */
    private suspend fun removedInNextRoom(aToo: Boolean) {
        lostByVice()
        val rc = c.top()
        c.engine.handOverRoom(rc, c.who(rc, "A"), false)
        settle(8)
        a.engine.handOverRoom(a.top(), a.who(a.top(), "C"), false)
        settle(8)
        c.engine.removeFromRoom(c.top(), c.who(c.top(), "B"))
        settle(4)
        if (aToo) {
            c.engine.removeFromRoom(c.top(), c.who(c.top(), "A"))
            settle(4)
        }
        resent(8)
        // 이어진 방에서 내보내진 사람은 예전 방의 참여자였으므로 연결해서 기록으로 알린다. 들인 사람이 그 뒤 어떻게 됐는지에 따라 달라지지 않는다.
        assertEquals(0L, b.whys(), "들인 사람이 방에 있는지에 따라 답이 달라졌다")
        assertTrue(b.count("SELECT count(*) FROM room_record") > 0, "내보내진 것을 기록으로 알리지 않았다")
        assertFalse(b.room(b.top()).joined)
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("이어진 방에서 내보내진 사람에게는 기록으로 알린다")
    fun removedInNextRoomLearnsByRecord() = runBlocking { removedInNextRoom(false) }

    @Test
    @DisplayName("이어진 방에서 내보내진 사람에게는 들인 사람이 그 뒤 내보내졌어도 똑같이 기록으로 알린다")
    fun removedInNextRoomLearnsByRecordWhenInviterIsOutToo() = runBlocking { removedInNextRoom(true) }

    @Test
    @DisplayName("들인 사람이 내보내진 뒤에도, 그의 기록에서 이미 사라진 사람에게는 방에 있을 때와 같은 답을 한다")
    fun removedInviterAnswersTheSame() = runBlocking {
        lostByVice()
        val rc = c.top()
        c.engine.removeFromRoom(rc, c.who(rc, "B"))
        settle()
        assertEquals(RoomWhy.OUT, b.why())
        c.engine.removeFromRoom(rc, c.who(rc, "A"))
        settle()
        forget()
        retryNote(b, a, 1)
        settle()
        assertEquals(RoomWhy.OUT, b.why(), "들인 사람이 방에 있는지에 따라 답이 달라졌다")
        nothingGiven()
    }

    // 화면에 보이는 방의 상태

    @Test
    @DisplayName("받아들였지만 기록을 아직 못 받은 방은 나온 방이 아니라 들어가는 중이다. 연결되면 들어간 방이 되고, 내보내지면 나온 방이 된다")
    fun waitingIsNotLeft() = runBlocking {
        listOf(a, b).forEach { it.connect() }
        offline += listOf(c, d)
        link(a, b)
        ra = a.engine.createRoom("모임", "A", true)
        a.engine.inviteToRoom(ra, a.id("b"))
        b.engine.sync()
        a.leave()
        val rb = b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        settle()
        assertTrue(b.room(rb).waiting, "기록을 받기 전인데 들어가는 중이 아니다")
        assertFalse(b.room(rb).joined)
        a.back()
        settle()
        assertTrue(b.room(rb).joined, "연결됐는데 들어가지 못했다")
        assertFalse(b.room(rb).waiting)
        a.engine.removeFromRoom(ra, a.who(ra, "B"))
        settle()
        assertFalse(b.room(rb).joined)
        assertFalse(b.room(rb).waiting, "내보내진 방이 들어가는 중으로 나온다")
    }

    @Test
    @DisplayName("나갔거나 내보내진 사람은 명단에서 빠지지만, 그 사람의 표시와 예전 글에 붙일 이름은 남는다")
    fun formerNamed() = runBlocking {
        listOf(a, b, c).forEach { it.connect() }
        offline += d
        for (p in listOf(b, c)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        val rb = admit(a, ra, b)
        val rc = admit(a, ra, c)
        settle()
        val cInA = a.who(ra, "C")
        val bInA = a.who(ra, "B")
        val cInB = b.who(rb, "C")
        assertTrue(a.room(ra).former.isEmpty())
        c.engine.leaveRoom(rc, false)
        settle()
        a.engine.removeFromRoom(ra, bInA)
        settle()
        val room = a.room(ra)
        assertTrue(room.members.isEmpty())
        assertEquals(mapOf(bInA to "B", cInA to "C"), room.former.associate { it.id to it.name })
        // 나갔다는 표시를 쓴 사람이 이름 붙일 수 있는 사람이다.
        a.engine.openRoom(ra)
        val marks = a.engine.roomHistory(ra).filter { it.event == RoomEvent.LEFT }.map { it.sender }.toSet()
        assertEquals(setOf(bInA, cInA), marks)
        // 내보내진 b도 먼저 나간 c의 이름을 안다.
        assertEquals(listOf(cInB to "C"), b.room(rb).former.map { it.id to it.name })
    }

    @Test
    @DisplayName("기록이 많은 방에 들어가다 첫 봉투만 받고 끊기면, 나를 들인 기록이 올 때까지는 들어가는 중이다")
    fun partialIsWaiting() = runBlocking {
        listOf(a, b, c).forEach { it.connect() }
        offline += d
        for (p in listOf(b, c)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, c)
        repeat(60) { a.engine.muteRoom(ra, it % 2 == 0) }
        settle()
        a.engine.inviteToRoom(ra, a.id("b"))
        b.engine.sync()
        val rb = b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        b.onStep = { if (it == mailbox.core.Step.ROOM_SYNC_APPLIED) throw Killed(it) }
        var killed = false
        for (i in 1..8) {
            a.engine.sync()
            try {
                b.engine.sync()
            } catch (_: Killed) {
                killed = true
                break
            }
        }
        b.onStep = {}
        b.restart()
        assertTrue(killed, "첫 봉투에서 멈추지 못했다")
        assertTrue(b.count("SELECT count(*) FROM room_record") > 0, "기록을 하나도 받지 못했다")
        assertFalse(b.room(rb).joined)
        assertTrue(b.room(rb).waiting, "앞의 기록만 받은 방이 나온 방으로 나온다")
        b.connect()
        settle()
        assertTrue(b.room(rb).joined)
        assertFalse(b.room(rb).waiting)
    }

    // 지운 뒤 잠그기: 화면이 보는 수

    @Test
    @DisplayName("이은 방을 지우다 두 번째 방에서 끊기면 폰에 있는 방의 수가 줄어 있고, 다시 지우면 나머지가 지워진다")
    fun partlyRemoved() = runBlocking {
        listOf(a, b, c).forEach { it.connect() }
        offline += d
        for (p in listOf(b, c)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, b)
        admit(a, ra, c)
        settle()
        a.engine.handOverRoom(ra, a.who(ra, "C"), false)
        settle(8)
        assertEquals(1L, b.moved(), "새 방으로 옮기지 않았다")
        val held = b.engine.heldRooms()
        assertEquals(2, held)
        // 첫 방을 지운 뒤부터 서버에 닿지 못한다.
        b.onStep = { if (it == mailbox.core.Step.ROOM_REMOVED) b.fault = { LoopbackLink.Fault.BEFORE } }
        val failed = try {
            b.engine.leaveRoom(b.top())
            false
        } catch (_: LinkLost) {
            true
        }
        b.onStep = {}
        b.fault = { LoopbackLink.Fault.NONE }
        assertTrue(failed, "도중에 끊기지 않았다")
        assertEquals(1, b.engine.heldRooms(), "하나만 지워져 있어야 한다")
        b.connect()
        b.engine.leaveRoom(b.top())
        assertEquals(0, b.engine.heldRooms())
        assertEquals(0L, b.count("SELECT count(*) FROM room_member"))
    }
}
