package mailbox.harness

import mailbox.core.Db
import mailbox.core.Row
import org.sqlite.SQLiteConfig
import java.nio.file.Path
import java.sql.PreparedStatement
import java.sql.ResultSet

/** PC에서 엔진을 돌리기 위한 DB. 암호화하지 않으므로 앱에는 쓰지 않는다. */
class JdbcDb(path: Path, durable: Boolean = true) : Db {
    private val c = SQLiteConfig().apply {
        setJournalMode(SQLiteConfig.JournalMode.WAL)
        // 프로세스만 죽이는 시험에서는 fsync가 없어도 확정된 트랜잭션이 남는다.
        setSynchronous(if (durable) SQLiteConfig.SynchronousMode.FULL else SQLiteConfig.SynchronousMode.OFF)
        setPragma(SQLiteConfig.Pragma.SECURE_DELETE, "true")
    }.createConnection("jdbc:sqlite:$path")

    init {
        settle()
    }

    override fun settle() = c.createStatement().use { s -> s.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { } }

    override fun <T> tx(body: () -> T): T {
        check(c.autoCommit) { "nested transaction" }
        c.autoCommit = false
        try {
            val result = body()
            c.commit()
            return result
        } catch (t: Throwable) {
            c.rollback()
            throw t
        } finally {
            c.autoCommit = true
        }
    }

    override fun run(sql: String, vararg args: Any?) {
        c.prepareStatement(sql).use { it.bind(args); it.executeUpdate() }
    }

    override fun insert(sql: String, vararg args: Any?): Long {
        run(sql, *args)
        return query("SELECT last_insert_rowid()") { it.long(0) }.single()
    }

    override fun <T> query(sql: String, vararg args: Any?, row: (Row) -> T): List<T> = c.prepareStatement(sql).use { st ->
        st.bind(args)
        st.executeQuery().use { rs ->
            val r = JdbcRow(rs)
            buildList { while (rs.next()) add(row(r)) }
        }
    }

    override fun close() = c.close()

    private fun PreparedStatement.bind(args: Array<out Any?>) = args.forEachIndexed { i, a ->
        when (a) {
            null -> setObject(i + 1, null)
            is ByteArray -> setBytes(i + 1, a)
            is Long -> setLong(i + 1, a)
            is String -> setString(i + 1, a)
            else -> error("unsupported ${a::class}")
        }
    }

    private class JdbcRow(private val rs: ResultSet) : Row {
        override fun long(i: Int) = rs.getLong(i + 1)
        override fun text(i: Int): String = rs.getString(i + 1)
        override fun blob(i: Int): ByteArray = rs.getBytes(i + 1)
        override fun isNull(i: Int): Boolean = rs.getObject(i + 1) == null
    }
}
