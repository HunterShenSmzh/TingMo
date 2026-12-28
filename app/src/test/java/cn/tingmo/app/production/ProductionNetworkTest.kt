package cn.tingmo.app

import android.app.Application
import android.content.Intent
import android.os.Looper
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProductionNetworkTest {
    @Test
    fun waitingIsSharedCancellableAndBounded() = runBlocking {
        val statuses = mutableListOf<String?>()
        val ready = MutableStateFlow(false)
        val network = ProductionNetwork(ready, statuses::add, {}, timeoutMs = 3000)
        val workers = List(3) { launch(start = CoroutineStart.UNDISPATCHED) { network.awaitReady() } }
        assertEquals(1, statuses.size)
        workers.first().cancelAndJoin()
        assertNotNull(statuses.last())
        ready.value = true
        workers.joinAll()
        assertEquals(2, statuses.size)
        assertNull(statuses.last())
        val offline = ProductionNetwork(MutableStateFlow(false), statuses::add, {}, timeoutMs = 15)
        assertTrue(runCatching { offline.awaitReady() }.exceptionOrNull() is OfflineTimeout)
        assertNull(statuses.last())
        Unit
    }

    @Test
    fun analysisChargesOnlyPossibleSubmissionsAndKeepsAnAttemptLimit() = runBlocking {
        val session = ProductionNetwork(MutableStateFlow(true), {}, {}, delays = listOf(1L, 1L, 1L))
        var charges = 0
        var sends = 0
        val failure = runCatching {
            session.textOrLookup(readOnly = false) {
                sends++
                if (sends > 1) charges++
                throw NetworkDrop("DeepSeek", if (sends == 1) UnknownHostException() else SocketTimeoutException())
            }
        }
        assertTrue(failure.exceptionOrNull() is NetworkDrop)
        assertEquals(2, sends)
        assertEquals(1, charges)
        var reads = 0
        val get = runCatching {
            session.textOrLookup(readOnly = true) {
                reads++
                throw NetworkDrop("Fish Audio", SocketTimeoutException())
            }
        }
        assertTrue(get.exceptionOrNull() is NetworkDrop)
        assertEquals(4, reads)
        Unit
    }

    @Test
    fun lockOutlastsAnHourAndNeverReturnsAfterStop() {
        val app = RuntimeEnvironment.getApplication()
        val log = ProductionLog(app)
        val runtime = ProductionRuntime(app, log) {}
        val main = shadowOf(Looper.getMainLooper())
        runtime.start()
        val lock = checkNotNull(ShadowPowerManager.getLatestWakeLock())
        try {
            assertTrue(lock.isHeld)
            app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            main.idleFor(Duration.ofMinutes(67))
            assertTrue(lock.isHeld)
            assertTrue("息屏" in log.lines.value)
        } finally {
            runtime.close()
        }
        assertFalse(lock.isHeld)
        runtime.close()
        main.idleFor(Duration.ofMinutes(15))
        assertFalse(lock.isHeld)
        assertTrue("已释放唤醒锁" in log.lines.value)
    }

    @Test
    fun historyIsBoundedLocalAndDoesNotIncludeExceptionDetails() {
        val app = RuntimeEnvironment.getApplication()
        val log = ProductionLog(app)
        repeat(115) { log.record("开始第 $it 章") }
        log.record(ServiceError(402, "private payload").productionReason())
        val restored = ProductionLog(app).lines.value
        assertEquals(100, restored.lines().size)
        assertTrue("HTTP 402" in restored)
        assertFalse("第 1 章" in restored)
        assertFalse("private" in restored)
    }
}
