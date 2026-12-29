package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Db
import mailbox.core.group.Add
import mailbox.core.group.Leave
import mailbox.core.group.Line
import mailbox.core.group.Pen
import mailbox.core.group.RecordFormat
import mailbox.core.group.Rules
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import java.util.concurrent.TimeUnit

/**
 * 코드 리뷰가 그룹 채팅에서 찾은 문제들. 방에 있는 사람이 앱을 고쳐서 남의 앱을 멈추거나, 기록을 끝없이 쌓거나, 남의 정보를 얻으려는 경우다.
 * "고친 앱"은 앱이 꺼진 동안 DB 파일을 직접 고쳐서 흉내 낸다.
 */
class GroupReviewTest {
    private val world = World(tempDir())
    private val a = Phone(world, "a")
    private val b = Phone(world, "b")
    private val c = Phone(world, "c")
    private val d = Phone(world, "d")
    private val phones = listOf(a, b, c, d)
    private var ra = 0L

    @AfterEach
    fun close() = world.close()

    private suspend fun settle(n: Int = 6) = repeat(n) { phones.forEach { it.engine.sync() } }

    private suspend fun admit(host: Phone, room: Long, guest: Phone): Long {
        host.engine.inviteToRoom(room, host.id(guest.name))
        guest.engine.sync()
        return guest.engine.acceptRoomInvite(guest.engine.roomInvites().first().id, "방", guest.name.uppercase()).also { settle() }
    }

    /** a가 방을 만든다. 모두 a와 연결되어 있다. */
    private suspend fun start(vices: Boolean = true) {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, d)) link(a, p)
        ra = a.engine.createRoom("모임", "A", vices)
    }

    private fun Phone.count(sql: String): Long = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { db -> db.query(sql) { it.long(0) }.single() }

    private suspend fun Phone.hack(change: (Db) -> Unit) {
        restart(offline = change)
        connect()
    }

    @Test
    @DisplayName("신원 키가 아닌 바이트가 든 명함을 받아도 앱이 멈추지 않는다")
    fun badIdentity() = runBlocking {
        phones.forEach { it.connect() }
        link(a, b)
        link(b, c)
        ra = a.engine.createRoom("모임", "A", false)
        admit(a, ra, b)
        // 방장의 앱을 고쳤다: 키가 아닌 바이트로 명함을 만들어 사람을 들이고, 그 사람의 초대를 b에게 소개한다.
        a.hack { db ->
            val key = ECPrivateKey(db.query("SELECT my_key FROM room") { it.blob(0) }.single())
            val me = Id(key.getPublicKey().serialize())
            val room = db.query("SELECT id FROM room") { it.long(0) }.single()
            val records = db.query("SELECT wire FROM room_record") { RecordFormat.open(it.blob(0)) }
            val x = Id(ECKeyPair.generate().publicKey.serialize())
            val junk = ByteArray(33) { 9 }
            val wire = Pen.write(key, me, records, Rules.resolve(records)!!, Add(x, Pen.card(junk, "X")))
            db.run("INSERT INTO room_record VALUES(?, ?, ?)", room, RecordFormat.open(wire).hash.bytes, wire)
            val id = db.insert("INSERT INTO room_member(room, number, identity, name, learned) VALUES(?, ?, ?, ?, ?)", room, x.bytes, junk, "X", 0L)
            val to = db.query("SELECT id FROM room_member WHERE name = 'B'") { it.long(0) }.single()
            db.run("INSERT INTO room_intro(room, to_member, about, target, secret) VALUES(?, ?, ?, ?, ?)", room, to, id, to, ByteArray(32) { 5 })
        }
        settle(2)
        c.engine.openConversation(c.id("b"))
        c.engine.send(c.id("b"), "1:1 안녕")
        settle(2)
        // b는 다시 켜도 접속하고, 방과 상관없는 1:1 메시지도 받는다.
        b.restart()
        b.connect()
        settle(1)
        b.open("c")
        assertEquals(listOf("1:1 안녕"), b.texts("c"))
        // 키가 아닌 명함은 폰에 두지 않는다.
        assertEquals(0, b.count("SELECT count(*) FROM room_member WHERE name = 'X'"))
    }

    @Test
    @DisplayName("방에 들어온 적 없는 키로 쓴 나가기 기록은 쌓이지 않는다")
    fun strangersLeaves() = runBlocking {
        start()
        for (p in listOf(b, c, d)) admit(a, ra, p)
        val before = listOf(a, b, d).map { it.count("SELECT count(*) FROM room_record") }
        // c의 앱을 고쳤다: 새로 만든 키 300개로 나가기 기록을 써서 퍼뜨린다.
        c.hack { db ->
            val room = db.query("SELECT id FROM room") { it.long(0) }.single()
            val number = Id(db.query("SELECT number FROM room") { it.blob(0) }.single())
            db.tx {
                repeat(300) {
                    val k = ECKeyPair.generate()
                    val wire = RecordFormat.write(k.privateKey, number, Line.LEAVE, Id(k.publicKey.serialize()), 0, null, emptyList(), Leave)
                    db.run("INSERT INTO room_record VALUES(?, ?, ?)", room, RecordFormat.open(wire).hash.bytes, wire)
                }
            }
        }
        settle(3)
        assertEquals(before, listOf(a, b, d).map { it.count("SELECT count(*) FROM room_record") })
        // 방은 그대로 쓸 수 있다.
        val rb = b.engine.rooms().single().id
        b.engine.openRoom(rb)
        b.engine.sendToRoom(rb, "아직 되나")
        settle(2)
        assertTrue(a.fullRoom(ra).any { it.text == "아직 되나" })
    }

    @Test
    @DisplayName("진짜 나가기는 그대로 적용된다")
    fun realLeave() = runBlocking {
        start()
        admit(a, ra, b)
        val rc = admit(a, ra, c)
        c.engine.leaveRoom(rc)
        settle()
        assertEquals(listOf("B"), a.engine.rooms().single().members.map { it.name })
        assertEquals(listOf("A"), b.engine.rooms().single().members.map { it.name })
    }

    @Test
    @DisplayName("내보낸 사람이 있던 방에 새로 온 사람도 지금의 명단을 받는다")
    fun departedCard() = runBlocking {
        start()
        admit(a, ra, b)
        admit(a, ra, c)
        a.engine.removeFromRoom(ra, a.engine.rooms().single().members.single { it.name == "C" }.id)
        settle()
        admit(a, ra, d)
        // 내보낸 사람의 명함을 보내지 않게 된 것은 여기서 볼 수 없다. 받는 쪽은 전에도 그 명함을 버렸다. 명단이 맞게 오는지만 본다.
        assertEquals(listOf("A", "B"), d.engine.rooms().single().members.map { it.name }.sorted())
        assertEquals(0, d.count("SELECT count(*) FROM room_member WHERE name = 'C'"))
    }

    @Test
    @DisplayName("지운 방의 번호를 다시 쓰지 않고, 대신할 방의 초대가 다른 방으로 가지 않는다")
    fun renewReuse() = runBlocking {
        start()
        val rb = admit(a, ra, b)
        admit(a, ra, c)
        val made = b.engine.renewRoom(rb)
        settle()
        for (p in listOf(a, c)) for (o in p.engine.roomInvites()) p.engine.declineRoomInvite(o.id)
        settle()
        b.engine.dissolveRoom(made)
        settle()
        val secret = b.engine.createRoom("비밀 방", "진짜이름", false)
        assertNotEquals(made, secret)
        val again = b.engine.renewRoom(rb)
        assertNotEquals(secret, again)
        settle()
        for (o in c.engine.roomInvites()) c.engine.acceptRoomInvite(o.id, "x", "C2")
        settle()
        assertTrue(b.engine.rooms().single { it.id == secret }.members.isEmpty())
        assertFalse(c.engine.rooms().any { it.name == "비밀 방" })
    }

    @Test
    @DisplayName("방장과 부방장이 같은 사람을 초대해도 한 번만 들어간다")
    fun twoOffers() = runBlocking {
        phones.forEach { it.connect() }
        link(a, b)
        link(a, c)
        link(b, c)
        ra = a.engine.createRoom("모임", "A", true)
        val rb = admit(a, ra, b)
        a.engine.setVice(ra, a.engine.rooms().single().members.single().id, true)
        settle()
        a.engine.inviteToRoom(ra, a.id("c"))
        b.engine.inviteToRoom(rb, b.id("c"))
        c.engine.sync()
        val offers = c.engine.roomInvites()
        assertEquals(2, offers.size)
        c.engine.acceptRoomInvite(offers[0].id, "방", "C")
        assertTrue(c.engine.roomInvites().isEmpty())
        settle()
        assertEquals(1, c.engine.rooms().size)
        assertEquals(listOf("A", "B"), c.engine.rooms().single().members.map { it.name }.sorted())
        assertEquals(0, phones.sumOf { it.undecryptable })
    }

    @Test
    @DisplayName("서명이 없는 소개는 보내지지도 받아지지도 않고, 진짜 소개로 연결된다")
    fun fakeIntroduction() = falseIntroduction { secret, time -> intro(d, secret, c, time).first to null }

    @Test
    @DisplayName("본인의 서명이 아닌 서명이 붙은 소개도 받지 않는다")
    fun forgedIntroduction() = falseIntroduction { secret, time -> intro(d, secret, c, time).first to ByteWriter().i64(time).raw(ByteArray(64) { 3 }).done() }

    @Test
    @DisplayName("남의 몫으로 잠그고 서명한 초대를 넘겨받아도 쓰지 않는다")
    fun passedOnIntroduction() = falseIntroduction { secret, time -> intro(d, secret, a, time) }

    @Test
    @DisplayName("본인이 나에게 주려고 서명한 소개라도 7일이 지난 것은 받지 않는다")
    fun staleIntroduction() = falseIntroduction { secret, time -> intro(d, secret, c, time - TimeUnit.DAYS.toMillis(8)) }

    @Test
    @DisplayName("본인이 나에게 주려고 서명한 소개라도 수명이 하루도 남지 않은 것은 받지 않는다")
    fun dyingIntroduction() = falseIntroduction { secret, time -> intro(d, secret, c, time - TimeUnit.HOURS.toMillis(6 * 24 + 1)) }

    @Test
    @DisplayName("잠긴 덩어리가 한 비트라도 바뀐 소개는 받지 않는다")
    fun flippedIntroduction() = falseIntroduction { secret, time -> intro(d, secret, c, time).let { (sealed, proof) -> sealed.also { it[40] = (it[40].toInt() xor 1).toByte() } to proof } }

    @Test
    @DisplayName("다른 방에서 서명한 소개는 받지 않는다")
    fun otherRoomIntroduction() = falseIntroduction { secret, time -> intro(d, secret, c, time, room = ByteArray(32) { 5 }) }

    @Test
    @DisplayName("초대의 비밀에 바로 서명하던 예전 형식의 서명은 받지 않는다")
    fun oldFormatIntroduction() = falseIntroduction { secret, time -> intro(d, secret, c, time, label = "Thyrida room introduction 1") }

    @Test
    @DisplayName("본인이 나에게 주려고 지금 잠그고 서명한 소개는 누가 전해도 받는다")
    fun signedIntroduction() = falseIntroduction(taken = true) { secret, time -> intro(d, secret, c, time) }

    /** [by]가 자기 방 열쇠로 [secret]을 [target]만 열 수 있게 잠그고 서명한 것. 앱이 하는 것과 같은 모양이다. */
    private fun intro(by: Phone, secret: ByteArray, target: Phone, time: Long, room: ByteArray? = null, label: String = "Thyrida room introduction 2"): Pair<ByteArray, ByteArray> {
        fun Phone.blob(sql: String): ByteArray = JdbcDb(world.dir.resolve("$name.db"), durable = false).use { db -> db.query(sql) { it.blob(0) }.single() }
        val to = ECPrivateKey(target.blob("SELECT my_key FROM room")).getPublicKey().serialize()
        return lockedInvite(ECPrivateKey(by.blob("SELECT my_key FROM room")), room ?: by.blob("SELECT number FROM room"), to, time, secret, label)
    }

    private fun falseIntroduction(taken: Boolean = false, make: (ByteArray, Long) -> Pair<ByteArray, ByteArray?>) = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c)) link(a, p)
        link(b, d)
        ra = a.engine.createRoom("모임", "A", true)
        val rb = admit(a, ra, b)
        admit(a, ra, c)
        a.engine.setVice(ra, a.engine.rooms().single().members.single { it.name == "B" }.id, true)
        settle()
        // 부방장 b가 d를 들인다. b의 앱이 d가 만든 초대를 a와 c에게 나눠 보낸다. c는 아직 받지 않았다.
        b.engine.inviteToRoom(rb, b.id("d"))
        d.engine.sync()
        d.engine.acceptRoomInvite(d.engine.roomInvites().single().id, "방", "D")
        b.engine.sync()
        a.engine.sync()
        // a의 앱을 고쳤다: d의 초대라며 아무 값이나 c에게 보낸다. c는 a와 먼저 연결했으므로 이것을 먼저 받는다.
        // a는 d가 실제로 올린 키 묶음을 그 자리에 다시 올려 진짜처럼 보이게 할 수도 있다. 그래도 c는 소개부터 받지 않는다.
        val secret = ByteArray(32) { 7 }
        val (sealed, proof) = make(secret, world.now)
        a.hack { db ->
            val room = db.query("SELECT id FROM room") { it.long(0) }.single()
            val to = db.query("SELECT id FROM room_member WHERE name = 'C'") { it.long(0) }.single()
            val about = db.query("SELECT id FROM room_member WHERE name = 'D'") { it.long(0) }.single()
            db.run("INSERT OR REPLACE INTO room_intro(room, to_member, about, target, secret, proof) VALUES(?, ?, ?, ?, ?, ?)", room, to, about, to, sealed, proof)
        }
        a.engine.sync()
        c.engine.sync()
        // 받았으면 그 비밀로 d의 초대를 기다린다.
        assertEquals(if (taken) 1L else 0L, c.count("SELECT count(*) FROM invite WHERE secret = x'${"07".repeat(32)}'"))
        if (taken) return@runBlocking
        settle()
        // c와 d는 서로의 글을 받는다.
        val rc = c.engine.rooms().single().id
        c.engine.openRoom(rc)
        c.engine.sendToRoom(rc, "D 보이나")
        settle(3)
        assertTrue(d.fullRoom(d.engine.rooms().single().id).any { it.text == "D 보이나" })
        // d를 들인 사람은 b다. a가 건넨 소개는 받지 않으므로 그것으로 만든 초대도 없다.
        assertEquals(0, c.count("SELECT count(*) FROM invite WHERE state = 'WAITING' OR state = 'GREETED'"))
    }
}
