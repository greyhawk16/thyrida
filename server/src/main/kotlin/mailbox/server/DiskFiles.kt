package mailbox.server

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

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

/**
 * 새 파일을 무작위 값으로 채운다. 쓰지 않은 칸과 쓴 칸을 구별할 수 없게 한다.
 * [fill]은 시험에서만 끈다. 그러면 크기만 잡고 채우지 않아 금방 만든다.
 */
internal fun createRandomFile(path: Path, size: Long, fill: Boolean = true) {
    FileChannel.open(path, CREATE_NEW, WRITE).use { ch ->
        if (fill) ch.fillRandom(0, size) else ch.writeAt(size - 1, ByteArray(1))
        ch.force(true)
    }
    syncDir(path.toAbsolutePath().parent)
}

/** 자리를 모두 만들면 200 MB가 넘는다. [random]보다 빠르도록 한 번 쓰고 버리는 AES 키로 난수를 만든다. */
internal fun FileChannel.fillRandom(start: Long, size: Long) {
    val stream = Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(randomBytes(32), "AES"), IvParameterSpec(ByteArray(16)))
    }
    val zeros = ByteArray(64 * 1024)
    var at = start
    while (at < start + size) {
        val n = minOf(zeros.size.toLong(), start + size - at).toInt()
        writeAt(at, stream.update(zeros, 0, n))
        at += n
    }
}

/**
 * 같은 자리를 무작위 값으로 덮어쓰고 디스크에 확정한 뒤 지운다.
 * 그냥 지우면 내용이 볼륨의 빈 공간에 남는다.
 */
internal fun destroyFile(path: Path) {
    if (!Files.exists(path)) return
    FileChannel.open(path, WRITE).use { ch ->
        ch.fillRandom(0, ch.size())
        ch.force(true)
    }
    Files.delete(path)
    syncDir(path.parent)
}
