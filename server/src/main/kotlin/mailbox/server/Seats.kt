package mailbox.server

import mailbox.protocol.Limits
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/** 파일에서 한 가입자가 쓰는 부분. */
internal class Region(private val file: FileChannel, private val start: Long, val size: Int) {
    fun readAt(pos: Long, n: Int): ByteArray {
        require(pos >= 0 && pos + n <= size)
        return file.readAt(start + pos, n)
    }

    fun writeAt(pos: Long, data: ByteArray) {
        require(pos >= 0 && pos + data.size <= size)
        file.writeAt(start + pos, data)
    }

    fun wipe() {
        file.fillRandom(start, size.toLong())
        force()
    }

    fun force() = file.force(false)
}

/**
 * 서버 조각과 보관함을 담는 파일 하나. 가입할 수 있는 수만큼 자리를 미리 만들고 무작위 값으로 채운다.
 *
 * 가입자마다 파일을 두면 파일 이름에 가입자 번호가, 수정 시각에 그 사람이 마지막으로 비밀번호를 넣고 대화한 때가 남는다.
 * 어느 자리가 누구 것인지는 `members.db`에만 있고, 자리는 무작위로 고르므로 가입한 순서도 드러나지 않는다.
 */
internal class Seats(path: Path, capacity: Int = Limits.MAX_MEMBERS) : AutoCloseable {
    /** 처음 만들 때 정해진다. */
    val count: Int
    private val file: FileChannel

    init {
        val draft = path.resolveSibling("${path.fileName}.new")
        Files.deleteIfExists(draft)
        if (!Files.exists(path)) {
            createRandomFile(draft, SEAT * capacity)
            Files.move(draft, path, ATOMIC_MOVE)
            syncDir(path.toAbsolutePath().parent)
        }
        file = FileChannel.open(path, READ, WRITE)
        check(file.size() > 0 && file.size() % SEAT == 0L) { "bad seat file size" }
        count = (file.size() / SEAT).toInt()
    }

    private fun region(seat: Int, at: Int, size: Int): Region {
        require(seat in 0 until count)
        return Region(file, seat * SEAT + at, size)
    }

    fun lock(seat: Int) = LockFile(region(seat, 0, LockFile.SIZE))
    fun journal(seat: Int) = region(seat, LockFile.SIZE, VaultFile.JOURNAL_SIZE)
    fun vault(seat: Int) = region(seat, LockFile.SIZE + VaultFile.JOURNAL_SIZE, VaultFile.VAULT_SIZE)

    /** 보관함을 먼저 지운다. 도중에 꺼져도 잠금 부분이 남아 있어 다음에 켤 때 다시 지운다. */
    fun wipe(seat: Int) {
        vault(seat).wipe()
        journal(seat).wipe()
        lock(seat).wipe()
    }

    override fun close() = file.close()

    companion object {
        const val SEAT = (LockFile.SIZE + VaultFile.JOURNAL_SIZE + VaultFile.VAULT_SIZE).toLong()
    }
}
