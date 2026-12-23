package mailbox.server

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.SecureRandom

internal val random = SecureRandom()

internal fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)

internal fun FileChannel.writeAt(pos: Long, data: ByteArray) {
    val buf = ByteBuffer.wrap(data)
    var at = pos
    while (buf.hasRemaining()) at += write(buf, at)
}

internal fun FileChannel.readAt(pos: Long, n: Int): ByteArray {
    val buf = ByteBuffer.allocate(n)
    while (buf.hasRemaining()) check(read(buf, pos + buf.position()) >= 0) { "file too short" }
    return buf.array()
}

internal fun syncDir(dir: Path) = FileChannel.open(dir, READ).use { it.force(true) }

/** 새 파일을 무작위 값으로 채운다. 쓰지 않은 칸과 쓴 칸을 구별할 수 없게 한다. */
internal fun createRandomFile(path: Path, size: Int) {
    FileChannel.open(path, CREATE_NEW, WRITE).use { ch ->
        var at = 0
        while (at < size) {
            val n = minOf(64 * 1024, size - at)
            ch.writeAt(at.toLong(), randomBytes(n))
            at += n
        }
        ch.force(true)
    }
    syncDir(path.parent)
}

/**
 * 같은 자리를 무작위 값으로 덮어쓰고 디스크에 확정한 뒤 지운다.
 * 그냥 지우면 내용이 볼륨의 빈 공간에 남는다.
 */
internal fun destroyFile(path: Path) {
    if (!Files.exists(path)) return
    FileChannel.open(path, WRITE).use { ch ->
        val size = ch.size()
        var at = 0L
        while (at < size) {
            val n = minOf(64L * 1024, size - at).toInt()
            ch.writeAt(at, randomBytes(n))
            at += n
        }
        ch.force(true)
    }
    Files.delete(path)
    syncDir(path.parent)
}
