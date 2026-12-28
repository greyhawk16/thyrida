package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Db
import mailbox.core.NotAllowed
import mailbox.core.Room
import mailbox.core.RoomEvent
import mailbox.core.RoomRole
import mailbox.core.Status
import mailbox.core.Step
import mailbox.core.group.Act
import mailbox.core.group.Kick
import mailbox.core.group.Line
import mailbox.core.group.Mute
import mailbox.core.group.MuteAll
import mailbox.core.group.Pen
import mailbox.core.group.RecordFormat
import mailbox.core.group.Rules
import mailbox.protocol.Id
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import java.util.concurrent.TimeUnit

/**
 * 방을 관리한다: 막기, 내보내기, 부방장, 나가기, 깨진 방.
 * "고친 앱"은 앱이 꺼진 동안 DB 파일을 직접 고쳐서 흉내 낸다. 기록을 지우거나, 앱이라면 쓰지 않았을 기록을 자기 키로 서명해 넣는다.
 */
class GroupManageTest {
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

    private suspend fun settle(rounds: Int = 6) = repeat(rounds) { phones.forEach { if (it.online) it.engine.sync() } }

    private val offline = HashSet<Phone>()
    private val Phone.online get() = this !in offline

    private suspend fun admit(guest: Phone): Long {
        a.engine.inviteToRoom(ra, a.id(guest.name))
        guest.engine.sync()
        val mine = guest.engine.acceptRoomInvite(guest.engine.roomInvites().single().id, "방", guest.name.uppercase())
        settle()
        return mine
    }

    private suspend fun Phone.room(id: Long): Room = engine.rooms().single { it.id == id }
    private suspend fun Phone.who(room: Long, name: String): Long = room(room).members.single { it.name == name }.id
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

    private suspend fun refused(body: suspend () -> Unit) {
        try {
            body()
        } catch (_: NotAllowed) {
            return
        }
        throw AssertionError("받아들여지지 않을 일을 했다")
    }

    /** 앱을 끄고 DB를 고친 뒤 다시 켠다. */
    private suspend fun Phone.hack(change: (Db) -> Unit) {
        restart(offline = change)
        connect()
    }

    /** 마지막으로 받은 기록을 지운다. 그 기록이 없던 때의 상태로 돌아간 앱이 된다. */
    private fun dropLastRecord(db: Db) = db.run("DELETE FROM room_record WHERE rowid = (SELECT max(rowid) FROM room_record)")

    /** 앱이라면 쓰지 않았을 기록을 내 키로 서명해 넣는다. 서명은 진짜다. */
    private fun forge(db: Db, act: (Map<String, Id>) -> Act) {
        val key = ECPrivateKey(db.query("SELECT my_key FROM room") { it.blob(0) }.single())
        val me = Id(key.getPublicKey().serialize())
        val room = db.query("SELECT id FROM room") { it.long(0) }.single()
        val records = db.query("SELECT wire FROM room_record") { RecordFormat.open(it.blob(0)) }
        val people = db.query("SELECT name, number FROM room_member") { it.text(0) to Id(it.blob(1)) }.toMap()
        val wire = Pen.write(key, me, records, Rules.resolve(records)!!, act(people))
        db.run("INSERT INTO room_record VALUES(?, ?, ?)", room, RecordFormat.open(wire).hash.bytes, wire)
        db.run("DELETE FROM room_known")
    }

    @Test
    @DisplayName("막힌 사람은 쓸 수 없고, 막은 기록을 지운 앱이 보낸 글은 다른 앱이 버린다. 풀면 다시 쓴다")
    fun mute() = started {
        a.engine.muteInRoom(ra, a.who(ra, "C"), true)
        settle()
        assertFalse(c.room(rc).canTalk)
        assertTrue(b.room(rb).members.single { it.name == "C" }.muted)
        assertTrue(b.room(rb).canTalk)
        refused { c.say(rc, "막힌 글") }
        // 이미 막힌 사람을 또 막는 기록은 쓰지 않는다.
        refused { a.engine.muteInRoom(ra, a.who(ra, "C"), true) }

        c.hack(::dropLastRecord)
        assertTrue(c.room(rc).canTalk)
        c.say(rc, "몰래 쓴 글")
        b.say(rb, "보통 글")
        settle()
        for ((p, r) in listOf(a to ra, b to rb, d to rd)) assertFalse(p.lines(r).any { "몰래" in it }, p.name)
        assertTrue(d.lines(rd).contains("B: 보통 글"))

        a.engine.muteInRoom(ra, a.who(ra, "C"), false)
        settle()
        // c는 지운 기록을 하루 한 번의 다시 받기로 채운다.
        world.now += TimeUnit.DAYS.toMillis(1) + 1
        settle()
        assertTrue(c.room(rc).canTalk)
        c.say(rc, "풀린 뒤")
        settle()
        assertTrue(b.lines(rb).contains("C: 풀린 뒤"))
    }

    @Test
    @DisplayName("전체 막기는 참여자만 막고, 따로 막은 사람은 전체를 풀어도 막혀 있다")
    fun muteAll() = started {
        a.engine.setVice(ra, a.who(ra, "B"), true)
        a.engine.muteInRoom(ra, a.who(ra, "D"), true)
        a.engine.muteRoom(ra, true)
        settle()
        assertTrue(c.room(rc).allMuted)
        assertEquals(listOf(true, true, false, false), listOf(a.room(ra), b.room(rb), c.room(rc), d.room(rd)).map { it.canTalk })
        b.say(rb, "부방장의 글")
        refused { c.say(rc, "참여자의 글") }
        b.engine.muteRoom(rb, false)
        settle()
        assertEquals(listOf(true, true, true, false), listOf(a.room(ra), b.room(rb), c.room(rc), d.room(rd)).map { it.canTalk })
        c.say(rc, "풀린 글")
        settle()
        assertEquals(listOf("B: 부방장의 글", "C: 풀린 글"), a.lines(ra).filter { ":" in it })
    }

    @Test
    @DisplayName("내보내면 모두가 그 사람에게 보내기를 멈추고 나감을 표시한다. 내보낸 기록을 지운 앱의 글은 버린다")
    fun kick() = started {
        val names = mapOf(b.who(rb, "D") to "D")
        b.say(rb, "앞 글")
        settle()
        a.engine.removeFromRoom(ra, a.who(ra, "D"))
        settle()
        assertFalse(d.room(rd).joined)
        assertFalse(d.room(rd).canTalk)
        refused { d.say(rd, "나간 뒤") }
        for ((p, r) in listOf(a to ra, b to rb, c to rc)) assertEquals(setOf("A", "B", "C") - p.name.uppercase(), p.room(r).members.map { it.name }.toSet())
        assertEquals("-D", b.lines(rb, names).last())
        // d에게는 이제 아무도 보내지 않는다.
        val before = d.roomMessages.size
        b.say(rb, "뒤 글")
        settle()
        assertEquals(before, d.roomMessages.size)
        assertFalse(d.lines(rd).any { "뒤 글" in it })
        assertTrue(d.lines(rd).contains("B: 앞 글"))

        d.hack(::dropLastRecord)
        if (d.room(rd).canTalk) d.say(rd, "몰래 쓴 글")
        settle()
        for ((p, r) in listOf(a to ra, b to rb, c to rc)) assertFalse(p.lines(r).any { "몰래" in it }, p.name)
    }

    @Test
    @DisplayName("부방장은 참여자를 막고 내보낸다. 방장과 다른 부방장은 건드리지 못하고, 참여자가 서명해 넣은 기록은 아무것도 바꾸지 못한다")
    fun vice() = started {
        refused { b.engine.muteInRoom(rb, b.who(rb, "C"), true) }
        a.engine.setVice(ra, a.who(ra, "B"), true)
        a.engine.setVice(ra, a.who(ra, "C"), true)
        settle()
        assertEquals(RoomRole.VICE, b.room(rb).role)
        assertTrue(b.room(rb).canInvite)
        assertEquals(RoomRole.VICE, d.room(rd).members.single { it.name == "B" }.role)
        refused { b.engine.removeFromRoom(rb, b.who(rb, "A")) }
        refused { b.engine.removeFromRoom(rb, b.who(rb, "C")) }
        refused { b.engine.muteInRoom(rb, b.who(rb, "C"), true) }
        refused { b.engine.setVice(rb, b.who(rb, "D"), true) }
        refused { b.engine.setViceLimit(rb, 5) }
        // 부방장 수의 한도: 지금 수보다 적게는 못 하고, 찬 뒤에는 더 올리지 못한다.
        refused { a.engine.setViceLimit(ra, 1) }
        a.engine.setViceLimit(ra, 2)
        refused { a.engine.setVice(ra, a.who(ra, "D"), true) }
        settle()
        assertEquals(2, c.room(rc).viceLimit)

        // 고친 앱: 참여자 d가 b를 내보내고 c를 막는 기록을 서명해 넣고, 부방장 b가 방장을 내보내는 기록을 넣는다.
        d.hack { db -> forge(db) { Kick(it.getValue("B")) } }
        d.hack { db -> forge(db) { Mute(it.getValue("C"), true) } }
        b.hack { db -> forge(db) { Kick(it.getValue("A")) } }
        settle()
        for ((p, r) in listOf(a to ra, c to rc)) {
            assertEquals(setOf("A", "B", "C", "D") - p.name.uppercase(), p.room(r).members.map { it.name }.toSet(), p.name)
            assertTrue(p.room(r).members.none { it.muted })
            assertFalse(p.room(r).broken)
        }
        c.say(rc, "그대로")
        settle()
        assertTrue(a.lines(ra).contains("C: 그대로"))

        b.engine.muteInRoom(rb, b.who(rb, "D"), true)
        b.engine.removeFromRoom(rb, b.who(rb, "D"))
        settle()
        assertEquals(setOf("A", "B"), c.room(rc).members.map { it.name }.toSet())
        // 방장이 부방장을 내리면 그 뒤로는 못 한다.
        a.engine.setVice(ra, a.who(ra, "B"), false)
        settle()
        assertEquals(RoomRole.MEMBER, b.room(rb).role)
        refused { b.engine.muteInRoom(rb, b.who(rb, "C"), true) }
    }

    @Test
    @DisplayName("나가면 내 폰과 보관함에서 방이 사라지고 남은 사람들은 나감을 표시한다. 방장은 나갈 수 없다")
    fun leave() = started {
        val names = mapOf(b.who(rb, "C") to "C")
        refused { a.engine.leaveRoom(ra) }
        c.say(rc, "가기 전")
        settle()
        c.engine.leaveRoom(rc)
        assertTrue(c.engine.rooms().isEmpty())
        settle()
        assertEquals(setOf("A", "D"), b.room(rb).members.map { it.name }.toSet())
        assertEquals(listOf("+C", "+D", "C: 가기 전", "-C"), b.lines(rb, names))
        // 다시 켜도 지운 방은 돌아오지 않는다.
        c.restart()
        c.connect()
        settle()
        assertTrue(c.engine.rooms().isEmpty())
        b.say(rb, "남은 사람끼리")
        settle()
        assertTrue(d.lines(rd).contains("B: 남은 사람끼리"))
        // 보관함에서도 지워졌다. 새로 만든 방이 같은 번호를 물려받아도 예전 방의 글이 보이지 않는다.
        val fresh = c.engine.createRoom("새 방", "C", true)
        assertTrue(c.fullRoom(fresh).isEmpty())
    }

    @Test
    @DisplayName("부방장을 두지 않는 방: 한도가 0이라 올리지 못하고, 방장이 켜면 올릴 수 있다. 끄면 부방장이 모두 참여자로 내려가고 방에 남는다")
    fun withoutVices() = started {
        val plain = a.engine.createRoom("방장 혼자 관리하는 방", "A", false)
        assertEquals(0, a.room(plain).viceLimit)
        a.engine.setVice(ra, a.who(ra, "B"), true)
        a.engine.setVice(ra, a.who(ra, "C"), true)
        settle()
        // 부방장이 있으면 한도만 0으로 줄이지는 못한다.
        refused { a.engine.setViceLimit(ra, 0) }
        a.engine.allowVices(ra, false)
        settle()
        for ((p, r) in listOf(a to ra, b to rb, c to rc, d to rd)) {
            assertEquals(0, p.room(r).viceLimit, p.name)
            assertTrue(p.room(r).members.none { it.role == RoomRole.VICE }, p.name)
            assertEquals(3, p.room(r).members.size, p.name)
        }
        assertEquals(RoomRole.MEMBER, b.room(rb).role)
        refused { a.engine.setVice(ra, a.who(ra, "B"), true) }
        refused { b.engine.removeFromRoom(rb, b.who(rb, "D")) }
        a.engine.allowVices(ra, true)
        a.engine.setVice(ra, a.who(ra, "D"), true)
        settle()
        assertEquals(Rules.MAX_VICES, c.room(rc).viceLimit)
        assertEquals(RoomRole.VICE, d.room(rd).role)
    }

    @Test
    @DisplayName("깨진 방에서는 어느 가지에서든 방장이 내보낸 사람을 뺀다. 그 사람에게는 더 보내지 않는다")
    fun brokenAfterKick() = started {
        a.engine.muteInRoom(ra, a.who(ra, "C"), true)
        settle()
        a.hack { db ->
            dropLastRecord(db)
            db.run("DELETE FROM room_known")
        }
        a.engine.removeFromRoom(ra, a.who(ra, "D"))
        settle()
        for ((p, r) in listOf(b to rb, c to rc)) {
            assertTrue(p.room(r).broken, p.name)
            assertEquals(setOf("A", "B", "C") - p.name.uppercase(), p.room(r).members.map { it.name }.toSet(), p.name)
            // 갈라지기 전에는 c가 막혀 있지 않았다.
            assertTrue(p.room(r).members.none { it.muted })
        }
        assertFalse(d.room(rd).joined)
    }

    @Test
    @DisplayName("방장이 같은 순번에 기록을 둘 쓰면 방이 깨진다. 글 봉투는 하나도 나가지 않고, 깨진 줄 모르고 온 글은 버리지 않는다")
    fun broken() = started {
        // 참여자가 서명해 넣은 내보내기는 깨진 방에서도 세지 않는다. 세면 아무나 남을 뺄 수 있다.
        d.hack { db -> forge(db) { Kick(it.getValue("B")) } }
        settle()
        a.engine.muteInRoom(ra, a.who(ra, "C"), true)
        settle()
        // 고친 앱: 방장이 방금 쓴 기록을 지우고 같은 순번에 다른 기록을 쓴다.
        a.hack { db ->
            dropLastRecord(db)
            db.run("DELETE FROM room_known")
        }
        a.engine.muteInRoom(ra, a.who(ra, "D"), true)
        a.say(ra, "깨진 줄 모르고 쓴 글")
        settle()
        for ((p, r) in listOf(b to rb, c to rc, d to rd)) {
            assertTrue(p.room(r).broken, p.name)
            assertFalse(p.room(r).canTalk)
            assertFalse(p.room(r).canInvite)
            // 갈라지기 전의 상태로 본다. 그때 방장은 막혀 있지 않았으니 글을 버리지 않는다.
            assertTrue(p.lines(r).contains("A: 깨진 줄 모르고 쓴 글"), p.name)
            assertEquals(setOf("A", "B", "C", "D") - p.name.uppercase(), p.room(r).members.map { it.name }.toSet())
        }
        // 글을 받은 앱들이 갈라진 기록을 돌려보내서 방장의 앱도 깨진 것을 안다.
        assertTrue(a.room(ra).broken)
        var texts = 0
        var records = 0
        for (p in phones) p.onStep = { if (it == Step.ROOM_TEXT_MARKED) texts++ else if (it == Step.ROOM_SYNC_PUT) records++ }
        for ((p, r) in listOf(a to ra, b to rb, c to rc, d to rd)) {
            refused { p.say(r, "깨진 방에 쓰기") }
            refused { p.engine.muteRoom(r, true) }
        }
        settle()
        world.now += TimeUnit.DAYS.toMillis(2)
        settle()
        assertEquals(0, texts)
        // 깨진 뒤에는 기록도 사람마다 한 번만 간다. 이미 다 전했으니 더 가는 것이 없다. 하루 한 번의 다시 받기만 있다.
        assertTrue(records <= 24, "기록 봉투 $records")
        for ((p, r) in listOf(b to rb, c to rc, d to rd)) assertFalse(p.lines(r).any { "깨진 방에" in it })
    }

    private fun Phone.count(sql: String): Long {
        var n = 0L
        restart(offline = { db -> n = db.query(sql) { it.long(0) }.single() })
        return n
    }

    @Test
    @DisplayName("서명이 맞아도 쓸모없는 기록은 한 사람에 64개까지만 받아 둔다")
    fun flood() = started {
        // 고친 앱: 부방장이었던 적이 없는 d가 부방장 줄에 기록 200개를 써서 보낸다.
        d.hack { db -> repeat(200) { n -> forge(db) { Mute(it.getValue("C"), n % 2 == 0) } } }
        settle()
        for (p in listOf(a, b, c)) {
            assertEquals(64, p.count("SELECT count(*) FROM room_record") - 4, p.name)
            p.connect()
        }
        // 방은 그대로 돌아간다.
        assertTrue(a.room(ra).members.none { it.muted })
        c.say(rc, "그대로")
        a.engine.setVice(ra, a.who(ra, "D"), true)
        settle()
        assertTrue(b.lines(rb).contains("C: 그대로"))
        // 이제 d는 부방장이다. 받지 않았던 기록은 하루 한 번의 다시 받기로 채워지고, 부방장이 된 뒤에 쓴 것만 인정된다.
        world.now += TimeUnit.DAYS.toMillis(1) + 1
        settle()
        assertEquals(RoomRole.VICE, b.room(rb).members.single { it.name == "D" }.role)
        assertTrue(a.room(ra).members.none { it.muted })
    }

    @Test
    @DisplayName("방장 줄은 순번 4,000까지다. 3,600에서 방을 이으라고 알리고, 마지막 순번은 닫는 데만 쓴다")
    fun ownerLineLimit() = runBlocking {
        // 기록이 많으면 오래 걸리므로 둘만 있는 방에서 본다.
        offline += listOf(c, d)
        listOf(a, b).forEach { it.connect() }
        link(a, b)
        ra = a.engine.createRoom("모임", "A", true)
        rb = admit(b)
        assertFalse(a.room(ra).renewSoon)
        // 방장 줄을 3,590까지 미리 채운다. 앱이 썼을 것과 같은 기록이다.
        a.hack { db ->
            val key = ECPrivateKey(db.query("SELECT my_key FROM room") { it.blob(0) }.single())
            val me = Id(key.getPublicKey().serialize())
            val target = db.query("SELECT number FROM room_member") { Id(it.blob(0)) }.single()
            val state = Rules.resolve(db.query("SELECT wire FROM room_record") { RecordFormat.open(it.blob(0)) })!!
            var last = state.chain.last().hash
            db.tx {
                for (seq in state.chain.size..3590) {
                    val wire = RecordFormat.write(key, state.chain.first().hash, Line.OWNER, me, seq, last, emptyList(), Mute(target, seq % 2 == 0))
                    last = RecordFormat.open(wire).hash
                    db.run("INSERT INTO room_record VALUES((SELECT id FROM room), ?, ?)", last.bytes, wire)
                }
            }
        }
        val t = System.nanoTime()
        val target = a.who(ra, "B")
        var seq = 3590
        while (true) {
            try {
                a.engine.muteInRoom(ra, target, seq % 2 == 1)
            } catch (_: NotAllowed) {
                break
            }
            seq++
            // 방장 줄의 길이(다음 순번)가 3,600이 되면 알린다.
            assertEquals(seq + 1 >= 3600, a.room(ra).renewSoon, "순번 $seq")
        }
        // 순번 3,999까지 썼다. 4,000은 닫는 데 쓰려고 남긴다.
        assertEquals(Rules.MAX_OWNER - 1, seq)
        refused { a.engine.setViceLimit(ra, 5) }
        settle()
        println("ownerLineLimit: ${(System.nanoTime() - t) / 1_000_000} ms")
        assertEquals(true, b.room(rb).members.single().role == RoomRole.OWNER && !b.room(rb).broken)
        assertEquals(seq % 2 == 0, !b.room(rb).canTalk)
        // 고친 앱이 한도를 넘겨 쓴 기록은 받지도 않는다.
        val before = b.count("SELECT count(*) FROM room_record")
        b.connect()
        a.hack { db ->
            val key = ECPrivateKey(db.query("SELECT my_key FROM room") { it.blob(0) }.single())
            val records = db.query("SELECT wire FROM room_record") { RecordFormat.open(it.blob(0)) }
            val state = Rules.resolve(records)!!
            var last = state.chain.last().hash
            for (n in Rules.MAX_OWNER..Rules.MAX_OWNER + 1) {
                val wire = RecordFormat.write(key, state.chain.first().hash, Line.OWNER, state.owner, n, last, emptyList(), MuteAll(true))
                last = RecordFormat.open(wire).hash
                db.run("INSERT INTO room_record VALUES((SELECT id FROM room), ?, ?)", last.bytes, wire)
            }
            db.run("DELETE FROM room_known")
        }
        settle()
        assertEquals(before + 1, b.count("SELECT count(*) FROM room_record"))
        b.connect()
        // 순번 4,000은 유효하다. 4,001은 없는 것으로 친다.
        assertTrue(b.room(rb).allMuted)
    }

    @Test
    @DisplayName("7일 동안 누군가에게 보내지 못한 글은 보냄이 되지 않고, 누구에게 못 갔는지 남는다")
    fun undelivered() = started {
        // d를 들이기 전부터 있던 e는 없다. c와 d의 연결을 끊어, c의 글이 d에게 갈 길이 없게 한다.
        c.restart(offline = { db -> db.run("UPDATE contact SET mailbox = NULL WHERE room_member = (SELECT id FROM room_member WHERE name = 'D')") })
        c.connect()
        c.say(rc, "d에게는 못 가는 글")
        settle()
        val key = c.fullRoom(rc).single { it.text == "d에게는 못 가는 글" }
        assertEquals(Status.SENDING, key.status)
        assertTrue(b.lines(rb).contains("C: d에게는 못 가는 글"))
        world.now += TimeUnit.DAYS.toMillis(7) + 1
        settle()
        val after = c.fullRoom(rc).single { it.text == "d에게는 못 가는 글" }
        assertEquals(Status.UNCONFIRMED, after.status)
        assertEquals(listOf("D"), after.failed.map { id -> c.room(rc).members.single { it.id == id }.name })
        assertEquals(Status.UNCONFIRMED, c.roomStatuses[key.id])
        // 다시 켜도 남아 있다.
        c.restart()
        c.connect()
        assertEquals(listOf(after.failed), c.fullRoom(rc).filter { it.failed.isNotEmpty() }.map { it.failed })
    }
}
