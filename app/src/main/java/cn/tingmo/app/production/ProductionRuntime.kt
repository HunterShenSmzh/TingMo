package cn.tingmo.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow

// Keep only controlled event labels, never exception messages, URLs, progress text or titles.
internal class ProductionLog(context: Context) {
    private val prefs = context.getSharedPreferences("production_events", Context.MODE_PRIVATE)
    val lines = MutableStateFlow(prefs.getString("recent", "").orEmpty())

    @Synchronized
    fun record(label: String) {
        val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date())
        val recent = ("$time  $label\n" + lines.value).lineSequence().take(100).joinToString("\n")
        lines.value = recent
        prefs.edit { putString("recent", recent) }
    }
}

internal fun Throwable.productionReason(): String =
    when (this) {
        is ServiceError -> "HTTP $code"
        is OfflineTimeout -> "等待联网超时"
        is NetworkDrop -> if (timedOut) "请求超时" else "连接中断"
        is java.io.IOException -> (cause as? NetworkDrop)?.productionReason() ?: "读写失败"
        is android.database.sqlite.SQLiteFullException -> "存储已满"
        is MarkError, is ChapterInputError, is org.json.JSONException -> "台本或章节异常"
        else -> "任务异常"
    }

/** Created and closed on the service main thread. The finite timeout also protects against
 * a stalled service. A non-counted acquire refreshes it without accumulating releases. */
internal class ProductionRuntime(
    private val context: Context,
    private val log: ProductionLog,
    private val task: String = "制作服务",
    status: (String?) -> Unit,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val power = context.getSystemService(PowerManager::class.java)
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tingmo:studio").apply {
        setReferenceCounted(false)
    }
    private var closed = false
    private var watching = false
    private var listening = false
    private var blocked: Network? = null
    private val online = MutableStateFlow(true)
    val network = ProductionNetwork(online, status, log::record)

    private fun refresh() {
        if (closed) return
        // Re-query the default route instead of treating a late onLost for the previous SIM
        // or Wi-Fi network as loss of the new route. Some reachable VPNs lack VALIDATED.
        val available = try {
            val route = cm.activeNetwork
            val caps = route?.let { cm.getNetworkCapabilities(it) }
            val idleRestricted = power.isDeviceIdleMode &&
                !power.isIgnoringBatteryOptimizations(context.packageName)
            !idleRestricted && route != blocked && caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        } catch (_: SecurityException) {
            true
        }
        if (online.value != available) {
            log.record(if (available) "网络恢复" else "网络不可用或受限")
            online.value = available
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) {
            if (blocked == network) blocked = null
            refresh()
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            if (blocked) this@ProductionRuntime.blocked = network
            else if (this@ProductionRuntime.blocked == network) this@ProductionRuntime.blocked = null
            refresh()
        }
    }

    private val renew = object : Runnable {
        override fun run() {
            if (closed) return
            if (!wake.isHeld) log.record("重新获取唤醒锁")
            wake.acquire(10 * 60_000L)
            refresh()
            main.postDelayed(this, 4 * 60_000L)
        }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (closed) return
            val action = when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> "息屏"
                Intent.ACTION_SCREEN_ON -> "亮屏"
                else -> if (power.isDeviceIdleMode) "进入系统休眠" else "退出系统休眠"
            }
            log.record("$action · " + if (wake.isHeld) "持有唤醒锁" else "唤醒锁已失效")
            main.removeCallbacks(renew)
            renew.run()
        }
    }

    fun start() {
        wake.acquire(10 * 60_000L)
        log.record("${task}启动 · " + if (power.isInteractive) "亮屏" else "息屏")
        main.postDelayed(renew, 4 * 60_000L)
        try {
            cm.registerDefaultNetworkCallback(callback, main)
            watching = true
            refresh()
        } catch (_: RuntimeException) {
            log.record("无法监测网络，按请求结果重试")
        }
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
            ContextCompat.registerReceiver(context, screen, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            listening = true
        } catch (_: RuntimeException) {
            log.record("无法监测屏幕状态")
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(renew)
        if (watching) runCatching { cm.unregisterNetworkCallback(callback) }
        if (listening) runCatching { context.unregisterReceiver(screen) }
        if (wake.isHeld) wake.release()
        log.record("${task}结束 · 已释放唤醒锁")
    }
}
