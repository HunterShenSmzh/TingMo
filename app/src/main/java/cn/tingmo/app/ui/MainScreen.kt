package cn.tingmo.app

import android.os.Build
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable
fun MainScreen(vm: Reader) {
    val page = vm.route.page
    val night =
        when (vm.preferences.mode) {
            1 -> false
            2 -> true
            else -> isSystemInDarkTheme()
        }
    if (page != Screen.Read) AppSystemBars(night)
    MaterialTheme(
        colorScheme = if (night) Night else Day,
        shapes =
            Shapes(
                small = small,
                medium = regular,
                large = RoundedCornerShape(24.dp),
                extraLarge = RoundedCornerShape(26.dp),
            ),
    ) {
        val primary = page in listOf(Screen.Home, Screen.Find, Screen.Stats, Screen.Settings)
        val msg by vm.app.notice.collectAsStateWithLifecycle()
        val work by vm.app.active.collectAsStateWithLifecycle()
        val listen by vm.app.listening.collectAsStateWithLifecycle()
        val snack = remember { SnackbarHostState() }
        LaunchedEffect(page) { snack.currentSnackbarData?.dismiss() }
        LaunchedEffect(msg) {
            if (msg.isNotBlank()) {
                snack.showSnackbar(msg, duration = SnackbarDuration.Short)
                if (vm.app.notice.value == msg) vm.app.notice.value = ""
            }
        }
        BackHandler(page != Screen.Home) { vm.back() }
        val state = rememberSaveableStateHolder()
        val permission =
            rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
        if (vm.data.loaded) {
            vm.incoming?.let { uri ->
                Confirm("从其他应用打开", "是否将这个文件导入听墨的本地书架？", "导入", { vm.incoming = null }) {
                    vm.incoming = null
                    vm.pick(uri, "自动")
                }
            }
            vm.selectedPassage?.let { SelectionTools(vm, it) }
            vm.zipPrompt?.let { ZipChoices(vm, it) }
        }
        if (vm.showJobs) JobsDialog(vm)
        if (vm.confirm.isNotEmpty()) {
            ProductionConfirm(vm) {
                vm.start()
                val prompts = vm.app.getSharedPreferences("device-prompts", 0)
                if (Build.VERSION.SDK_INT >= 33 && !prompts.getBoolean("notifications", false)) {
                    prompts.edit().putBoolean("notifications", true).apply()
                    permission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
        val reading = page == Screen.Read
        var immersivePlayer by remember(page, listen?.book?.id) { mutableStateOf(false) }
        val useCutout =
            reading &&
                vm.preferences.flag("cutout") &&
                !vm.session.menu &&
                vm.session.panel.isEmpty()
        Scaffold(
            containerColor = if (reading) Color(vm.preferences.color(false)) else colors.background,
            contentWindowInsets =
                if (useCutout) WindowInsets.systemBars.union(WindowInsets.ime)
                else WindowInsets.safeDrawing,
            snackbarHost = {
                SnackbarHost(
                    snack,
                    Modifier.padding(
                        bottom =
                            when (page) {
                                Screen.Play -> if (immersivePlayer) 0.dp else 210.dp
                                Screen.Read -> 166.dp
                                else -> 0.dp
                            }
                    ),
                )
            },
            bottomBar = {
                if (page != Screen.Read && !immersivePlayer)
                    Column(Modifier.navigationBarsPadding().imePadding()) {
                        EngineMini(vm)
                        work?.let { p ->
                            Surface(color = colors.primaryContainer) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    CircularProgressIndicator(
                                        Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Heading(p.name, size = 14, limit = 1)
                                        Hint(p.label)
                                    }
                                    if (p.revoiceBook == 0L && p.pageFirst == 0 && p.onlyCue == 0)
                                        TextButton({ vm.showJobs = true }) { Text("队列") }
                                    TextButton(vm::pause) { Text("暂停") }
                                }
                            }
                        }
                        if (page != Screen.Play)
                            listen?.let { s ->
                                Surface(
                                    onClick = { vm.go(Screen.Play) },
                                    color = colors.surfaceContainer,
                                    shape = regular,
                                    modifier =
                                        Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Cover(s.book, 32)
                                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                            Heading(s.ch.title, size = 15, limit = 1)
                                            Hint(s.book.name, limit = 1)
                                        }
                                        Act(
                                            if (s.playing) Icons.Rounded.Pause
                                            else Icons.Rounded.PlayArrow,
                                            "播放或暂停",
                                        ) {
                                            vm.app.deck?.toggle()
                                        }
                                        Act(Icons.Rounded.Close, "关闭播放器") { vm.app.deck?.close() }
                                    }
                                }
                            }
                        if (primary)
                            Row(
                                Modifier.fillMaxWidth()
                                    .background(colors.surface)
                                    .padding(vertical = 4.dp)
                            ) {
                                listOf(
                                        Triple(Screen.Home, "书架", Icons.Rounded.AutoStories),
                                        Triple(Screen.Find, "找书", Icons.Rounded.TravelExplore),
                                        Triple(Screen.Stats, "统计", Icons.Rounded.Insights),
                                        Triple(Screen.Settings, "设置", Icons.Rounded.Tune),
                                    )
                                    .forEach { (dest, title, icon) ->
                                        val selected = page == dest
                                        val ink =
                                            if (selected) colors.primary
                                            else colors.onSurfaceVariant
                                        Column(
                                            Modifier.weight(1f)
                                                .selectable(
                                                    selected = selected,
                                                    role = androidx.compose.ui.semantics.Role.Tab,
                                                    onClick = { if (!selected) vm.go(dest) },
                                                )
                                                .padding(vertical = 7.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                        ) {
                                            Icon(icon, null, Modifier.size(24.dp), tint = ink)
                                            Text(
                                                title,
                                                color = ink,
                                                fontSize = 12.sp,
                                                lineHeight = 18.sp,
                                                fontWeight =
                                                    if (selected) FontWeight.Bold
                                                    else FontWeight.Normal,
                                            )
                                        }
                                    }
                            }
                    }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                Column((if (reading) Modifier else Modifier.widthIn(max = 740.dp)).fillMaxSize()) {
                    if (vm.busy.isNotBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (
                        !vm.data.loaded ||
                            vm.route.book != 0L && vm.data.book?.id != vm.route.book ||
                            vm.route.chapter != 0L && vm.data.ch?.id != vm.route.chapter
                    ) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else
                        state.SaveableStateProvider(vm.route.toString()) {
                            when (page) {
                                Screen.Read -> ReadingScreen(vm)
                                Screen.Home -> Home(vm)
                                Screen.Find -> FindBooks(vm)
                                Screen.Book -> BookScreen(vm)
                                Screen.Workshop -> WorkshopScreen(vm)
                                Screen.Chapter -> ChapterScreen(vm)
                                Screen.Cast -> CastScreen(vm)
                                Screen.Settings -> Settings(vm)
                                Screen.Play -> Player(vm, listen) { immersivePlayer = it }
                                Screen.Stats -> Stats(vm)
                            }
                        }
                }
            }
        }
    }
}
