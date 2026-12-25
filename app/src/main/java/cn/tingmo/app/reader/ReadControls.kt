package cn.tingmo.app

import android.view.KeyEvent
import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

@Composable
internal fun ControlPanel(vm: Reader, book: Book) {
    val prefs = vm.preferences
    var tab by remember { mutableIntStateOf(0) }
    Chips(listOf("显示", "点击区域", "按键", "净化", "重置"), tab) { tab = it }
    HorizontalDivider()
    key(tab) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (tab) {
                0 -> {
                    Section("说话人标记")
                    Chips(listOf("隐藏", "仅人物", "人物和旁白"), prefs.int("speakerMode", 1)) {
                        prefs.put("speakerMode", it)
                    }
                    Hint("拆好台本即可显示，不需要合成音频。标记不会写入原文。")
                    Toggle("跟随系统亮度", prefs.flag("systemBrightness", true)) {
                        prefs.put("systemBrightness", it)
                    }
                    if (!prefs.flag("systemBrightness", true))
                        Range("阅读亮度", prefs.int("brightness", 52), 2..100, "%") {
                            prefs.put("brightness", it)
                        }
                    Section("保持亮屏")
                    Chips(
                        listOf("跟随系统", "1 分钟", "3 分钟", "5 分钟", "10 分钟", "常亮"),
                        prefs.int("timeout"),
                    ) {
                        prefs.put("timeout", it)
                    }
                    Hint("在设定时间内保持亮屏，之后交给系统管理。操作正文会重新计时。")
                    Toggle("隐藏状态栏", prefs.flag("hideTop")) { prefs.put("hideTop", it) }
                    Toggle("隐藏导航栏", prefs.flag("hideBottom")) { prefs.put("hideBottom", it) }
                    if (prefs.flag("hideTop")) {
                        Toggle("使用刘海与挖孔区域", prefs.flag("cutout")) { prefs.put("cutout", it) }
                        Hint("开启后正文可延伸到摄像头区域，可调整上边距避开遮挡。")
                    }
                    Toggle("长按选字、复制与摘录", prefs.flag("select", true)) { prefs.put("select", it) }
                    Section("屏幕方向")
                    Chips(listOf("跟随系统", "竖向", "横向"), prefs.int("orientation")) {
                        prefs.put("orientation", it)
                    }
                    Hint("亮度和方向只在阅读界面生效。系统或分屏环境可能限制屏幕旋转。")
                }
                1 -> {
                    Toggle("点按翻页", prefs.flag("tap", true)) { prefs.put("tap", it) }
                    Hint("点选一个区域，再指定操作。中间保留为菜单入口。")
                    var target by remember { mutableIntStateOf(5) }
                    for (row in 0..2) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (column in 0..2) {
                            val i = row * 3 + column
                            Surface(
                                onClick = { target = i },
                                enabled = i != 4,
                                modifier = Modifier.weight(1f),
                                shape = small,
                                color =
                                    if (target == i) colors.primaryContainer
                                    else colors.surfaceContainer,
                            ) {
                                Text(
                                    prefs.zone(i).label,
                                    Modifier.padding(vertical = 17.dp),
                                    textAlign = TextAlign.Center,
                                    fontSize = 15.sp,
                                )
                            }
                        }
                    }
                    val actions = ReadAction.entries
                    Chips(actions.map { it.label }, prefs.zone(target).ordinal) {
                        prefs.put("zone$target", it)
                    }
                }
                2 -> {
                    Toggle("音量键翻页", prefs.flag("volume")) { prefs.put("volume", it) }
                    if (prefs.flag("volume"))
                        Toggle("朗读时也用音量键翻页", prefs.flag("volumeAudio")) {
                            prefs.put("volumeAudio", it)
                        }
                    var custom by remember { mutableStateOf(false) }
                    val customCodes = prefs.boundKeys()
                    val codes =
                        mutableListOf(
                            24 to "音量加",
                            25 to "音量减",
                            21 to "方向左",
                            22 to "方向右",
                            19 to "方向上",
                            20 to "方向下",
                            92 to "Page Up",
                            93 to "Page Down",
                            62 to "空格",
                        )
                    for (customCode in customCodes) if (codes.none { it.first == customCode })
                        codes += customCode to KeyEvent.keyCodeToString(customCode)
                    codes.forEach { (code, label) ->
                        if (code !in 24..25 || prefs.flag("volume")) {
                            var open by remember(code) { mutableStateOf(false) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(label, Modifier.weight(1f))
                                Box {
                                    TextButton({ open = true }) {
                                        Text(prefs.hardware(code)?.label ?: "无")
                                        Icon(Icons.Rounded.ArrowDropDown, null)
                                    }
                                    DropdownMenu(open, { open = false }) {
                                        hardwareActions.forEachIndexed { i, a ->
                                            DropdownMenuItem(
                                                { Text(a.label) },
                                                {
                                                    prefs.put("key$code", i)
                                                    open = false
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    OutlinedButton({ custom = true }, Modifier.fillMaxWidth()) { Text("绑定外接翻页器按键") }
                    if (custom) {
                        val focus = remember { FocusRequester() }
                        AlertDialog(
                            onDismissRequest = { custom = false },
                            title = { Text("按下翻页器按钮") },
                            text = {
                                Text(
                                    "记录可由应用接收的按键，返回键取消。",
                                    Modifier.focusRequester(focus)
                                        .onPreviewKeyEvent {
                                            val code = it.nativeKeyEvent.keyCode
                                            if (
                                                code in
                                                    setOf(
                                                        KeyEvent.KEYCODE_BACK,
                                                        KeyEvent.KEYCODE_HOME,
                                                        KeyEvent.KEYCODE_POWER,
                                                        KeyEvent.KEYCODE_UNKNOWN,
                                                    )
                                            )
                                                false
                                            else {
                                                if (
                                                    it.nativeKeyEvent.action == KeyEvent.ACTION_DOWN
                                                ) {
                                                    if (code in 24..25) prefs.put("volume", true)
                                                    prefs.put("key$code", 1)
                                                    custom = false
                                                }
                                                true
                                            }
                                        }
                                        .focusable(),
                                )
                            },
                            confirmButton = { TextButton({ custom = false }) { Text("取消") } },
                        )
                        LaunchedEffect(focus) { focus.requestFocus() }
                    }
                }
                3 -> {
                    val k = "rules.${book.id}"
                    var rules by remember { mutableStateOf(prefs.str(k)) }
                    var invalid by remember { mutableStateOf("") }
                    Toggle("长段落按标点分段", prefs.flag("split")) { prefs.put("split", it) }
                    Toggle("启用本书替换规则", prefs.flag("purify.${book.id}", true)) {
                        prefs.put("purify.${book.id}", it)
                    }
                    Hint("每行一条，按原文逐字匹配。等号后留空可去掉重复广告语。只改变阅读显示，原文、搜索、书签位置和配音保留。")
                    OutlinedTextField(
                        rules,
                        {
                            rules = it
                            invalid = ""
                        },
                        Modifier.fillMaxWidth(),
                        minLines = 5,
                        maxLines = 8,
                        label = { Text("原词=替换词") },
                        placeholder = { Text("请收藏本站=\n小張=小张") },
                    )
                    if (invalid.isNotEmpty()) Hint(invalid, tint = colors.error)
                    MainButton("保存替换规则", Modifier.fillMaxWidth()) {
                        try {
                            replacementRules(rules)
                            prefs.put(k, rules)
                            vm.session.panel = ""
                            vm.session.menu = false
                        } catch (e: Exception) {
                            invalid = e.userMessage()
                        }
                    }
                }
                else -> {
                    Hint("恢复所有主题、排版、显示、按键和点击区域。保留书籍、阅读进度、书签、每本书的替换规则与配音。")
                    var reset by remember { mutableStateOf(false) }
                    OutlinedButton({ reset = true }, Modifier.fillMaxWidth()) { Text("恢复阅读默认设置") }
                    if (reset)
                        Confirm("恢复默认设置？", "将覆盖当前阅读偏好。", "恢复", { reset = false }) {
                            prefs.clear()
                            reset = false
                            vm.session.panel = ""
                        }
                }
            }
        }
    }
}
