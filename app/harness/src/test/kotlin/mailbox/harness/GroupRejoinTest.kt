package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Db
import mailbox.core.Step
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Request
import mailbox.protocol.Response
import org.signal.libsignal.protocol.kdf.HKDF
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
    private var world = World(tempDir())
    private var a = Phone(world, "a")
    private var b = Phone(world, "b")
    private var c = Phone(world, "c")
    private var d = Phone(world, "d")
    private var e = Phone(world, "e")
    private var f = Phone(world, "f")
    private var phones = listOf(a, b, c, d, e, f)

    /**
     * 처음부터 다시 한다. 짝마다 초대를 만드는 쪽은 방 번호가 큰 쪽이고, 방 번호는 들어올 때 만드는 키라서 미리 정할 수 없다.
     * 누가 만드는지에 따라 달라지는 시험은 바라는 쪽이 될 때까지 판을 새로 짠다.
     */
    private fun reset() {
        world.close()
        world = World(tempDir())
        a = Phone(world, "a")
        b = Phone(world, "b")
        c = Phone(world, "c")
        d = Phone(world, "d")
        e = Phone(world, "e")
        f = Phone(world, "f")
        phones = listOf(a, b, c, d, e, f)
        offline.clear()
    }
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
    private suspend fun apart(back: Boolean = true, newcomerMakes: Boolean? = null, before: suspend () -> Unit = {}) {
        seed(newcomerMakes)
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
        // c는 방장에게서 닫기를 먼저 받아 옮겼다. b가 예전 방에서 넣어 둔 소개는 닫힌 방의 것이라 쓰지 않는다.
        assertEquals(3L, c.links(), "c와 d가 이미 연결되었다")
        assertEquals(3L, d.links(), "c와 d가 이미 연결되었다")
    }

    /**
     * 방장 a, 부방장 b, 참여자 c와 e. c가 꺼져 있는 동안 b가 d를 들였다. [newcomerMakes]를 주면 d의 번호가 c보다 큰지가 그 값과 같을 때까지 다시 한다.
     * d의 번호가 크면 d는 들어오자마자 c에게 줄 초대를 만들어 b에게 맡겼고, b는 그것을 c의 우편함에 넣었다.
     */
    private suspend fun seed(newcomerMakes: Boolean? = null) {
        while (true) {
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
            if (newcomerMakes == null || newcomerMakes == bigger(d, c)) break
            reset()
        }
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

    @RepeatedTest(4)
    @DisplayName("방을 이은 뒤 연결되지 않은 짝은 1시간 뒤에 새 초대로 이어진다. 번호가 어느 쪽이 크든 같다")
    fun rejoin() = runBlocking {
        apart()
        // 옮긴 직후에는 모두가 한꺼번에 초대를 만들지 않게 기다린다.
        pass(50, TimeUnit.MINUTES)
        assertEquals(3L, c.links())
        // d의 번호가 크면 들어올 때 만든 초대가 남아 있다. 그것을 다음 사람에게 맡기는 것도, c가 새로 만드는 것도 1시간 뒤다.
        assertEquals(if (bigger(d, c)) 1L else 0L, c.pending() + d.pending(), "1시간이 되기 전에 초대를 만들었다")
        assertEquals(0L, phones.sumOf { it.count("SELECT count(*) FROM room_intro") }, "1시간이 되기 전에 소개를 맡겼다")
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
    @DisplayName("이어 만든 방에서 부방장이 새 사람을 들이면 모두와 바로 연결된다")
    fun viceAdmitsAfterMove() = runBlocking {
        apart()
        val room = b.count("SELECT id FROM room WHERE previous IS NOT NULL")
        admit(b, room, f)
        settle()
        assertEquals(5L, f.links(), "새로 들어온 사람이 모두와 연결되지 않았다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("이어 만든 방에 새로 들어온 사람의 번호가 가장 작아 보낼 것이 없어도, 다른 사람들이 만든 초대가 전해져 모두와 연결된다")
    fun smallestNewcomerAfterMove() = runBlocking {
        while (true) {
            listOf(a, b, e, f).forEach { it.connect() }
            offline += listOf(c, d)
            for (p in listOf(b, e)) link(a, p)
            link(b, f)
            ra = a.engine.createRoom("모임", "A", true)
            rb = admit(a, ra, b)
            admit(a, ra, e)
            a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
            settle()
            a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
            settle()
            for (p in listOf(a, b, e)) assertEquals(1L, p.moved())
            admit(b, b.count("SELECT id FROM room WHERE previous IS NOT NULL"), f)
            if (listOf(a, b, e).all { bigger(it, f) }) break
            reset()
        }
        settle()
        assertEquals(3L, f.links(), "새로 들어온 사람이 모두와 연결되지 않았다")
        for (p in listOf(a, b, e)) assertEquals(3L, p.links())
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
        // 처음 맡은 b는 예전 방에서 곧바로 c의 우편함에 넣었다. 뒤의 둘은 c가 새 방에 오기를 기다리며 쥐고 있다.
        assertEquals(if (made) 2L else 0L, listOf(a, b, e).sumOf { it.count("SELECT count(*) FROM room_intro") })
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
    private fun started(stage: Int, who: String?, age: Long = 0, away: Long = TimeUnit.MINUTES.toMillis(70)) = runBlocking {
        seed(true)
        // 판을 새로 짰을 수 있으므로 폰은 여기서 고른다.
        val late = when (who) {
            "c" -> c
            "d" -> d
            else -> null
        }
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
        assertEquals(listOf(if (stage == 3) "JOINED" else "OFFERED"), d.states("C"), "d의 초대")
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
    fun waitingGuestLate() = started(1, "c")

    @RepeatedTest(2) @DisplayName("인사를 보낸 채 방을 이어도 연결이 끝난다")
    fun greetedTogether() = started(2, null)

    @RepeatedTest(4) @DisplayName("인사를 보낸 채 방을 잇고 받은 쪽이 늦게 옮겨도 연결이 끝난다")
    fun greetedGuestLate() = started(2, "c")

    // c의 번호가 더 크면 c는 옮긴 지 1시간 뒤에 d에게 줄 초대를 새로 만든다. d는 돌아와서 예전 초대로 온 인사와 새 초대를 함께 받는다.
    @RepeatedTest(6) @DisplayName("인사를 보낸 채 방을 잇고 만든 쪽이 늦게 옮겨도 연결이 끝난다")
    fun greetedHostLate() = started(2, "d")

    @RepeatedTest(2) @DisplayName("답을 보낸 채 방을 이어도 연결이 끝난다")
    fun joinedTogether() = started(3, null)

    @RepeatedTest(2) @DisplayName("답을 보낸 채 방을 잇고 받은 쪽이 늦게 옮겨도 연결이 끝난다")
    fun joinedGuestLate() = started(3, "c")

    @RepeatedTest(2) @DisplayName("답을 보낸 채 방을 잇고 만든 쪽이 늦게 옮겨도 연결이 끝난다")
    fun joinedHostLate() = started(3, "d")

    @RepeatedTest(3) @DisplayName("6일 반 묵은 초대로 인사를 보낸 채 방을 잇고, 만든 쪽이 초대가 끝나기 전에 돌아와도 연결이 끝난다")
    fun oldInviteHostLate() = started(2, "d", age = TimeUnit.HOURS.toMillis(156))

    @RepeatedTest(3) @DisplayName("6일 반 묵은 초대로 인사를 보낸 채 방을 잇고, 만든 쪽이 초대가 끝난 뒤에 돌아와도 새 초대로 이어진다")
    fun deadInviteHostLate() = started(2, "d", age = TimeUnit.HOURS.toMillis(156), away = TimeUnit.DAYS.toMillis(1))

    @RepeatedTest(3) @DisplayName("6일 반 묵은 초대의 답을 받지 못한 채 방을 잇고, 받은 쪽이 초대가 끝난 뒤에 돌아와도 연결은 하나다")
    fun deadInviteGuestLate() = started(3, "c", age = TimeUnit.HOURS.toMillis(156), away = TimeUnit.DAYS.toMillis(1))

    @RepeatedTest(3)
    @DisplayName("인사를 보낸 상대가 방에서 내보내진 뒤 방을 이으면, 그 사람과의 초대는 남지 않고 나머지는 그대로 이어져 있다")
    fun guestRemoved() = runBlocking {
        seed(true)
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
        val v = db.query("SELECT m.v FROM invite i JOIN meta m ON m.k = 'invite-relays-' || i.id WHERE i.state = 'OFFERED'") { it.blob(0) }.singleOrNull() ?: return@use emptyList()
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
            assertEquals(0L, p.count("SELECT count(*) FROM invite WHERE room_member IS NOT NULL AND state = 'JOINED'"), "${p.name}: 상대가 답을 받았는데도 답을 다시 넣을 줄이 남았다")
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
            // 들어올 때는 연결된 사람이 b뿐이라 b에게 맡겼다. 그 소개는 닫힌 방의 것이라 쓰이지 못했다.
            assertEquals(listOf(b.hex(), a.hex()), d.asked())
            assertEquals(3L, d.links())
            // 한 시간 뒤 남은 한 사람 e에게 맡겨 이어진다. 이어지면 그 초대의 기록은 지워진다.
            pass(70, TimeUnit.MINUTES)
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
            assertEquals(listOf(b.hex(), f.hex()), d.asked())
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
        assertEquals(listOf(b.hex(), a.hex()), first.take(2))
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
            assertEquals(listOf(b.hex(), f.hex()), d.asked())
            assertEquals(listOf(b.hex(), d.hex()), f.asked())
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


    // 잠긴 초대

    private fun <T> Phone.rows(sql: String, read: (mailbox.core.Row) -> T): List<T> = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { it.query(sql, row = read) }

    /** [who]에게 주려고 만들었거나 [who]에게서 받은, 아직 쓰는 중인 초대의 비밀. */
    private fun Phone.secrets(who: String): List<ByteArray> =
        rows("SELECT secret FROM invite WHERE state != 'DONE' AND room_member IN (SELECT id FROM room_member WHERE name = '$who') ORDER BY created, id") { it.blob(0) }

    /** 초대의 비밀에서 나오는, 만든 쪽이 인사를 받는 우편함. */
    private fun toHost(secret: ByteArray) = Id(HKDF.deriveSecrets(secret, "mailbox-invite-v1".toByteArray(), 128).copyOfRange(32, 64))

    /** 서버에서 우편함 [box]에 든 것을 모두 꺼내 지운다. 보관 기간이 지나 사라진 것과 같다. 우편함 번호는 초대를 아는 두 사람만 안다. */
    private suspend fun lose(box: Id): List<ByteArray> {
        val x = Phone(world, "x${world.now}${box.bytes[0]}")
        x.connect()
        x.wire.request(Request.Listen(listOf(box)))
        val mails = (x.wire.request(Request.Fetch(box, emptyList())) as Response.Mails).mails
        for (m in mails) x.wire.request(Request.Delete(box, m.id))
        x.engine.disconnect()
        return mails.map { it.body }
    }

    private fun contains(file: ByteArray, part: ByteArray): Boolean {
        outer@ for (i in 0..file.size - part.size) {
            for (j in part.indices) if (file[i + j] != part[j]) continue@outer
            return true
        }
        return false
    }

    @Test
    @DisplayName("전해 준 사람과 들인 사람의 폰에는 남의 초대의 비밀이 없고, 받을 사람은 그 초대로 곧바로 연결된다")
    fun relayLearnsNothing() = runBlocking {
        seed(true)
        // d가 c에게 줄 초대를 만들어 b에게 맡겼다. b는 d를 들인 사람이기도 하다. b는 그것을 c의 우편함에 넣었다.
        val secret = d.secrets("C").single()
        for (p in listOf(a, b, e)) {
            p.restart()
            val files = world.dir.toFile().listFiles { f -> f.name.startsWith("${p.name}.") }!!
            for (f in files) assertEquals(false, contains(f.readBytes(), secret), "${f.name}에 남의 초대의 비밀이 있다")
            p.connect()
        }
        c.back()
        settle()
        whole(listOf(a, b, c, d, e))
    }

    @RepeatedTest(3)
    @DisplayName("인사가 서버에서 사라지면 같은 초대를 차례로 전해 받아도 바꾸지 않다가, 7일 뒤 새 초대로 바꿔 이어진다. 죽었다 살아나도 줄은 하나다")
    fun helloLost() = runBlocking {
        seed(true)
        c.back()
        c.engine.sync()
        assertEquals(listOf("GREETED"), c.states("D"))
        val old = d.secrets("C").single()
        val hello = lose(toHost(old)).single()
        val row = c.count("SELECT id FROM invite WHERE state = 'GREETED'")
        // d는 인사가 오지 않으니 한 시간마다 같은 초대를 다음 사람에게 맡긴다. c는 같은 초대로 본다.
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        assertEquals(3, d.asked().size)
        assertEquals(row, c.count("SELECT id FROM invite WHERE state = 'GREETED'"), "같은 초대인데 바꿨다")
        assertEquals(3L, c.links())
        repeat(6) { pass(1, TimeUnit.DAYS) }
        assertEquals(row, c.count("SELECT id FROM invite WHERE state = 'GREETED'"))
        // 7일째에 d가 예전 초대를 거두고 새로 만든다. c가 그것을 받아 바꾸는 바로 그때 앱이 죽는다.
        var killed = false
        c.onStep = { step -> if (step == Step.ROOM_SYNC_APPLIED && !killed && c.secrets("D").none { it.contentEquals(old) }) { killed = true; throw Killed(step) } }
        world.now += TimeUnit.DAYS.toMillis(1)
        repeat(8) {
            for (p in listOf(a, b, d, e)) p.engine.sync()
            try {
                c.engine.sync()
            } catch (_: Killed) {
                c.restart()
                // 예전 줄과 반쯤 만든 연결이 함께 지워지고 새 줄만 있다.
                assertEquals(1, c.secrets("D").size, "죽은 뒤 줄이 둘이거나 없다")
                assertEquals(false, c.secrets("D").single().contentEquals(old))
                assertEquals(3L, c.count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL"), "반쯤 만든 연결이 남았다")
                c.connect()
            }
        }
        c.onStep = {}
        assertEquals(true, killed, "바꾸는 때를 지나지 않았다")
        // d가 새 초대에 서명한 때에는 c 앞의 예전 줄이 없다. 예전 인사가 뒤늦게 닿아도 받을 줄이 없다.
        assertEquals(false, d.rows("SELECT secret FROM invite") { it.blob(0) }.any { it.contentEquals(old) })
        val x = Phone(world, "late")
        x.connect()
        x.wire.request(Request.Put(toHost(old), 7, hello))
        settle(8)
        whole(listOf(a, b, c, d, e))
    }

    @RepeatedTest(2)
    @DisplayName("답을 받을 사람이 20일 꺼져 있어도, 답을 6일마다 다시 넣어 두어 돌아오면 이어지고 그 뒤로는 넣지 않는다")
    fun welcomeLost() = runBlocking {
        seed(true)
        d.leave()
        c.back()
        c.engine.sync()
        assertEquals(listOf("GREETED"), c.states("D"))
        c.leave()
        d.back()
        d.engine.sync()
        assertEquals(listOf("JOINED"), d.states("C"))
        val at = "SELECT welcome_at FROM invite WHERE state = 'JOINED' AND room_member IN (SELECT id FROM room_member WHERE name = 'C')"
        val first = d.count(at)
        // 서버는 답을 7일 뒤에 버린다. 처음 넣은 답을 지워 그것을 흉내 낸다.
        val guestBox = Id(HKDF.deriveSecrets(d.secrets("C").single(), "mailbox-invite-v1".toByteArray(), 128).copyOfRange(0, 32))
        repeat(20) {
            pass(1, TimeUnit.DAYS)
            if (it == 6) assertEquals(true, lose(guestBox).isNotEmpty())
        }
        assertEquals(listOf("JOINED"), d.states("C"), "답을 다시 넣을 줄을 지웠다")
        assertEquals(true, d.count(at) >= first + TimeUnit.DAYS.toMillis(18), "답을 다시 넣지 않았다")
        c.back()
        settle(8)
        whole(listOf(a, b, c, d, e))
        // 같은 답이 여러 번 들어 있었어도 연결은 하나이고, 상대에게서 받은 뒤로는 다시 넣지 않는다.
        val frames = d.wire.frames
        pass(7, TimeUnit.DAYS)
        assertEquals(0L, d.count("SELECT count(*) FROM outgoing"))
        whole(listOf(a, b, c, d, e))
        assertEquals(true, d.wire.frames > frames)
    }

    @Test
    @DisplayName("답을 받지 못한 상대가 방에서 내보내지면 답을 다시 넣던 줄도 지워진다")
    fun welcomeDropped() = runBlocking {
        seed(true)
        d.leave()
        c.back()
        c.engine.sync()
        c.leave()
        d.back()
        d.engine.sync()
        assertEquals(listOf("JOINED"), d.states("C"))
        a.engine.removeFromRoom(ra, a.engine.rooms().single().members.single { it.name == "C" }.id)
        settle(8)
        // 내보낸 기록을 그 사람에게 전하려고 연결은 7일까지 둔다. 그 뒤에 연결과 함께 지운다.
        repeat(8) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, d.count("SELECT count(*) FROM invite WHERE state != 'DONE' AND room_member IS NOT NULL"))
        assertEquals(3L, d.count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL"))
    }

    @Test
    @DisplayName("인사만 보낸 채로 더 일찍 서명된 초대를 받으면 바꾸지 않고, 연결이 끝난 뒤에는 더 나중 것을 받아도 새로 시작하지 않는다")
    fun olderOrConnected() = runBlocking {
        seed(true)
        d.leave()
        c.back()
        c.engine.sync()
        assertEquals(listOf("GREETED"), c.states("D"))
        val current = c.secrets("D").single()
        // a의 앱을 고쳤다: d가 예전에 c에게 서명해 준 다른 초대를 가지고 있다가 다시 보낸다.
        suspend fun inject(time: Long, fill: Int) {
            val key = ECPrivateKey(d.rows("SELECT my_key FROM room") { it.blob(0) }.single())
            val room = d.rows("SELECT number FROM room") { it.blob(0) }.single()
            val (sealed, proof) = lockedInvite(key, room, c.number(), time, ByteArray(32) { fill.toByte() })
            a.hack { db ->
                val to = db.query("SELECT id FROM room_member WHERE name = 'C'") { it.long(0) }.single()
                val about = db.query("SELECT id FROM room_member WHERE name = 'D'") { it.long(0) }.single()
                db.run("INSERT OR REPLACE INTO room_intro(room, to_member, about, target, secret, proof) VALUES((SELECT id FROM room), ?, ?, ?, ?, ?)", to, about, to, sealed, proof)
            }
            a.engine.sync()
            c.engine.sync()
        }
        inject(world.now - TimeUnit.HOURS.toMillis(1), 8)
        assertEquals(true, c.secrets("D").single().contentEquals(current), "더 일찍 서명된 초대로 바꿨다")
        d.back()
        settle()
        assertEquals(4L, c.links())
        inject(world.now + TimeUnit.HOURS.toMillis(1), 9)
        assertEquals(0, c.secrets("D").size, "연결된 사람의 초대로 새로 시작했다")
        whole(listOf(a, b, c, d, e))
    }

    @RepeatedTest(2)
    @DisplayName("들인 사람과의 첫 인사가 사라지면, 들어온 사람이 7일 뒤 1대1 대화로 초대를 다시 보내 연결된다")
    fun inviterHelloLost() = runBlocking {
        listOf(a, b).forEach { it.connect() }
        link(a, b)
        ra = a.engine.createRoom("모임", "A", true)
        a.engine.inviteToRoom(ra, a.id("b"))
        b.engine.sync()
        b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        b.engine.sync()
        a.engine.sync()
        assertEquals(listOf("GREETED"), a.states("B"))
        lose(toHost(b.secrets("A").single()))
        offline += listOf(c, d, e, f)
        repeat(6) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, a.links() + b.links())
        // 방에 아는 사람이 a뿐이라 전해 줄 사람이 없다. 초대가 끝나면 같은 길로 다시 보낸다.
        pass(1, TimeUnit.DAYS)
        pass(10, TimeUnit.MINUTES)
        whole(listOf(a, b))
    }

    @Test
    @DisplayName("방장과 부방장이 서로 모르게 한 사람씩 들여도, 방장과 부방장이 같은 사람을 따로 초대해도 모두 연결된다")
    fun admittedApart() = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, f)) link(a, p)
        for (p in listOf(d, f)) link(b, p)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(a, ra, b)
        a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
        settle()
        offline += listOf(e)
        // 서로의 들이는 기록을 보지 못한 채 c와 d가 들어온다.
        a.engine.inviteToRoom(ra, a.id("c"))
        b.engine.inviteToRoom(rb, b.id("d"))
        for (p in listOf(c, d)) {
            p.engine.sync()
            p.engine.acceptRoomInvite(p.engine.roomInvites().single().id, "방", p.name.uppercase())
        }
        settle(8)
        whole(listOf(a, b, c, d))
        // 같은 사람을 둘이 따로 초대했다. 하나만 받는다.
        a.engine.inviteToRoom(ra, a.id("f"))
        b.engine.inviteToRoom(rb, b.id("f"))
        f.engine.sync()
        f.engine.acceptRoomInvite(f.engine.roomInvites().first().id, "방", "F")
        settle(8)
        whole(listOf(a, b, c, d, f))
    }

    @RepeatedTest(3)
    @DisplayName("들어와서 들인 사람하고만 연결된 채로 방이 이어져도, 옮긴 뒤 모두와 연결된다")
    fun joinedWhileMoving() = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, e)) link(a, p)
        link(b, d)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(a, ra, b)
        admit(a, ra, c)
        admit(a, ra, e)
        a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
        settle()
        offline += f
        b.engine.inviteToRoom(rb, b.id("d"))
        d.engine.sync()
        d.engine.acceptRoomInvite(d.engine.roomInvites().single().id, "방", "D")
        repeat(3) { listOf(b, d).forEach { it.engine.sync() } }
        assertEquals(1L, d.links())
        // 방장은 d가 들어온 기록까지만 받고 방을 넘긴다. d의 초대는 아직 아무에게도 닿지 않았다.
        d.leave()
        listOf(b, a).forEach { it.engine.sync() }
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle()
        d.back()
        settle()
        repeat(2) { pass(70, TimeUnit.MINUTES) }
        for (p in listOf(a, b, c, d, e)) assertEquals(1L, p.moved(), "${p.name}: 새 방으로 옮기지 않았다")
        whole(listOf(a, b, c, d, e))
    }

    @RepeatedTest(2)
    @DisplayName("명함이 맞지 않아 새 방으로 옮기지 못한 사람 앞의 초대는 지우고, 명함을 받은 뒤 새로 연결한다. 연결은 하나다")
    fun unmovedInvite() = runBlocking {
        seed(true)
        d.leave()
        c.back()
        c.engine.sync()
        assertEquals(listOf("GREETED"), c.states("D"))
        // c가 아는 d의 이름이 기록과 다르다. 옮길 때 d의 연결을 새 방으로 가져가지 못한다.
        c.hack { db -> db.run("UPDATE room_member SET name = 'DX' WHERE name = 'D'") }
        d.back()
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle(8)
        assertEquals(1L, c.moved())
        assertEquals(0L, c.count("SELECT count(*) FROM invite WHERE state != 'DONE' AND room IN (SELECT id FROM room WHERE previous IS NULL)"), "닫힌 방에 초대가 남았다")
        repeat(2) { pass(70, TimeUnit.MINUTES) }
        whole(listOf(a, b, c, d, e))
    }

    @Test
    @DisplayName("들인 사람이 초대를 전하지 않아 하루가 지나도 그 사람하고만 연결돼 있으면 방에 그렇게 보인다")
    fun onlyInviterShown() = runBlocking {
        listOf(a, b, c).forEach { it.connect() }
        offline += listOf(d, e, f)
        for (p in listOf(b, c)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, b)
        // a의 앱을 고쳤다: 전해 달라고 받은 초대를 모두 버린다.
        a.hack { db -> db.run("CREATE TRIGGER lose AFTER INSERT ON room_intro BEGIN DELETE FROM room_intro; END") }
        admit(a, ra, c)
        assertEquals(false, c.engine.rooms().single().onlyInviter)
        pass(25, TimeUnit.HOURS)
        assertEquals(1L, c.links())
        assertEquals(true, c.engine.rooms().single().onlyInviter)
        assertEquals(false, a.engine.rooms().single().onlyInviter)
        a.hack { db -> db.run("DROP TRIGGER lose") }
        pass(7, TimeUnit.DAYS)
        whole(listOf(a, b, c))
        assertEquals(false, c.engine.rooms().single().onlyInviter)
    }

    private companion object {
        /** [heldInCircle]에서 고리가 실제로 생기고 풀린 횟수. */
        var circles = 0
    }

    // 들인 사람과 들어온 사람의 짝

    /**
     * 방장 a, 부방장 b, 참여자 c와 e. b가 d를 들였고 모두 연결됐다. [newcomerMakes]를 주면 d의 번호가 b보다 큰지가 그 값과 같을 때까지 다시 한다.
     */
    private suspend fun joined(newcomerMakes: Boolean?) {
        while (true) {
            phones.forEach { it.connect() }
            for (p in listOf(b, c, e)) link(a, p)
            link(b, d)
            ra = a.engine.createRoom("모임", "A", true)
            rb = admit(a, ra, b)
            admit(a, ra, c)
            admit(a, ra, e)
            a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
            settle()
            offline += f
            admit(b, rb, d)
            if (newcomerMakes == null || newcomerMakes == bigger(d, b)) break
            reset()
        }
        whole(listOf(a, b, c, d, e))
    }

    /**
     * [x]와 [y]가 방에서 맺은 연결을 양쪽 폰에서 지운다. 들인 사람과 연결되지 않은 사람은 방의 누구와도 연결될 수 없으므로,
     * 앱을 그대로 써서는 "다른 사람과는 연결됐는데 들인 사람과만 끊긴" 상태가 되지 않는다. 그 상태에서도 길이 남는지 보려고 만든다.
     */
    private suspend fun cut(x: Phone, y: Phone) {
        for ((p, q) in listOf(x to y, y to x)) p.restart(offline = { db ->
            val who = "(SELECT id FROM room_member WHERE name = '${q.name.uppercase()}')"
            for (table in listOf("session", "received", "room_known")) {
                db.run("DELETE FROM $table WHERE ${if (table == "room_known") "connection" else "contact"} IN (SELECT id FROM contact WHERE room_member IN $who)")
            }
            db.run("DELETE FROM contact WHERE room_member IN $who")
            db.run("DELETE FROM invite WHERE room_member IN $who")
        })
        // 둘이 같은 때에 돌아온다. 접속하면서 저마다 할 일을 한다.
        x.connect()
        y.connect()
    }

    private fun inviterContactGone(newcomerMakes: Boolean, newcomerRemoves: Boolean) = runBlocking {
        joined(newcomerMakes)
        if (newcomerRemoves) d.engine.removeContact(d.id("b")) else b.engine.removeContact(b.id("d"))
        cut(b, d)
        settle(8)
        if (newcomerMakes && newcomerRemoves) {
            // d는 1대1 대화가 없으므로 기다리지 않고, 번호가 크니 곧바로 초대를 만들어 방의 다른 사람에게 맡긴다.
            whole(listOf(a, b, c, d, e))
            return@runBlocking
        }
        // 1대1 대화로 초대가 오기를 7일 기다린다. 그동안은 따로 만들지 않는다.
        repeat(6) { pass(1, TimeUnit.DAYS) }
        assertEquals(3L, b.links())
        assertEquals(3L, d.links())
        pass(1, TimeUnit.DAYS)
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        whole(listOf(a, b, c, d, e))
    }

    @Test
    @DisplayName("들어온 사람이 들인 사람을 연락처에서 지웠고 번호가 더 크면, 곧바로 방의 다른 사람을 거쳐 다시 연결한다")
    fun newcomerRemovedMakes() = inviterContactGone(newcomerMakes = true, newcomerRemoves = true)

    @Test
    @DisplayName("들어온 사람이 들인 사람을 연락처에서 지웠고 번호가 더 작으면, 들인 사람이 7일 뒤 방의 다른 사람을 거쳐 다시 연결한다")
    fun newcomerRemovedWaits() = inviterContactGone(newcomerMakes = false, newcomerRemoves = true)

    @Test
    @DisplayName("들인 사람이 들어온 사람을 연락처에서 지웠고 들어온 사람의 번호가 더 크면, 7일 뒤 같은 초대를 방의 다른 사람에게도 맡겨 연결한다")
    fun inviterRemovedNewcomerMakes() = inviterContactGone(newcomerMakes = true, newcomerRemoves = false)

    @Test
    @DisplayName("들인 사람이 들어온 사람을 연락처에서 지웠고 번호가 더 크면, 7일 뒤 초대를 만들고 들어온 사람은 제 초대를 걸어 둔 채로도 그것을 받는다")
    fun inviterRemovedMakes() = inviterContactGone(newcomerMakes = false, newcomerRemoves = false)

    @RepeatedTest(3)
    @DisplayName("7일 뒤 두 길이 겹쳐 서로의 초대로 동시에 연결하게 돼도 연결은 하나만 남는다")
    fun bothPaths() = runBlocking {
        joined(false)
        pass(7, TimeUnit.DAYS)
        pass(10, TimeUnit.MINUTES)
        cut(b, d)
        // d는 1대1 대화로 초대를 다시 보내고, 번호가 큰 b는 같은 때에 방의 다른 사람에게 초대를 맡긴다.
        assertEquals(listOf("OFFERED"), d.states("B"))
        assertEquals(true, "OFFERED" in b.states("D"), "b가 따로 만들지 않았다: ${b.states("D")}")
        settle(8)
        pass(10, TimeUnit.MINUTES)
        whole(listOf(a, b, c, d, e))
        val room = d.count("SELECT max(id) FROM room")
        d.engine.openRoom(room)
        d.engine.sendToRoom(room, "겹친 뒤의 글")
        settle()
        assertEquals(1, b.roomMessages.count { it.text == "겹친 뒤의 글" })
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @RepeatedTest(3)
    @DisplayName("이어 만든 방에서는 들인 사람과의 짝도 보통 짝이다. 한쪽이 예전 방을 지우고 다른 쪽이 연락처를 지웠어도 한 시간 뒤 다시 연결한다")
    fun inviterPairAfterMove() = runBlocking {
        joined(null)
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle()
        for (p in listOf(a, b, c, d, e)) assertEquals(1L, p.moved(), "${p.name}: 새 방으로 옮기지 않았다")
        d.engine.leaveRoom(d.count("SELECT min(id) FROM room"))
        assertEquals(1L, d.count("SELECT count(*) FROM room"))
        b.engine.removeContact(b.id("d"))
        cut(b, d)
        settle(8)
        assertEquals(3L, d.links())
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        whole(listOf(a, b, c, d, e))
    }

    /** [from]이 연락처 [to]에게 1대1 대화로 "이 초대로 다시 연결해 달라"고 보낸다. 고친 앱이 마음대로 보내는 것을 흉내 낸다. */
    private suspend fun retryNote(from: Phone, to: Phone, time: Long, fill: Int) {
        val contact = from.id(to.name)
        from.hack { db ->
            val room = db.query("SELECT number FROM room ORDER BY id LIMIT 1") { it.blob(0) }.single()
            // 7은 방의 쪽지 가운데 "다시 연결해 달라", 12는 방의 쪽지라는 종류다.
            val plain = ByteWriter().u8(7).raw(room).raw(ByteArray(32) { fill.toByte() }).i64(time).done()
            db.run("INSERT INTO note(id, contact, kind, plain) VALUES(randomblob(16), ?, ?, ?)", contact, 12L, plain)
        }
        repeat(2) { listOf(from, to).forEach { it.engine.sync() } }
    }

    @Test
    @DisplayName("다시 온 초대는 내가 들인 지금의 참여자가 보낸 것만, 하루에 한 번만, 더 나중 것만 받는다")
    fun retryChecked() = runBlocking {
        listOf(a, b).forEach { it.connect() }
        offline += listOf(c, d, e, f)
        link(a, b)
        ra = a.engine.createRoom("모임", "A", true)
        a.engine.inviteToRoom(ra, a.id("b"))
        b.engine.sync()
        b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        b.engine.sync()
        a.engine.sync()
        assertEquals(listOf("GREETED"), a.states("B"))
        lose(toHost(b.secrets("A").single()))
        fun held() = a.secrets("B").single()[0].toInt()
        val t = world.now
        // 인사만 보낸 줄을 더 나중 것으로 바꾼다.
        retryNote(b, a, t + 1, 11)
        assertEquals(11, held())
        assertEquals(0L, a.count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL"), "반쯤 만든 연결이 남았다")
        // 같은 날에 또 오면 받지 않는다.
        retryNote(b, a, t + 2, 12)
        assertEquals(11, held())
        // 하루 뒤에는 받는다. 소개만 받은 줄도 바꾼다.
        pass(25, TimeUnit.HOURS)
        retryNote(b, a, t + 3, 13)
        assertEquals(13, held())
        // 더 일찍 만든 것으로는 바꾸지 않는다.
        pass(25, TimeUnit.HOURS)
        retryNote(b, a, t, 14)
        assertEquals(13, held())
        // 내보낸 사람이 보낸 것은 받지 않는다.
        a.engine.removeFromRoom(ra, a.engine.rooms().single().members.single { it.name == "B" }.id)
        pass(25, TimeUnit.HOURS)
        retryNote(b, a, t + 10, 16)
        assertEquals(0L, a.count("SELECT count(*) FROM invite WHERE substr(hex(secret), 1, 2) = '10'"))
    }

    @Test
    @DisplayName("내가 들이지 않은 참여자가 1대1 대화로 보낸 초대는 받지 않는다. 그 짝은 방의 다른 사람을 거쳐 연결한다")
    fun retryFromOther() = runBlocking {
        listOf(a, b, c).forEach { it.connect() }
        offline += listOf(d, e, f)
        for (p in listOf(b, c)) link(a, p)
        link(b, c)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, b)
        admit(a, ra, c)
        whole(listOf(a, b, c))
        // b와 c는 둘 다 a가 들였다. 둘의 연결이 없어진 뒤 c가 b에게 1대1 대화로 초대를 보낸다.
        cut(b, c)
        retryNote(c, b, world.now, 21)
        assertEquals(0L, b.count("SELECT count(*) FROM invite WHERE substr(hex(secret), 1, 2) = '15'"), "들이지 않은 사람이 보낸 초대를 받았다")
        settle(8)
        whole(listOf(a, b, c))
    }

    @RepeatedTest(2)
    @DisplayName("초대한 쪽의 키가 서버에서 사라져 소개만 받은 채로 있어도, 7일 뒤 새 초대가 오면 바로 바꿔 연결한다")
    fun waitingReplaced() = runBlocking {
        seed(true)
        val guestBox = Id(HKDF.deriveSecrets(d.secrets("C").single(), "mailbox-invite-v1".toByteArray(), 128).copyOfRange(0, 32))
        assertEquals(true, lose(guestBox).isNotEmpty())
        // c는 하루 뒤에 돌아온다. c의 줄은 d의 초대보다 하루 늦게 끝난다.
        pass(1, TimeUnit.DAYS)
        c.back()
        settle()
        assertEquals(listOf("WAITING"), c.states("D"))
        val old = c.secrets("D").single()
        repeat(5) { pass(1, TimeUnit.DAYS) }
        assertEquals(true, c.secrets("D").single().contentEquals(old))
        assertEquals(3L, c.links())
        // 7일째에 d가 새 초대를 만든다. c의 예전 줄이 아직 살아 있지만 새것으로 바꾼다.
        pass(1, TimeUnit.DAYS)
        repeat(2) { pass(70, TimeUnit.MINUTES) }
        whole(listOf(a, b, c, d, e))
    }

    @Test
    @DisplayName("새 방에 없던 사람을 8일 안에 새 방에 다시 들여도, 닫힌 방에 남은 줄과 새 방의 줄은 섞이지 않는다")
    fun readdedAfterClose() = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, e)) link(a, p)
        link(b, d)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(a, ra, b)
        admit(a, ra, c)
        admit(a, ra, e)
        a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
        settle()
        offline += f
        b.engine.inviteToRoom(rb, b.id("d"))
        d.engine.sync()
        d.engine.acceptRoomInvite(d.engine.roomInvites().single().id, "방", "D")
        // b는 d를 들이는 기록을 쓰고 아무에게도 보내기 전에 꺼졌다. 방장은 모르고 넘긴다. 새 방에 d는 없다.
        b.onStep = { if (it == Step.ROOM_NOTE_APPLIED) throw Killed(it) }
        try {
            b.engine.sync()
            throw AssertionError("꺼지지 않았다")
        } catch (_: Killed) {
        }
        b.onStep = {}
        b.restart()
        offline += b
        d.leave()
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle()
        b.back()
        settle()
        assertEquals(1L, b.moved())
        // b는 닫힌 방에서 d의 초대에 인사를 보냈고, 그 인사는 서버에서 사라졌다. 닫힌 방에 인사만 보낸 줄이 남는다.
        val closed = "SELECT secret FROM invite WHERE state = 'GREETED' AND room = (SELECT min(id) FROM room)"
        val old = b.rows(closed) { it.blob(0) }.single()
        assertEquals(true, lose(toHost(old)).isNotEmpty())
        d.back()
        settle()
        // b가 d를 새 방에 다시 초대한다.
        b.engine.inviteToRoom(b.count("SELECT max(id) FROM room"), b.id("d"))
        d.engine.sync()
        d.engine.acceptRoomInvite(d.engine.roomInvites().single().id, "새 방", "D")
        settle(8)
        repeat(2) { pass(70, TimeUnit.MINUTES) }
        val linked = "SELECT count(*) FROM contact WHERE mailbox IS NOT NULL AND room_member IN (SELECT id FROM room_member WHERE room = (SELECT max(id) FROM room))"
        for (p in listOf(a, b, c, d, e)) assertEquals(4L, p.count(linked), "${p.name}: 새 방에서 연결되지 않은 사람이 남았다")
        // 닫힌 방의 줄은 새 방의 초대로 바뀌지 않고 그대로다.
        assertEquals(true, b.rows(closed) { it.blob(0) }.single().contentEquals(old), "닫힌 방의 줄이 바뀌었다")
        assertEquals(0L, b.count("SELECT count(*) FROM invite WHERE state IN ('OFFERED', 'WAITING', 'GREETED') AND room = (SELECT max(id) FROM room)"))
        // d는 예전 방이 닫힌 것을 모른다. 7일째에 예전 방의 초대를 1대1 대화로 다시 보내고, b는 닫힌 방에서 그것으로 연결해 닫힌 것을 알린다.
        // 새 방의 d는 번호가 다른 사람이라 그 연결과 섞이지 않는다.
        repeat(9) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, b.count("SELECT count(*) FROM invite WHERE state != 'DONE' AND room = (SELECT min(id) FROM room)"))
        assertEquals(true, d.engine.rooms().single { it.id == d.count("SELECT min(id) FROM room") }.closed, "예전 방이 닫힌 것을 알리지 못했다")
        for (p in listOf(a, b, c, d, e)) assertEquals(4L, p.count(linked), "${p.name}: 새 방의 연결이 끊겼다")
        // 그 연결은 받은 때부터 7일 뒤에 지운다. 새 방의 연결은 그대로다.
        repeat(7) { pass(1, TimeUnit.DAYS) }
        assertEquals(4L, b.count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL"))
        assertEquals(4L, d.count("SELECT count(*) FROM contact WHERE room_member IS NOT NULL"))
        assertEquals(0L, d.count("SELECT count(*) FROM invite WHERE state != 'DONE' AND room_member IS NOT NULL"))
        for (p in listOf(a, b, c, d, e)) assertEquals(4L, p.count(linked), "${p.name}: 새 방의 연결이 끊겼다")
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    @RepeatedTest(8)
    @DisplayName("내보낸 사람을 같은 방에 다시 들이면 번호가 새것이어도 모두와 연결된다")
    fun readmitted() = runBlocking {
        phones.forEach { it.connect() }
        offline += listOf(d, f)
        for (p in listOf(b, c, e)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, b)
        admit(a, ra, e)
        val rc = admit(a, ra, c)
        settle()
        a.engine.removeFromRoom(ra, a.engine.rooms().single().members.single { it.name == "C" }.id)
        settle()
        c.engine.leaveRoom(rc)
        settle()
        admit(a, ra, c)
        settle(8)
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        assertEquals(3L, c.links(), "다시 들어온 사람이 모두와 연결되지 않았다")
        val again = "SELECT count(*) FROM contact WHERE mailbox IS NOT NULL AND room_member = (SELECT max(id) FROM room_member WHERE name = 'C')"
        for (p in listOf(a, b, e)) assertEquals(1L, p.count(again), "${p.name}: 다시 들어온 사람과 연결되지 않았다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    // 들인 사람과 연결되기 전에 방이 닫힌 새 사람

    @RepeatedTest(2)
    @DisplayName("첫 인사가 사라진 채로 방이 이어져도, 들어온 사람이 7일 뒤 다시 보낸 초대로 새 방에서 들인 사람과 연결되고 나머지와도 연결된다")
    fun strandedOnRoster() = runBlocking {
        listOf(a, b, c).forEach { it.connect() }
        offline += listOf(d, e, f)
        for (p in listOf(b, c)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, c)
        a.engine.inviteToRoom(ra, a.id("b"))
        b.engine.sync()
        b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        b.engine.sync()
        a.engine.sync()
        assertEquals(listOf("GREETED"), a.states("B"))
        lose(toHost(b.secrets("A").single()))
        repeat(3) { listOf(a, c).forEach { it.engine.sync() } }
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "C" }.id, false)
        settle(8)
        // b는 새 방의 명단에 있지만 기록을 받은 적이 없어 방이 닫힌 것을 모른다.
        assertEquals(0L, b.moved())
        assertEquals(false, b.engine.rooms().single().noOne)
        repeat(6) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, b.links())
        assertEquals(true, b.engine.rooms().single().noOne, "아무와도 연결되지 않은 것이 보이지 않는다")
        // 7일째에 b의 초대가 끝나고, b가 예전 방 번호로 초대를 다시 보낸다. a는 새 방에서 그것으로 연결한다.
        pass(1, TimeUnit.DAYS)
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        assertEquals(1L, b.moved(), "새 방으로 옮기지 않았다")
        whole(listOf(a, b, c))
        assertEquals(false, b.engine.rooms().any { it.noOne })
        val room = b.count("SELECT max(id) FROM room")
        b.engine.openRoom(room)
        b.engine.sendToRoom(room, "뒤늦게 온 사람의 글")
        settle()
        for (p in listOf(a, c)) assertEquals(1, p.roomMessages.count { it.text == "뒤늦게 온 사람의 글" })
    }

    @Test
    @DisplayName("새 방의 명단에 없는 사람이 닫힌 지 10일 뒤에 초대를 다시 보내도, 닫힌 방에서 연결해 닫힌 것을 알리고 7일 뒤 그 연결을 지운다")
    fun strandedNotOnRoster() = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, e)) link(a, p)
        link(b, d)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(a, ra, b)
        admit(a, ra, c)
        admit(a, ra, e)
        a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
        settle()
        offline += f
        b.engine.inviteToRoom(rb, b.id("d"))
        d.engine.sync()
        d.engine.acceptRoomInvite(d.engine.roomInvites().single().id, "방", "D")
        // b는 d를 들이는 기록을 쓰고 아무에게도 보내기 전에 꺼졌다. 방장은 모르고 넘긴다. 새 방에 d는 없다.
        b.onStep = { if (it == Step.ROOM_NOTE_APPLIED) throw Killed(it) }
        try {
            b.engine.sync()
            throw AssertionError("꺼지지 않았다")
        } catch (_: Killed) {
        }
        b.onStep = {}
        b.restart()
        offline += b
        d.leave()
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle()
        b.back()
        settle()
        assertEquals(1L, b.moved())
        // b가 닫힌 방에서 보낸 인사는 서버에서 사라졌다. d는 10일 뒤에 돌아온다.
        lose(toHost(b.rows("SELECT secret FROM invite WHERE state = 'GREETED'") { it.blob(0) }.single()))
        repeat(10) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, b.count("SELECT count(*) FROM invite WHERE state != 'DONE' AND room_member IS NOT NULL"), "닫힌 방의 줄이 8일 뒤에도 남았다")
        d.back()
        settle(8)
        pass(10, TimeUnit.MINUTES)
        val old = "(SELECT id FROM room_member WHERE name = 'D')"
        assertEquals(1L, b.count("SELECT count(*) FROM contact WHERE mailbox IS NOT NULL AND room_member IN $old"), "닫힌 방에서 연결하지 않았다")
        assertEquals(true, d.engine.rooms().single().closed, "방이 닫힌 것을 알리지 못했다")
        assertEquals(null, d.engine.rooms().single().next)
        // 받은 때부터 7일이 지나면 다른 닫힌 방의 연결처럼 지운다. d도 더는 초대를 보내지 않는다.
        repeat(8) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, b.count("SELECT count(*) FROM contact WHERE room_member IN $old"))
        assertEquals(0L, b.count("SELECT count(*) FROM invite WHERE state != 'DONE' AND room_member IN $old"))
        assertEquals(0L, d.count("SELECT count(*) FROM invite WHERE state != 'DONE' AND room_member IS NOT NULL"))
        assertEquals(3L, b.links())
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    @RepeatedTest(2)
    @DisplayName("한 번 이어진 방에 바로 들어온 사람도 그다음 방에서는 옮겨 왔다고 알린 뒤에야 소개를 받는다")
    fun movedTwiceNewcomer() = runBlocking {
        while (true) {
            listOf(a, b, c, e, f).forEach { it.connect() }
            offline += d
            for (p in listOf(b, c, e)) link(a, p)
            link(b, f)
            ra = a.engine.createRoom("모임", "A", true)
            rb = admit(a, ra, b)
            admit(a, ra, e)
            a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
            settle()
            a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
            settle()
            // f는 한 번 이어진 방에 바로 들어왔다. 이 방에서는 첫 명단에 없는 사람이다.
            admit(b, b.count("SELECT max(id) FROM room"), f)
            settle()
            assertEquals(3L, f.links())
            // f가 꺼져 있는 동안 방이 한 번 더 이어지고, 새 방장 a가 c를 들인다. f는 이 방의 첫 명단에 있다.
            f.leave()
            val second = e.count("SELECT max(id) FROM room")
            e.engine.handOverRoom(second, e.count("SELECT id FROM room_member WHERE room = $second AND name = 'A'"), false)
            settle()
            for (p in listOf(a, b, e)) assertEquals(2L, p.moved(), "${p.name}: 두 번째 방으로 옮기지 않았다")
            admit(a, a.count("SELECT max(id) FROM room"), c)
            if (bigger(c, f)) break
            reset()
        }
        // c가 f에게 줄 초대를 만들어 맡겼다. f가 옮겨 왔다고 알리기 전에는 아무도 그것을 f에게 보내지 않는다.
        repeat(2) { pass(70, TimeUnit.MINUTES) }
        assertEquals(listOf("OFFERED"), c.states("F"))
        assertEquals(true, listOf(a, b, e).sumOf { it.held() } > 0, "옮기지 않은 사람에게 소개를 보냈다")
        f.back()
        settle(8)
        pass(10, TimeUnit.MINUTES)
        assertEquals(1L, f.moved())
        whole(listOf(a, b, c, e, f))
    }

    // 닫힌 방에 남았다가 새 방에서 사라진 사람에게 알리기

    private fun Phone.top(): Long = count("SELECT max(id) FROM room")
    private suspend fun Phone.room(id: Long) = engine.rooms().single { it.id == id }
    private suspend fun Phone.who(room: Long, name: String): Long = room(room).members.single { it.name == name }.id

    /**
     * a가 c를 들이고 b도 들였지만 b와의 첫 인사는 서버에서 사라졌다. 그 뒤 a가 c에게 방을 넘겨 방이 이어졌다.
     * b는 새 방의 명단에 있지만 기록을 받은 적이 없어 아무것도 모른다. [leaving]이면 a는 새 방에 들어가지 않는다.
     */
    private suspend fun strand(leaving: Boolean = false) {
        listOf(a, b, c).forEach { it.connect() }
        offline += listOf(d, e, f)
        for (p in listOf(b, c)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, c)
        a.engine.inviteToRoom(ra, a.id("b"))
        b.engine.sync()
        b.engine.acceptRoomInvite(b.engine.roomInvites().single().id, "방", "B")
        b.engine.sync()
        a.engine.sync()
        assertEquals(listOf("GREETED"), a.states("B"))
        lose(toHost(b.secrets("A").single()))
        repeat(3) { listOf(a, c).forEach { it.engine.sync() } }
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "C" }.id, leaving)
        settle(8)
        assertEquals(0L, b.moved())
    }

    /** b의 초대가 7일째에 끝나 b가 다시 보내고, 그 뒤 몇 시간이 지난다. */
    private suspend fun resent() {
        repeat(7) { pass(1, TimeUnit.DAYS) }
        repeat(3) { pass(70, TimeUnit.MINUTES) }
    }

    private val toB = "SELECT count(*) FROM contact WHERE room_member IN (SELECT id FROM room_member WHERE name = 'B')"

    @RepeatedTest(3)
    @DisplayName("새 방에서 내보내진 것을 모르던 사람이 초대를 다시 보내면, 자기를 뺀 기록과 그 앞 기록만 받아 내보내진 것으로 보인다. 알린 뒤에는 더 받지 않는다")
    fun kickedInNew() = runBlocking {
        strand()
        val nr = c.top()
        c.engine.removeFromRoom(nr, c.who(nr, "B"))
        settle()
        // 내보낸 뒤에 d가 들어오고 부방장이 된다. b는 이것을 받으면 안 된다.
        offline -= d
        d.connect()
        link(c, d)
        admit(c, nr, d)
        c.engine.setVice(nr, c.who(nr, "D"), true)
        settle()
        c.engine.openRoom(nr)
        c.engine.sendToRoom(nr, "내보낸 뒤의 글")
        settle()
        repeat(6) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, b.moved())
        pass(1, TimeUnit.DAYS)
        repeat(3) { pass(70, TimeUnit.MINUTES) }
        assertEquals(1L, b.moved(), "새 방으로 옮기지 않았다")
        assertEquals(false, b.room(b.top()).joined, "내보내진 것으로 보이지 않는다")
        assertEquals(false, b.room(b.top()).waiting, "내보내진 방이 들어가는 중으로 나온다")
        // b가 새 방에 대해 받은 것은 뺀 기록과 그 앞 기록뿐이다. 뒤의 기록, 뒤에 들어온 사람의 명함, 글은 없다.
        val records = "SELECT count(*) FROM room_record WHERE room = (SELECT max(id) FROM room)"
        assertEquals(true, b.count(records) < a.count(records), "뒤의 기록까지 받았다")
        assertEquals(0L, b.count("SELECT count(*) FROM room_member WHERE name = 'D'"), "뒤에 들어온 사람의 명함을 받았다")
        assertEquals(0, b.roomMessages.count { it.text == "내보낸 뒤의 글" })
        // b가 새 방에 쓰려 해도 아무에게도 가지 않는다.
        try {
            b.engine.openRoom(b.top())
            b.engine.sendToRoom(b.top(), "내보내진 사람의 글")
        } catch (_: Exception) {
        }
        settle()
        for (p in listOf(a, c, d)) assertEquals(0, p.roomMessages.count { it.text == "내보내진 사람의 글" })
        // a는 그 연결을 받은 때부터 7일 동안 둔다. 다 알렸으므로 그사이 다시 온 초대는 받지 않는다.
        pass(2, TimeUnit.DAYS)
        assertEquals(1L, a.count(toB), "알리자마자 연결을 지웠다")
        retryNote(b, a, world.now, 0x21)
        assertEquals(0L, a.count("SELECT count(*) FROM invite WHERE substr(hex(secret), 1, 2) = '21'"), "다 알린 뒤에 다시 온 초대를 받았다")
        repeat(6) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, a.count(toB), "7일 뒤에도 연결이 남았다")
        assertEquals(0L, a.count("SELECT count(*) FROM invite WHERE state != 'DONE' AND room_member IN (SELECT id FROM room_member WHERE name = 'B')"))
        retryNote(b, a, world.now, 0x22)
        assertEquals(0L, a.count("SELECT count(*) FROM invite WHERE substr(hex(secret), 1, 2) = '22'"), "연결을 지운 뒤에 다시 온 초대를 받았다")
        assertEquals(0L, a.count(toB))
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    @RepeatedTest(2)
    @DisplayName("부방장이 내보낸 경우에도 뺀 기록과 그 앞 기록만으로 내보내진 것으로 보인다")
    fun kickedByVice() = runBlocking {
        strand()
        val nr = c.top()
        c.engine.setVice(nr, c.who(nr, "A"), true)
        settle()
        a.engine.removeFromRoom(a.top(), a.who(a.top(), "B"))
        settle()
        c.engine.setViceLimit(nr, 2)
        settle()
        resent()
        assertEquals(1L, b.moved(), "새 방으로 옮기지 않았다")
        assertEquals(false, b.room(b.top()).joined, "내보내진 것으로 보이지 않는다")
        assertEquals(false, b.room(b.top()).waiting, "내보내진 방이 들어가는 중으로 나온다")
        val records = "SELECT count(*) FROM room_record WHERE room = (SELECT max(id) FROM room)"
        assertEquals(true, b.count(records) < a.count(records), "뒤의 기록까지 받았다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("꺼져 있던 사람을 내보낸 뒤에 쓴 기록과 그 뒤에 들어온 사람의 명함은 그 사람에게 가지 않는다")
    fun kickedGetsNoMore() = runBlocking {
        listOf(a, b, c, d).forEach { it.connect() }
        offline += listOf(e, f)
        for (p in listOf(b, c, d)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, b)
        admit(a, ra, c)
        whole(listOf(a, b, c))
        b.leave()
        a.engine.removeFromRoom(ra, a.who(ra, "B"))
        settle()
        admit(a, ra, d)
        a.engine.setVice(ra, a.who(ra, "D"), true)
        settle()
        b.back()
        settle(8)
        assertEquals(false, b.engine.rooms().single().joined, "내보내진 것으로 보이지 않는다")
        assertEquals(0L, b.count("SELECT count(*) FROM room_member WHERE name = 'D'"), "뒤에 들어온 사람의 명함을 받았다")
        assertEquals(true, b.count("SELECT count(*) FROM room_record") < a.count("SELECT count(*) FROM room_record"), "뒤의 기록까지 받았다")
        // 다 보냈으면 연결을 지운다. 보통의 내보내기는 지금처럼 바로다.
        assertEquals(0L, a.count(toB))
        pass(1, TimeUnit.DAYS)
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("오래 쉬다 돌아와 하루 동안 방을 옮기지 않는 사람에게도, 옮겨 왔다고 알린 뒤에 뺀 기록이 가서 내보내진 것으로 보인다")
    fun kickedWhileDeferred() = runBlocking {
        strand()
        val nr = c.top()
        c.engine.removeFromRoom(nr, c.who(nr, "B"))
        settle()
        b.leave()
        repeat(8) { pass(1, TimeUnit.DAYS) }
        b.returned()
        settle(8)
        pass(70, TimeUnit.MINUTES)
        // a와 연결돼 예전 방의 기록과 닫기는 받았지만 하루 동안은 옮기지 않는다. 새 방의 기록은 아직 오지 않았다.
        assertEquals(1L, b.links())
        assertEquals(0L, b.moved())
        assertEquals(true, b.engine.rooms().single().closed)
        pass(1, TimeUnit.DAYS)
        repeat(2) { pass(70, TimeUnit.MINUTES) }
        assertEquals(1L, b.moved(), "새 방으로 옮기지 않았다")
        assertEquals(false, b.room(b.top()).joined, "내보내진 것으로 보이지 않는다")
        assertEquals(false, b.room(b.top()).waiting, "내보내진 방이 들어가는 중으로 나온다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @RepeatedTest(2)
    @DisplayName("내보내진 방이 또 이어져 들인 사람이 그 방을 떠났어도 내보내진 것으로 보인다")
    fun kickedThenContinued() = runBlocking {
        strand()
        val nr = c.top()
        c.engine.removeFromRoom(nr, c.who(nr, "B"))
        settle()
        c.engine.handOverRoom(nr, c.who(nr, "A"), false)
        settle(8)
        assertEquals(2L, a.moved())
        resent()
        assertEquals(1L, b.moved(), "내보내진 방으로 옮기지 않았다")
        assertEquals(false, b.room(b.top()).joined, "내보내진 것으로 보이지 않는다")
        assertEquals(false, b.room(b.top()).waiting, "내보내진 방이 들어가는 중으로 나온다")
        // 그 뒤의 방은 b와 상관없다.
        assertEquals(2L, b.count("SELECT count(*) FROM room"))
        repeat(8) { pass(1, TimeUnit.DAYS) }
        assertEquals(0L, a.count(toB))
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @RepeatedTest(2)
    @DisplayName("두 번 이어진 방의 둘째 방에서 내보내졌으면 거기까지 옮겨 가서 내보내진 것으로 보인다")
    fun kickedInSecond() = runBlocking {
        strand()
        val nr = c.top()
        c.engine.handOverRoom(nr, c.who(nr, "A"), false)
        settle(8)
        assertEquals(2L, a.moved())
        a.engine.removeFromRoom(a.top(), a.who(a.top(), "B"))
        settle()
        resent()
        assertEquals(2L, b.moved(), "둘째 방까지 옮기지 않았다")
        assertEquals(false, b.room(b.top()).joined, "내보내진 것으로 보이지 않는다")
        assertEquals(false, b.room(b.top()).waiting, "내보내진 방이 들어가는 중으로 나온다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("새 방이 없어졌으면 그 방 앞으로 연결해 없어진 것을 알린다")
    fun dissolvedNew() = runBlocking {
        strand()
        c.engine.dissolveRoom(c.top())
        settle()
        resent()
        assertEquals(1L, b.moved(), "새 방으로 옮기지 않았다")
        assertEquals(true, b.room(b.top()).dissolved, "방이 없어진 것으로 보이지 않는다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("들인 사람이 새 방에 가지 않았으면 알릴 사람이 없다. 들어온 사람은 하루 뒤 아무와도 연결되지 않았다는 안내를 본다")
    fun inviterNotInNew() = runBlocking {
        strand(leaving = true)
        resent()
        assertEquals(0L, b.links())
        assertEquals(true, b.engine.rooms().single().noOne, "아무와도 연결되지 않은 것이 보이지 않는다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("이어 만든 방으로 옮겨 온 지 하루가 지났는데 연결된 사람이 없으면 방에 그렇게 보인다")
    fun cutOffShown() = runBlocking {
        joined(null)
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "E" }.id, false)
        settle()
        assertEquals(1L, d.moved())
        pass(25, TimeUnit.HOURS)
        assertEquals(false, d.room(d.top()).cutOff)
        // d의 폰에서 방의 연결이 모두 없어졌다고 친다. 다른 사람들은 d와 연결돼 있다고 알아 새로 만들지 않는다.
        d.hack { db ->
            db.run("DELETE FROM session WHERE contact IN (SELECT id FROM contact WHERE room_member IS NOT NULL)")
            db.run("DELETE FROM contact WHERE room_member IS NOT NULL")
        }
        assertEquals(true, d.room(d.top()).cutOff, "아무와도 연결되지 않은 것이 보이지 않는다")
        assertEquals(false, d.room(d.count("SELECT min(id) FROM room")).cutOff, "닫힌 방에 안내를 띄웠다")
        for (p in listOf(a, b, c, e)) assertEquals(false, p.room(p.top()).cutOff)
    }

    @Test
    @DisplayName("사라진 사람이 옮겨 왔다고 끝내 알리지 않으면 다시 온 초대는 세 번까지만 받는다")
    fun partedThreeTimes() = runBlocking {
        strand()
        val nr = c.top()
        c.engine.removeFromRoom(nr, c.who(nr, "B"))
        settle()
        // 고친 앱: b가 날마다 없는 초대를 보낸다. 연결되지 않으므로 알릴 수 없다.
        fun held() = a.rows("SELECT hex(substr(secret, 1, 1)) FROM invite WHERE state = 'WAITING'") { it.text(0) }
        for (n in 1..5) {
            retryNote(b, a, world.now, 0x30 + n)
            assertEquals(listOf("3" + minOf(n, 3)), held(), "${n}번째")
            pass(25, TimeUnit.HOURS)
        }
        // 마지막으로 받은 때부터 7일 뒤에 줄을 지운다. 그 뒤에도 받지 않는다.
        repeat(8) { pass(1, TimeUnit.DAYS) }
        assertEquals(emptyList<String>(), held())
        retryNote(b, a, world.now, 0x39)
        assertEquals(emptyList<String>(), held())
    }

    @RepeatedTest(3)
    @DisplayName("모두와 연결돼 있던 사람이 꺼져 있는 사이 방이 이어지고 새 방에서 내보내지면, 돌아와서 내보내진 것으로 본다")
    fun offlineKicked() = runBlocking {
        listOf(a, b, c, e).forEach { it.connect() }
        offline += listOf(d, f)
        for (p in listOf(b, c, e)) link(a, p)
        ra = a.engine.createRoom("모임", "A", true)
        admit(a, ra, b)
        admit(a, ra, c)
        admit(a, ra, e)
        settle()
        b.leave()
        a.engine.handOverRoom(ra, a.engine.rooms().single().members.single { it.name == "C" }.id, false)
        settle(8)
        c.engine.removeFromRoom(c.top(), c.who(c.top(), "B"))
        settle(8)
        pass(1, TimeUnit.DAYS)
        b.back()
        settle(8)
        pass(70, TimeUnit.MINUTES)
        assertEquals(1L, b.moved(), "새 방으로 옮기지 않았다")
        assertEquals(false, b.room(b.top()).joined, "내보내진 것으로 보이지 않는다")
        assertEquals(false, b.room(b.top()).waiting, "내보내진 방이 들어가는 중으로 나온다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @RepeatedTest(3)
    @DisplayName("꺼져 있던 부방장이 들인 사람은, 그사이 부방장이 내려져 들임이 인정되지 않으면 방에 없는 것으로 본다")
    fun demotedAdd() = runBlocking {
        listOf(a, b, c, d).forEach { it.connect() }
        offline += listOf(e, f)
        for (p in listOf(b, c)) link(a, p)
        link(b, d)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(a, ra, b)
        admit(a, ra, c)
        a.engine.setVice(ra, a.who(ra, "B"), true)
        settle()
        // a와 c가 꺼져 있는 동안 b가 d를 들인다. a는 그것을 보기 전에 b를 내린다.
        b.engine.inviteToRoom(rb, b.id("d"))
        a.leave()
        c.leave()
        d.engine.sync()
        d.engine.acceptRoomInvite(d.engine.roomInvites().single().id, "방", "D")
        repeat(3) {
            d.engine.sync()
            b.engine.sync()
        }
        assertEquals(true, d.engine.rooms().single().joined)
        a.engine.setVice(ra, a.who(ra, "B"), false)
        a.back()
        c.back()
        settle(8)
        repeat(3) { pass(1, TimeUnit.DAYS) }
        assertEquals(false, d.engine.rooms().single().joined, "방에 없는 것으로 보이지 않는다")
        assertEquals(0, phones.sumOf { it.undecryptable })
    }
}
