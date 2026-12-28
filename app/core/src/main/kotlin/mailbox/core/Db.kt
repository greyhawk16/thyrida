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

    /**
     * 지운 것이 WAL 파일에 남지 않게, WAL에 쌓인 것을 DB 파일로 옮기고 WAL을 비운다. 상대나 방을 지운 뒤에 부른다.
     * DB 파일에서는 `secure_delete`가 지운 자리를 0으로 덮지만, WAL에는 바꾸기 전의 쪽이 다음에 덮일 때까지 그대로 있다.
     * DB를 열 때에도 한 번 한다. 지우고 나서 여기까지 오기 전에 꺼졌을 수 있다.
     */
    fun settle()
}

/** 열 번호는 0부터 센다. */
interface Row {
    fun long(i: Int): Long
    fun int(i: Int): Int = long(i).toInt()
    fun text(i: Int): String
    fun blob(i: Int): ByteArray
    fun isNull(i: Int): Boolean
}
