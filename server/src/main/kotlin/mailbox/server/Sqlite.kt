package mailbox.server

import org.sqlite.SQLiteConfig
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

internal fun openSqlite(path: Path): Connection {
    val config = SQLiteConfig().apply {
        setJournalMode(SQLiteConfig.JournalMode.WAL)
        setSynchronous(SQLiteConfig.SynchronousMode.FULL)
        setPragma(SQLiteConfig.Pragma.SECURE_DELETE, "true")
        setTempStore(SQLiteConfig.TempStore.MEMORY)
        busyTimeout = 5_000
    }
    return config.createConnection("jdbc:sqlite:$path")
}

private fun PreparedStatement.bind(args: Array<out Any>) = args.forEachIndexed { i, a ->
    when (a) {
        is ByteArray -> setBytes(i + 1, a)
        is Int -> setInt(i + 1, a)
        is Long -> setLong(i + 1, a)
        else -> error("unsupported ${a::class}")
    }
}

internal fun Connection.run(sql: String, vararg args: Any): Int =
    prepareStatement(sql).use { it.bind(args); it.executeUpdate() }

internal fun <T> Connection.query(sql: String, vararg args: Any, row: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { st ->
        st.bind(args)
        st.executeQuery().use { rs -> buildList { while (rs.next()) add(row(rs)) } }
    }
