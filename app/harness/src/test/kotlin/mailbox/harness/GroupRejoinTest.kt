package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import mailbox.protocol.ByteWriter
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Test
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import java.util.Arrays
import java.util.concurrent.TimeUnit

/**
 * 방을 이어 만든 뒤, 아직 서로 연결되지 않았던 참여자들이 다시 이어지는 데 걸리는 시간.
 * 예전 방에서 건네던 서명 없는 소개는 이어 만든 방에서 쓸 수 없으므로, 본인이 서명한 초대를 새로 만들어 잇는다.
 */
class GroupRejoinTest {
    private val world = World(tempDir())
    private val a = Phone(world, "a")
    private val b = Phone(world, "b")
    private val c = Phone(world, "c")
    private val d = Phone(world, "d")
    private val e = Phone(world, "e")
    private val f = Phone(world, "f")
    private val phones = listOf(a, b, c, d, e, f)
    private var ra = 0L
    private var rb = 0L

    @AfterEach
    fun close() = world.close()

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

    private suspend fun admit(host: Phone, room: Long, guest: Phone): Long {
        host.engine.inviteToRoom(room, host.id(guest.name))
        guest.engine.sync()
        return guest.engine.acceptRoomInvite(guest.engine.roomInvites().first().id, "방", guest.name.uppercase()).also { settle() }
    }

    private fun Phone.count(sql: String): Long = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { db -> db.query(sql) { it.long(0) }.single() }

    /** 방에서 맺은 연결의 수. */
    private fun Phone.links(): Long = count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL AND mailbox IS NOT NULL")

    private suspend fun Phone.hack(change: (Db) -> Unit) {
        restart(offline = change)
        connect()
    }

    private suspend fun pass(time: Long, unit: TimeUnit) {
        world.now += unit.toMillis(time)
        settle(8)
    }

    /**
     * 방장 a, 부방장 b, 참여자 c와 e. c가 꺼져 있는 동안 b가 d를 들이고, a가 방장을 e에게 넘겨 방을 잇는다.
     * c는 돌아와서 닫기를 먼저 받으므로 b가 건넨 d의 소개를 쓰지 못한다. c와 d만 연결되지 않은 채로 새 방에 있다.
     */
    private suspend fun apart(back: Boolean = true, before: suspend () -> Unit = {}) {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, e)) link(a, p)
        for (p in listOf(d, f)) link(b, p)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(a, ra, b)
        admit(a, ra, c)
        admit(a, ra, e)
        a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
        settle()
        c.leave()
        admit(b, rb, d)
        before()
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle()
        for (p in listOf(a, b, d, e)) if (p !in offline) assertEquals(1L, p.moved(), "${p.name}: 새 방으로 옮기지 않았다")
        if (!back) return
        c.back()
        settle()
        assertEquals(1L, c.moved())
        for (p in listOf(a, b, e)) if (p !in offline) assertEquals(4L, p.links())
        assertEquals(3L, c.links(), "c와 d가 이미 연결되었다")
        assertEquals(3L, d.links(), "c와 d가 이미 연결되었다")
    }

    /** 방의 참여자와 연결하려고 만들었거나 받은 초대 가운데 아직 끝나지 않은 것. */
    private fun Phone.pending(): Long = count("SELECT count(*) FROM invite WHERE room_member IS NOT NULL AND state != 'DONE'")

    private fun Phone.moved(): Long = count("SELECT count(*) FROM room WHERE previous IS NOT NULL")

    /** 오래 쉬다 돌아온 앱으로 만든다. 하루 동안은 새 방으로 옮기지 않는다. */
    private suspend fun Phone.returned() {
        restart(offline = { db -> db.run("INSERT OR REPLACE INTO meta VALUES('returned', ?)", ByteWriter().i64(world.now).done()) })
        back()
    }

    /** 방에서 쓰는 번호. 연결되지 않은 짝은 번호가 큰 쪽이 초대를 만든다. */
    private fun Phone.number(): ByteArray =
        JdbcDb(world.dir.resolve("$name.db"), durable = false).use { db -> db.query("SELECT my_key FROM room LIMIT 1") { it.blob(0) }.single() }.let { ECPrivateKey(it).getPublicKey().serialize() }

    private fun bigger(x: Phone, y: Phone): Boolean = Arrays.compareUnsigned(x.number(), y.number()) > 0

    /** 새 방에서 [from]이 [about]을 [to]에게 서명 없이 소개한다. 받아들여지면 [to]에 그 비밀의 초대가 생긴다. */
    private suspend fun unsigned(from: Phone, about: String, to: Phone): Long {
        from.hack { db ->
            val room = db.query("SELECT id FROM room WHERE previous IS NOT NULL") { it.long(0) }.single()
            val target = db.query("SELECT id FROM room_member WHERE room = ? AND name = ?", room, to.name.uppercase()) { it.long(0) }.single()
            val who = db.query("SELECT id FROM room_member WHERE room = ? AND name = ?", room, about) { it.long(0) }.single()
            db.run("INSERT OR REPLACE INTO room_intro(room, to_member, about, target, secret) VALUES(?, ?, ?, ?, ?)", room, target, who, target, ByteArray(32) { 9 })
        }
        from.engine.sync()
        to.engine.sync()
        return to.count("SELECT count(*) FROM invite WHERE secret = x'${"09".repeat(32)}'")
    }

    @Test
    @DisplayName("이어 만든 방에서는 예전 방에서 들인 사람이 건네는 서명 없는 소개를 받지 않는다")
    fun unsignedFromOldAdmitter() = runBlocking {
        apart()
        // b는 예전 방에서 d를 들인 사람이지만, 새 방의 첫 명단은 새 방장이 썼다.
        assertEquals(0L, unsigned(b, "D", c))
    }

    @Test
    @DisplayName("이어 만든 방의 방장이 첫 명단 사람에 대해 건네는 서명 없는 소개도 받지 않는다")
    fun unsignedFromNewOwner() = runBlocking {
        apart()
        // 첫 명단을 쓴 방장을 모두의 "들인 사람"으로 치면 방장의 가짜 소개가 방의 모든 짝에 통한다.
        assertEquals(0L, unsigned(e, "D", c))
    }

    @RepeatedTest(4)
    @DisplayName("방을 이은 뒤 연결되지 않은 짝은 1시간 뒤에 새 초대로 이어진다. 번호가 어느 쪽이 크든 같다")
    fun rejoin() = runBlocking {
        apart()
        // 옮긴 직후에는 모두가 한꺼번에 초대를 만들지 않게 기다린다.
        pass(50, TimeUnit.MINUTES)
        assertEquals(3L, c.links())
        assertEquals(0L, c.pending() + d.pending(), "1시간이 되기 전에 초대를 만들었다")
        pass(20, TimeUnit.MINUTES)
        assertEquals(4L, c.links(), "c와 d가 1시간 뒤에도 연결되지 않았다")
        assertEquals(4L, d.links())
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @RepeatedTest(4)
    @DisplayName("오래 쉬다 돌아와 하루 뒤에 옮기는 사람에게 간 소개는 사라지지 않고, 옮긴 뒤에 이어진다")
    fun lateMover() = runBlocking {
        apart(back = false)
        // 오래 쉬다 돌아온 앱은 하루 동안 옮기지 않는다.
        c.returned()
        pass(2, TimeUnit.HOURS)
        assertEquals(0L, c.moved())
        assertEquals(3L, d.links())
        pass(23, TimeUnit.HOURS)
        assertEquals(1L, c.moved())
        // c가 번호가 크면 c가 옮긴 때부터 1시간 뒤에 만든다.
        pass(70, TimeUnit.MINUTES)
        assertEquals(4L, c.links(), "c가 옮긴 뒤에도 d와 연결되지 않았다")
        assertEquals(4L, d.links())
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @RepeatedTest(4)
    @DisplayName("받을 사람이 6.5일 뒤에 옮기면 쥐고 있던 소개는 전하지 않고, 초대가 끝난 뒤 새로 만든 것으로 이어진다")
    fun dyingIntroduction() = runBlocking {
        apart(back = false)
        pass(70, TimeUnit.MINUTES)
        repeat(6) { pass(1, TimeUnit.DAYS) }
        pass(11, TimeUnit.HOURS)
        val made = bigger(d, c)
        // d가 번호가 크면 옮긴 지 1시간 뒤에 초대를 만들었고, 전해 줄 사람이 c가 옮기기를 기다리며 쥐고 있다.
        assertEquals(if (made) 1L else 0L, d.pending(), "d가 만든 초대")
        // 전해 줄 사람은 수명이 하루도 남지 않은 소개를 버렸다.
        assertEquals(0L, phones.sumOf { it.count("SELECT count(*) FROM room_intro") })
        c.back()
        settle(8)
        assertEquals(1L, c.moved())
        if (made) {
            // 수명이 하루도 남지 않은 소개다. 받으면 곧 거둬질 초대에 인사를 보내고 8일을 붙들게 된다.
            assertEquals(0L, c.pending(), "c가 죽어 가는 소개를 받았다")
            assertEquals(3L, c.links())
            pass(14, TimeUnit.HOURS)
        } else {
            pass(70, TimeUnit.MINUTES)
        }
        assertEquals(4L, c.links(), "새로 만든 초대로 이어지지 않았다")
        assertEquals(4L, d.links())
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @RepeatedTest(6)
    @DisplayName("전해 줄 사람은 새 방으로 옮긴 사람 가운데서만 고른다. 옮기지 않은 사람은 새 방의 소개를 버린다")
    fun lateRelay() = runBlocking {
        apart { b.leave() }
        b.returned()
        pass(70, TimeUnit.MINUTES)
        assertEquals(0L, b.moved())
        assertEquals(4L, c.links(), "옮기지 않은 사람에게 전해 달라고 해서 소개가 사라졌다")
        assertEquals(4L, d.links())
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("이어 만든 방에서 부방장이 새 사람을 들이면, 예전 방의 초대를 쓰지 않아 모두와 바로 연결된다")
    fun viceAdmitsAfterMove() = runBlocking {
        // b가 예전 방에서 d의 초대를 하나 맡아 두었다. 옮긴 뒤에 그것을 새 사람에게 건네면, d는 첫 명단 사람이라 받아들여지지 않는다.
        apart {
            b.hack { db ->
                val member = db.query("SELECT id, room FROM room_member WHERE name = 'D'") { it.long(0) to it.long(1) }.single()
                db.run("INSERT INTO room_spare(room, member, secret, asked, created) VALUES(?, ?, ?, ?, ?)", member.second, member.first, ByteArray(32) { 4 }, Long.MAX_VALUE / 2, world.now)
            }
        }
        for (p in listOf(a, b, c, d, e)) {
            assertEquals(0L, p.count("SELECT count(*) FROM room_spare"), "${p.name}: 맡아 둔 초대가 남았다")
            assertEquals(0L, p.count("SELECT count(*) FROM room_intro WHERE proof IS NULL"), "${p.name}: 서명 없는 소개가 남았다")
        }
        val room = b.count("SELECT id FROM room WHERE previous IS NOT NULL")
        admit(b, room, f)
        settle()
        assertEquals(5L, f.links(), "새로 들어온 사람이 모두와 연결되지 않았다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    /** 방의 연결로 받은 기록과 알림의 양. 받을 때마다 는다. */
    private fun Phone.received(): String = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { db ->
        db.query("SELECT k, hex(v) FROM meta WHERE k LIKE 'sync-%' ORDER BY k") { it.text(0) + "=" + it.text(1) }.joinToString()
    }

    @Test
    @DisplayName("방을 두 번 이어도 옮겼다는 알림은 연결마다 한 번만 보낸다")
    fun movedTwice() = runBlocking {
        apart()
        pass(70, TimeUnit.MINUTES)
        val second = e.count("SELECT max(id) FROM room")
        e.engine.handOverRoom(second, e.engine.rooms().single { it.id == second }.members.single { it.name == "A" }.id, false)
        settle(10)
        for (p in listOf(a, b, c, d, e)) assertEquals(2L, p.moved(), "${p.name}: 세 번째 방으로 옮기지 않았다")
        val before = listOf(a, b, c, d, e).map { it.received() }
        settle(10)
        assertEquals(before, listOf(a, b, c, d, e).map { it.received() }, "보낼 것이 없는데 계속 보낸다")
        // 세 번째 방에서도 소개가 간다: 옮겼다는 표시가 지금 방의 것이다.
        for (p in listOf(a, b, c, d, e)) {
            val now = JdbcDb(world.dir.resolve("${p.name}.db"), durable = false).use { db ->
                val top = db.query("SELECT number FROM room WHERE id = (SELECT max(id) FROM room)") { it.blob(0) }.single()
                db.query("SELECT v FROM meta WHERE k LIKE 'room-here-%'") { it.blob(0).contentEquals(top) }
            }
            assertEquals(List(4) { true }, now, "${p.name}: 상대가 지금 방에 있다는 표시가 없다")
        }
    }

    @RepeatedTest(3)
    @DisplayName("옮긴 뒤에 예전 방의 기록이 다시 오가도 옮겼다는 표시는 지워지지 않는다")
    fun oldRoomTraffic() = runBlocking {
        apart()
        // 예전 방의 기록을 상대가 모른다고 적어 다시 보내게 한다. 예전 방에 늦은 기록이 생긴 것과 같다.
        for (p in listOf(a, b, c, d, e)) p.hack { db ->
            db.run("DELETE FROM room_known WHERE hash IN (SELECT hash FROM room_record WHERE room = (SELECT min(id) FROM room) AND hash NOT IN (SELECT number FROM room))")
        }
        settle()
        pass(70, TimeUnit.MINUTES)
        assertEquals(4L, c.links(), "예전 방의 것이 표시를 덮어서 소개가 멈췄다")
        assertEquals(4L, d.links())
        assertEquals(0, phones.sumOf { it.undecryptable })
    }
}
