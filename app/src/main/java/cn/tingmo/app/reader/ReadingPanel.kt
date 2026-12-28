package cn.tingmo.app

import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.*
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.*

@Composable
fun ReadingPanel(
    vm: Reader,
    ch: Chapter,
    book: Book,
    style: Appearance,
    jump: (Long, Int, String) -> Unit,
) {
    val s = vm.session
    val prefs = vm.preferences
    val requested = s.panel
    // Keep the outgoing panel's content and exact height until it has slid below the viewport.
    var last by remember(s) { mutableStateOf(requested) }
    SideEffect { if (requested.isNotEmpty()) last = requested }
    val panel = requested.ifEmpty { last }
    val title =
        when (panel) {
            "progress" -> "跳转进度"
            "style" -> "阅读排版"
            "bookmark" -> "书签与笔记"
            "search" -> "全文搜索"
            "toc" -> "目录与书签"
            "controls" -> "阅读设置"
            "auto" -> "自动翻页"
            "listen" -> "朗读"
            else -> "阅读"
        }
    fun dismiss() {
        s.panel = ""
    }
    AnimatedVisibility(
        requested.isNotEmpty(),
        enter = EnterTransition.None,
        exit = ExitTransition.None,
    ) {
        val height =
            when (panel) {
                "search",
                "toc" -> .86f
                "style",
                "controls" -> .67f
                "auto" -> .40f
                else -> .54f
            }
        val density = LocalDensity.current
        val maxListen =
            with(density) { (LocalWindowInfo.current.containerSize.height * .76f).toDp() }
        var pull by remember(panel) { mutableFloatStateOf(0f) }
        var dragging by remember(panel) { mutableStateOf(false) }
        val dragOffset by
            animateFloatAsState(pull, if (dragging) snap() else tween(160), label = "面板拖动")
        val drag = rememberDraggableState { delta -> pull = (pull + delta).coerceAtLeast(0f) }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Box(
                Modifier.matchParentSize()
                    .animateEnterExit(enter = fadeIn(tween(195)), exit = fadeOut(tween(185)))
                    .background(Color.Black.copy(alpha = .42f))
                    .pointerInput(Unit) { detectTapGestures { dismiss() } }
            )
            Surface(
                Modifier.widthIn(max = 700.dp)
                    .fillMaxWidth()
                    .then(
                        if (panel == "listen") Modifier.heightIn(max = maxListen)
                        else Modifier.fillMaxHeight(height)
                    )
                    .animateEnterExit(
                        enter =
                            slideInVertically(tween(240, easing = LinearOutSlowInEasing)) { it },
                        exit =
                            slideOutVertically(tween(195, easing = FastOutLinearInEasing)) { it },
                    )
                    .graphicsLayer { translationY = dragOffset }
                    .semantics { paneTitle = title },
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                color = colors.surface,
            ) {
                Column(Modifier.padding(horizontal = 18.dp).padding(top = 10.dp, bottom = 8.dp)) {
                    Row(
                        Modifier.draggable(
                            drag,
                            Orientation.Vertical,
                            onDragStarted = { dragging = true },
                            onDragStopped = { velocity ->
                                if (
                                    pull > 64 * density.density ||
                                        velocity > 850 * density.density &&
                                            pull > 8 * density.density
                                )
                                    dismiss()
                                else pull = 0f
                                dragging = false
                            },
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Heading(title, Modifier.weight(1f), 20)
                        if (panel == "style" || panel == "controls")
                            TextButton({
                                s.panel = if (panel == "style") "controls" else "style"
                            }) {
                                Text(if (panel == "style") "更多设置" else "排版")
                            }
                        Act(Icons.Rounded.Close, "关闭面板", click = ::dismiss)
                    }
                    when (panel) {
                        "progress" -> PositionPanel(vm, ch, book, jump)
                        "style" -> StylePanel(vm, style)
                        "controls" -> ControlPanel(vm, book)
                        "toc" -> CatalogPanel(vm, ch, book, jump)
                        "search" -> SearchPanel(vm, book, jump)
                        "bookmark" -> BookmarkForm(vm, book)
                        "auto" ->
                            Column(
                                Modifier.verticalScroll(rememberScrollState()),
                                verticalArrangement = gap,
                            ) {
                                Hint("轻触正文或返回即可停止。")
                                Range("每屏用时", prefs.int("autoTime", 14), 3..90, " 秒") {
                                    prefs.put("autoTime", it)
                                }
                                MainButton(
                                    if (s.auto) "停止自动翻页" else "开始自动翻页",
                                    Modifier.fillMaxWidth(),
                                ) {
                                    s.auto = !s.auto
                                    s.follow = false
                                    s.menu = false
                                    dismiss()
                                }
                            }
                        "listen" ->
                            Column(
                                Modifier.verticalScroll(rememberScrollState()),
                                verticalArrangement = gap,
                            ) listen@{
                                val current by vm.app.listening.collectAsStateWithLifecycle()
                                val work by vm.app.active.collectAsStateWithLifecycle()
                                val session = current?.takeIf { it.book.id == book.id }
                                var more by remember(ch.id) { mutableStateOf(false) }
                                val authorization by produceState<ListeningPlan?>(null, ch.book) {
                                    value = vm.io { vm.app.plans.read(ch.book) }
                                }
                                Hint("当前位置 · ${ch.title}", limit = 2)
                                fun start(make: Boolean) {
                                    dismiss()
                                    vm.listenHere(ch, make)
                                }
                                if (!ch.done) {
                                    MainButton(
                                        "从本页开始听",
                                        Modifier.fillMaxWidth(),
                                        vm.busy.isBlank(),
                                        Icons.Rounded.Headphones,
                                    ) {
                                        start(true)
                                    }
                                    val plan = authorization
                                    val note = when {
                                        plan == null -> "正在读取合成设置…"
                                        plan.enabled -> "按已授权计划自动合成 · ${plan.authorizationLabel()}"
                                        else -> "AI 配音 · 新增录音前确认费用"
                                    }
                                    Hint(note, Modifier.align(Alignment.CenterHorizontally))
                                    if (ch.ready > 0)
                                        OutlinedButton(
                                            { start(false) },
                                            Modifier.fillMaxWidth(),
                                            vm.busy.isBlank(),
                                        ) {
                                            Text("仅播放已缓存片段")
                                        }
                                } else
                                    MainButton(
                                        "从本页播放配音",
                                        Modifier.fillMaxWidth(),
                                        vm.busy.isBlank(),
                                        Icons.Rounded.Headphones,
                                    ) {
                                        start(true)
                                    }
                                work
                                    ?.takeIf { it.ch == ch.id && it.pageFirst > 0 }
                                    ?.let { p ->
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Hint(p.label, Modifier.weight(1f))
                                            TextButton(vm::pause) { Text("暂停制作") }
                                        }
                                    }
                                EngineChapter(vm, ch, primary = false)
                                if (session != null) {
                                    HorizontalDivider(color = colors.outlineVariant)
                                    val same = session.ch.id == ch.id
                                    val prefix = if (session.playing) "正在播放" else "上次听到"
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Hint("$prefix · ${session.ch.title}", Modifier.weight(1f), limit = 2)
                                        TextButton(
                                            {
                                                if (!same) s.follow = false
                                                vm.app.deck?.toggle()
                                                if (!session.playing && !session.waiting) {
                                                    s.auto = false
                                                    s.menu = false
                                                    dismiss()
                                                }
                                            },
                                        ) {
                                            Text(
                                                if (session.playing || session.waiting) "暂停"
                                                else "继续收听"
                                            )
                                        }
                                    }
                                    if (same)
                                        Toggle("跟随朗读翻页", s.follow) {
                                            s.follow = it
                                            s.auto = false
                                        }
                                }
                                HorizontalDivider(color = colors.outlineVariant)
                                TextButton({ more = !more }, Modifier.fillMaxWidth()) {
                                    Text(if (more) "收起选项" else "更多选项")
                                    Icon(
                                        if (more) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                        null,
                                        Modifier.size(18.dp),
                                    )
                                }
                                if (!more) return@listen
                                if (session != null)
                                    OutlinedButton(
                                        {
                                            dismiss()
                                            vm.openPlayer()
                                        },
                                        Modifier.fillMaxWidth(),
                                    ) {
                                        Text("打开播放器")
                                    }
                                if (!ch.done && (work?.pageFirst ?: 0) == 0) {
                                    FilledTonalButton(
                                        {
                                            dismiss()
                                            vm.prepare(listOf(ch))
                                        },
                                        Modifier.fillMaxWidth(),
                                        enabled = ch.queue == 0 && !vm.working,
                                    ) {
                                        Text(
                                            if (ch.queue > 0) "制作中"
                                            else if (ch.ready > 0) "继续本章配音" else "生成整章音频"
                                        )
                                    }
                                }
                                TextButton(
                                    {
                                        dismiss()
                                        vm.go(Screen.Chapter, book.id, ch.id)
                                    },
                                    Modifier.fillMaxWidth(),
                                ) {
                                    Text("查看台本与配音")
                                }
                            }
                    }
                }
            }
        }
    }
}

internal fun positionAt(chapters: List<Chapter>, fraction: Double): Pair<Long, Int> {
    var target = (chapters.sumOf { it.chars } * fraction.coerceIn(0.0, 1.0)).roundToInt()
    for (c in chapters) {
        if (target < c.chars) return c.id to target
        target -= c.chars
    }
    return chapters.last().let { it.id to it.chars }
}

@Composable
private fun PositionPanel(vm: Reader, ch: Chapter, book: Book, jump: (Long, Int, String) -> Unit) {
    val chapters = vm.data.chapters
    val fraction =
        (chapters.take(ch.no - 1).sumOf { it.chars } + vm.session.anchor.coerceIn(0, ch.chars))
            .toDouble() / book.chars.coerceAtLeast(1)
    val time = vm.preferences.int("seconds.${book.id}")
    var byChapter by rememberSaveable { mutableStateOf(false) }
    var value by rememberSaveable {
        mutableStateOf(String.format(Locale.ROOT, "%.2f", fraction * 100))
    }
    val pct = value.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }
    val dest =
        if (byChapter) value.toIntOrNull()?.let { chapters.getOrNull(it - 1) }?.let { it.id to 0 }
        else pct?.let { positionAt(chapters, it / 100.0) }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = gap) {
        Hint("全书 ${book.count} 章   ·   ${book.chars} 字   ·   已阅读 ${(time*1000L).clock()}")
        Chips(listOf("全书百分比", "指定章节"), if (byChapter) 1 else 0) {
            byChapter = it == 1
            value =
                if (byChapter) ch.no.toString()
                else String.format(Locale.ROOT, "%.2f", fraction * 100)
        }
        OutlinedTextField(
            value,
            { input ->
                if (input.length <= 8 && input.all { it.isDigit() || it == '.' }) value = input
            },
            Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text(if (byChapter) "章节序号" else "阅读进度 (%)") },
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = if (byChapter) KeyboardType.Number else KeyboardType.Decimal
                ),
        )
        if (!byChapter)
            InkSlider(
                (pct ?: 0.0).toFloat(),
                { value = String.format(Locale.ROOT, "%.2f", it) },
                valueRange = 0f..100f,
            )
        Hint(chapters.firstOrNull { it.id == dest?.first }?.title ?: "请输入范围内的数字")
        MainButton("跳转至此处", Modifier.fillMaxWidth(), dest != null) {
            if (dest != null) jump(dest.first, dest.second, "")
        }
    }
}

internal fun exportNotes(title: String, entries: List<Passage>) = buildString {
    appendLine("《$title》")
    entries.forEach {
        appendLine()
        appendLine("${it.title}  ·  第 ${it.offset+1} 字")
        appendLine(it.quote)
        if (it.note.isNotBlank()) appendLine("笔记　${it.note}")
    }
}

@Composable
private fun BookmarkForm(vm: Reader, book: Book) {
    val session = vm.session
    val p = session.pending ?: return
    var note by rememberSaveable(p) { mutableStateOf(p.note) }
    LaunchedEffect(p) {
        if (p.id == 0L) {
            val found = vm.io {
                vm.db.bookmarks(book.id).firstOrNull {
                    it.chapter == p.chapter && it.offset == p.offset
                }
            }
            if (found != null && note.isBlank()) note = found.note
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = gap) {
        Hint(p.title)
        Text(p.quote, maxLines = 4, overflow = TextOverflow.Ellipsis, lineHeight = 24.sp)
        OutlinedTextField(
            note,
            { note = it.take(1000) },
            Modifier.fillMaxWidth(),
            label = { Text("笔记 · 可选") },
            minLines = 2,
            maxLines = 5,
        )
        MainButton("保存书签", Modifier.fillMaxWidth()) {
            vm.run("保存书签") {
                vm.io { vm.db.bookmark(p.copy(note = note)) }
                vm.say("已保存书签")
            }
            session.panel = ""
            session.menu = false
        }
    }
}

@Composable
private fun ColumnScope.CatalogPanel(
    vm: Reader,
    ch: Chapter,
    book: Book,
    jump: (Long, Int, String) -> Unit,
) {
    var marks by remember { mutableStateOf(false) }
    var term by remember { mutableStateOf("") }
    var reverse by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf<Passage?>(null) }
    val changes by vm.db.changes.collectAsStateWithLifecycle()
    val saved by
        produceState(emptyList<Passage>(), changes) { value = vm.io { vm.db.bookmarks(book.id) } }
    val export =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
            uri ->
            if (uri != null)
                vm.run("导出书签") {
                    vm.io {
                        val notes = exportNotes(book.name, vm.db.bookmarks(book.id))
                        val stream =
                            vm.app.contentResolver.openOutputStream(uri, "wt") ?: error("无法打开目标文件")
                        stream.bufferedWriter(Charsets.UTF_8).use { it.write(notes) }
                    }
                    vm.say("已导出本书的书签和笔记")
                }
        }
    val choices =
        vm.data.chapters
            .filter { term.isBlank() || it.title.contains(term, true) || term == it.no.toString() }
            .let { if (reverse) it.asReversed() else it }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    LaunchedEffect(marks, reverse, term) {
        if (!marks)
            list.scrollToItem(
                if (term.isBlank()) (choices.indexOfFirst { it.id == ch.id } - 2).coerceAtLeast(0)
                else 0
            )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Chips(listOf("目录 ${book.count}", "书签 ${saved.size}"), if (marks) 1 else 0) {
            marks = it == 1
        }
        Spacer(Modifier.weight(1f))
        if (!marks) {
            Act(Icons.Rounded.MyLocation, "定位当前章节") {
                term = ""
                scope.launch {
                    list.scrollToItem(choices.indexOfFirst { it.id == ch.id }.coerceAtLeast(0))
                }
            }
            Act(Icons.Rounded.SwapVert, "正序或倒序") { reverse = !reverse }
        } else if (saved.isNotEmpty())
            Act(Icons.Rounded.FileDownload, "导出书签和笔记") {
                export.launch("${book.name.take(56)}-书签.txt")
            }
    }
    OutlinedTextField(
        term,
        { term = it },
        Modifier.fillMaxWidth(),
        singleLine = true,
        shape = small,
        placeholder = { Text(if (marks) "搜索摘录、笔记" else "章节名或序号") },
        trailingIcon = { if (term.isNotBlank()) Act(Icons.Rounded.Close, "清空") { term = "" } },
    )
    Spacer(Modifier.height(8.dp))
    if (marks) {
        val filtered = saved.filter { (it.note + it.quote + it.title).contains(term, true) }
        if (filtered.isEmpty()) Hint("没有匹配的书签。在正文中长按选择文字可以摘录。")
        LazyColumn(Modifier.weight(1f)) {
            items(filtered, key = { it.id }) { m ->
                Column(
                    Modifier.fillMaxWidth()
                        .clickable { jump(m.chapter, m.offset, "") }
                        .padding(vertical = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Hint(m.title, Modifier.weight(1f), colors.primary, 1)
                        Act(Icons.Rounded.Edit, "修改笔记") {
                            vm.session.pending = m
                            vm.session.panel = "bookmark"
                        }
                        Act(Icons.Rounded.DeleteOutline, "删除书签") { delete = m }
                    }
                    Text(m.quote, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (m.note.isNotBlank())
                        Hint(m.note, Modifier.padding(top = 8.dp), colors.secondary)
                }
                HorizontalDivider()
            }
        }
        delete?.let { mark ->
            Confirm("删除这条书签？", "摘录与笔记将一并删除。", "删除", { delete = null }) {
                vm.run("删除书签") { vm.io { vm.db.removeBookmark(mark.id) } }
                delete = null
            }
        }
    } else {
        if (choices.isEmpty()) Hint("没有匹配的章节")
        LazyColumn(Modifier.weight(1f), state = list) {
            items(choices, key = { it.id }) { c ->
                Row(
                    Modifier.fillMaxWidth()
                        .clip(small)
                        .background(
                            if (c.id == ch.id) colors.primaryContainer else Color.Transparent
                        )
                        .clickable {
                            if (c.id == ch.id) vm.session.panel = "" else jump(c.id, 0, "")
                        }
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Hint(c.no.toString().padStart(2, '0'), Modifier.widthIn(min = 34.dp))
                    Text(
                        c.title,
                        Modifier.weight(1f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (c.done) Hint("已缓存", Modifier.padding(start = 6.dp), colors.secondary)
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.SearchPanel(vm: Reader, book: Book, jump: (Long, Int, String) -> Unit) {
    var term by rememberSaveable { mutableStateOf(vm.session.selected) }
    var results by remember { mutableStateOf<List<Passage>?>(emptyList()) }
    val needle = term.trim()
    LaunchedEffect(needle) {
        if (needle.isEmpty()) {
            results = emptyList()
            return@LaunchedEffect
        }
        results = null
        delay(250)
        results = vm.io {
            val task = currentCoroutineContext()
            vm.db.search(book.id, needle) { task.isActive }
        }
    }
    OutlinedTextField(
        term,
        { term = it.take(100) },
        Modifier.fillMaxWidth(),
        singleLine = true,
        shape = small,
        placeholder = { Text("在全书原文中查找") },
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        trailingIcon = {
            if (term.isNotEmpty())
                Act(Icons.Rounded.Close, "清空搜索") {
                    term = ""
                    vm.session.selected = ""
                }
        },
    )
    val matches = results
    if (matches == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else if (needle.isNotBlank()) {
        Hint(
            if (matches.size >= 300) "显示前 300 处，请细化关键词" else "找到 ${matches.size} 处",
            Modifier.padding(vertical = 10.dp),
        )
        LazyColumn(Modifier.weight(1f)) {
            items(matches) { p ->
                Column(
                    Modifier.fillMaxWidth()
                        .clickable { jump(p.chapter, p.offset, needle) }
                        .padding(vertical = 12.dp)
                ) {
                    Hint(p.title, tint = colors.primary)
                    val index = p.quote.indexOf(needle, ignoreCase = true)
                    Text(
                        buildAnnotatedString {
                            if (index < 0) append(p.quote)
                            else {
                                append(p.quote.take(index))
                                withStyle(SpanStyle(background = Color(0x70E2AA4E))) {
                                    append(p.quote.substring(index, index + needle.length))
                                }
                                append(p.quote.drop(index + needle.length))
                            }
                        },
                        lineHeight = 24.sp,
                    )
                }
                HorizontalDivider()
            }
        }
    }
}
