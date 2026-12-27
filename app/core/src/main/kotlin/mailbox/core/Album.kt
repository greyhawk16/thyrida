package mailbox.core

import mailbox.protocol.ByteReader
import mailbox.protocol.ByteWriter
import mailbox.protocol.Id
import mailbox.protocol.Limits

/**
 * 서버의 내 사진 자리에서 어느 칸을 누구와의 어느 메시지가 쓰는지. 서버는 모르므로 폰 DB에 적는다.
 * 사진을 여는 열쇠는 여기 없고 보관함의 메시지 안에 있다.
 */
internal class Album(private val db: Db) {
    init {
        db.tx {
            db.run("CREATE TABLE IF NOT EXISTS photo(n INTEGER PRIMARY KEY AUTOINCREMENT, contact INTEGER NOT NULL, id BLOB NOT NULL, mine INTEGER NOT NULL, slots BLOB NOT NULL)")
        }
    }

    private class Row(val n: Long, val slots: List<Int>)

    private fun rows(where: String = "", vararg args: Any?) =
        db.query("SELECT n, slots FROM photo $where ORDER BY n", *args) { Row(it.long(0), decode(it.blob(1))) }

    private fun row(contact: Long, id: Id, mine: Boolean) =
        rows("WHERE contact = ? AND id = ? AND mine = ?", contact, id.bytes, if (mine) 1L else 0L).firstOrNull()

    /**
     * 칸을 잡는다. 모자라면 가장 오래된 사진부터 놓아준다. 놓아준 사진은 이때부터 "지워진 사진"이고, 곧 새 사진이 덮어쓴다.
     * 도중에 끊겨 다시 부르면 같은 칸을 준다. 메시지가 끝내 저장되지 않은 자리도 오래되면 이렇게 돌아온다.
     */
    fun reserve(contact: Long, id: Id, mine: Boolean, count: Int): List<Int> = db.tx {
        row(contact, id, mine)?.let { if (it.slots.size == count) return@tx it.slots else db.run("DELETE FROM photo WHERE n = ?", it.n) }
        val held = ArrayDeque(rows())
        while (Limits.ALBUM_SLOTS - held.sumOf { it.slots.size } < count) db.run("DELETE FROM photo WHERE n = ?", held.removeFirst().n)
        val used = held.flatMap { it.slots }.toSet()
        val slots = (0 until Limits.ALBUM_SLOTS).filter { it !in used }.shuffled(random).take(count)
        db.run("INSERT INTO photo(contact, id, mine, slots) VALUES(?, ?, ?, ?)", contact, id.bytes, if (mine) 1L else 0L, encode(slots))
        slots
    }

    /** 아직 이 메시지의 칸인지. */
    fun holds(contact: Long, id: Id, mine: Boolean, slots: List<Int>) = row(contact, id, mine)?.slots == slots

    fun slots(contact: Long): List<Int> = rows("WHERE contact = ?", contact).flatMap { it.slots }
    fun forget(contact: Long) = db.tx { db.run("DELETE FROM photo WHERE contact = ?", contact) }

    /** 차 있는 칸 수. */
    fun used(): Int = rows().sumOf { it.slots.size }

    private fun encode(slots: List<Int>) = ByteWriter().also { w -> slots.forEach { w.u16(it) } }.done()
    private fun decode(data: ByteArray) = ByteReader(data).run { List(data.size / 2) { u16() } }
}
