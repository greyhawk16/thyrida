package mailbox.core

/**
 * 폰 DB. Android에서는 SQLCipher로, PC 시험에서는 JDBC로 구현한다.
 * [tx] 안의 변경은 모두 남거나 하나도 남지 않아야 하고, 끝났을 때는 디스크에 확정되어 있어야 한다.
 */
interface Db : AutoCloseable {
    fun <T> tx(body: () -> T): T
    fun run(sql: String, vararg args: Any?)
    fun insert(sql: String, vararg args: Any?): Long
    fun <T> query(sql: String, vararg args: Any?, row: (Row) -> T): List<T>
}

/** 열 번호는 0부터 센다. */
interface Row {
    fun long(i: Int): Long
    fun int(i: Int): Int = long(i).toInt()
    fun text(i: Int): String
    fun blob(i: Int): ByteArray
    fun isNull(i: Int): Boolean
}
