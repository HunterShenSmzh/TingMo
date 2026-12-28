package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.animation.core.spring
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
import androidx.compose.material.icons.automirrored.rounded.LibraryBooks
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@Composable
fun Home(vm: Reader) {
    val covers = remember { ShelfImages() }
    CompositionLocalProvider(LocalShelfImages provides covers) { ShelfHome(vm) }
}

@Composable
private fun ShelfHome(vm: Reader) {
    var add by remember { mutableStateOf(false) }
    var paste by remember { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(false) }
    val player by vm.app.listening.collectAsStateWithLifecycle()
    val all = vm.data.books
    val index = rememberShelfIndex(vm)
    val prefs = vm.app.shelfPrefs()
    var covers by remember { mutableIntStateOf(prefs.getInt("covers", 1).coerceIn(0, 2)) }
    val counts = listOf(0, 2, 3, 4)
    var columns by remember {
        mutableIntStateOf(prefs.getInt("columns", 0).takeIf { it in counts } ?: 0)
    }
    var sort by remember {
        mutableIntStateOf(prefs.getInt("sort", 0).coerceIn(ShelfOrder.entries.indices))
    }
    var desc by remember { mutableStateOf(prefs.getBoolean("desc", false)) }
    var positions by remember { mutableStateOf(prefs.getString("positions", "").orEmpty()) }
    fun saveOrder(rows: List<ShelfRow>) {
        positions = rows.joinToString(",") { it.gridKey.toString() }
        sort = ShelfOrder.MANUAL.ordinal
        prefs.edit {
            putString("positions", positions)
            putInt("sort", sort)
        }
    }
    var group by rememberSaveable { mutableLongStateOf(0L) }
    if (index.loaded && group > 0 && group !in index.groups)
        LaunchedEffect(index.groups) { group = 0 }
    var settings by remember { mutableStateOf(false) }
    var groups by remember { mutableStateOf(false) }
    var seriesManager by remember { mutableStateOf(false) }
    var editingSeries by remember { mutableStateOf<Series?>(null) }
    var seriesDetails by remember { mutableLongStateOf(0) }
    var folder by remember { mutableStateOf<FolderRequest?>(null) }
    var arriving by remember { mutableStateOf<Long?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<Long>()) }
    var remove by remember { mutableIntStateOf(0) }
    val books =
        remember(all, index, group, search, sort, desc) {
            index.arrange(all, group, search, ShelfOrder.entries[sort], desc)
        }
    val list = rememberLazyGridState()
    val overview = !filter && group == 0L && search.isBlank()
    val bookIndex = remember(all) { all.associateBy { it.id } }
    val suggestions = remember(all, index.series) { seriesSuggestions(all, index.series) }
    val entries =
        remember(overview, books, index.series, positions, sort) {
            val rows = shelfRows(books, if (overview) index.series else emptyList())
            if (!overview || sort != ShelfOrder.MANUAL.ordinal) rows
            else {
                val rank = positions.split(',').withIndex().associate { it.value to it.index }
                rows.sortedBy { row ->
                    rank[row.gridKey.toString()]
                        ?: row.series?.books?.firstNotNullOfOrNull { rank[it.toString()] }
                        ?: Int.MAX_VALUE
                }
            }
        }
    // Remember newly imported entries and replace merged book keys with their folder key.
    // Otherwise recent activity could reorder new books until the next manual drag.
    if (overview && sort == ShelfOrder.MANUAL.ordinal && index.loaded && entries.isNotEmpty()) {
        LaunchedEffect(entries) {
            if (entries.joinToString(",") { it.gridKey.toString() } != positions) saveOrder(entries)
        }
    }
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
    fun merge(chosen: List<Book>, origin: Rect? = null) {
        if (vm.working) return vm.say("请先暂停制作再整理系列")
        try {
            folder = FolderRequest(mergeVolumes(chosen, index.series), true, origin)
            finish()
        } catch (error: IllegalArgumentException) {
            vm.say(error.userMessage())
        }
    }
    val inset =
        with(LocalDensity.current) {
            pagePadding.calculateLeftPadding(LocalLayoutDirection.current).toPx()
        }
    val haptics = LocalHapticFeedback.current
    val drag =
        remember(list, entries, index.series, inset, selecting, index.loaded, overview) {
            if (selecting || !index.loaded || entries.isEmpty()) null
            else ShelfDrag(list, entries, index.series, inset, sortable = overview)
        }
    val shelf = rememberUpdatedState(entries to drag)
    fun transfer(move: VolumeMove, finishDrag: () -> Unit) {
        // Hand off the preview and the real folder in a single frame. The gesture owner can be
        // disposed by the database refresh, so run this commit in the lifetime of the shelf.
        scope.launch {
            try {
                if (vm.working || vm.busy.isNotBlank()) return@launch vm.say("请先暂停制作再整理系列")
                val updated = vm.io { vm.db.moveVolume(move) }
                folder = if (move.opened) FolderRequest(updated, false, focus = move.book) else null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                vm.say(failure.userMessage())
            } finally {
                finishDrag()
            }
        }
    }
    suspend fun revealBook(id: Long): Rect? {
        arriving = id
        if (!overview) {
            group = 0
            search = ""
            filter = false
        }
        return withTimeoutOrNull(900) {
            // The new standalone tile follows the reader's current sort and pin preferences.
            val (rows, home) =
                snapshotFlow { shelf.value }
                    .first { (rows, home) ->
                        home != null && rows.any { it.gridKey == id }
                    }
            withFrameNanos {}
            val layout = list.layoutInfo
            val tile = layout.visibleItemsInfo.firstOrNull { it.key == id }
            if (
                tile == null ||
                    tile.offset.y < layout.viewportStartOffset ||
                    tile.offset.y + tile.size.height > layout.viewportEndOffset
            ) {
                val headers = layout.totalItemsCount - rows.size
                list.scrollToItem(
                    (headers + rows.indexOfFirst { it.gridKey == id }).coerceAtLeast(0)
                )
            }
            withFrameNanos {}
            home?.windowBounds(id)
        }
    }
    BackHandler(selecting) { finish() }
    folder?.let { request ->
        key(request) {
            val saved = index.series.firstOrNull { it.id == request.series.id }
            if (request.draft || saved != null)
                SeriesFolder(
                    vm,
                    request,
                    saved?.takeUnless { request.focus != null && request.focus !in it.books }
                        ?: request.series,
                    bookIndex,
                    if (selecting) selected else null,
                    ::choose,
                    {
                        folder = null
                        arriving = null
                    },
                    { seriesDetails = request.series.id },
                    ::revealBook,
                    { shelf.value.second },
                    ::transfer,
                )
            else LaunchedEffect(request) { folder = null }
        }
    }
    ShelfImportActions(vm, index, add, { add = false }, { paste = true })
    if (settings)
        Modal("书架管理", { settings = false }) {
            Heading("封面大小", size = 15)
            Chips(listOf("小", "中", "大"), covers) {
                covers = it
                prefs.edit { putInt("covers", it) }
            }
            Heading("每行本数", size = 15)
            WrappedChips(listOf("自动", "2 本", "3 本", "4 本"), counts.indexOf(columns)) {
                columns = counts[it]
                prefs.edit { putInt("columns", columns) }
            }
            Heading("书架排序", size = 15)
            WrappedChips(ShelfOrder.entries.map { it.label }, sort) {
                if (
                    it == ShelfOrder.MANUAL.ordinal &&
                        positions.isEmpty() &&
                        overview &&
                        entries.isNotEmpty()
                )
                    saveOrder(entries)
                else {
                    sort = it
                    prefs.edit { putInt("sort", sort) }
                }
                resetScroll()
            }
            if (sort == ShelfOrder.MANUAL.ordinal) Hint("手动顺序只用于全部书架。切回自动排序时，置顶和反向排序重新生效。")
            else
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
            OutlinedButton(
                {
                    settings = false
                    seriesManager = true
                },
                Modifier.fillMaxWidth(),
            ) {
                Text("系列管理")
            }
            MainButton("批量管理", Modifier.fillMaxWidth(), all.isNotEmpty()) {
                settings = false
                selecting = true
            }
            Hint("长按书或系列，拖到间隙让位并保存顺序。停在另一本书中央，出现加号后松手合并。停在系列上可展开选位置。")
        }
    if (groups) ShelfGroups(vm, index, selected) { groups = false }
    if (seriesManager)
        SeriesManager(
            index.series,
            suggestions,
            { seriesManager = false },
            {
                seriesManager = false
                editingSeries = it
            },
            {
                seriesManager = false
                folder = FolderRequest(it, false)
            },
        )
    editingSeries?.let { SeriesEditor(vm, index.series, it) { editingSeries = null } }
    index.series
        .find { it.id == seriesDetails }
        ?.let { s ->
            SeriesDetails(
                vm,
                s,
                { seriesDetails = 0 },
                {
                    seriesDetails = 0
                    editingSeries = s
                },
            )
        }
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
    val density = LocalDensity.current
    var selectionBarHeight by remember { mutableStateOf(72.dp) }
    AdaptiveToolbar(
        Modifier.padding(start = 20.dp, end = 14.dp).heightIn(min = 62.dp),
        title = {
            InkMark()
            Heading("听墨", size = 26, limit = 1)
        },
    ) {
        ThemeButton(vm)
        BookNotes(vm)
        if (all.isNotEmpty()) {
            Act(Icons.Rounded.Search, "搜索书架") {
                filter = !filter
                search = ""
                resetScroll()
            }
        }
        FilledIconButton({ add = true }) {
            Icon(Icons.Rounded.Add, "导入书籍")
        }
    }
    Box(
        Modifier.fillMaxSize()
            .then(
                drag?.gestures {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                } ?: Modifier
            )
    ) {
        LazyVerticalGrid(
            columns =
                if (columns > 0) GridCells.Fixed(columns)
                else GridCells.Adaptive(listOf(70, 92, 124)[covers].dp),
            state = list,
            modifier = Modifier.fillMaxSize(),
            contentPadding =
                PaddingValues(
                    start = 20.dp,
                    end = 20.dp,
                    top = 10.dp,
                    bottom = 32.dp + if (selecting) selectionBarHeight else 0.dp,
                ),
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
                        Box(
                            Modifier.fillMaxWidth().height(250.dp).clip(RoundedCornerShape(26.dp))
                        ) {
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
                            Entry(Icons.Rounded.ContentPaste, "粘贴正文", "阅读或生成音频") { paste = true }
                            Entry(Icons.Rounded.GraphicEq, "配置 AI 配音", "系统朗读无需配置") {
                                vm.go(Screen.Settings)
                            }
                        }
                    }
                }
            } else {
                val lastRead = all.filter { it.reading != 0L }.maxByOrNull { it.opened }
                val latest = all.lastListened()
                val recent = lastRead ?: latest
                val showRecent = !filter && group == 0L
                if (showRecent && recent != null)
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        LastBook(
                            vm,
                            recent,
                            lastRead != null,
                            latest == recent && player?.book?.id != recent.id,
                        )
                    }
                if (
                    showRecent &&
                        latest != null &&
                        latest != recent &&
                        latest.id != player?.book?.id
                )
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Surface(
                            onClick = { vm.resumeListening(latest) },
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
                        AdaptiveToolbar(
                            title = {
                                Heading("我的书架", size = 20)
                                Hint("${books.size} 本", Modifier.padding(start = 9.dp))
                            }
                        ) {
                            TextButton({ if (selecting) finish() else selecting = true }) {
                                Text(if (selecting) "完成" else "多选")
                            }
                            Act(Icons.Rounded.Tune, "书架管理", enabled = !selecting) {
                                settings = true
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
                if (overview && suggestions.isNotEmpty())
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        val first = suggestions.first()
                        Surface(
                            onClick = {
                                if (suggestions.size == 1) folder = FolderRequest(first, true)
                                else seriesManager = true
                            },
                            enabled = !selecting,
                            shape = small,
                            color = colors.primaryContainer,
                        ) {
                            Row(
                                Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.LibraryBooks,
                                    null,
                                    tint = colors.primary,
                                )
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Heading(
                                        if (suggestions.size == 1) "发现系列 · ${first.title}"
                                        else "发现 ${suggestions.size} 个系列",
                                        size = 16,
                                    )
                                    Hint("核对卷序后归入")
                                }
                                Icon(Icons.Rounded.ChevronRight, "核对系列")
                            }
                        }
                    }
                items(drag?.preview ?: entries, key = { it.gridKey }) { row ->
                    val b = row.book
                    val s = row.series
                    val ids = s?.books ?: listOf(b.id)
                    val chosen = ids.count { it in selected }
                    ShelfDropCard(
                        drag,
                        row,
                        arriving == row.gridKey,
                        Modifier.animateItem(
                            fadeInSpec = null,
                            placementSpec = spring(.85f, 460f),
                            fadeOutSpec = null,
                        ),
                    ) {
                        ShelfIcon(
                            row,
                            bookIndex,
                            drag,
                            covers,
                            pinned = ids.any { it in index.pinned },
                            selectedCount = if (selecting) chosen else null,
                            toggle = {
                                selected =
                                    if (chosen == ids.size) selected - ids.toSet()
                                    else selected + ids
                            },
                            open = {
                                when {
                                    s != null ->
                                        folder =
                                            FolderRequest(s, false, drag?.windowBounds(row.gridKey))
                                    selecting -> choose(b.id)
                                    else -> vm.go(Screen.Book, b.id)
                                }
                            },
                        )
                    }
                }
            }
        }
        if (drag != null)
            ShelfDragOverlay(drag, bookIndex, ::transfer, ::saveOrder) { source, over ->
                merge(listOf(over.book, source), drag.windowBounds(over.gridKey))
            }
        ShelfSelectionBar(
            Modifier.align(Alignment.BottomCenter).onSizeChanged {
                selectionBarHeight = with(density) { it.height.toDp() }
            },
            selecting,
            selected,
            books,
            index,
            vm.working,
            close = ::finish,
            select = { selected = it },
            merge = { merge(all.filter { it.id in selected }) },
            groups = { groups = true },
            pin = { pinned ->
                val ids = selected
                vm.run("更新置顶") {
                    vm.io { vm.db.pinBooks(ids, pinned) }
                    finish()
                }
            },
            remove = { remove = it },
        )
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
        Hint("原文直读不调用文字模型，文本和录音会存入书架。")
        MainButton("原文直读 · 合成音频", Modifier.fillMaxWidth(), content.isNotBlank() && !vm.working) {
            vm.paste(name, content, textOnly = true)
            close()
        }
        OutlinedButton({
            vm.paste(name, content)
            close()
        }, Modifier.fillMaxWidth(), enabled = content.isNotBlank()) { Text("加入书架") }
    }
}
