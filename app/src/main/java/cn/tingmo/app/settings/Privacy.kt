package cn.tingmo.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal class Access(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("device-access", Context.MODE_PRIVATE)
    var enabled by mutableStateOf(prefs.getBoolean("enabled", false))
        private set

    var delaySeconds by mutableIntStateOf(prefs.getInt("delay", 0))
        private set

    var locked by mutableStateOf(enabled)
        private set

    var request by mutableStateOf("")
    private var backgroundAt: Long? = null

    fun setDelay(seconds: Int) {
        require(seconds in listOf(0, 30, 120, 300))
        prefs.edit().putInt("delay", seconds).apply()
        delaySeconds = seconds
    }

    fun leave(now: Long = SystemClock.elapsedRealtime()) {
        if (!enabled) return
        backgroundAt = now
        if (delaySeconds == 0) locked = true
    }

    fun enter(now: Long = SystemClock.elapsedRealtime()) {
        val start = backgroundAt ?: return
        if (enabled && (now < start || now - start >= delaySeconds * 1000L)) locked = true
        backgroundAt = null
    }

    fun lockNow() {
        if (enabled) locked = true
    }

    fun verified(purpose: String) {
        if (purpose == "enable" || purpose == "disable") {
            enabled = purpose == "enable"
            prefs.edit().putBoolean("enabled", enabled).apply()
        } else require(purpose == "unlock")
        locked = false
        backgroundAt = null
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun PrivateScreen(host: MainActivity, vm: Reader) {
    val access = vm.access
    val state = rememberSaveableStateHolder()
    var pending by rememberSaveable { mutableStateOf("") }
    var warning by remember { mutableStateOf("") }
    val unlock =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result
            ->
            val purpose = pending
            pending = ""
            if (purpose.isNotBlank() && result.resultCode == Activity.RESULT_OK) {
                access.verified(purpose)
                warning = ""
            }
        }
    LaunchedEffect(access.request) {
        val command = access.request
        if (command.isEmpty() || pending.isNotEmpty()) return@LaunchedEffect
        access.request = ""
        val manager = host.getSystemService(KeyguardManager::class.java)
        val intent =
            if (manager.isDeviceSecure)
                manager.createConfirmDeviceCredentialIntent("听墨", "请使用本机锁屏凭据验证身份")
            else null
        if (intent == null) {
            warning = "请先在系统设置中启用安全锁屏，再回到听墨验证。"
            vm.say(warning)
        } else {
            pending = command
            try {
                unlock.launch(intent)
            } catch (_: Exception) {
                pending = ""
                warning = "系统验证不可用，请稍后重试"
                vm.say(warning)
            }
        }
    }
    val protectWindow = access.enabled && (access.locked || vm.route.page != Screen.Settings)
    SideEffect {
        if (protectWindow) host.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else host.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    if (access.locked) {
        MaterialTheme {
            Surface(Modifier.fillMaxSize()) {
                Column(
                    Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("听墨已锁定", style = MaterialTheme.typography.headlineMedium)
                    Spacer(Modifier.height(16.dp))
                    if (warning.isNotBlank()) Text(warning)
                    Button({ access.request = "unlock" }, enabled = pending.isBlank()) {
                        Text("使用系统锁屏验证")
                    }
                }
            }
        }
    } else state.SaveableStateProvider("main") { MainScreen(vm) }
}

@Composable
internal fun PrivacyPanel(vm: Reader) {
    val gate = vm.access
    Panel {
        Heading("隐私保护")
        Toggle("应用锁", gate.enabled) { gate.request = if (it) "enable" else "disable" }
        TextButton({
            try {
                vm.app.startActivity(
                    android.content
                        .Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, vm.app.packageName)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: android.content.ActivityNotFoundException) {
                vm.say("请在系统设置中管理听墨通知")
            }
        }) {
            Text("管理制作与播放通知")
        }
        Hint("开启后冷启动需验证，设置页仍可截图。后台制作和播放仍可继续，通知、导出及备份文件需单独保管。")
        if (gate.enabled) {
            val times = listOf(0, 30, 120, 300)
            Hint("离开应用后重新验证")
            Chips(listOf("立即", "30 秒", "2 分钟", "5 分钟"), times.indexOf(gate.delaySeconds)) {
                gate.setDelay(times[it])
            }
            TextButton({ gate.lockNow() }) { Text("立即锁定") }
        }
    }
}
