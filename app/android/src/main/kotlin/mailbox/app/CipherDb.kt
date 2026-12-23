package mailbox.app

import android.database.Cursor
import mailbox.core.Db
import mailbox.core.Row
import mailbox.protocol.hex
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File

/** SQLCipher로 암호화한 폰 DB. [key]는 이미 무작위 32바이트라 비밀번호처럼 늘리지 않고 그대로 쓴다. */
class CipherDb(file: File, key: ByteArray) : Db {
    // 기본 처리기는 열쇠가 틀렸을 때도 손상으로 보고 파일을 지운다.
    private val db = SQLiteDatabase.openOrCreateDatabase(file, "x'${key.hex()}'".toByteArray(), null, DatabaseErrorHandler { _, e -> throw e })

    init {
        // 끝난 트랜잭션은 바로 전원이 꺼져도 남아야 한다.
        listOf("journal_mode = WAL", "synchronous = FULL", "secure_delete = ON").forEach { pragma(it) }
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
        init {
            System.loadLibrary("sqlcipher")
        }

        fun delete(file: File) = listOf("", "-wal", "-shm", "-journal").forEach { File(file.path + it).delete() }
    }
}
