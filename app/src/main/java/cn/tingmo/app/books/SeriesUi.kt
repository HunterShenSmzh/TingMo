package cn.tingmo.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal data class ShelfRow(val book: Book, val series: Series? = null)

internal fun shelfRows(books: List<Book>, series: List<Series>): List<ShelfRow> {
    if (series.isEmpty()) return books.map { ShelfRow(it) }
    val index = books.associateBy { it.id }
    val membership = series.flatMap { s -> s.books.map { it to s } }.toMap()
    val seen = mutableSetOf<Long>()
    return buildList {
        for (book in books) {
            val s = membership[book.id]
            if (s == null) add(ShelfRow(book))
            else if (seen.add(s.id)) add(ShelfRow(s.books.firstNotNullOf(index::get), s))
        }
    }
}

@Composable
internal fun SeriesManager(
    series: List<Series>,
    suggestions: List<Series>,
    close: () -> Unit,
    edit: (Series) -> Unit,
    open: (Series) -> Unit,
) {
    Modal("系列管理", close) {
        MainButton("新建系列", Modifier.fillMaxWidth(), icon = Icons.Rounded.Add) {
            edit(Series(0, "", emptyList()))
        }
        Hint("也可在书架长按一本书，拖到另一本书或系列上。各卷共享角色音色和读音。")
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 390.dp)) {
            if (suggestions.isNotEmpty()) item { Heading("待确认", size = 16) }
            items(suggestions) { s ->
                ListItem(
                    { Text(s.title) },
                    Modifier.clickable { edit(s) },
                    supportingContent = { Hint("核对卷序 · 共 ${s.books.size} 卷") },
                    trailingContent = { Icon(Icons.Rounded.ChevronRight, null) },
                )
            }
            if (series.isNotEmpty()) item { Heading("已归档", size = 16) }
            items(series) { s ->
                ListItem(
                    { Text(s.title) },
                    Modifier.clickable { open(s) },
                    supportingContent = { Hint("${s.books.size} 卷") },
                    trailingContent = { Icon(Icons.Rounded.ChevronRight, null) },
                )
            }
        }
    }
}

@Composable
internal fun SeriesEditor(vm: Reader, series: List<Series>, initial: Series, close: () -> Unit) {
    val books = vm.data.books
    val index = remember(books) { books.associateBy { it.id } }
    var title by remember { mutableStateOf(initial.title) }
    var order by remember { mutableStateOf(initial.books) }
    var search by remember { mutableStateOf("") }
    val available =
        remember(series, books, order, search) {
            val busy = series.filter { it.id != initial.id }.flatMap { it.books }.toSet() + order
            books.filter {
                it.id !in busy &&
                    (it.name.contains(search, true) || it.author.contains(search, true))
            }
        }
    fun move(i: Int, delta: Int) {
        if (i + delta !in order.indices) return
        order = order.toMutableList().apply { add(i + delta, removeAt(i)) }
    }
    Modal(if (initial.id == 0L) "新建系列" else "编辑系列", close) {
        OutlinedTextField(
            title,
            { title = it.take(80) },
            Modifier.fillMaxWidth(),
            label = { Text("系列名") },
            singleLine = true,
        )
        Heading("卷序 · ${order.size} 卷", size = 16)
        if (order.isEmpty()) Hint("从下方添加书籍，再用箭头调整先后。")
        else
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 246.dp)) {
                itemsIndexed(order, key = { _, id -> id }) { i, id ->
                    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                        Text("${i+1}  ${index[id]?.name.orEmpty()}")
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Act(Icons.Rounded.ArrowUpward, "第${i+1}卷上移", i > 0) { move(i, -1) }
                            Act(Icons.Rounded.ArrowDownward, "第${i+1}卷下移", i < order.lastIndex) {
                                move(i, 1)
                            }
                            Act(Icons.Rounded.RemoveCircleOutline, "移出第${i+1}卷") {
                                order = order - id
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        if (available.isNotEmpty() || search.isNotBlank()) {
            OutlinedTextField(
                search,
                { search = it },
                Modifier.fillMaxWidth(),
                label = { Text("添加未归档书籍") },
                singleLine = true,
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
            )
            LazyColumn(Modifier.heightIn(max = 148.dp).fillMaxWidth()) {
                items(available, key = { it.id }) { b ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { order = order + b.id }
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(b.name, Modifier.weight(1f))
                        Icon(Icons.Rounded.Add, "加入系列", tint = colors.primary)
                    }
                }
            }
        }
        Hint("按角色名和别名共享音色与读音。锁定音色有冲突时保留本卷设置，已有录音不变。")
        MainButton(
            "保存系列",
            Modifier.fillMaxWidth(),
            !vm.working && title.isNotBlank() && order.isNotEmpty(),
        ) {
            vm.run("整理系列") {
                vm.io { vm.db.saveSeries(Series(initial.id, title, order)) }
                close()
            }
        }
    }
}

@Composable
internal fun SeriesDetails(vm: Reader, s: Series, close: () -> Unit, edit: () -> Unit) {
    var dissolve by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf(false) }
    var dictionary by remember { mutableStateOf(false) }
    val books = vm.data.books.associateBy { it.id }
    val first = s.books.firstOrNull()?.let(books::get)
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val stats by
        produceState<SeriesStats?>(null, s.id, revision) {
            value = vm.io { vm.db.seriesStats(s.id) }
        }
    if (dissolve)
        Confirm("解散系列？", "书籍、各卷角色与录音都会保留。共享角色档案、系列词典和卷序将移除。", "解散", { dissolve = false }) {
            vm.run("解散系列") {
                vm.io { vm.db.dissolveSeries(s.id) }
                close()
            }
        }
    if (profiles && first != null) SeriesProfiles(vm, s, first) { profiles = false }
    if (dictionary && first != null) PronunciationDialog(vm, first, s) { dictionary = false }
    Modal(s.title, close) {
        stats?.let {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Hint("${s.books.size} 卷 · 已读 ${(it.fraction*100).toInt()}%")
                Hint("缓存 ${it.cached}/${it.chapters} 章")
            }
            LinearProgressIndicator(
                progress = { it.fraction },
                modifier = Modifier.fillMaxWidth(),
                drawStopIndicator = {},
            )
            Hint("累计估算费用  ${it.cost.range}")
        }
        if (first != null) {
            OutlinedButton({ profiles = true }, Modifier.fillMaxWidth()) { Text("系列角色档案") }
            OutlinedButton({ dictionary = true }, Modifier.fillMaxWidth()) { Text("读音词典") }
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton({ dissolve = true }, enabled = !vm.working) {
                Text("解散系列", color = colors.error)
            }
            MainButton("编辑系列", Modifier.widthIn(min = 112.dp), !vm.working) { edit() }
        }
    }
}

@Composable
internal fun PronunciationDialog(vm: Reader, book: Book, s: Series?, close: () -> Unit) {
    val loaded by
        produceState<Pronunciation?>(null, book.id) {
            value = vm.io { vm.db.pronunciation(book.id) }
        }
    val original = loaded ?: return
    var volume by remember { mutableStateOf(original.volume) }
    var shared by remember { mutableStateOf(original.series) }
    val error =
        remember(volume, shared) {
            runCatching {
                Script.dictionary(volume)
                Script.dictionary(shared)
            }
                .exceptionOrNull()
                ?.message
        }
    SeriesForm(
        "读音词典",
        close,
        save = {
            MainButton("保存读音", Modifier.fillMaxWidth(), !vm.working && error == null) {
                vm.run("保存读音") {
                    vm.io { vm.db.savePronunciation(book.id, s?.id, Pronunciation(volume, shared)) }
                    close()
                }
            }
        },
    ) {
        Hint("同一词依次取本卷、系列和全局读音。每行一条，如\n重庆=chong2 qing4")
        if (s != null) {
            Heading(s.title, size = 16)
            OutlinedTextField(
                shared,
                { shared = it },
                Modifier.fillMaxWidth(),
                label = { Text("系列共享") },
                minLines = 2,
                maxLines = 5,
            )
        }
        Heading(book.name, size = 16)
        OutlinedTextField(
            volume,
            { volume = it },
            Modifier.fillMaxWidth(),
            label = { Text("仅本卷") },
            minLines = 2,
            maxLines = 5,
        )
        if (error != null) Hint(error, tint = colors.error)
        Hint("仅用于后续配音。")
    }
}

@Composable
internal fun SeriesForm(
    title: String,
    close: () -> Unit,
    save: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.padding(16.dp).widthIn(max = 560.dp).fillMaxWidth().imePadding(),
            shape = regular,
            color = colors.surface,
        ) {
            Column(
                Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading(title, Modifier.weight(1f), 20)
                    Act(Icons.Rounded.Close, "关闭", click = close)
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = gap,
                    content = content,
                )
                save()
            }
        }
    }
}
