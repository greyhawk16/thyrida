package mailbox.harness

import kotlinx.coroutines.runBlocking
import mailbox.core.Db
import mailbox.core.Room
import mailbox.protocol.hex
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.readBytes

/**
 * 방에서 나간 뒤와 닫힌 방을 지운 뒤, 폰의 DB 파일과 서버의 폴더에서 그 방의 글, 이름, 열쇠를 찾는다.
 *
 * 여기서 폰의 DB는 암호화하지 않으므로 파일에 남은 것은 그대로 보인다. 진짜 앱에서는 같은 자리가 SQLCipher로 암호화되어 있다.
 * 저장장치의 빈 블록까지 보는 시험은 `volume-check.sh`가 한다.
 */
class GroupForensicTest {
    private val world = World(tempDir())
    private val a = Phone(world, "a")
    private val b = Phone(world, "b")
    private val c = Phone(world, "c")
    private val d = Phone(world, "d")
    private val phones = listOf(a, b, c, d)
    private val mine = HashMap<Phone, Long>()

    @AfterEach
    fun close() = world.close()

    /** a가 방을 만들고 b, c, d를 들여 한마디씩 한 데서 시작한다. 이름과 글은 다른 데서 우연히 나올 수 없게 길게 쓴다. */
    private fun started(body: suspend () -> Unit) = runBlocking {
        phones.forEach { it.connect() }
        for (p in listOf(b, c, d)) link(a, p)
        mine[a] = a.engine.createRoom(ROOM, alias(a), true)
        for (guest in listOf(b, c, d)) {
            a.engine.inviteToRoom(mine.getValue(a), a.id(guest.name))
            guest.engine.sync()
            mine[guest] = guest.engine.acceptRoomInvite(guest.engine.roomInvites().single().id, "$ROOM ${guest.name}", alias(guest))
            settle()
        }
        for (p in phones) {
            p.engine.openRoom(p.at())
            p.engine.sendToRoom(p.at(), said(p))
            settle()
        }
        for (p in phones) assertEquals(phones.map { said(it) }.toSet(), p.fullRoom(p.at()).filter { it.event == null }.map { it.text }.toSet(), p.name)
        body()
        assertEquals(0, phones.sumOf { it.undecryptable })
        assertEquals(0, phones.sumOf { it.conflicts })
    }

    private fun alias(p: Phone) = "방에서 쓰는 이름 ${p.name} 수달"
    private fun said(p: Phone) = "${p.name}가 방에서 한 말: 우산을 두고 온 고래"
    private fun Phone.at(): Long = mine.getValue(this)
    private suspend fun settle(rounds: Int = 6) = repeat(rounds) { phones.forEach { it.engine.sync() } }
    private suspend fun Phone.room(id: Long): Room = engine.rooms().single { it.id == id }

    /** 찾을 값 하나. 긴 값은 [PIECE]바이트씩 잘라서 찾는다. 지워지다 만 것도 찾기 위해서다. */
    private class Needle(val what: String, val bytes: ByteArray)

    /** 0이나 같은 값이 이어진 조각은 어디에나 있으므로 뺀다. */
    private fun pieces(what: String, value: ByteArray?): List<Needle> = when {
        value == null || value.size < PIECE -> emptyList()
        else -> (0..value.size - PIECE step PIECE).map { value.copyOfRange(it, it + PIECE) }.filter { it.toSet().size >= PIECE / 2 }.map { Needle(what, it) }
    }

    private fun words(what: String, text: String) = listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE).map { Needle(what, text.toByteArray(it)) }

    private fun Db.cells(sql: String, vararg args: Any?, columns: Int): List<ByteArray?> =
        query(sql, *args) { row -> (0 until columns).map { if (row.isNull(it)) null else row.blob(it) } }.flatten()

    /** 이 폰이 [rooms]에 대해 DB에 적어 둔 것 모두. 지우기 전에 부른다. */
    private fun Phone.secrets(rooms: List<Long>): List<Needle> {
        val found = ArrayList<Needle>()
        restart(offline = { db ->
            for (room in rooms) {
                found += db.cells("SELECT number, my_key FROM room WHERE id = ?", room, columns = 2).flatMap { pieces("방의 번호와 내 서명 키", it) }
                found += db.query("SELECT name, my_name FROM room WHERE id = ?", room) { listOf(it.text(0), it.text(1)) }.flatten().flatMap { words("방 이름과 내 이름", it) }
                found += db.cells("SELECT number, identity FROM room_member WHERE room = ?", room, columns = 2).flatMap { pieces("참여자의 번호와 신원 키", it) }
                found += db.query("SELECT name FROM room_member WHERE room = ?", room) { it.text(0) }.filter { it.isNotEmpty() }.flatMap { words("참여자 이름", it) }
                for (table in listOf("room_record", "room_next", "room_carry")) {
                    found += db.cells("SELECT wire FROM $table WHERE room = ?", room, columns = 1).flatMap { pieces("방의 기록", it) }
                }
                val members = "SELECT id FROM room_member WHERE room = ?"
                found += db.cells("SELECT my_mailbox, my_key, mailbox, key, identity FROM contact WHERE room_member IN ($members)", room, columns = 5)
                    .flatMap { pieces("연결의 우편함과 열쇠", it) }
                found += db.cells("SELECT record FROM session WHERE contact IN (SELECT id FROM contact WHERE room_member IN ($members))", room, columns = 1)
                    .flatMap { pieces("연결의 세션", it) }
            }
        })
        return found
    }

    /** 지운 뒤에도 DB에 살아 있는 값. 1:1 대화의 상대와 겹치는 신원 키처럼 남아야 하는 것을 가려낸다. */
    private fun Phone.alive(): String {
        val all = StringBuilder()
        restart(offline = { db ->
            for (table in db.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'") { it.text(0) }) {
                val columns = db.query("SELECT name FROM pragma_table_info(?)", table) { it.text(0) }
                for (cell in db.cells("SELECT ${columns.joinToString { "CAST($it AS BLOB)" }} FROM $table", columns = columns.size)) {
                    if (cell != null) all.append(String(cell, Charsets.ISO_8859_1)).append('\u0000')
                }
            }
        })
        return all.toString()
    }

    /** DB 파일과 그 옆의 WAL, 색인 파일을 통째로 읽는다. */
    private fun Phone.disk(): String = listOf("", "-wal", "-shm").map { world.dir.resolve("$name.db$it") }.filter { it.exists() }
        .joinToString("") { String(it.readBytes(), Charsets.ISO_8859_1) }

    private fun serverDisk(): String = Files.walk(world.dir.resolve("server")).use { paths ->
        paths.filter { Files.isRegularFile(it) }.toList().joinToString("") { String(it.readBytes(), Charsets.ISO_8859_1) }
    }

    /**
     * [needles] 가운데 폰의 파일에 남은 것을 종류별로 센다. 앱이 켜져 있을 때의 파일과 끈 뒤의 파일을 모두 본다.
     * 반드시 없어야 하는 [gone]이 살아 있는 값에 들어 있으면 지우지 않은 것이므로 그것도 센다.
     */
    private suspend fun Phone.left(needles: List<Needle>, gone: List<Needle>): Map<String, Int> {
        val running = disk()
        val alive = alive()
        val stopped = disk()
        connect()
        val leaks = HashMap<String, Int>()
        for (n in needles) {
            val s = String(n.bytes, Charsets.ISO_8859_1)
            if (s in alive) continue
            if (s in running) leaks.merge("${n.what}(켜져 있을 때)", 1, Int::plus)
            if (s in stopped) leaks.merge("${n.what}(끈 뒤)", 1, Int::plus)
        }
        for (n in gone) if (String(n.bytes, Charsets.ISO_8859_1) in alive) leaks.merge("${n.what}(살아 있음)", 1, Int::plus)
        return leaks
    }

    /**
     * 살아 있는 값에도 없어야 하는 것: 방의 번호와 내 서명 키, 이름, 기록, 그리고 방에서 오간 글.
     * 신원 키는 1:1 상대와 겹치고 세션에는 내 신원 키가 들어 있어서, 그런 것은 파일에 남은 것만 본다.
     */
    private fun must(needles: List<Needle>) =
        needles.filter { it.what in setOf("방의 번호와 내 서명 키", "방 이름과 내 이름", "참여자 이름", "방의 기록") } + phones.flatMap { words("방의 글", said(it)) }

    private suspend fun Phone.clean(rooms: List<Long>, erase: suspend () -> Unit) {
        val needles = secrets(rooms)
        connect()
        assertTrue(needles.groupBy { it.what }.keys.containsAll(listOf("방의 번호와 내 서명 키", "방 이름과 내 이름", "참여자 이름", "방의 기록", "연결의 우편함과 열쇠", "연결의 세션")), "찾을 값을 다 모으지 못했다")
        // 찾는 방법이 맞는지: 지우기 전에는 모두 나와야 한다.
        val before = disk()
        // 큰 값은 여러 쪽에 나뉘어 적히므로 쪽의 경계에 걸친 조각은 나오지 않는다.
        val seen = needles.count { String(it.bytes, Charsets.ISO_8859_1) in before }
        assertTrue(seen >= needles.size * 9 / 10, "지우기 전인데 파일에서 찾은 값이 $seen/${needles.size}뿐이다")
        erase()
        assertTrue(engine.rooms().none { it.id in rooms })
        val all = needles + phones.flatMap { words("방의 글", said(it)) }
        assertEquals(emptyMap<String, Int>(), left(all, must(needles)), "$name: 폰에 남은 것")
    }

    @Test
    @DisplayName("방에서 나가면 폰의 DB 파일에 방의 글, 이름, 열쇠, 기록, 연결이 남지 않는다")
    fun leave() = started {
        c.clean(listOf(c.at())) { c.engine.leaveRoom(c.at()) }
        settle()
        assertTrue(a.room(a.at()).members.none { it.name == alias(c) })
    }

    @Test
    @DisplayName("없앤 방을 지우면 폰의 DB 파일에 아무것도 남지 않는다")
    fun dissolved() = started {
        a.engine.dissolveRoom(a.at())
        settle()
        assertTrue(b.room(b.at()).dissolved)
        b.clean(listOf(b.at())) { b.engine.leaveRoom(b.at()) }
    }

    @Test
    @DisplayName("방장이 넘어가 이어진 방에서 나가면 예전 방의 것도 함께 사라진다")
    fun lineage() = started {
        a.engine.handOverRoom(a.at(), a.room(a.at()).members.single { it.name == alias(b) }.id, false)
        settle()
        val next = d.room(d.at()).next!!
        d.clean(listOf(d.at(), next)) { d.engine.leaveRoom(next) }
    }

    @Test
    @DisplayName("닫힌 예전 방만 지우면 그 방의 이름과 기록은 사라지고 이어진 방은 그대로 쓴다")
    fun closedOnly() = started {
        a.engine.handOverRoom(a.at(), a.room(a.at()).members.single { it.name == alias(b) }.id, false)
        settle()
        val next = c.room(c.at()).next!!
        val needles = c.secrets(listOf(c.at()))
        c.connect()
        c.engine.leaveRoom(c.at())
        // 연결과 참여자는 이어진 방으로 옮겨 가서 남는다. 예전 방에만 있던 것은 없어야 한다.
        val old = needles.filter { it.what == "방의 기록" }
        assertTrue(old.isNotEmpty())
        assertEquals(emptyMap<String, Int>(), c.left(old, emptyList()), "c: 폰에 남은 것")
        c.engine.openRoom(next)
        c.engine.sendToRoom(next, "남은 방에서")
        settle()
        assertTrue(b.fullRoom(b.room(b.at()).next!!).any { it.text == "남은 방에서" })
    }

    @Test
    @DisplayName("1:1 상대를 지워도 폰의 DB 파일에 그 사람의 이름, 우편함, 열쇠, 세션이 남지 않는다")
    fun contact() = started {
        c.engine.acceptInvite(b.engine.createInvite(FRIEND), "우산 가게 수달 사장")
        repeat(3) { listOf(b, c).forEach { it.engine.sync() } }
        val friend = b.id(FRIEND)
        b.open(FRIEND)
        b.engine.send(friend, said(b))
        settle()
        val needles = ArrayList<Needle>()
        b.restart(offline = { db ->
            needles += words("상대의 이름", FRIEND)
            needles += db.cells("SELECT my_mailbox, my_key, mailbox, key FROM contact WHERE id = ?", friend, columns = 4).flatMap { pieces("상대의 우편함과 열쇠", it) }
            needles += db.cells("SELECT record FROM session WHERE contact = ?", friend, columns = 1).flatMap { pieces("상대와의 세션", it) }
        })
        b.connect()
        assertEquals(setOf("상대의 이름", "상대의 우편함과 열쇠", "상대와의 세션"), needles.map { it.what }.toSet())
        b.engine.removeContact(friend)
        assertEquals(emptyMap<String, Int>(), b.left(needles, needles.filter { it.what != "상대와의 세션" }), "b: 폰에 남은 것")
    }

    @Test
    @DisplayName("서버의 폴더에는 방의 글과 이름이 처음부터 없다. 방을 나가고 지운 뒤에도 같다")
    fun server() = started {
        val plain = phones.flatMap { words("방의 글", said(it)) + words("이름", alias(it)) } + words("이름", ROOM)
        fun found() = serverDisk().let { disk -> plain.filter { String(it.bytes, Charsets.ISO_8859_1) in disk }.map { it.what } }
        assertEquals(emptyList<String>(), found())
        c.engine.leaveRoom(c.at())
        settle()
        a.engine.dissolveRoom(a.at())
        settle()
        b.engine.leaveRoom(b.at())
        assertEquals(emptyList<String>(), found())
    }

    private companion object {
        const val ROOM = "일곱 번째 고래 모임"
        const val FRIEND = "오래 알고 지낸 고래 친구"
        const val PIECE = 16
    }
}
