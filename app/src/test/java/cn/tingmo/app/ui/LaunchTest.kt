package cn.tingmo.app

import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import java.time.Duration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TingMo::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LaunchTest {
    @Test
    fun launchBookReadJobsSettingsStatsAndLock() {
        val app = RuntimeEnvironment.getApplication() as TingMo
        runBlocking { app.startup.await() }
        val book =
            app.db.add(
                Importer.text("本地界面回归", "第一章 起点\n" + "从前有一座高山。\n".repeat(100) + "第二章 回家\n回来了。")
            )
        val ch = app.db.chapters(book).first()
        UserAgreement.accept(org.robolectric.RuntimeEnvironment.getApplication())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val vm = ViewModelProvider(controller.get())[Reader::class.java]
        val ui = shadowOf(Looper.getMainLooper())
        fun frames(until: () -> Boolean = { true }) {
            repeat(120) {
                ui.idleFor(Duration.ofMillis(42))
                if (until()) {
                    ui.idleFor(Duration.ofMillis(300))
                    return
                }
                Thread.sleep(15)
            }
            fail("页面加载超时 " + vm.route.page)
        }
        try {
            frames { vm.data.loaded }
            vm.go(Screen.Book, book)
            frames { vm.data.book?.id == book }
            vm.showJobs = true
            frames()
            vm.showJobs = false
            vm.read(vm.data.book!!, ch.id)
            frames()
            vm.openSelection(ch.id, 0, "从前")
            frames()
            vm.selectedPassage = null
            vm.go(Screen.Home)
            frames { vm.data.book == null }
            vm.go(Screen.Settings)
            frames()
            vm.go(Screen.Stats)
            frames()
            vm.access.verified("enable")
            vm.access.lockNow()
            frames()
            assertTrue(vm.access.locked)
            vm.access.verified("unlock")
            frames()
            assertEquals(Screen.Stats, vm.route.page)
            assertNull(app.active.value)
        } finally {
            controller.pause().stop().destroy()
            ui.idle()
        }
    }
}
