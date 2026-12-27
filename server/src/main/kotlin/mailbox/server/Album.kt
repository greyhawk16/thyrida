package mailbox.server

import mailbox.protocol.Limits
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 가입자마다 받은 사진과 보낸 사진을 두는 자리. [Seats]와 자리 번호가 같고, 미리 무작위 값으로 채워 제자리에서 덮어쓴다.
 * 어느 칸이 차 있는지는 서버도 모른다. 앱이 칸을 고르고, 다시 쓸 때 고른다.
 */
internal class Album(path: Path, seats: Int, fill: Boolean) : AutoCloseable {
    private val file: FileChannel

    init {
        val draft = path.resolveSibling("${path.fileName}.new")
        Files.deleteIfExists(draft)
        if (!Files.exists(path)) {
            createRandomFile(draft, seats * SEAT, fill)
            Files.move(draft, path, ATOMIC_MOVE)
            syncDir(path.toAbsolutePath().parent)
        }
        file = FileChannel.open(path, READ, WRITE)
        check(file.size() == seats * SEAT) { "bad album file size" }
    }

    private fun at(seat: Int, slot: Int): Long {
        require(slot in 0 until Limits.ALBUM_SLOTS)
        return seat * SEAT + slot * CHUNK
    }

    /**
     * 전달용 조각을 옮겨 쓴다. 두 사람의 사본이 디스크에서 같으면 누가 누구와 주고받았는지 드러나므로 [key]로 한 겹 더 잠근다.
     * [key]는 사진마다 앱이 새로 뽑고, 서버는 저장하지 않는다. 같은 것을 다시 쓰면 결과도 같다.
     */
    fun keep(seat: Int, slots: List<Int>, key: ByteArray, chunk: (Int) -> ByteArray) {
        slots.forEachIndexed { n, slot ->
            val iv = ByteArray(16).also { it[0] = n.toByte() }
            val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }
            file.writeAt(at(seat, slot), cipher.doFinal(chunk(n)))
        }
        file.force(false)
    }

    fun read(seat: Int, slot: Int): ByteArray = file.readAt(at(seat, slot), Limits.PARCEL_CHUNK)

    fun wipe(seat: Int, slots: List<Int>) {
        slots.forEach { file.fillRandom(at(seat, it), CHUNK) }
        file.force(false)
    }

    fun wipe(seat: Int) {
        file.fillRandom(seat * SEAT, SEAT)
        file.force(false)
    }

    override fun close() = file.close()

    private companion object {
        const val CHUNK = Limits.PARCEL_CHUNK.toLong()
        const val SEAT = Limits.ALBUM_SLOTS * CHUNK
    }
}
