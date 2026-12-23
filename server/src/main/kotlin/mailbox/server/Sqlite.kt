package mailbox.server

import org.sqlite.SQLiteConfig
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * 저널은 지우지도 줄이지도 않는다. 그러면 바꾸기 전 내용이 담긴 블록이 볼륨의 빈 공간으로 풀려나 덮어쓸 수 없게 된다.
 * 대신 [scrubJournal]이 제자리에서 0으로 덮는다.
 */
internal fun openSqlite(path: Path): Connection {
    if (isWal(path)) leaveWal(path)
    // 쓰는 도중에 꺼졌으면 SQLite는 되돌린 뒤 저널을 지운다. 이름을 하나 더 붙여 두었다가 지워졌으면 덮는다.
    val journal = journal(path)
    val held = path.resolveSibling("${path.fileName}-journal.held")
    letGo(held, journal)
    if (Files.exists(journal)) Files.createLink(held, journal)
    return connect(path, SQLiteConfig.JournalMode.PERSIST).also {
        it.query("SELECT count(*) FROM sqlite_master") { }
        letGo(held, journal)
    }
}

/** 서버가 이미 열어 둔 DB를 다른 프로세스에서 연다. */
internal fun openShared(path: Path) = connect(path, SQLiteConfig.JournalMode.PERSIST)

private fun journal(path: Path) = path.resolveSibling("${path.fileName}-journal")

private fun letGo(held: Path, journal: Path) {
    if (!Files.exists(held)) return
    if (!Files.exists(journal) || !Files.isSameFile(held, journal)) zero(held)
    Files.delete(held)
}

private fun connect(path: Path, mode: SQLiteConfig.JournalMode): Connection {
    val config = SQLiteConfig().apply {
        setJournalMode(mode)
        setSynchronous(SQLiteConfig.SynchronousMode.FULL)
        setPragma(SQLiteConfig.Pragma.SECURE_DELETE, "true")
        setTempStore(SQLiteConfig.TempStore.MEMORY)
        busyTimeout = 5_000
    }
    return config.createConnection("jdbc:sqlite:$path")
}

/** 끝난 트랜잭션이 저널에 남긴 번호와 봉투를 덮는다. 다른 프로세스가 `invite`로 쓰는 중이면 끝나기를 기다린다. */
internal fun Connection.scrubJournal(path: Path) {
    val journal = journal(path)
    // 쓰기 잠금을 잡아야 다른 연결이 저널을 쓰지 않고, 되돌릴 트랜잭션이 남아 있으면 이때 먼저 되돌린다.
    run("BEGIN IMMEDIATE")
    try {
        if (Files.exists(journal)) zero(journal)
    } finally {
        run("ROLLBACK")
    }
}

private fun zero(path: Path) = FileChannel.open(path, READ, WRITE).use { ch ->
    val chunk = 64 * 1024
    val empty = ByteArray(chunk)
    var changed = false
    for (at in 0 until ch.size() step chunk.toLong()) {
        val n = minOf(chunk.toLong(), ch.size() - at).toInt()
        if (ch.readAt(at, n).all { it == 0.toByte() }) continue
        ch.writeAt(at, empty.copyOf(n))
        changed = true
    }
    if (changed) ch.force(false)
}

/** 0.1.2까지는 WAL을 썼다. DB 머리말의 18번째 바이트가 2면 WAL이다. */
private fun isWal(path: Path): Boolean {
    if (!Files.exists(path) || Files.size(path) < 100) return false
    return FileChannel.open(path, READ).use { it.readAt(18, 1)[0] == 2.toByte() }
}

/** WAL의 내용을 DB로 옮기고 파일을 덮은 뒤에 방식을 바꾼다. 그냥 바꾸면 SQLite가 덮지 않고 지운다. */
private fun leaveWal(path: Path) {
    connect(path, SQLiteConfig.JournalMode.WAL).use { db ->
        val done = db.query("PRAGMA wal_checkpoint(FULL)") { it.getInt(1) == 0 && it.getInt(2) == it.getInt(3) }.single()
        check(done) { "database is in use" }
        val wal = path.resolveSibling("${path.fileName}-wal")
        if (Files.exists(wal)) zero(wal)
        db.query("PRAGMA journal_mode = PERSIST") { it.getString(1) }.single().let { check(it == "persist") { "journal mode is $it" } }
    }
}

internal fun Connection.transaction(body: () -> Unit) {
    run("BEGIN IMMEDIATE")
    try {
        body()
        run("COMMIT")
    } catch (t: Throwable) {
        runCatching { run("ROLLBACK") }
        throw t
    }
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
