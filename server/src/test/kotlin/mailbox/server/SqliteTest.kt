package mailbox.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

class SqliteTest {
    @TempDir
    lateinit var dir: Path

    @Test
    @DisplayName("쓰는 도중에 꺼져 저널로 되돌릴 때도, 저널의 내용을 디스크에서 덮는다")
    fun interruptedJournalIsOverwritten() {
        val path = dir.resolve("x.db")
        val journal = dir.resolve("x.db-journal")
        val old = randomBytes(1000)
        val crashed = Files.createDirectories(dir.resolve("crashed"))
        openSqlite(path).use { db ->
            db.run("CREATE TABLE t(v BLOB)")
            db.run("INSERT INTO t VALUES(?)", old)
            db.scrubJournal(path)
            // 트랜잭션이 디스크까지 내려간 순간의 파일을 떠 둔다. 전원이 꺼진 것과 같다.
            db.run("PRAGMA cache_size = 1")
            db.run("BEGIN IMMEDIATE")
            db.run("UPDATE t SET v = ?", randomBytes(1000))
            repeat(200) { db.run("INSERT INTO t VALUES(?)", randomBytes(1000)) }
            for (f in listOf(path, journal)) Files.copy(f, crashed.resolve(f.fileName))
            db.run("ROLLBACK")
        }
        val left = crashed.resolve(journal.fileName)
        assertTrue(old.toString(Charsets.ISO_8859_1) in Files.readAllBytes(left).toString(Charsets.ISO_8859_1))
        // 파일을 지워도 열어 둔 채널로 그 블록을 계속 읽을 수 있다.
        FileChannel.open(left, READ).use { blocks ->
            openSqlite(crashed.resolve(path.fileName)).use { db ->
                db.scrubJournal(crashed.resolve(path.fileName))
                val rows = db.query("SELECT v FROM t") { it.getBytes(1) }
                assertEquals(1, rows.size)
                assertTrue(old.contentEquals(rows.single()))
            }
            assertTrue(blocks.size() > 0)
            assertFalse(blocks.readAt(0, blocks.size().toInt()).any { it != 0.toByte() })
        }
        assertFalse(Files.exists(crashed.resolve("x.db-journal.held")))
    }
}
