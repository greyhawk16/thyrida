package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.sql.Connection
import kotlin.random.asKotlinRandom

/**
 * 아직 전달되지 않은 사진과 파일. 앱이 잠근 조각만 받고, 누가 올렸고 누가 받는지 적지 않는다. 번호를 아는 사람만 읽을 수 있다.
 *
 * 조각은 미리 무작위 값으로 채운 파일 하나에 제자리에서 쓰고 덮는다. 파일로 만들었다 지우면 내용이 볼륨의 빈 공간에 남는다.
 * DB에는 번호, 만료 날짜, 어느 칸을 쓰는지만 둔다.
 */
class Parcels(dir: Path, capacity: Int, fill: Boolean = true) : AutoCloseable {
    private val path = dir.resolve("parcels.db")
    private val db: Connection = openSqlite(path)
    private val file: FileChannel
    private val count: Int
    private var written = true
    private var expiredDay: Long? = null

    init {
        db.run("CREATE TABLE IF NOT EXISTS parcel(id BLOB PRIMARY KEY, chunks INTEGER NOT NULL, expires_day INTEGER NOT NULL) WITHOUT ROWID")
        db.run("CREATE TABLE IF NOT EXISTS chunk(slot INTEGER PRIMARY KEY, parcel BLOB NOT NULL, n INTEGER NOT NULL, ready INTEGER NOT NULL, UNIQUE(parcel, n))")
        val space = dir.resolve("parcels.bin")
        val draft = dir.resolve("parcels.bin.new")
        Files.deleteIfExists(draft)
        if (!Files.exists(space)) {
            createRandomFile(draft, capacity * SLOT, fill)
            Files.move(draft, space, ATOMIC_MOVE)
            syncDir(dir.toAbsolutePath())
        }
        file = FileChannel.open(space, READ, WRITE)
        check(file.size() > 0 && file.size() % SLOT == 0L) { "bad parcel file size" }
        count = (file.size() / SLOT).toInt()
    }

    /** 조각 [chunks]개의 자리를 잡는다. 이미 있는 번호면 그대로 둔다. 자리가 없으면 false. */
    @Synchronized
    fun open(id: Id, chunks: Int, expiresDay: Long): Boolean {
        size(id)?.let { return it == chunks }
        val used = db.query("SELECT slot FROM chunk") { it.getInt(1) }.toHashSet()
        if (count - used.size < chunks) return false
        // 앞뒤 칸을 보고 함께 온 것을 알 수 없게 아무 자리에나 흩어 놓는다.
        val free = (0 until count).filter { it !in used }.shuffled(random.asKotlinRandom()).take(chunks)
        written = true
        db.transaction {
            db.run("INSERT INTO parcel VALUES(?, ?, ?)", id.bytes, chunks, expiresDay)
            free.forEachIndexed { n, slot -> db.run("INSERT INTO chunk VALUES(?, ?, ?, 0)", slot, id.bytes, n) }
        }
        return true
    }

    /** 이미 다 쓴 조각은 바꾸지 않는다. 자리를 잡지 않은 조각이면 false. */
    @Synchronized
    fun write(id: Id, n: Int, data: ByteArray): Boolean {
        require(data.size == Limits.PARCEL_CHUNK)
        val (slot, ready) = slot(id, n) ?: return false
        if (ready) return true
        file.writeAt(slot * SLOT, data)
        file.force(false)
        written = true
        db.run("UPDATE chunk SET ready = 1 WHERE slot = ?", slot)
        return true
    }

    /** 없거나, 만료됐거나, 아직 다 올라오지 않은 조각이면 null. */
    @Synchronized
    fun read(id: Id, n: Int): ByteArray? {
        val (slot, ready) = slot(id, n) ?: return null
        return if (ready) file.readAt(slot * SLOT, Limits.PARCEL_CHUNK) else null
    }

    /** 먼저 덮어쓰고 나서 지운다. 도중에 꺼지면 다시 지우거나 만료될 때 마저 덮는다. */
    @Synchronized
    fun delete(id: Id) {
        val slots = db.query("SELECT slot FROM chunk WHERE parcel = ?", id.bytes) { it.getInt(1) }
        slots.forEach { file.fillRandom(it * SLOT, SLOT) }
        if (slots.isNotEmpty()) file.force(false)
        written = true
        db.transaction {
            db.run("DELETE FROM chunk WHERE parcel = ?", id.bytes)
            db.run("DELETE FROM parcel WHERE id = ?", id.bytes)
        }
    }

    /** 만료는 날짜로만 정하므로 하루에 한 번이면 된다. */
    fun expire(today: Long) {
        if (today == expiredDay) return
        val old = synchronized(this) { db.query("SELECT id FROM parcel WHERE expires_day < ?", today) { Id(it.getBytes(1)) } }
        for (id in old) {
            delete(id)
            Thread.sleep(2) // 쉬지 않으면 기다리던 요청보다 먼저 잠금을 다시 잡는다.
        }
        expiredDay = today
    }

    /** 지운 번호가 저널에 남지 않게 한다. */
    @Synchronized
    fun scrub() {
        if (!written) return
        db.scrubJournal(path)
        written = false
    }

    /** 자리를 잡은 조각 수. 없으면 null. */
    @Synchronized
    fun size(id: Id) = db.query("SELECT chunks FROM parcel WHERE id = ?", id.bytes) { it.getInt(1) }.firstOrNull()
    private fun slot(id: Id, n: Int) =
        db.query("SELECT slot, ready FROM chunk WHERE parcel = ? AND n = ?", id.bytes, n) { it.getInt(1) to (it.getInt(2) == 1) }.firstOrNull()

    @Synchronized
    override fun close() {
        db.close()
        file.close()
    }

    private companion object {
        const val SLOT = Limits.PARCEL_CHUNK.toLong()
    }
}
