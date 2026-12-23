package mailbox.server

import mailbox.protocol.Id
import mailbox.protocol.hex
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import kotlin.io.path.exists
import kotlin.io.path.readBytes

/**
 * 0.1.2까지는 가입자마다 파일 세 개를 두었다. 그 내용을 [Seats]로 옮기고 옛 파일은 덮어쓴 뒤 지운다.
 *
 * 표의 이름도 바꿨다. 옛 버전으로 되돌리면 옛 서버가 잠금 파일이 없는 가입자를 파기한 것으로 보고 지우기 때문이다.
 * 모두 옮긴 뒤에 한 트랜잭션으로 표를 바꾸므로, 도중에 꺼지면 처음부터 다시 한다.
 */
internal fun moveOldFiles(dir: Path, db: Connection, seats: Seats) {
    val locks = dir.resolve("locks")
    val vaults = dir.resolve("vaults")
    if (db.query("SELECT 1 FROM sqlite_master WHERE name = 'member'") { }.isNotEmpty()) {
        val members = db.query("SELECT id, device_key FROM member") { Id(it.getBytes(1)) to it.getBytes(2) }
        // 옮긴 뒤에 옛 버전으로 돌아가 가입을 받았으면 이미 쓰는 자리가 있다.
        val used = db.query("SELECT seat FROM account") { it.getInt(1) }.toSet()
        val free = ((0 until seats.count) - used).shuffled(random)
        check(members.size <= free.size) { "not enough seats" }
        val moved = members.zip(free).mapNotNull { (member, seat) ->
            val (id, key) = member
            val name = id.bytes.hex()
            val lock = locks.resolve("$name.lock")
            // 파기하거나 가입하던 도중에 꺼졌으면 옮기지 않는다.
            if (!lock.exists()) return@mapNotNull null
            seats.lock(seat).copyFrom(lock.readBytes())
            if (seats.lock(seat).isDestroyed()) return@mapNotNull null
            seats.vault(seat).writeAt(0, vaults.resolve("$name.vault").readBytes())
            seats.journal(seat).writeAt(0, vaults.resolve("$name.journal").readBytes())
            seats.vault(seat).force()
            Triple(id, key, seat)
        }
        db.transaction {
            moved.forEach { (id, key, seat) -> db.run("INSERT INTO account VALUES(?, ?, ?)", id.bytes, key, seat) }
            db.run("DROP TABLE member")
        }
    }
    for (d in listOf(locks, vaults).filter { it.exists() }) {
        Files.list(d).use { it.toList() }.forEach(::destroyFile)
        Files.delete(d)
    }
}
