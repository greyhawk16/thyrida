package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.Limits
import mailbox.protocol.Mail
import java.nio.file.Path
import java.sql.Connection

/**
 * 아직 전달되지 않은 봉투. 우편함 번호, 봉투, 만료 날짜만 둔다.
 *
 * 순번 n은 우편함마다 따로 매긴다. 서버 전체에 순번을 하나로 두면
 * 서로 다른 우편함에 들어온 메시지의 앞뒤가 디스크에 남아 대화 상대를 짐작할 수 있다.
 */
class Mailboxes(private val path: Path, private val capacity: Int = Limits.MAILBOX_CAPACITY, private val maxTotal: Long = 2L shl 30) :
    AutoCloseable {
    private val db: Connection = openSqlite(path)
    private var total: Long

    /** 저널을 덮은 뒤에 쓴 적이 있는지. 이 DB에는 이 프로세스만 쓴다. */
    private var written = true
    private var expiredDay: Long? = null

    init {
        db.run(
            """CREATE TABLE IF NOT EXISTS mail(
                 mailbox BLOB NOT NULL, n INTEGER NOT NULL, id BLOB NOT NULL,
                 expires_day INTEGER NOT NULL, body BLOB NOT NULL,
                 PRIMARY KEY(mailbox, n)) WITHOUT ROWID""",
        )
        total = sumBodies()
    }

    private fun sumBodies() = db.query("SELECT coalesce(sum(length(body)), 0) FROM mail") { it.getLong(1) }.single()

    @Synchronized
    fun put(mailbox: Id, body: ByteArray, expiresDay: Long): Boolean {
        val (count, last) = db.query("SELECT count(*), coalesce(max(n), 0) FROM mail WHERE mailbox = ?", mailbox.bytes) {
            it.getInt(1) to it.getLong(2)
        }.single()
        if (count >= capacity || total + body.size > maxTotal) return false
        db.run(
            "INSERT INTO mail VALUES(?, ?, ?, ?, ?)",
            mailbox.bytes, last + 1, randomBytes(Limits.MAIL_ID), expiresDay, body,
        )
        written = true
        total += body.size
        return true
    }

    /** 오래된 것부터 [Limits.FETCH_BYTES]까지. 두 번째 값은 남은 것이 더 있는지다. */
    @Synchronized
    fun fetch(mailbox: Id, exclude: Set<Id>): Pair<List<Mail>, Boolean> {
        val out = mutableListOf<Mail>()
        var size = 0
        db.prepareStatement("SELECT id, body FROM mail WHERE mailbox = ? ORDER BY n").use { st ->
            st.setBytes(1, mailbox.bytes)
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = Id(rs.getBytes(1))
                    if (id in exclude) continue
                    val body = rs.getBytes(2)
                    if (size + body.size > Limits.FETCH_BYTES) return out to true
                    size += body.size
                    out += Mail(id, body)
                }
            }
        }
        return out to false
    }

    @Synchronized
    fun delete(mailbox: Id, mail: Id) {
        val size = db.query("SELECT length(body) FROM mail WHERE mailbox = ? AND id = ?", mailbox.bytes, mail.bytes) { it.getInt(1) }
        db.run("DELETE FROM mail WHERE mailbox = ? AND id = ?", mailbox.bytes, mail.bytes)
        written = true
        total -= size.sum()
    }

    /** 만료는 날짜로만 정하므로 하루에 한 번이면 된다. */
    fun expire(today: Long) {
        if (today == expiredDay) return
        var from: Pair<ByteArray, Long>? = ByteArray(0) to 0L
        while (from != null) {
            from = expireSome(today, from)
            Thread.sleep(2) // 쉬지 않으면 기다리던 요청보다 먼저 잠금을 다시 잡는다.
        }
        expiredDay = today
    }

    /**
     * [from] 다음부터 조금만 훑고 어디까지 봤는지 돌려준다. 끝까지 봤으면 null.
     * 한 번에 지우면 그만큼 커진 저널이 줄지 않고 남고, 그동안 다른 요청도 기다려야 한다.
     */
    @Synchronized
    private fun expireSome(today: Long, from: Pair<ByteArray, Long>): Pair<ByteArray, Long>? {
        val rows = db.query(
            "SELECT mailbox, n, expires_day, length(body) FROM mail WHERE (mailbox, n) > (?, ?) ORDER BY mailbox, n LIMIT $EXPIRE_SCAN",
            from.first, from.second,
        ) { Row(it.getBytes(1), it.getLong(2), it.getLong(3), it.getInt(4)) }
        val old = rows.filter { it.expiresDay < today }.take(EXPIRE_BATCH)
        if (old.isNotEmpty()) {
            written = true
            db.transaction { old.forEach { db.run("DELETE FROM mail WHERE mailbox = ? AND n = ?", it.mailbox, it.n) } }
            total -= old.sumOf { it.size }
        }
        val last = if (old.size == EXPIRE_BATCH) old.last() else rows.lastOrNull()
        return last?.let { it.mailbox to it.n }
    }

    private class Row(val mailbox: ByteArray, val n: Long, val expiresDay: Long, val size: Int)

    @Synchronized
    fun count(): Int = db.query("SELECT count(*) FROM mail") { it.getInt(1) }.single()

    /** 지운 번호와 봉투가 저널에 남지 않게 한다. */
    @Synchronized
    fun scrub() {
        if (!written) return
        db.scrubJournal(path)
        written = false
    }

    @Synchronized
    override fun close() = db.close()

    private companion object {
        const val EXPIRE_SCAN = 1000
        const val EXPIRE_BATCH = 64
    }
}
