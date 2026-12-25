package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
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
fun Home(vm: Reader) {
    var add by remember { mutableStateOf(false) }
    var paste by remember { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(false) }
    val player by vm.app.listening.collectAsStateWithLifecycle()
    val all = vm.data.books
    val index = rememberShelfIndex(vm)
    val prefs = vm.app.shelfPrefs()
    var grid by remember { mutableStateOf(prefs.getBoolean("grid", false)) }
    var sort by remember {
        mutableIntStateOf(prefs.getInt("sort", 0).coerceIn(ShelfOrder.entries.indices))
    }
    var desc by remember { mutableStateOf(prefs.getBoolean("desc", false)) }
    var group by rememberSaveable { mutableLongStateOf(0L) }
    if (index.loaded && group > 0 && group !in index.groups)
        LaunchedEffect(index.groups) { group = 0 }
    var settings by remember { mutableStateOf(false) }
    var groups by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<Long>()) }
    var remove by remember { mutableIntStateOf(0) }
    val books =
        remember(all, index, group, search, sort, desc) {
            index.arrange(all, group, search, ShelfOrder.entries[sort], desc)
        }
    val list = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    fun resetScroll() {
        scope.launch { list.scrollToItem(0) }
    }
    fun finish() {
        selected = emptySet()
        selecting = false
    }
    fun choose(id: Long) {
        selecting = true
        selected = if (id in selected) selected - id else selected + id
    }
    BackHandler(selecting) { finish() }
    ShelfImportActions(vm, index, add, { add = false }, { paste = true })
    if (settings)
        Modal("书架管理", { settings = false }) {
            Heading("布局")
            Chips(listOf("列表", "网格"), if (grid) 1 else 0) {
                grid = it == 1
                prefs.edit { putBoolean("grid", grid) }
            }
            Heading("置顶书籍优先，其他按以下方式排列", size = 15)
            Chips(ShelfOrder.entries.map { it.label }, sort) {
                sort = it
                prefs.edit { putInt("sort", sort) }
                resetScroll()
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("反向排序", Modifier.weight(1f))
                Switch(
                    desc,
                    {
                        desc = it
                        prefs.edit { putBoolean("desc", desc) }
                        resetScroll()
                    },
                )
            }
            OutlinedButton(
                {
                    settings = false
                    groups = true
                },
                Modifier.fillMaxWidth(),
            ) {
                Text("管理分组")
            }
            MainButton("批量管理", Modifier.fillMaxWidth()) {
                settings = false
                selecting = true
            }
            Hint("长按书籍也可多选、分组或置顶。")
        }
    if (groups) ShelfGroups(vm, index, selected) { groups = false }
    if (remove == 2)
        RemoveBooksDialog(vm, all.filter { it.id in selected }, { remove = 0 }, ::finish)
    if (remove == 1) {
        Confirm(
            "清空 ${selected.size} 本书的音频？",
            "原文、台本和角色保留。重新合成可能产生费用。\n\n" +
                all.filter { it.id in selected }
                    .joinToString("\n", limit = 8, truncated = "…") { it.name },
            "清空音频",
            { remove = 0 },
        ) {
            remove = 0
            if (vm.working) vm.say("请先等待当前任务结束")
            else {
                val ids = selected
                if (vm.app.listening.value?.book?.id?.let { it in ids } == true)
                    vm.app.deck?.close()
                vm.run("批量整理") {
                    vm.io { vm.db.clearShelfBooks(ids, false) }
                    finish()
                }
            }
        }
    }

    if (paste) PasteBookDialog(vm) { paste = false }
    if (selecting) {
        Bar("已选 ${selected.size} 本", ::finish) {
            val visible = books.map { it.id }
            val everything = selected.containsAll(visible)
            TextButton({
                selected = if (everything) selected - visible.toSet() else selected + visible
            }) {
                Text(if (everything) "取消全选" else "全选当前")
            }
        }
        Row(
            Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp)
        ) {
            val ready = selected.isNotEmpty() && !vm.working
            val pinned = index.pinned.containsAll(selected)
            TextButton({ groups = true }, enabled = ready) { Text("分组") }
            TextButton(
                {
                    val ids = selected
                    vm.run("更新置顶") {
                        vm.io { vm.db.pinBooks(ids, !pinned) }
                        finish()
                    }
                },
                enabled = ready,
            ) {
                Text(if (pinned && selected.isNotEmpty()) "取消置顶" else "置顶")
            }
            TextButton({ remove = 1 }, enabled = ready) { Text("清空音频") }
            TextButton({ remove = 2 }, enabled = ready) {
                Text("删除", color = if (ready) colors.error else colors.onSurfaceVariant)
            }
        }
    } else
        Bar("听墨") {
            ThemeButton(vm)
            BookNotes(vm)
            if (all.isNotEmpty()) {
                Act(Icons.Rounded.Search, "搜索书架") {
                    filter = !filter
                    search = ""
                    resetScroll()
                }
                Act(Icons.Rounded.Tune, "书架管理") { settings = true }
            }
            FilledIconButton({ add = true }, Modifier.padding(horizontal = 4.dp)) {
                Icon(Icons.Rounded.Add, "导入书籍")
            }
        }
    LazyVerticalGrid(
        columns = if (grid) GridCells.Adaptive(104.dp) else GridCells.Fixed(1),
        state = list,
        modifier = Modifier.fillMaxSize(),
        contentPadding = pagePadding,
        verticalArrangement = gap,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (filter)
            item(span = { GridItemSpan(maxLineSpan) }) {
                OutlinedTextField(
                    search,
                    {
                        search = it
                        resetScroll()
                    },
                    Modifier.fillMaxWidth(),
                    placeholder = { Text("书名或作者") },
                    singleLine = true,
                    shape = small,
                )
            }
        if (all.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    Box(Modifier.fillMaxWidth().height(250.dp).clip(RoundedCornerShape(26.dp))) {
                        Harbour(Modifier.matchParentSize(), wide = true)
                        Column(Modifier.padding(23.dp).align(Alignment.CenterStart)) {
                            Text(
                                "翻开一页，\n听见故事。",
                                color = Color.White,
                                fontSize = 27.sp,
                                lineHeight = 39.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.height(24.dp))
                            Button(
                                { add = true },
                                colors =
                                    ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFFFFF4E3),
                                        contentColor = Color(0xFF342736),
                                    ),
                            ) {
                                Icon(Icons.Rounded.Add, null, Modifier.size(19.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("导入第一本书", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Heading("快速开始", size = 19)
                    Column(Modifier.clip(regular).background(colors.surface)) {
                        Entry(Icons.Rounded.FolderOpen, "导入书籍", "本地文件、文件夹与书源搜索") { add = true }
                        Entry(Icons.Rounded.ContentPaste, "粘贴正文", "直接开始阅读") { paste = true }
                        Entry(Icons.Rounded.GraphicEq, "配置 AI 配音", "系统朗读无需配音服务") {
                            vm.go(Screen.Settings)
                        }
                    }
                }
            }
        } else {
            val lastRead = all.filter { it.reading != 0L }.maxByOrNull { it.opened }
            val latest = all.firstOrNull { it.chapter != 0L && it.ready > 0 }
            val recent = lastRead ?: latest
            val showRecent = !selecting && !filter && group == 0L
            if (showRecent && recent != null)
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LastBook(
                        vm,
                        recent,
                        lastRead != null,
                        latest == recent && player?.book?.id != recent.id,
                    )
                }
            if (showRecent && latest != null && latest != recent && latest.id != player?.book?.id)
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Surface(
                        onClick = { vm.play(latest.chapter) },
                        shape = regular,
                        color = colors.surface,
                    ) {
                        Row(
                            Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Cover(latest, 38)
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Heading(latest.name, size = 16, limit = 1)
                                Hint("继续收听 · ${latest.last}", limit = 1)
                            }
                            Icon(
                                Icons.Rounded.PlayCircle,
                                "继续播放",
                                Modifier.size(32.dp),
                                tint = colors.primary,
                            )
                        }
                    }
                }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Heading("我的书架", size = 20)
                        Hint("${books.size} 本", Modifier.weight(1f).padding(start = 9.dp))
                        Act(
                            if (grid) Icons.AutoMirrored.Rounded.ViewList
                            else Icons.Rounded.GridView,
                            if (grid) "切换列表" else "切换网格",
                        ) {
                            grid = !grid
                            prefs.edit { putBoolean("grid", grid) }
                        }
                    }
                    if (index.groups.isNotEmpty()) {
                        val ids = listOf(0L, -1L) + index.groups.keys
                        Chips(
                            listOf("全部", "未分组") + index.groups.values,
                            ids.indexOf(group).coerceAtLeast(0),
                        ) {
                            group = ids[it]
                            resetScroll()
                        }
                    }
                }
            }
            if (books.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Hint("未找到匹配书籍") }
            items(books, key = { it.id }) { b ->
                ShelfBookCard(
                    b,
                    index,
                    b.id in selected,
                    selecting,
                    grid,
                    onClick = { if (selecting) choose(b.id) else vm.go(Screen.Book, b.id) },
                    onLongClick = { choose(b.id) },
                )
            }
        }
    }
}

@Composable
private fun PasteBookDialog(vm: Reader, close: () -> Unit) {
    Modal("粘贴文本", { close() }) {
        var name by remember { mutableStateOf("") }
        var content by remember { mutableStateOf("") }
        OutlinedTextField(
            name,
            { name = it },
            label = { Text("书名") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            content,
            { content = it },
            label = { Text("粘贴小说正文") },
            minLines = 6,
            maxLines = 12,
            modifier = Modifier.fillMaxWidth(),
        )
        MainButton("加入书架", Modifier.fillMaxWidth(), content.isNotBlank()) {
            vm.paste(name, content)
            close()
        }
    }
}

@Composable
private fun ShelfBookCard(
    b: Book,
    index: ShelfIndex,
    checked: Boolean,
    selecting: Boolean,
    grid: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val pinned = b.id in index.pinned
    val label = index.labels[b.id].orEmpty().mapNotNull { index.groups[it] }.joinToString(" · ")
    Surface(
        shape = regular,
        color = if (checked) colors.primaryContainer else colors.surface,
        modifier =
            Modifier.clip(regular)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                    onLongClickLabel = "选择书籍",
                ),
    ) {
        if (grid)
            Column(
                Modifier.fillMaxWidth().padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box {
                    Cover(b, 82)
                    if (selecting)
                        Checkbox(
                            checked,
                            null,
                            Modifier.background(colors.surface, CircleShape),
                        )
                }
                Spacer(Modifier.height(6.dp))
                Heading((if (pinned) "置顶 · " else "") + b.name, size = 14, limit = 2)
                Hint(
                    if (b.ready > 0) "已缓存 ${b.ready} 章" else b.author.ifBlank { "${b.count} 章" },
                    limit = 1,
                )
            }
        else
            Row(
                Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Cover(b, 56)
                Column(
                    Modifier.weight(1f).padding(horizontal = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    if (pinned || label.isNotEmpty())
                        Hint(
                            (if (pinned) "置顶  " else "") + label,
                            tint = colors.secondary,
                            limit = 1,
                        )
                    Heading(b.name, size = 17)
                    Hint(
                        listOf(
                                b.author,
                                b.format.substringBefore(" · "),
                                "${b.count} 章",
                            )
                            .filter { it.isNotBlank() }
                            .joinToString(" · "),
                        limit = 1,
                    )
                    Hint(
                        if (b.ready > 0) "已缓存 ${b.ready} 章" else "${b.chars} 字",
                        tint = colors.primary,
                    )
                }
                if (selecting) Checkbox(checked, null)
                else
                    Icon(
                        Icons.Rounded.ChevronRight,
                        null,
                        tint = colors.onSurfaceVariant,
                    )
            }
    }
}
