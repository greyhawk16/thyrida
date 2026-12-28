package mailbox.server

import mailbox.protocol.Limits
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/**
 * 가입자마다 그룹 대화를 두는 보관함과 그 사본. [Seats]와 자리 번호가 같고, 미리 무작위 값으로 채워 제자리에서 덮어쓴다.
 * 1:1용 보관함과 표식, 사본을 따로 두어 서로 영향을 주지 않는다. 서버는 이 안에 무엇이 있는지, 그룹이 있는지도 모른다.
 *
 * [Seats]의 자리를 늘리지 않고 파일을 따로 둔 것은 이미 쓰고 있는 서버의 자리 배치를 바꾸지 않기 위해서다.
 */
internal class GroupVaults(path: Path, seats: Int, fill: Boolean) : AutoCloseable {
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
        check(file.size() == seats * SEAT) { "bad group vault file size" }
    }

    fun journal(seat: Int) = Region(file, seat * SEAT, VaultFile.JOURNAL_SIZE)
    fun vault(seat: Int) = Region(file, seat * SEAT + VaultFile.JOURNAL_SIZE, VAULT_SIZE)

    fun wipe(seat: Int) {
        file.fillRandom(seat * SEAT, SEAT)
        file.force(false)
    }

    override fun close() = file.close()

    companion object {
        val VAULT_SIZE = VaultFile.size(Limits.GROUP_SLOT_COUNT)
        val SEAT = (VaultFile.JOURNAL_SIZE + VAULT_SIZE).toLong()
    }
}
