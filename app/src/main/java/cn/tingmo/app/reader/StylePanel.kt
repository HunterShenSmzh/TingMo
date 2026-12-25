package cn.tingmo.app

import android.os.Build
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.*

@Composable
internal fun Range(
    label: String,
    value: Int,
    range: IntRange,
    suffix: String = "",
    change: (Int) -> Unit,
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), fontSize = 15.sp)
            Act(Icons.Rounded.Remove, "减小$label", value > range.first) { change(value - 1) }
            Text(
                "$value$suffix",
                Modifier.widthIn(min = 44.dp),
                textAlign = TextAlign.Center,
                fontSize = 14.sp,
            )
            Act(Icons.Rounded.Add, "增大$label", value < range.last) { change(value + 1) }
        }
        InkSlider(
            value.toFloat(),
            { v ->
                val n = v.roundToInt()
                if (value != n) change(n)
            },
            Modifier.fillMaxWidth().height(36.dp).semantics { contentDescription = label },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first - 1).coerceAtLeast(0),
        )
    }
}

@Composable
internal fun Toggle(label: String, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(enabled, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), fontSize = 15.sp)
        Switch(checked = enabled, onCheckedChange = null)
    }
}

@Composable
internal fun Section(label: String) {
    Text(
        label,
        Modifier.padding(top = 8.dp),
        fontSize = 14.sp,
        color = colors.primary,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
internal fun StylePanel(vm: Reader, style: Appearance) {
    val prefs = vm.preferences
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Chips(listOf("字体", "主题", "翻页", "间距", "边距", "标题", "页眉页脚"), tab) { tab = it }
    HorizontalDivider()
    val t = style.type
    fun change(name: String, v: Any) = prefs.put(prefs.key(name), v)
    val font =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                vm.run("导入字体") {
                    vm.io { prefs.import(uri, true) }
                    prefs.put("fontVersion", prefs.int("fontVersion") + 1)
                    change("font", 4)
                }
        }
    val image =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                vm.run("导入背景") {
                    vm.io { prefs.import(uri, false) }
                    prefs.put("imageVersion", prefs.int("imageVersion") + 1)
                    prefs.put("image.${prefs.theme}", true)
                }
        }
    key(tab) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).fillMaxWidth().padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            when (tab) {
                0 -> {
                    Range("字号", t.size, 12..44, " sp") { change("size", it) }
                    Chips(readerFonts, t.font) {
                        if (it == 4 && t.version == 0) font.launch(arrayOf("*/*"))
                        else change("font", it)
                    }
                    Chips(listOf("常规", "加粗", "细体"), t.weight) { change("weight", it) }
                    Toggle("文字下划线", t.underline) { change("underline", it) }
                    OutlinedButton({ font.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) {
                        Text("导入字体文件  TTF / OTF / TTC")
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        Section("简繁转换 · 仅影响显示")
                        Chips(listOf("原文", "转简体", "转繁体"), t.transform) {
                            prefs.put("transform", it)
                        }
                    }
                }
                1 -> {
                    ThemeChoices(prefs)
                    ReaderThemeTools(vm, compact = true)
                    Toggle("所有主题共用排版", prefs.flag("shared", true)) { prefs.put("shared", it) }
                    ColorEdit("纸张", style.page) { prefs.put("paper.${prefs.theme}", it) }
                    ColorEdit("文字", style.ink) { prefs.put("ink.${prefs.theme}", it) }
                    TextButton({
                        prefs.put("paper.${prefs.theme}", papers[prefs.theme].page)
                        prefs.put("ink.${prefs.theme}", papers[prefs.theme].ink)
                        prefs.put("image.${prefs.theme}", false)
                    }) {
                        Text("恢复当前主题配色")
                    }
                    OutlinedButton({ image.launch(arrayOf("image/*")) }, Modifier.fillMaxWidth()) {
                        Text("选择本地背景图片")
                    }
                    if (prefs.int("imageVersion") > 0) {
                        Toggle("使用背景图片", style.pic > 0) { prefs.put("image.${prefs.theme}", it) }
                        Range("图片不透明度", style.opacity, 5..100, "%") { prefs.put("opacity", it) }
                    }
                }
                2 -> {
                    Section("翻页效果")
                    Chips(Turn.entries.map { it.label }, style.turn.ordinal) {
                        prefs.put("turn", it)
                    }
                    Hint(
                        when (style.turn) {
                            Turn.Scroll -> "上下滑动阅读，轻点正文中间呼出菜单。"
                            Turn.Curl -> "左右拖动翻页，拖回原处取消。轻点正文中间呼出菜单。"
                            else -> "左右滑动或轻点两侧翻页，轻点正文中间呼出菜单。"
                        }
                    )
                    if (style.turn == Turn.Scroll)
                        Toggle("连续滚动到相邻章节", prefs.flag("continuous", true)) {
                            prefs.put("continuous", it)
                        }
                    else Toggle("横屏双页", prefs.flag("spread", true)) { prefs.put("spread", it) }
                    Toggle("点按翻页", prefs.flag("tap", true)) { prefs.put("tap", it) }
                    Toggle("音量键翻页", prefs.flag("volume")) { prefs.put("volume", it) }
                    TextButton({ vm.session.panel = "controls" }) { Text("设置点击区域和按键") }
                }
                3 -> {
                    Range("字间距", t.letter, -5..30, "%") { change("letter", it) }
                    Range("行间距", t.line, 0..32) { change("line", it) }
                    Range("段间距", t.paragraph, 0..40) { change("paragraph", it) }
                    Range("首行缩进", t.indent, 0..4, " 字") { change("indent", it) }
                    Toggle("两端对齐", t.justify) { change("justify", it) }
                    Toggle("分页时底部对齐", t.bottomAlign) { change("bottomAlign", it) }
                }
                4 -> {
                    Range("左边距", t.left, 0..68) { change("left", it) }
                    Range("右边距", t.right, 0..68) { change("right", it) }
                    Range("上边距", t.top, 0..72) { change("top", it) }
                    Range("下边距", t.bottom, 0..72) { change("bottom", it) }
                }
                5 -> {
                    Chips(listOf("靠左", "居中", "隐藏"), t.title) { change("title", it) }
                    Range("标题比正文大", t.titleSize, 0..16, " sp") { change("titleSize", it) }
                    Range("标题上间距", t.aboveTitle, 0..56) { change("aboveTitle", it) }
                    Range("标题下间距", t.belowTitle, 0..56) { change("belowTitle", it) }
                }
                else -> {
                    for (header in listOf(true, false)) {
                        val name = if (header) "top" else "bottom"
                        Toggle(if (header) "显示页眉" else "显示页脚", prefs.flag("show$name", true)) {
                            prefs.put("show$name", it)
                        }
                        if (prefs.flag("show$name", true)) {
                            val def = if (header) listOf(2, 0, 3) else listOf(6, 5, 4)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (i in 0..2) {
                                    var open by remember { mutableStateOf(false) }
                                    Box(Modifier.weight(1f)) {
                                        OutlinedButton(
                                            { open = true },
                                            Modifier.fillMaxWidth(),
                                            contentPadding = PaddingValues(6.dp),
                                        ) {
                                            Text(tipOptions[prefs.int("$name$i", def[i])])
                                        }
                                        DropdownMenu(open, { open = false }) {
                                            tipOptions.forEachIndexed { index, choice ->
                                                DropdownMenuItem(
                                                    { Text(choice) },
                                                    {
                                                        prefs.put("$name$i", index)
                                                        open = false
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            Toggle("分隔线", prefs.flag("line$name")) { prefs.put("line$name", it) }
                            Range("水平边距", prefs.int("margin$name", 22), 0..64) {
                                prefs.put("margin$name", it)
                            }
                            Range("垂直边距", prefs.int("space$name", 8), 0..18) {
                                prefs.put("space$name", it)
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemeChoices(prefs: ReadingSettings) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        papers.forEachIndexed { i, theme ->
            Column(
                Modifier.clip(small).clickable { prefs.theme(i) }.padding(3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.size(48.dp)
                        .background(Color(prefs.int("paper.$i", theme.page)), CircleShape)
                        .border(
                            if (i == prefs.theme) 2.dp else 1.dp,
                            if (i == prefs.theme) colors.primary else colors.outlineVariant,
                            CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("文", fontSize = 20.sp, color = Color(prefs.int("ink.$i", theme.ink)))
                }
                Hint(theme.name)
            }
        }
    }
}

@Composable
internal fun ColorEdit(label: String, value: Int, apply: (Int) -> Unit) {
    var text by
        remember(value) { mutableStateOf(String.format(Locale.ROOT, "%06X", value and 0xffffff)) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(44.dp)
                .clip(CircleShape)
                .background(Color(value))
                .border(1.dp, colors.outlineVariant, CircleShape)
                .clickable(onClickLabel = "调整${label}颜色") { expanded = !expanded },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Rounded.Colorize,
                "调整${label}颜色",
                tint = if (Color(value).luminance() > .45f) Color.Black else Color.White,
            )
        }
        OutlinedTextField(
            text,
            { text = it.uppercase().filter { c -> c in "0123456789ABCDEF" }.take(6) },
            Modifier.weight(1f),
            label = { Text("$label · RGB") },
            prefix = { Text("#") },
            singleLine = true,
        )
        TextButton({ apply(text.toInt(16) or 0xff000000.toInt()) }, enabled = text.length == 6) {
            Text("应用")
        }
    }
    if (expanded)
        Column {
            listOf("红", "绿", "蓝").forEachIndexed { i, name ->
                val shift = (2 - i) * 8
                val level = value shr shift and 255
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.width(32.dp))
                    InkSlider(
                        level.toFloat(),
                        { v ->
                            apply((value and (255 shl shift).inv()) or (v.roundToInt() shl shift))
                        },
                        Modifier.weight(1f),
                        valueRange = 0f..255f,
                    )
                    Text(level.toString(), Modifier.width(36.dp), textAlign = TextAlign.End)
                }
            }
        }
}
