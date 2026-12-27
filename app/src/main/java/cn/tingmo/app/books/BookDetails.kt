package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable
fun SizeLabel(b: Bill) {
    Hint("音频占用 " + String.format(java.util.Locale.ROOT, "%.2f MB", b.bytes / 1048576.0))
}

internal fun Chapter.isAppendix() =
    listOf(
            "后记",
            "後記",
            "作者的话",
            "作者的話",
            "译后记",
            "后序",
            "卷末跋",
            "鸣谢",
            "鳴謝",
            "致谢",
            "致謝",
            "出版信息",
            "出版資訊",
            "版权页",
            "版權頁",
            "afterword",
            "acknowledgments",
            "copyright",
        )
        .any {
            title.contains(it, ignoreCase = true)
        }

@Composable
fun BookScreen(vm: Reader) {
    val b = vm.data.book!!
    val work by vm.app.active.collectAsStateWithLifecycle()
    val chapters = vm.data.chapters
    val shelf = rememberShelfIndex(vm)
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val description by
        produceState<String?>(null, b.id, revision) { value = vm.io { vm.db.description(b.id) } }
    var edit by rememberSaveable { mutableStateOf(false) }
    var groups by remember { mutableStateOf(false) }
    var manage by remember { mutableStateOf(false) }
    var del by remember { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable(b.id) { mutableStateOf(false) }
    var only by rememberSaveable { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val resume =
        chapters.firstOrNull { it.id == b.chapter && it.ready > 0 }
            ?: chapters.firstOrNull { it.done }
    val shown = chapters.filter {
        (query.isBlank() || it.title.contains(query, true) || query == it.no.toString()) &&
            when (only) {
                1 -> it.done
                2 -> !it.done
                3 -> it.error.isNotBlank()
                else -> true
            }
    }
    val spoken =
        chapters.firstOrNull { it.id == b.reading && it.chars > 0 }
            ?: chapters.firstOrNull { it.chars > 0 }
    val narrate = spoken?.let { chapterNarration(vm, it) }
    val reading = spoken?.takeIf { it.id == b.reading }
    var playlist by remember { mutableStateOf(false) }
    if (playlist) PlayQueue(vm, b.id) { playlist = false }
    var queues by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    if (history) ListeningLog(vm, b.id) { history = false }
    if (queues)
        Modal("读听进度", { queues = false }) {
            if (reading != null) {
                Hint("上次阅读 · ${reading.title}", limit = 2)
                ShortAction("从阅读处听", Icons.Rounded.Headphones, Modifier.fillMaxWidth()) {
                    queues = false
                    vm.listenHere(reading, make = false, fromBook = b)
                }
                if (!reading.done) Hint("当前位置缺少录音时，先到制作页确认范围和费用。")
            }
            if (b.chapter != 0L) {
                Hint("上次收听 · ${b.last}", limit = 2)
                ShortAction("从收听处读", Icons.Rounded.AutoStories, Modifier.fillMaxWidth()) {
                    queues = false
                    vm.readFromListening(b)
                }
            }
            if (reading != null || b.chapter != 0L) HorizontalDivider()
            ShortAction("播放队列", Icons.AutoMirrored.Rounded.QueueMusic, Modifier.fillMaxWidth()) {
                queues = false
                playlist = true
            }
            ShortAction("收听记录", Icons.Rounded.History, Modifier.fillMaxWidth()) {
                queues = false
                history = true
            }
        }
    Bar("书籍详情", vm::back) {
        ThemeButton(vm)
        Act(Icons.Rounded.History, "读听进度") { queues = true }
        Act(Icons.Rounded.MoreHoriz, "管理书籍") { manage = true }
    }
    if (edit && description != null) EditShelfBook(vm, b, description.orEmpty()) { edit = false }
    if (groups) ShelfGroups(vm, shelf, setOf(b.id)) { groups = false }

    if (manage)
        BookManagement(
            vm,
            b,
            description,
            shelf,
            close = { manage = false },
            editBook = { edit = true },
            editGroups = { groups = true },
            requestRemoval = { del = it },
        )
    if (del == 2) RemoveBooksDialog(vm, listOf(b), { del = 0 }) { vm.go(Screen.Home) }
    if (del == 1)
        Confirm(
            "清空音频？",
            "保留原文、台本和角色。再次生成可能产生费用。",
            "确认",
            { del = 0 },
        ) {
            vm.change(b.id, { vm.db.clear(b.id) })
            del = 0
        }

    LazyColumn(
        state = list,
        contentPadding = pagePadding,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Cover(b, 80)
                Column(
                    Modifier.weight(1f).padding(start = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Heading(b.name, size = 20, limit = 3)
                    if (b.author.isNotBlank()) Hint(b.author)
                    Hint("${b.count} 章 · ${b.chars} 字 · ${b.format.substringBefore(" · ")}")
                    if (b.ready > 0) {
                        LinearProgressIndicator(
                            progress = { b.ready.toFloat() / b.count },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Hint("已缓存 ${b.ready} 章", tint = colors.primary)
                    }
                }
            }
            if (!description.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Hint(description.orEmpty(), Modifier.clickable { manage = true }, limit = 3)
            }
            Spacer(Modifier.height(18.dp))
            val scale = LocalDensity.current.fontScale
            FlowRow(
                Modifier.fillMaxWidth(),
                maxItemsInEachRow = if (scale > 1.35f) 1 else 2,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MainButton(
                    if (b.reading == 0L) "开始阅读" else "继续阅读",
                    Modifier.weight(1f),
                    icon = Icons.Rounded.AutoStories,
                ) {
                    vm.read(b, b.reading.takeIf { it != 0L } ?: chapters.first().id)
                }
                FilledTonalButton(
                    {
                        if (resume != null) vm.play(resume.id) else narrate?.invoke()
                    },
                    Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(15.dp),
                    enabled = resume != null || (spoken != null && !vm.working),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Icon(
                        if (resume == null) Icons.Rounded.Headphones else Icons.Rounded.PlayArrow,
                        null,
                        Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (resume == null) "开始听书"
                        else if (resume.id == b.chapter) "继续收听" else "开始收听",
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            if (spoken != null) {
                Surface(shape = small, color = colors.surface) {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        maxItemsInEachRow = if (scale > 1.35f) 1 else 2,
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        ShortAction("角色与音色", Icons.Rounded.PeopleOutline, Modifier.weight(1f)) {
                            vm.go(Screen.Cast, b.id)
                        }
                        ShortAction("制作有声书", Icons.Rounded.GraphicEq, Modifier.weight(1f)) {
                            vm.go(Screen.Workshop, b.id)
                        }
                    }
                }
            }
        }
        item {
            val filters = listOf("全部", "已缓存", "未完成", "暂停中")
            var filtering by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Heading("目录", Modifier.weight(1f), size = 19)
                if (b.chapter != 0L || b.reading != 0L)
                    Act(Icons.Rounded.MyLocation, "定位进度") {
                        only = 0
                        query = ""
                        searching = false
                        scope.launch {
                            withFrameNanos {}
                            val chapterId = b.reading.takeIf { it != 0L } ?: b.chapter
                            val chapterIndex = chapters.indexOfFirst { it.id == chapterId }
                            if (chapterIndex >= 0) list.scrollToItem(chapterIndex + 2)
                        }
                    }
                if (chapters.size > 6 || searching)
                    Act(
                        if (searching) Icons.Rounded.Close else Icons.Rounded.Search,
                        if (searching) "关闭搜索" else "搜索章节",
                    ) {
                        searching = !searching
                        if (!searching) query = ""
                    }
                Box {
                    if (only == 0) Act(Icons.Rounded.FilterList, "筛选章节") { filtering = true }
                    else
                        TextButton({ filtering = true }) {
                            Text(filters[only])
                            Icon(Icons.Rounded.ArrowDropDown, null)
                        }
                    DropdownMenu(filtering, { filtering = false }) {
                        filters.forEachIndexed { i, label ->
                            DropdownMenuItem(
                                { Text(label) },
                                {
                                    only = i
                                    filtering = false
                                },
                                trailingIcon = { if (i == only) Icon(Icons.Rounded.Check, null) },
                            )
                        }
                    }
                }
            }
            if (searching) {
                OutlinedTextField(
                    query,
                    { query = it },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = small,
                    leadingIcon = { Icon(Icons.Rounded.Search, null) },
                    placeholder = { Text("搜索章节名或序号") },
                )
            }
        }
        if (shown.isEmpty())
            item {
                Hint("未找到匹配的章节")
                TextButton({
                    only = 0
                    query = ""
                    searching = false
                }) {
                    Text("查看全部章节")
                }
            }
        items(shown, key = { it.id }) { c ->
            ChapterRow(vm, b, c, work)
        }
    }
}

@Composable
private fun ChapterRow(vm: Reader, b: Book, c: Chapter, work: Progress?) {
    Surface(
        onClick = { vm.read(b, c.id) },
        color = if (b.reading == c.id) colors.primaryContainer.copy(.48f) else colors.surface,
        shape = small,
    ) {
        Row(
            Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Hint(c.no.toString().padStart(2, '0'), Modifier.widthIn(min = 32.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    c.title,
                    fontSize = 16.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = FontWeight.Medium,
                )
                val marker =
                    when {
                        c.id == b.reading && c.id == b.chapter -> "上次读听 · "
                        c.id == b.reading -> "上次读到 · "
                        c.id == b.chapter -> "上次听到 · "
                        else -> ""
                    }
                val tint = if (c.error.isNotBlank()) colors.error else colors.onSurfaceVariant
                val status =
                    if (c.marked == 0 && c.queue == 0 && c.error.isBlank() && c.chars > 0)
                        "${c.chars} 字"
                    else c.displayStatus(work)
                if (marker.isNotEmpty() && LocalDensity.current.fontScale > 1.35f) {
                    Hint(marker.removeSuffix(" · "))
                    Hint(status, tint = tint)
                } else Hint(marker + status, tint = tint)
            }
            if (c.done) Act(Icons.Rounded.PlayCircleFilled, "播放") { vm.play(c.id) }
            if (c.marked > 0 || c.error.isNotBlank())
                Act(Icons.Rounded.Description, "第${c.no}章台本与配音") {
                    vm.go(Screen.Chapter, b.id, c.id)
                }
        }
    }
}
