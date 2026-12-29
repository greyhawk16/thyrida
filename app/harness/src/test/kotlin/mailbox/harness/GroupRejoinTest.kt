package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Db
import mailbox.core.Step
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import mailbox.protocol.ByteWriter
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.RepetitionInfo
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
        if (f.moved() == 1L) return
        for (p in listOf(a, b, e)) if (p !in offline) assertEquals(4L, p.links())
        assertEquals(3L, c.links(), "c와 d가 이미 연결되었다")
        assertEquals(3L, d.links(), "c와 d가 이미 연결되었다")
    }

    /** 방의 참여자와 연결하려고 만들었거나 받은 초대 가운데 아직 연결되지 않은 것. 연결된 뒤 하루 동안 남는 줄은 세지 않는다. */
    private fun Phone.pending(): Long = count("SELECT count(*) FROM invite WHERE room_member IS NOT NULL AND state IN ('OFFERED', 'WAITING', 'GREETED')")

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

    @RepeatedTest(10)
    @DisplayName("전해 줄 사람이 받을 사람과 연결돼 있지 않아 소개를 버려도, 다른 사람에게 다시 맡겨 이어진다")
    fun relayNotConnected() = runBlocking {
        // c가 꺼져 있는 동안 d와 f가 들어왔다. d와 f는 서로 연결됐지만 둘 다 c와는 연결되지 않았다.
        // d가 c에게 줄 초대를 f에게 맡기면 f는 c에게 전할 길이 없어 버린다. f가 d에게 맡겨도 같다.
        apart { admit(b, rb, f) }
        assertEquals(3L, c.links())
        assertEquals(4L, d.links())
        assertEquals(4L, f.links())
        // 처음 맡긴 사람이 전하지 못했으면 1시간 뒤에 다른 사람에게 맡긴다.
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        assertEquals(5L, c.links(), "c가 d, f와 이어지지 않았다")
        assertEquals(5L, d.links())
        assertEquals(5L, f.links())
        for (p in listOf(c, d, f)) assertEquals(0L, p.pending(), "${p.name}: 초대가 남았다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @RepeatedTest(4)
    @DisplayName("받을 사람이 꺼져 있는 동안 소개는 한 시간마다 한 사람씩 셋에게까지 맡겨지고, 연결은 하나만 생긴다")
    fun handedToThree() = runBlocking {
        apart(back = false)
        val made = bigger(d, c)
        repeat(4) { pass(70, TimeUnit.MINUTES) }
        // 맡긴 때(8바이트) 뒤에 맡긴 사람의 번호가 하나씩(33바이트) 붙는다.
        assertEquals(if (made) 1L else 0L, d.count("SELECT count(*) FROM meta WHERE k LIKE 'invite-relays-%' AND length(v) = 107"), "셋에게 맡기지 않았거나 더 맡겼다")
        assertEquals(if (made) 3L else 0L, listOf(a, b, e).sumOf { it.count("SELECT count(*) FROM room_intro") })
        c.back()
        settle(8)
        pass(70, TimeUnit.MINUTES)
        for (p in listOf(c, d)) {
            assertEquals(4L, p.links())
            assertEquals(4L, p.count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL"), "${p.name}: 같은 사람과의 연결이 둘 남았다")
            assertEquals(0L, p.pending())
        }
        assertEquals(0L, d.count("SELECT count(*) FROM meta WHERE k LIKE 'invite-relays-%'") - d.count("SELECT count(*) FROM invite WHERE room_member IS NOT NULL AND state != 'DONE'"), "지운 초대의 기록이 남았다")
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    // 방을 닫기 전에 시작한 연결

    /** [who]와 연결하려는 초대의 상태. 들어올 때 만들어 두고 아직 누가 쓸지 모르는 초대는 세지 않는다. */
    private fun Phone.states(who: String): List<String> = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { db ->
        db.query(
            """SELECT state FROM invite WHERE state != 'DONE' AND (room_member IN (SELECT id FROM room_member WHERE name = ?)
                 OR contact IN (SELECT id FROM contact WHERE room_member IN (SELECT id FROM room_member WHERE name = ?)))""",
            who, who,
        ) { it.text(0) }
    }

    /**
     * c와 d가 예전 방에서 연결하던 중에 방을 잇는다. d가 만든 초대를 c가 받았다.
     * [stage] 1: c가 소개만 받음. 2: c가 인사를 보냈고 d는 아직 못 받음. 3: d가 답했고 c는 아직 못 받음.
     * [late]는 방을 이을 때 꺼져 있다가 1시간 넘게 지나서 돌아오는 사람이다. 없으면 둘 다 바로 옮긴다.
     */
    private fun started(stage: Int, late: Phone?, age: Long = 0, away: Long = TimeUnit.MINUTES.toMillis(70)) = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, e)) link(a, p)
        link(b, d)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(a, ra, b)
        admit(a, ra, c)
        admit(a, ra, e)
        a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
        settle()
        c.leave()
        admit(b, rb, d)
        d.leave()
        if (stage != 1) c.back()
        if (stage == 1) {
            // 소개를 받아 적은 직후에 앱이 죽었다. 초대한 사람의 키는 아직 받아 오지 않았다.
            // 켜져 있으면 곧바로 키를 받아 인사를 보내므로, 이 상태는 꺼져 있는 동안에만 이어진다.
            c.onStep = { step -> if (step == Step.ROOM_SYNC_APPLIED) throw Killed(step) }
            for (attempt in 1..12) {
                try {
                    c.connect()
                    c.engine.sync()
                } catch (_: Killed) {
                }
                c.restart()
                if (c.states("D").isNotEmpty()) break
            }
            c.onStep = {}
        } else {
            c.engine.sync()
        }
        if (stage == 3) {
            d.back()
            d.engine.sync()
        }
        assertEquals(listOf(if (stage == 1) "WAITING" else "GREETED"), c.states("D"), "c의 초대")
        assertEquals(if (stage == 3) listOf("JOINED") else emptyList(), d.states("C"), "d의 초대")
        if (late != d && d in offline) d.back()
        if (late != c && c in offline) c.back()
        if (late != null && late !in offline) late.leave()
        // 초대는 7일 동안 산다. [age]만큼 묵은 뒤에 방을 잇는다.
        if (age > 0) pass(age, TimeUnit.MILLISECONDS)
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle()
        // 번호가 큰 쪽은 옮긴 지 1시간 뒤에 연결되지 않은 사람에게 초대를 새로 만든다.
        pass(away, TimeUnit.MILLISECONDS)
        late?.back()
        settle(10)
        pass(10, TimeUnit.MINUTES)
        // 예전 초대가 그사이 끝났으면, 늦게 온 쪽이 옮긴 지 1시간 뒤에 새로 만든다. 오래 꺼져 있던 앱은 하루 뒤에 옮긴다.
        if (age > 0) {
            pass(1, TimeUnit.DAYS)
            pass(70, TimeUnit.MINUTES)
        }
        for (p in listOf(a, b, c, d, e)) assertEquals(1L, p.moved(), "${p.name}: 새 방으로 옮기지 않았다")
        for (p in listOf(c, d)) {
            assertEquals(4L, p.links(), "${p.name}: 연결이 끝나지 않았다")
            assertEquals(4L, p.count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL"), "${p.name}: 같은 사람과의 연결이 둘 남았다")
            assertEquals(0L, p.pending(), "${p.name}: 연결된 사람 앞으로 만든 초대가 남았다")
        }
        // 새 방에서 글이 오간다.
        val room = c.count("SELECT max(id) FROM room")
        c.engine.openRoom(room)
        c.engine.sendToRoom(room, "옮긴 뒤의 글")
        settle()
        assertEquals(1, d.roomMessages.count { it.text == "옮긴 뒤의 글" })
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    // 받은 쪽이 켜져 있으면 소개를 받자마자 인사를 보낸다. 소개만 받은 상태는 받은 쪽이 꺼져 있는 경우에만 있다.
    @RepeatedTest(8) @DisplayName("소개만 받고 꺼진 채 방이 이어지고, 받은 쪽이 늦게 옮겨도 연결이 끝난다")
    fun waitingGuestLate() = started(1, c)

    @RepeatedTest(2) @DisplayName("인사를 보낸 채 방을 이어도 연결이 끝난다")
    fun greetedTogether() = started(2, null)

    @RepeatedTest(4) @DisplayName("인사를 보낸 채 방을 잇고 받은 쪽이 늦게 옮겨도 연결이 끝난다")
    fun greetedGuestLate() = started(2, c)

    // c의 번호가 더 크면 c는 옮긴 지 1시간 뒤에 d에게 줄 초대를 새로 만든다. d는 돌아와서 예전 초대로 온 인사와 새 초대를 함께 받는다.
    @RepeatedTest(6) @DisplayName("인사를 보낸 채 방을 잇고 만든 쪽이 늦게 옮겨도 연결이 끝난다")
    fun greetedHostLate() = started(2, d)

    @RepeatedTest(2) @DisplayName("답을 보낸 채 방을 이어도 연결이 끝난다")
    fun joinedTogether() = started(3, null)

    @RepeatedTest(2) @DisplayName("답을 보낸 채 방을 잇고 받은 쪽이 늦게 옮겨도 연결이 끝난다")
    fun joinedGuestLate() = started(3, c)

    @RepeatedTest(2) @DisplayName("답을 보낸 채 방을 잇고 만든 쪽이 늦게 옮겨도 연결이 끝난다")
    fun joinedHostLate() = started(3, d)

    @RepeatedTest(3) @DisplayName("6일 반 묵은 초대로 인사를 보낸 채 방을 잇고, 만든 쪽이 초대가 끝나기 전에 돌아와도 연결이 끝난다")
    fun oldInviteHostLate() = started(2, d, age = TimeUnit.HOURS.toMillis(156))

    @RepeatedTest(3) @DisplayName("6일 반 묵은 초대로 인사를 보낸 채 방을 잇고, 만든 쪽이 초대가 끝난 뒤에 돌아와도 새 초대로 이어진다")
    fun deadInviteHostLate() = started(2, d, age = TimeUnit.HOURS.toMillis(156), away = TimeUnit.DAYS.toMillis(1))

    @RepeatedTest(3) @DisplayName("6일 반 묵은 초대의 답을 받지 못한 채 방을 잇고, 받은 쪽이 초대가 끝난 뒤에 돌아와도 연결은 하나다")
    fun deadInviteGuestLate() = started(3, c, age = TimeUnit.HOURS.toMillis(156), away = TimeUnit.DAYS.toMillis(1))

    @RepeatedTest(3)
    @DisplayName("인사를 보낸 상대가 방에서 내보내진 뒤 방을 이으면, 그 사람과의 초대는 남지 않고 나머지는 그대로 이어져 있다")
    fun guestRemoved() = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, e)) link(a, p)
        link(b, d)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(a, ra, b)
        admit(a, ra, c)
        admit(a, ra, e)
        a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
        settle()
        c.leave()
        admit(b, rb, d)
        d.leave()
        c.back()
        c.engine.sync()
        assertEquals(listOf("GREETED"), c.states("D"))
        a.engine.removeFromRoom(ra, a.engine.rooms().single().members.single { it.name == "D" }.id)
        settle()
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle()
        repeat(2) { pass(70, TimeUnit.MINUTES) }
        d.back()
        settle(10)
        pass(70, TimeUnit.MINUTES)
        for (p in listOf(a, b, c, e)) {
            assertEquals(1L, p.moved(), "${p.name}: 새 방으로 옮기지 않았다")
            assertEquals(3L, p.links(), "${p.name}")
            assertEquals(3L, p.count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL"), "${p.name}: 내보낸 사람과의 연결이 남았다")
            assertEquals(0L, p.pending(), "${p.name}: 내보낸 사람 앞으로 만든 초대가 남았다")
            assertEquals(0L, p.count("SELECT count(*) FROM room_intro"), "${p.name}: 소개가 남았다")
        }
        assertEquals(0L, d.moved(), "내보내진 사람이 새 방에 들어왔다")
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    // 소개를 맡길 사람 고르기

    /** 아직 쓰이지 않은 내 초대 하나를 지금까지 맡긴 사람들의 번호. 맡긴 차례대로다. */
    private fun Phone.asked(): List<String> = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { db ->
        val v = db.query("SELECT v FROM meta WHERE k LIKE 'invite-relays-%'") { it.blob(0) }.single()
        List((v.size - 8) / 33) { v.copyOfRange(8 + it * 33, 41 + it * 33).toHex() }
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
    private fun Phone.hex() = number().toHex()

    /** 남의 초대를 전해 주려고 쥐고 있는 소개의 수. */
    private fun Phone.held(): Long = count("SELECT count(*) FROM room_intro WHERE about != 0 AND proof IS NOT NULL")

    private suspend fun whole(people: List<Phone>) {
        for (p in people) {
            assertEquals(people.size - 1L, p.links(), "${p.name}: 연결되지 않은 사람이 남았다")
            assertEquals(people.size - 1L, p.count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL"), "${p.name}: 같은 사람과의 연결이 둘 남았다")
            assertEquals(0L, p.pending(), "${p.name}: 초대가 남았다")
        }
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    @RepeatedTest(6)
    @DisplayName("이어 만든 방에서도 먼저 맡는 사람은 받을 사람을 예전 방에서 실제로 들인 사람이고, 그 사람이 전하지 않으면 한 시간 뒤 나를 들인 사람에게 맡긴다")
    fun admitterFirst() = runBlocking {
        apart()
        // 새 방의 첫 명단은 e가 썼다. c를 실제로 들인 사람은 a, d를 들인 사람은 b다.
        // a가 받은 소개를 지우는 것과 밖에서 보기에 같도록, a를 꺼 둔다.
        a.leave()
        pass(70, TimeUnit.MINUTES)
        if (bigger(d, c)) {
            assertEquals(listOf(a.hex()), d.asked())
            assertEquals(3L, d.links())
            pass(70, TimeUnit.MINUTES)
            assertEquals(listOf(a.hex(), b.hex()), d.asked())
        }
        assertEquals(4L, c.links(), "c와 d가 이어지지 않았다")
        assertEquals(4L, d.links())
        a.back()
        pass(70, TimeUnit.MINUTES)
        whole(listOf(a, b, c, d, e))
        assertEquals(0L, phones.sumOf { it.held() }, "쓸모없어진 소개를 쥐고 있다")
    }

    @RepeatedTest(6)
    @DisplayName("전해 줄 사람이 받을 사람과 연결돼 있지 않으면 소개를 쥐고 있다가, 껐다 켠 뒤에도 연결되면 전한다")
    fun relayHolds() = runBlocking {
        // c가 꺼져 있는 동안 d와 f가 들어왔다. 둘 다 c와 연결되지 않았다.
        apart { admit(b, rb, f) }
        // d가 지난번에 a, b, e에게 맡겼다가 실패한 것으로 적는다. 이제 d는 c와 연결되지 않은 f에게 먼저 맡긴다.
        val tried = ByteWriter().raw(a.number()).raw(b.number()).raw(e.number()).done()
        d.hack { db ->
            val target = db.query("SELECT id FROM room_member WHERE name = 'C' AND room IN (SELECT id FROM room WHERE previous IS NOT NULL)") { it.long(0) }.single()
            db.run("INSERT OR REPLACE INTO meta VALUES(?, ?)", "room-relayed-$target", tried)
        }
        c.leave()
        pass(70, TimeUnit.MINUTES)
        if (bigger(d, c)) {
            assertEquals(listOf(f.hex()), d.asked())
            assertEquals(1L, f.held(), "f가 전하지 못한 소개를 버렸다")
            f.restart()
            f.connect()
            assertEquals(1L, f.held(), "껐다 켜니 쥐고 있던 소개가 없어졌다")
        }
        c.back()
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        // 쥐고 있던 것과 다른 사람이 전한 것이 함께 닿아도 연결은 하나다.
        whole(phones)
        assertEquals(0L, phones.sumOf { it.held() }, "쓸모없어진 소개를 쥐고 있다")
    }

    @RepeatedTest(6)
    @DisplayName("초대가 쓰이지 않고 끝나면, 다음 초대는 지난번에 맡겼던 사람들이 아닌 사람에게 먼저 맡긴다")
    fun othersNextRound() = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, e, f)) link(a, p)
        link(b, d)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(a, ra, b)
        for (p in listOf(c, e, f)) admit(a, ra, p)
        a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
        settle()
        c.leave()
        admit(b, rb, d)
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle()
        c.back()
        settle()
        assertEquals(1L, c.moved())
        assertEquals(4L, c.links())
        if (!bigger(d, c)) return@runBlocking
        // c가 옮긴 뒤 바로 꺼져서, 맡은 사람 누구도 전하지 못한다.
        c.leave()
        repeat(4) { pass(70, TimeUnit.MINUTES) }
        val first = d.asked()
        assertEquals(3, first.size)
        assertEquals(listOf(a.hex(), b.hex()), first.take(2))
        pass(7, TimeUnit.DAYS)
        val last = listOf(e, f).single { it.hex() !in first }
        assertEquals(listOf(last.hex()), d.asked().take(1), "지난번에 맡겼던 사람에게 또 먼저 맡겼다")
        c.back()
        pass(1, TimeUnit.DAYS)
        repeat(2) { pass(70, TimeUnit.MINUTES) }
        whole(phones)
    }

    // 고리는 d와 f의 번호가 모두 c보다 클 때만 생긴다(셋에 한 번). 생길 때까지 되풀이하고, 한 번 본 뒤로는 건너뛴다.
    @RepeatedTest(40)
    @DisplayName("두 사람이 같은 사람에게 줄 초대를 서로에게 맡겨 둘 다 쥐고만 있어도, 한 시간 뒤 다른 사람에게 맡겨 이어진다")
    fun heldInCircle(info: RepetitionInfo) = runBlocking {
        if (circles > 0) return@runBlocking
        if (info.currentRepetition == info.totalRepetitions) assertTrue(false, "고리가 한 번도 생기지 않았다")
        // c가 꺼져 있는 동안 d와 f가 들어왔다. 둘 다 c와 연결되지 않았다.
        apart { admit(b, rb, f) }
        // d와 f가 지난번에 a, b, e에게 맡겼다가 실패한 것으로 적는다. 이제 둘은 서로에게 먼저 맡긴다.
        val tried = ByteWriter().raw(a.number()).raw(b.number()).raw(e.number()).done()
        for (p in listOf(d, f)) p.hack { db ->
            val target = db.query("SELECT id FROM room_member WHERE name = 'C' AND room IN (SELECT id FROM room WHERE previous IS NOT NULL)") { it.long(0) }.single()
            db.run("INSERT OR REPLACE INTO meta VALUES(?, ?)", "room-relayed-$target", tried)
        }
        pass(70, TimeUnit.MINUTES)
        if (bigger(d, c) && bigger(f, c)) {
            assertEquals(listOf(f.hex()), d.asked())
            assertEquals(listOf(d.hex()), f.asked())
            assertEquals(1L, d.held())
            assertEquals(1L, f.held())
            assertEquals(3L, c.links())
        }
        val circle = bigger(d, c) && bigger(f, c)
        repeat(2) { pass(70, TimeUnit.MINUTES) }
        whole(phones)
        if (circle) circles++
        assertEquals(0L, phones.sumOf { it.held() }, "쓸모없어진 소개를 쥐고 있다")
    }

    private companion object {
        /** [heldInCircle]에서 고리가 실제로 생기고 풀린 횟수. */
        var circles = 0
    }
}
