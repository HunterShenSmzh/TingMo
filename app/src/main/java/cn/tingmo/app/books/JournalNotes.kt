package cn.tingmo.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

internal data class JournalEntry(
    val book: Long,
    val name: String,
    val chapter: Int,
    val passage: Passage,
)

internal data class JournalQuery(val book: Long = 0, val text: String = "", val mode: Int = 0) {
    fun select(limit: Int?, export: Boolean = false): Pair<String, Array<String>> {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (book > 0) {
            where += "b.id=?"
            args += book.toString()
        }
        if (mode == 1) where += "length(trim(m.note))>0"
        if (mode == 2) where += "length(trim(m.note))=0"
        if (text.isNotBlank()) {
            val fields = listOf("b.name", "c.title", "m.quote", "m.note")
            where += fields.joinToString(" OR ", "(", ")") { "instr(lower($it),lower(?))>0" }
            repeat(fields.size) { args += text.trim() }
        }
        val sql = buildString {
            append(
                """SELECT b.id,b.name,c.num,c.id,c.title,m.anchor,m.quote,m.note,m.id
                FROM bookmarks m JOIN chapters c ON c.id=m.ch JOIN books b ON b.id=c.book"""
            )
            if (where.isNotEmpty()) append(where.joinToString(" AND ", " WHERE "))
            append(if (export) " ORDER BY b.name,b.id,c.num,m.anchor" else " ORDER BY m.id DESC")
            if (limit != null) {
                append(" LIMIT ?")
                args += limit.coerceAtLeast(1).toString()
            }
        }
        return sql to args.toTypedArray()
    }
}

private fun Library.eachNote(query: JournalQuery, limit: Int?, add: (JournalEntry) -> Unit) {
    val (sql, args) = query.select(limit, export = limit == null)
    readableDatabase.rawQuery(sql, args).use { c ->
        while (c.moveToNext()) add(
            JournalEntry(
                c.getLong(0),
                c.getString(1),
                c.getInt(2),
                Passage(
                    c.getLong(3),
                    c.getString(4),
                    c.getInt(5),
                    c.getString(6),
                    c.getString(7),
                    c.getLong(8),
                ),
            )
        )
    }
}

internal fun Library.globalNotes(query: JournalQuery, limit: Int): List<JournalEntry> = buildList {
    eachNote(query, limit) { add(it) }
}

private fun String.markdownLiteral() = buildString {
    for (ch in this@markdownLiteral) {
        when (ch) {
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '&' -> append("&amp;")
            '\r' -> Unit
            '\n' -> append("  \n> ")
            else -> {
                if (ch in "\\[]()!*_#~|" || ch.code == 96) append('\\')
                append(ch)
            }
        }
    }
}

internal fun Library.exportMarkdown(query: JournalQuery, out: Appendable): Int {
    out.appendLine("# 阅读笔记")
    var book = -1L
    var chapter = -1L
    var count = 0
    eachNote(query, null) { entry ->
        val p = entry.passage
        if (book != entry.book) {
            book = entry.book
            out.appendLine().appendLine("## ${entry.name.replace('\n',' ').markdownLiteral()}")
        }
        if (chapter != p.chapter) {
            chapter = p.chapter
            out.appendLine().appendLine("### ${p.title.replace('\n',' ').markdownLiteral()}")
        }
        out.appendLine().appendLine("第 ${p.offset+1} 字")
        if (p.quote.isNotBlank()) out.appendLine().appendLine("> ${p.quote.markdownLiteral()}")
        if (p.note.isNotBlank())
            out.appendLine().appendLine("笔记  ${p.note.markdownLiteral().replace("\n> ","\n")}")
        count++
    }
    return count
}

@Composable
fun BookNotes(vm: Reader) {
    var show by rememberSaveable { mutableStateOf(false) }
    Act(Icons.Rounded.Bookmarks, "全部笔记") { show = true }
    if (show) NotesWindow(vm) { show = false }
}

@Composable
private fun NotesWindow(vm: Reader, close: () -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    var book by rememberSaveable { mutableLongStateOf(0L) }
    var mode by rememberSaveable { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<JournalEntry?>(null) }
    val query = JournalQuery(book, search, mode)
    var limit by remember(query) { mutableIntStateOf(80) }
    val version by vm.db.changes.collectAsStateWithLifecycle()
    val result by
        produceState<Pair<JournalQuery, List<JournalEntry>>?>(null, query, version, limit) {
            val max = limit
            if (query.text.isNotBlank()) delay(150)
            value = vm.io { query to vm.db.globalNotes(query, max + 1) }
        }
    val entries = result?.takeIf { it.first == query }?.second
    val picker =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("text/markdown")
        ) { uri ->
            if (uri != null)
                vm.run("导出笔记") {
                    val count = vm.io {
                        val stream =
                            vm.app.contentResolver.openOutputStream(uri, "wt") ?: error("无法打开目标文件")
                        stream.bufferedWriter(Charsets.UTF_8).use { writer ->
                            vm.db.exportMarkdown(query, writer)
                        }
                    }
                    vm.say("已导出 $count 条笔记与书签")
                }
        }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.padding(12.dp)
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .fillMaxHeight(.95f)
                .imePadding(),
            shape = regular,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("书签与笔记", Modifier.weight(1f), 20)
                    Act(Icons.Rounded.Close, "关闭全部笔记", click = close)
                }
                OutlinedTextField(
                    search,
                    { search = it.take(200) },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("搜索书名、章节、摘录或笔记") },
                    trailingIcon = {
                        if (search.isNotEmpty()) Act(Icons.Rounded.Close, "清空搜索") { search = "" }
                    },
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { JournalFilter(vm.data.books, book) { book = it } }
                    TextButton({ picker.launch("阅读笔记.md") }, enabled = !entries.isNullOrEmpty()) {
                        Text("导出筛选结果")
                    }
                }
                Chips(listOf("全部", "有笔记", "仅书签"), mode) { mode = it }
                HorizontalDivider()
                if (entries == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (entries.isEmpty()) Hint("没有符合筛选条件的摘录。阅读时长按正文，选择「摘录」即可记录。")
                else
                    key(query) {
                        LazyColumn(Modifier.weight(1f)) {
                            items(entries.take(limit), key = { it.passage.id }) { entry ->
                                val p = entry.passage
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(
                                        Modifier.weight(1f)
                                            .clickable {
                                                val target =
                                                    vm.data.books.firstOrNull {
                                                        it.id == entry.book
                                                    }
                                                if (target != null) {
                                                    close()
                                                    vm.read(target, p.chapter, p.offset)
                                                } else vm.say("书籍已移除")
                                            }
                                            .padding(vertical = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(5.dp),
                                    ) {
                                        Hint(
                                            "《${entry.name}》 · ${p.title} · 第 ${p.offset+1} 字",
                                            tint = colors.primary,
                                            limit = 2,
                                        )
                                        if (p.quote.isNotBlank()) Text(p.quote)
                                        if (p.note.isNotBlank()) Hint(p.note)
                                    }
                                    Act(Icons.Rounded.Edit, "编辑笔记") { editing = entry }
                                }
                                HorizontalDivider()
                            }
                            if (entries.size > limit)
                                item {
                                    TextButton({ limit += 80 }, Modifier.fillMaxWidth()) {
                                        Text("加载更多")
                                    }
                                }
                        }
                    }
            }
        }
    }
    editing?.let { entry ->
        val p = entry.passage
        var note by rememberSaveable(p.id) { mutableStateOf(p.note) }
        var delete by remember { mutableStateOf(false) }
        Modal("编辑笔记", { editing = null }) {
            Hint("《${entry.name}》 · ${p.title}")
            Text(p.quote)
            OutlinedTextField(
                note,
                { note = it.take(1000) },
                Modifier.fillMaxWidth(),
                label = { Text("笔记") },
                minLines = 3,
                maxLines = 7,
            )
            Hint("留空保存为书签。")
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({ delete = true }) { Text("删除", color = colors.error) }
                Spacer(Modifier.weight(1f))
                MainButton("保存") {
                    val text = note
                    vm.run("保存笔记") {
                        vm.io { vm.db.bookmark(p.copy(note = text)) }
                        editing = null
                    }
                }
            }
        }
        if (delete)
            Confirm("删除书签与笔记", "该摘录及笔记会从本书和全部笔记中移除。", "删除", { delete = false }) {
                vm.run("删除笔记") {
                    vm.io { vm.db.removeBookmark(p.id) }
                    editing = null
                }
            }
    }
}
