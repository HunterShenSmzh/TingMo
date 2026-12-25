package cn.tingmo.app

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PrivacyTest {
    @Test
    fun coldStartGracePeriodAndManualLock() {
        val app = RuntimeEnvironment.getApplication()
        val a = Access(app)
        assertFalse(a.enabled)
        a.verified("enable")
        assertTrue(Access(app).locked)
        a.leave(1L)
        assertTrue(a.locked)
        a.verified("unlock")
        a.setDelay(30)
        a.leave(5L)
        a.enter(30004L)
        assertFalse(a.locked)
        a.leave(40000L)
        a.enter(70000L)
        assertTrue(a.locked)
        a.verified("unlock")
        a.lockNow()
        assertTrue(a.locked)
        a.verified("disable")
        assertFalse(Access(app).locked)
    }
}
