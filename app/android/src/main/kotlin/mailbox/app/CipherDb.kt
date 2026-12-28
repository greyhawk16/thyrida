package mailbox.app

import android.database.Cursor
import mailbox.core.Db
import mailbox.core.Row
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

/** SQLCipher로 암호화한 폰 DB. [key]는 이미 무작위 32바이트라 비밀번호처럼 늘리지 않고 그대로 쓴다. 부른 쪽이 지워도 된다. */
class CipherDb(file: File, key: ByteArray) : Db {
    // 기본 처리기는 열쇠가 틀렸을 때도 손상으로 보고 파일을 지운다.
    private val db = quoted(key).let { text ->
        try {
            SQLiteDatabase.openOrCreateDatabase(file, text, null, DatabaseErrorHandler { _, e -> throw e })
        } finally {
            // SQLCipher는 이 배열을 닫을 때까지 들고 있다. 연결은 하나를 계속 쓰므로 연 뒤에는 필요 없다.
            text.fill(0)
        }
    }

    init {
        // 끝난 트랜잭션은 바로 전원이 꺼져도 남아야 한다.
        listOf("journal_mode = WAL", "synchronous = FULL", "secure_delete = ON").forEach { pragma(it) }
        settle()
    }

    override fun settle() {
        pragma("wal_checkpoint(TRUNCATE)")
    }

    internal fun pragma(text: String): String? = db.rawQuery("PRAGMA $text", *arrayOf<Any?>()).use { if (it.moveToFirst()) it.getString(0) else null }

    override fun <T> tx(body: () -> T): T {
        check(!db.inTransaction()) { "nested transaction" }
        db.beginTransaction()
        try {
            return body().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    override fun run(sql: String, vararg args: Any?) = db.execSQL(sql, args)

    override fun insert(sql: String, vararg args: Any?): Long {
        run(sql, *args)
        return query("SELECT last_insert_rowid()") { it.long(0) }.single()
    }

    override fun <T> query(sql: String, vararg args: Any?, row: (Row) -> T): List<T> = db.rawQuery(sql, *args).use { c ->
        val r = CursorRow(c)
        buildList { while (c.moveToNext()) add(row(r)) }
    }

    override fun close() = db.close()

    private class CursorRow(private val c: Cursor) : Row {
        override fun long(i: Int) = c.getLong(i)
        override fun text(i: Int): String = c.getString(i)
        override fun blob(i: Int): ByteArray = c.getBlob(i)
        override fun isNull(i: Int) = c.isNull(i)
    }

    companion object {
        /** x'16진수'. 지울 수 없는 String을 거치지 않는다. */
        private fun quoted(key: ByteArray) = ByteArray(key.size * 2 + 3).also { out ->
            out[0] = 'x'.code.toByte()
            out[1] = '\''.code.toByte()
            for (i in key.indices) {
                out[2 + i * 2] = digit(key[i].toInt() shr 4 and 15)
                out[3 + i * 2] = digit(key[i].toInt() and 15)
            }
            out[out.size - 1] = '\''.code.toByte()
        }

        private fun digit(n: Int) = (if (n < 10) '0' + n else 'a' + n - 10).code.toByte()

        init {
            System.loadLibrary("sqlcipher")
        }

        fun delete(file: File) = listOf("", "-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
    }
}
