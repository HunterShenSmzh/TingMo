package cn.tingmo.app

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private data class BackgroundState(
    val optimized: Boolean,
    val restricted: Boolean,
    val dataSaver: Boolean,
    val notifications: Boolean,
)

private fun Context.backgroundState(): BackgroundState {
    val notify = getSystemService(NotificationManager::class.java)
    return BackgroundState(
        !getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
        Build.VERSION.SDK_INT >= 28 && getSystemService(ActivityManager::class.java).isBackgroundRestricted,
        getSystemService(ConnectivityManager::class.java).restrictBackgroundStatus ==
            ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED,
        notify.areNotificationsEnabled() &&
            notify.getNotificationChannel("studio")?.importance != NotificationManager.IMPORTANCE_NONE,
    )
}

@Composable
internal fun ProductionGuide(vm: Reader) {
    var open by remember { mutableStateOf(false) }
    TextButton({ open = true }) { Text("息屏制作与诊断") }
    if (!open) return
    val app = vm.app
    var state by remember { mutableStateOf(app.backgroundState()) }
    LifecycleResumeEffect(app) {
        state = app.backgroundState()
        onPauseOrDispose {}
    }
    var history by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    fun settings(intent: Intent) {
        unavailable = runCatching {
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isFailure
    }
    Modal("息屏制作与诊断", { open = false }) {
        Hint("台本、翻译、自动合成和 AI 编排遇到断网或系统休眠时，提交前最多等待 30 分钟。已提交的请求若结果不明，请先核对服务端记录，避免重复计费。")
        Heading("后台运行", size = 16)
        Hint(if (state.optimized) "系统电池优化已开启，长时间息屏可能中断制作。"
            else "听墨已豁免系统电池优化。")
        if (state.restricted) Hint("系统已限制后台活动，请在应用信息中允许后台运行。", tint = colors.error)
        if (state.dataSaver) Hint("省流量模式可能限制后台移动数据。", tint = colors.error)
        if (!state.notifications) Hint("制作通知已关闭，可在应用信息中开启以查看进度。")
        if (Build.MANUFACTURER.equals("HONOR", true) || Build.BRAND.equals("HONOR", true)) {
            Hint("荣耀手机可在设置中搜索「应用启动管理」，将听墨改为手动管理并允许后台活动。再检查「休眠时始终保持网络连接」。")
        }
        if (listOf(Build.MANUFACTURER, Build.BRAND).any {
                it.equals("OPPO", true) || it.equals("OnePlus", true)
            }) {
            Hint("ColorOS 可在听墨应用信息的「耗电管理」或系统电池设置中允许后台活动。若息屏后仍断网，请检查省电模式和后台数据限制。")
        }
        if (state.optimized) {
            Hint("如经常中断，可在电池优化中显示全部应用，找到听墨并选择不允许优化。耗电量可能增加。")
            FilledTonalButton({ settings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) },
                Modifier.fillMaxWidth()) { Text("查看电池优化") }
        }
        OutlinedButton({
            settings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${app.packageName}".toUri()))
        }, Modifier.fillMaxWidth()) { Text("打开听墨应用信息") }
        if (unavailable) Hint("未能打开该页面，请在系统设置中搜索。")
        HorizontalDivider()
        val lines by app.productionLog.lines.collectAsStateWithLifecycle()
        Heading("最近制作记录", size = 16)
        Hint("仅在本机保留最近 100 条，不记录正文和密钥。")
        if (lines.isBlank()) Hint("还没有制作记录")
        else {
            lines.lineSequence().take(if (history) 100 else 4).forEach {
                if (it.isNotBlank()) Hint(it)
            }
            if (lines.count { it == '\n' } >= 4) {
                TextButton({ history = !history }) { Text(if (history) "收起记录" else "查看全部记录") }
            }
        }
    }
}
