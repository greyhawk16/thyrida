package mailbox.server

import kotlinx.coroutines.runBlocking
import mailbox.protocol.Id
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

class HousekeepingTest {
    @TempDir
    lateinit var dir: Path

    @Test
    @DisplayName("다른 프로세스가 가입자 DB를 잡고 있어도 우편함의 흔적은 덮고, 풀리면 다시 된다")
    fun lockedMembersDoNotStopTheRest() = Core(dir, capacity = 2, parcelCapacity = 64, fill = false).use { core ->
        core.housekeeping()
        core.mailboxes.put(Id(randomBytes(32)), ByteArray(1024) { 7 }, 999_999)
        assertTrue(dirty())
        openShared(dir.resolve("members.db")).use { other ->
            other.run("BEGIN IMMEDIATE")
            assertThrows<SQLiteException> { core.housekeeping() }
            other.run("ROLLBACK")
        }
        assertFalse(dirty())
        core.housekeeping()
    }

    @Test
    @DisplayName("실패해도 계속 돌고, 오래 이어서 실패할 때만 알린다")
    fun keepsGoing() {
        var runs = 0
        var stuck = 0
        val bad = 2..HOUSEKEEPING_TRIES // 29번 실패한 뒤 한 번 된다.
        assertThrows<Stop> {
            runBlocking {
                keepHouse({
                    runs++
                    if (runs in bad || runs > HOUSEKEEPING_TRIES + 1) error("x")
                }, 1.milliseconds) {
                    stuck++
                    throw Stop()
                }
            }
        }
        assertEquals(1, stuck)
        assertEquals(2 * HOUSEKEEPING_TRIES + 1, runs)
    }

    private class Stop : Exception()

    private fun dirty() = Files.readAllBytes(dir.resolve("mail.db-journal")).any { it != 0.toByte() }
}
