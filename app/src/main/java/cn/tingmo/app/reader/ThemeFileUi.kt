package cn.tingmo.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
private fun ThemeSample(vm: Reader, t: ReaderThemeProfile) {
    val color = Color(t.ink)
    val family =
        remember(vm.preferences, t.int("font"), t.int("weight")) {
            FontFamily(
                vm.preferences.typeface(Typesetting(font = t.int("font"), weight = t.int("weight")))
            )
        }
    val size = t.int("size")
    val heading = size + t.int("titleSize")
    Column(
        Modifier.fillMaxWidth()
            .heightIn(max = 200.dp)
            .background(Color(t.paper), small)
            .verticalScroll(rememberScrollState())
            .padding(t.int("left").dp, t.int("top").dp, t.int("right").dp, t.int("bottom").dp)
    ) {
        if (t.int("title") != 2)
            Text(
                "第一章  初晴",
                Modifier.fillMaxWidth()
                    .padding(top = t.int("aboveTitle").dp, bottom = t.int("belowTitle").dp),
                color = color,
                fontFamily = family,
                fontSize = heading.sp,
                lineHeight = (heading + t.int("line")).sp,
                textAlign = if (t.int("title") == 1) TextAlign.Center else TextAlign.Start,
            )
        listOf("雨停了。屋檐下，最后一颗水珠落进青苔里。", "推开窗，河岸对面的灯一盏盏亮了起来。").forEachIndexed { i, s ->
            if (i != 0) Spacer(Modifier.height(t.int("paragraph").dp))
            Text(
                s,
                Modifier.fillMaxWidth(),
                color = color,
                fontFamily = family,
                fontSize = size.sp,
                letterSpacing = (size * t.int("letter") / 100f).sp,
                lineHeight = (size + t.int("line")).sp,
                textDecoration =
                    if (t.flag("underline")) TextDecoration.Underline else TextDecoration.None,
                textAlign = if (t.flag("justify")) TextAlign.Justify else TextAlign.Start,
                style =
                    LocalTextStyle.current.copy(
                        textIndent = TextIndent(firstLine = (size * t.int("indent")).sp)
                    ),
            )
        }
    }
}

@Composable
private fun ThemeEditor(
    vm: Reader,
    initial: ReaderThemeProfile,
    duplicate: (String) -> Boolean,
    close: () -> Unit,
    save: (ReaderThemeProfile) -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    val t = draft
    val available = vm.busy.isBlank()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val name = t.name.trim()
    val error =
        when {
            !ThemeFile.validName(name) -> "请填写主题名，避开文件名特殊符号。"
            duplicate(name) -> "已有同名主题，请换一个名称。"
            t.paper == t.ink -> "文字和纸张需要不同的颜色。"
            else -> ""
        }
    @Composable
    fun field(key: String, label: String, suffix: String = "") {
        Range(label, t.int(key), checkNotNull(ArchiveSettings.readingRange(key)), suffix) {
            draft = draft.change(key, it)
        }
    }
    @Composable
    fun toggle(key: String, label: String) {
        Toggle(label, t.flag(key)) { draft = draft.change(key, it) }
    }
    @Composable
    fun choices(key: String, labels: List<String>) {
        Chips(labels, t.int(key)) { draft = draft.change(key, it) }
    }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.padding(12.dp).widthIn(max = 580.dp).fillMaxWidth().imePadding(),
            shape = regular,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("编辑阅读主题", Modifier.weight(1f))
                    Act(Icons.Rounded.Close, "取消编辑", available, close)
                }
                BoxWithConstraints(Modifier.weight(1f, fill = false)) {
                    val large = maxHeight >= 360.dp
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (large) ThemeSample(vm, t)
                        Chips(listOf("配色", "文字", "间距", "标题", "页眉页脚", "其他"), tab) { tab = it }
                        key(tab) {
                            Column(
                                Modifier.weight(1f, fill = false)
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (!large) ThemeSample(vm, t)
                                when (tab) {
                                    0 -> {
                                        OutlinedTextField(
                                            t.name,
                                            { draft = t.copy(name = it.take(36)) },
                                            Modifier.fillMaxWidth(),
                                            label = { Text("主题名") },
                                            singleLine = true,
                                        )
                                        ColorEdit("纸张", t.paper) { draft = draft.copy(paper = it) }
                                        ColorEdit("文字", t.ink) { draft = draft.copy(ink = it) }
                                        val a = Color(t.paper).luminance() + .05f
                                        val b = Color(t.ink).luminance() + .05f
                                        if (maxOf(a, b) / minOf(a, b) < 4.5f)
                                            Hint("当前文字与底色的对比较低。", tint = colors.error)
                                        TextButton({
                                            draft = t.copy(ink = t.paper, paper = t.ink)
                                        }) {
                                            Text("交换纸张与文字颜色")
                                        }
                                        Section("应用到阅读器中的主题位置")
                                        choices("theme", papers.map { it.name })
                                        val p = papers[t.target]
                                        TextButton({
                                            draft = t.copy(paper = p.page, ink = p.ink)
                                        }) {
                                            Text("采用「${p.name}」的默认配色")
                                        }
                                    }
                                    1 -> {
                                        field("size", "字号", " sp")
                                        choices("font", readerFonts)
                                        choices("weight", listOf("常规", "加粗", "细体"))
                                        toggle("underline", "下划线")
                                        toggle("justify", "两端对齐")
                                        toggle("bottomAlign", "分页时底部对齐")
                                        toggle("split", "长段落按标点分段")
                                    }
                                    2 -> {
                                        field("letter", "字间距", "%")
                                        field("line", "行间距")
                                        field("paragraph", "段间距")
                                        field("indent", "首行缩进", " 字")
                                        field("left", "左边距")
                                        field("right", "右边距")
                                        field("top", "上边距")
                                        field("bottom", "下边距")
                                    }
                                    3 -> {
                                        choices("title", listOf("靠左", "居中", "隐藏"))
                                        field("titleSize", "标题比正文大", " sp")
                                        field("aboveTitle", "标题上间距")
                                        field("belowTitle", "标题下间距")
                                    }
                                    4 ->
                                        for ((slot, label) in
                                            listOf("top" to "页眉", "bottom" to "页脚")) {
                                            toggle("show$slot", "显示$label")
                                            if (t.flag("show$slot")) {
                                                listOf("左侧", "居中", "右侧").forEachIndexed { i, align
                                                    ->
                                                    Hint("$label · $align")
                                                    choices("$slot$i", tipOptions)
                                                }
                                                toggle("line$slot", "显示分隔线")
                                                field("margin$slot", "水平边距")
                                                field("space$slot", "垂直边距")
                                            }
                                        }
                                    else -> {
                                        Section("翻页")
                                        choices("turn", Turn.entries.map { it.label })
                                        Section("显示文字")
                                        choices("transform", listOf("原文", "转简体", "转繁体"))
                                        toggle("image", "使用本机背景图")
                                        if (t.flag("image")) field("opacity", "图片不透明度", "%")
                                        Hint("仅使用本机已导入的字体和背景，缺少时回退为系统字体和纯色纸张。示例只预览文字排版与底色。")
                                    }
                                }
                            }
                        }
                    }
                }
                if (error.isNotBlank()) Hint(error, tint = colors.error)
                MainButton("保存主题", Modifier.fillMaxWidth(), available && error.isEmpty()) {
                    save(t.copy(name = name))
                }
            }
        }
    }
}

@Composable
fun ReaderThemeTools(vm: Reader, compact: Boolean = false) {
    var show by rememberSaveable { mutableStateOf(false) }
    var saved by remember(vm.preferences) { mutableStateOf(ThemeFile.all(vm.app)) }
    var editing by remember { mutableStateOf<ReaderThemeProfile?>(null) }
    var original by remember { mutableStateOf("") }
    var remove by remember { mutableStateOf<ReaderThemeProfile?>(null) }
    var apply by remember { mutableStateOf<ReaderThemeProfile?>(null) }
    var importing by remember { mutableStateOf<List<ReaderThemeProfile>>(emptyList()) }
    var outgoing by rememberSaveable { mutableStateOf("") }
    val idle = vm.busy.isEmpty()
    val resolver = vm.app.contentResolver
    fun update(list: List<ReaderThemeProfile>) {
        vm.run("保存主题") {
            vm.io { ThemeFile.save(vm.app, list) }
            saved = list
            editing = null
            importing = emptyList()
            remove = null
        }
    }
    val read =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                vm.run("检查主题文件") {
                    importing = vm.io {
                        resolver.openInputStream(uri)?.use { ThemeFile.read(it) }
                            ?: error("无法读取主题文件")
                    }
                }
        }
    val write =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            if (uri != null)
                vm.run("导出阅读主题") {
                    val list =
                        if (outgoing.isBlank()) saved else saved.filter { it.name == outgoing }
                    check(list.isNotEmpty())
                    vm.io {
                        resolver.openOutputStream(uri, "wt")?.use {
                            it.write(ThemeFile.encode(list).toByteArray())
                        } ?: error("无法写入主题文件")
                    }
                    vm.say("已导出 ${list.size} 套主题")
                }
        }
    if (compact)
        OutlinedButton({ show = true }, Modifier.fillMaxWidth(), enabled = idle) { Text("管理自定义主题") }
    else
        Panel {
            Heading("自定义阅读主题")
            Hint("已保存 ${saved.size} 套。可调整配色、排版、页眉页脚和翻页方式，用 JSON 文件交换主题。")
            OutlinedButton({ show = true }, Modifier.fillMaxWidth(), enabled = idle) {
                Text("管理自定义主题")
            }
        }
    if (!show) return
    Modal("我的阅读主题", { show = false }) {
        MainButton("从当前阅读样式新建", Modifier.fillMaxWidth(), idle && saved.size < ThemeFile.MAX) {
            original = ""
            val name =
                generateSequence(1) { it + 1 }
                    .map { "自定义主题 $it" }
                    .first { n -> saved.none { it.name == n } }
            editing = ThemeFile.capture(vm.preferences, name)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                { read.launch(arrayOf("application/json", "text/*", "application/octet-stream")) },
                Modifier.weight(1f),
                enabled = idle,
            ) {
                Text("导入 JSON")
            }
            OutlinedButton(
                {
                    outgoing = ""
                    write.launch("听墨阅读主题.json")
                },
                Modifier.weight(1f),
                enabled = idle && saved.isNotEmpty(),
            ) {
                Text("全部导出")
            }
        }
        Hint("最多保存 ${ThemeFile.MAX} 套。导出只含样式，不含书籍、密钥、字体和图片文件。")
        for (t in saved) {
            HorizontalDivider()
            Heading(t.name, size = 16)
            Text(
                "山间新雨后  ·  ${t.int("size")} sp",
                Modifier.fillMaxWidth().background(Color(t.paper), small).padding(14.dp),
                color = Color(t.ink),
                fontSize = 18.sp,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ apply = t }, Modifier.weight(1f), enabled = idle) { Text("预览并应用") }
                Act(Icons.Rounded.Edit, "编辑${t.name}", idle) {
                    original = t.name
                    editing = t
                }
                Act(Icons.Rounded.FileDownload, "导出${t.name}", idle) {
                    outgoing = t.name
                    write.launch("${t.name}.json")
                }
                Act(Icons.Rounded.DeleteOutline, "删除${t.name}", idle) { remove = t }
            }
        }
    }
    editing?.let { t ->
        ThemeEditor(
            vm,
            t,
            { n -> saved.any { it.name == n && it.name != original } },
            { editing = null },
        ) { value ->
            update(
                if (original.isEmpty()) saved + value
                else saved.map { if (it.name == original) value else it }
            )
        }
    }
    remove?.let { t ->
        Confirm("删除「${t.name}」？", "只删除已保存的方案，当前阅读器样式保持不变。", "删除", { remove = null }) {
            update(saved - t)
        }
    }
    apply?.let { t ->
        Modal("应用「${t.name}」", { apply = null }) {
            ThemeSample(vm, t)
            Hint("将替换「${papers[t.target].name}」的配色并切换到该主题。翻页、页眉页脚、简繁转换和长段分段会应用到所有主题。建议先保存当前样式。")
            if (vm.preferences.flag("shared", true)) Hint("已开启共用排版，字号和间距等也将应用到所有主题。")
            if (t.flag("image") || t.int("font") == 4) Hint("使用本机的背景或字体文件。缺少时回退为纯色和系统字体。")
            MainButton("应用到阅读器", Modifier.fillMaxWidth(), idle) {
                vm.run("应用主题") {
                    vm.io { ThemeFile.apply(vm.app, t) }
                    vm.preferences = ReadingSettings(vm.app)
                    apply = null
                    show = false
                    vm.say("已应用「${t.name}」")
                }
            }
        }
    }
    if (importing.isNotEmpty())
        Modal("导入 ${importing.size} 套主题", { importing = emptyList() }) {
            Hint("新主题会追加到列表。同名但样式不同的方案会自动改名，完全相同的方案会跳过。")
            importing.forEach { t ->
                Text(
                    "${t.name} · ${t.int("size")} sp",
                    Modifier.fillMaxWidth().background(Color(t.paper), small).padding(12.dp),
                    color = Color(t.ink),
                )
            }
            val result = runCatching { ThemeFile.merge(saved, importing) }
            result.exceptionOrNull()?.let { Hint(it.message.orEmpty(), tint = colors.error) }
            MainButton("确认导入", Modifier.fillMaxWidth(), idle && result.isSuccess) {
                update(result.getOrThrow())
            }
        }
}
