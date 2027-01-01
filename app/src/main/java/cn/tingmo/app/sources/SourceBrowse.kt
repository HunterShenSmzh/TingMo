package cn.tingmo.app

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

private const val SOURCE_LIMIT = 100

internal fun sourceRange(
    text: String,
    entries: List<SourceEntry>,
    saved: Set<String>,
): Set<String> {
    val selected = linkedSetOf<String>()
    val format = Regex("""^(\d+)(?:\s*[-~至]\s*(\d+))?$""")
    for (range in text.replace('，', ',').split(',')) {
        val match = format.matchEntire(range.trim()) ?: error("请输入章节序号或范围，如 1-20,25")
        val start = match.groupValues[1].toIntOrNull() ?: 0
        val end =
            if (match.groupValues[2].isNotEmpty()) match.groupValues[2].toIntOrNull() ?: 0
            else start
        require(start in 1..entries.size && end in start..entries.size) {
            "序号须在 1 至 ${entries.size} 之间，并按升序填写"
        }
        for (i in start..end) {
            val link = entries[i - 1].url
            if (link.isNotEmpty() && entries[i - 1].notice.isEmpty() && link !in saved)
                selected += link
            require(selected.size <= SOURCE_LIMIT) { "每批最多导入 $SOURCE_LIMIT 章，请缩小范围" }
        }
    }
    return selected
}

internal class SourceBrowser(
    private val vm: Reader,
    private val rule: SourceRule,
    private val scope: CoroutineScope,
    private val client: (() -> SourceClient)? = null,
) {
    var query by mutableStateOf("")
    var word by mutableStateOf("")
    var page by mutableIntStateOf(1)
    var results by mutableStateOf<List<SourceHit>?>(null)
    var book by mutableStateOf<SourceBook?>(null)
    var bookId by mutableStateOf<Long?>(null)
    var saved by mutableStateOf(emptySet<String>())
    var selected by mutableStateOf(emptySet<String>())
    var range by mutableStateOf("")
    var notice by mutableStateOf("")
    var error by mutableStateOf("")
    var loading by mutableStateOf("")
    var preview by mutableStateOf<Part?>(null)
    private var job: Job? = null
    val idle
        get() = loading.isEmpty()

    fun stop() {
        job?.cancel()
    }

    private fun request(
        label: String,
        block: suspend (SourceClient) -> Unit,
    ) {
        if (!idle) return
        loading = label
        error = ""
        notice = ""
        job = scope.launch {
            try {
                block(client?.invoke() ?: SourceClient(rule))
            } catch (e: CancellationException) {
                notice = "已停止，已保存的章节会保留"
                throw e
            } catch (e: Exception) {
                error = e.sourceMessage()
            } finally {
                loading = ""
            }
        }
    }

    fun search(number: Int = 1) {
        val target = query.trim()
        request("正在搜索第 $number 页") { client ->
            val rows = vm.io { client.search(target, number) }
            results = rows
            word = target
            page = number
        }
    }

    fun details(hit: SourceHit) {
        request("读取详情与目录") { client ->
            val data = vm.io { client.details(hit) }
            val (id, done) =
                if (rule.searchOnly) null to emptySet<String>()
                else vm.io { vm.db.sourceDownloaded(rule, data.info.url) }
            selected = emptySet()
            saved = done
            range = ""
            bookId = id
            book = data
        }
    }

    fun pick(entries: List<SourceEntry>) {
        try {
            selected = sourceRange(range, entries, saved)
            error = ""
            notice = if (selected.isEmpty()) "所选范围没有待导入的公开章节" else ""
        } catch (e: Exception) {
            error = e.sourceMessage()
        }
    }

    fun toggle(entry: SourceEntry) {
        if (entry.notice.isNotEmpty() || entry.url.isBlank()) return
        if (entry.url in selected) selected = selected - entry.url
        else if (selected.size >= SOURCE_LIMIT) {
            error = "每批最多导入 $SOURCE_LIMIT 章"
            return
        } else selected = selected + entry.url
        error = ""
    }

    fun preview(entry: SourceEntry) {
        if (entry.notice.isNotEmpty() || entry.url.isBlank()) return
        val current = book ?: return
        request("预览 · ${entry.title}") { client ->
            val text = vm.io {
                client.content(entry, current.chapters.mapTo(mutableSetOf()) { it.url })
            }
            preview = Part(entry.title, text.take(3000))
        }
    }

    fun download() {
        val current = book ?: return
        if (vm.working) {
            error = "请在其他任务结束后导入"
            return
        }
        val items = current.chapters.filter { it.url in selected && it.url !in saved }
        if (items.size !in 1..SOURCE_LIMIT) return
        val order = current.chapters.mapIndexed { index, entry -> entry.url to index }.toMap()
        request("准备导入") { client ->
            var committed: Long? = null
            try {
                for ((index, entry) in items.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    loading = "${index+1} / ${items.size} · ${entry.title}"
                    try {
                        val body = vm.io { client.content(entry, order.keys) }
                        // Honor a stop only after the database and selection agree.
                        withContext(NonCancellable) {
                            bookId = vm.io {
                                vm.db.storeSourceEntry(rule, current.info, entry, body, order)
                            }
                            committed = bookId
                            saved = saved + entry.url
                            selected = selected - entry.url
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error =
                            "${entry.title} · ${e.sourceMessage()}。本批已保存 $index 章。可重试，或取消勾选本章后继续。"
                        return@request
                    }
                }
                notice = "已保存 ${items.size} 章。长章自动分节，已有章节和进度保持不变。"
            } finally {
                // Include chapters already committed even if the next fetch failed or was stopped.
                committed?.let { id ->
                    withContext(NonCancellable) {
                        loading = "正在保存 TXT"
                        try {
                            vm.io { vm.db.saveSourceFile(vm.app, id) }
                        } catch (_: Exception) {
                            error += "已导入的章节可离线阅读，TXT 保存失败，请在管理书籍中重试。"
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SourceBrowse(
    vm: Reader,
    rule: SourceRule,
    initial: SourceHit?,
    keyword: String = "",
    fromFind: Boolean = false,
    dismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val session = remember(rule, initial, keyword) { SourceBrowser(vm, rule, scope) }
    LaunchedEffect(session) {
        if (initial != null) session.details(initial)
        else if (keyword.isNotBlank()) {
            session.query = keyword
            session.search()
        }
    }
    val book = session.book
    fun back() {
        when {
            !session.idle -> session.stop()
            book != null && initial == null -> {
                session.book = null
                session.error = ""
                session.notice = ""
            }
            else -> dismiss()
        }
    }
    Modal(if (book == null) rule.name else book.info.title, ::back) {
        Hint(rule.summary, limit = 2)
        if (session.error.isNotEmpty()) {
            Hint(session.error, tint = colors.error)
        }
        if (session.notice.isNotEmpty()) Hint(session.notice, tint = colors.primary)
        if (!session.idle) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Hint(session.loading, Modifier.weight(1f), limit = 2)
                TextButton(session::stop) { Text("停止") }
            }
        }
        if (book == null && initial == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    session.query,
                    { session.query = it.take(100) },
                    Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("书名或作者") },
                    enabled = session.idle,
                )
                TextButton(
                    { session.search() },
                    enabled = session.idle && session.query.isNotBlank(),
                ) {
                    Text("搜索")
                }
            }
            session.results?.let { rows ->
                if (rows.isEmpty()) Hint("没有找到结果，请检查关键词或静态页面规则。")
                if (rule.paged) {
                    val canPage = session.idle && session.word == session.query.trim()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Hint("第 ${session.page} 页", Modifier.weight(1f))
                        TextButton(
                            { session.search(session.page - 1) },
                            enabled = canPage && session.page > 1,
                        ) {
                            Text("上一页")
                        }
                        TextButton(
                            { session.search(session.page + 1) },
                            enabled = canPage && rows.isNotEmpty() && session.page < 1000,
                        ) {
                            Text("下一页")
                        }
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 390.dp)) {
                    items(rows, key = { it.resultKey(rule.origin) }) { row ->
                        HorizontalDivider()
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable(enabled = session.idle) { session.details(row) }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Heading(row.title, size = 16)
                                if (row.author.isNotEmpty()) Hint(row.author, limit = 1)
                            }
                            Icon(Icons.Rounded.ChevronRight, "查看详情")
                        }
                    }
                }
            }
        } else if (book == null && initial != null && session.idle) {
            MainButton("重试", Modifier.fillMaxWidth()) { session.details(initial) }
        }
        if (book != null && rule.searchOnly) {
            if (book.info.author.isNotBlank()) Hint(book.info.author, limit = 2)
            if (book.info.url.isBlank()) {
                if (book.info.intro.isNotBlank()) Hint(book.info.intro, limit = 4)
                Hint("仅有书目信息，未取得可用的详情链接，暂不支持阅读或导入。")
            } else {
                Hint("此书源只能查找书目信息，暂不支持阅读或导入。可长按复制来源链接。")
                SelectionContainer {
                    Text(book.info.url, style = MaterialTheme.typography.bodySmall)
                }
            }
        } else if (book != null) {
            val chapters = book.chapters
            val missing =
                remember(book, session.saved) { chapters.filterNot { it.url in session.saved } }
            if (book.info.author.isNotBlank()) Hint(book.info.author, limit = 1)
            if (book.info.intro.isNotBlank()) Hint(book.info.intro, limit = 4)
            if (book.catalog.size != chapters.size) Hint("目录 ${book.catalog.size} 项 · 仅可预览和导入公开章节")
            Heading("共 ${chapters.size} 章 · 未导入 ${missing.size} 章", size = 16)
            if (missing.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        session.range,
                        { session.range = it.take(128) },
                        Modifier.weight(1f),
                        label = { Text("范围，如 1-20,25") },
                        singleLine = true,
                        enabled = session.idle,
                    )
                    TextButton({ session.pick(book.catalog) }, enabled = session.idle) {
                        Text("选择")
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val count = minOf(SOURCE_LIMIT, missing.size)
                    TextButton(
                        {
                            session.selected = missing.take(count).mapTo(mutableSetOf()) { it.url }
                            session.error = ""
                        },
                        enabled = session.idle,
                    ) {
                        Text(if (count == missing.size) "全选未导入" else "选前 $count 个缺章")
                    }
                    TextButton(
                        {
                            session.selected = emptySet()
                            session.error = ""
                        },
                        enabled = session.idle,
                    ) {
                        Text("清空选择")
                    }
                }
                if (session.bookId == null)
                    Hint(
                        if (Build.VERSION.SDK_INT >= 29) "同时保存 TXT 到 $SOURCE_LOCATION"
                        else "首次保存 TXT 时请选择文件夹"
                    )
                val download = rememberSourceDestination(vm, session::download)
                MainButton(
                    "导入选中 ${session.selected.size} 章",
                    Modifier.fillMaxWidth(),
                    session.idle && session.selected.isNotEmpty(),
                ) {
                    download()
                }
            } else Hint(if (chapters.isEmpty()) "当前目录没有公开章节" else "当前目录已全部导入")
            session.bookId?.let { id ->
                if (session.idle) SourceFileActions(vm, id)
                OutlinedButton(
                    {
                        dismiss()
                        if (initial == null || fromFind) vm.go(Screen.Book, id)
                    },
                    Modifier.fillMaxWidth(),
                    enabled = session.idle,
                ) {
                    Text(if (initial == null || fromFind) "打开本地书籍" else "完成")
                }
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 310.dp)) {
                itemsIndexed(
                    book.catalog,
                    key = { i, entry -> entry.url.ifEmpty { "notice:$i" } },
                ) { index, entry ->
                    if (entry.notice.isNotEmpty()) {
                        Hint(
                            "${index+1}  ${entry.title}  ·  ${entry.notice}",
                            Modifier.padding(vertical = 9.dp),
                            limit = 2,
                        )
                        return@itemsIndexed
                    }
                    val saved = entry.url in session.saved
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = session.idle && !saved) {
                            session.toggle(entry)
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (saved)
                            Icon(
                                Icons.Rounded.Check,
                                "已保存",
                                Modifier.size(34.dp).padding(5.dp),
                                tint = colors.primary,
                            )
                        else
                            Checkbox(
                                entry.url in session.selected,
                                null,
                                Modifier.size(34.dp),
                                enabled = session.idle,
                            )
                        Hint("${index+1}  ${entry.title}", Modifier.weight(1f), limit = 2)
                        Act(Icons.Rounded.Visibility, "预览${entry.title}", session.idle) {
                            session.preview(entry)
                        }
                    }
                }
            }
            if (initial == null) TextButton(::back, enabled = session.idle) { Text("返回搜索结果") }
        }
    }
    session.preview?.let { part ->
        Modal(part.name, { session.preview = null }) {
            Hint("网页预览 · 最多 3000 字")
            Text(part.body)
        }
    }
}
