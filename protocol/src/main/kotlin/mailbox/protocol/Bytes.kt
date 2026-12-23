package mailbox.protocol

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer

/** 잘못된 형식의 입력. 상대나 서버가 보낸 값을 읽을 때 난다. */
class MalformedException(message: String) : Exception(message)

class ByteWriter {
    private val bytes = ByteArrayOutputStream()
    private val out = DataOutputStream(bytes)

    fun u8(v: Int) = apply { out.writeByte(v) }
    fun u16(v: Int) = apply { require(v in 0..0xffff); out.writeShort(v) }
    fun i32(v: Int) = apply { out.writeInt(v) }
    fun i64(v: Long) = apply { out.writeLong(v) }
    fun raw(v: ByteArray) = apply { out.write(v) }
    fun blob(v: ByteArray) = apply { i32(v.size); raw(v) }
    val size: Int get() = bytes.size()
    fun done(): ByteArray = bytes.toByteArray()
}

class ByteReader(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
    private val buf = ByteBuffer.wrap(data, offset, length)

    val remaining: Int get() = buf.remaining()
    private fun need(n: Int) {
        if (n < 0 || buf.remaining() < n) throw MalformedException("truncated")
    }

    fun u8(): Int { need(1); return buf.get().toInt() and 0xff }
    fun u16(): Int { need(2); return buf.short.toInt() and 0xffff }
    fun i32(): Int { need(4); return buf.int }
    fun i64(): Long { need(8); return buf.long }
    fun raw(n: Int): ByteArray { need(n); return ByteArray(n).also { buf.get(it) } }
    fun blob(): ByteArray = raw(i32())
    fun end() { if (buf.hasRemaining()) throw MalformedException("trailing bytes") }
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
fun String.unhex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/** 내용으로 비교하는 바이트열. 번호와 표식처럼 Map의 키로 쓰는 값에 쓴다. */
class Id(val bytes: ByteArray) {
    override fun equals(other: Any?) = other is Id && bytes.contentEquals(other.bytes)
    override fun hashCode() = bytes.contentHashCode()
    override fun toString() = bytes.hex()
}
