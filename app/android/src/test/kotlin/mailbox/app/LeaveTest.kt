package mailbox.app

import android.os.Handler
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 앱을 떠나면 잠금이 예약되고, 돌아오면 풀리는지. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class LeaveTest {
    private fun <T> field(name: String, of: Any?): T {
        @Suppress("UNCHECKED_CAST")
        return MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(of) as T
    }

    private fun pending(a: MainActivity) = field<Handler>("timer", null).hasCallbacks(field<Runnable>("leave", a))
    private fun open() = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()

    /** 사진 고르는 화면은 앱을 다 가리지 않아서, 폰을 돌리면 뒤에서 새 화면이 만들어진다. */
    @Test
    fun rotatingWhilePickingStillLocks() {
        val first = open()
        assertFalse(pending(first.get()))
        Picking.begin(first.get())
        first.pause()
        assertTrue(pending(first.get()))
        val second = open()
        assertFalse(pending(first.get()))
        second.pause()
        assertTrue(pending(second.get()))
        second.stop()
        assertTrue(pending(second.get()))
        second.start().resume()
        assertFalse(pending(second.get()))
    }

    @Test
    fun returningAfterPickingDoesNotLock() {
        val screen = open()
        Picking.begin(screen.get())
        screen.pause().stop()
        assertTrue(pending(screen.get()))
        Picking.end(screen.get())
        screen.start().resume()
        assertFalse(pending(screen.get()))
        screen.pause().stop()
        assertTrue(pending(screen.get()))
    }
}
