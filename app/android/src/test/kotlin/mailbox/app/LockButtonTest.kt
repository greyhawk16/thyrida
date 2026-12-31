package mailbox.app

import android.os.Handler
import android.os.Looper
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 잠그기 단추를 누르면 잠그는 중 화면으로 바꾸고, 그리지 못해도 정한 시간 안에 잠그도록 걸어 두는지. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class LockButtonTest {
    private fun <T> field(name: String, of: Any?): T {
        @Suppress("UNCHECKED_CAST")
        return MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(of) as T
    }

    private fun press(a: MainActivity) = MainActivity::class.java.getDeclaredMethod("lockByButton").apply { isAccessible = true }.invoke(a)

    @Test
    fun pressingLockSchedulesTheLock() {
        val screen = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().get()
        val timer = field<Handler>("timer", null)
        val lockNow = field<Runnable>("lockNow", screen)
        assertFalse(timer.hasCallbacks(lockNow))
        press(screen)
        assertTrue(timer.hasCallbacks(lockNow))
        // 기다리는 시간은 계획이 정한 0.1초를 넘지 않는다.
        assertTrue(field<Long>("LOCKING_MS", null) <= 100L)
        // 두 번 눌러도 한 번만 건다.
        timer.removeCallbacks(lockNow)
        press(screen)
        assertFalse(timer.hasCallbacks(lockNow))
        assertEquals(true, field<androidx.compose.runtime.State<Boolean>>("locking\$delegate", screen).value)
    }

    /**
     * 누른 뒤 정한 시간이 지나면 실제로 [Messenger.lock]에 닿는다. 화면만 바꾸고 잠그지 않으면 열쇠가 메모리에 남는다.
     * 이 시험의 앱은 [MailboxApp]이 아니어서, 메신저를 꺼내는 순간 ClassCastException이 난다. 그것으로 닿았음을 안다.
     */
    @Test
    fun pressingLockReachesTheMessenger() {
        val screen = Robolectric.buildActivity(MainActivity::class.java).create().start().resume().get()
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        press(screen)
        val reached = try {
            main.idleFor(Duration.ofMillis(field<Long>("LOCKING_MS", null)))
            null
        } catch (e: ClassCastException) {
            e
        }
        assertTrue("잠그기에 닿지 않았다", reached?.message.orEmpty().contains("MailboxApp"))
    }
}
