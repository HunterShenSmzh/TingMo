package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun StorageDialog(vm: Reader, current: Long, close: () -> Unit) {
    val task = remember { ArchiveTask() }
    var result by remember { mutableStateOf("") }
    if (vm.busy == COMPRESSING) {
        task.Status(COMPRESSING)
        return
    }
    if (result.isNotEmpty()) {
        Modal("转换结果", close) {
            Text(result)
            MainButton("完成", Modifier.fillMaxWidth(), click = close)
        }
        return
    }
    val active by vm.app.active.collectAsStateWithLifecycle()
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val books by produceState<List<BookCompression>?>(null, revision) {
        value = vm.io { vm.db.booksToCompress() }
    }
    val rows = books.orEmpty()
    var search by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(if (current == 0L) emptySet() else setOf(current)) }
    var confirm by remember { mutableStateOf<List<BookCompression>?>(null) }
    val picked = rows.filter { it.book.id in selected }
    val visible = rows.filter { it.book.name.contains(search.trim(), ignoreCase = true) }
    val idle = active == null && vm.busy.isEmpty()

    confirm?.let { batch ->
        val chapters = batch.flatMap { it.choices }
        val names = batch.associate { it.book.id to it.book.name }
        val scope = names.values.take(3).joinToString("、") { "《$it》" } +
            if (names.size > 3) "等 ${names.size} 本" else ""
        val playing = vm.app.listening.value?.book?.id in names.keys
        Confirm(
            "转为 MP3 并删除原音？",
            "$scope，共 ${chapters.size} 章。\n\n" +
                (if (playing) "将停止所选书籍的播放。" else "") +
                "每章校验通过后才删除原始 WAV，删除后无法恢复。共用和历史录音保留，实际释放空间可能较少。",
            "确认转换并删除原音", { confirm = null },
        ) {
            confirm = null
            if (vm.working) vm.say("请先暂停制作或等待当前操作完成")
            else vm.compressRecordings(chapters, true, task, names) { result = it }
        }
        return
    }
    SeriesForm("选书转 MP3", close, save = {
        if (picked.isNotEmpty())
            Hint("已选 ${picked.size} 本 · 预计释放 ${picked.sumOf { it.savings }.storageLabel()}")
        if (!idle) Hint("请先暂停制作或等待当前操作完成")
        if (rows.isNotEmpty())
            MainButton("转为 MP3", Modifier.fillMaxWidth(), idle && picked.isNotEmpty()) {
                confirm = picked
            }
    }) {
        when {
            books == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            rows.isEmpty() -> Hint("暂无可节省空间的 WAV 录音。仅处理已完成配音的章节。")
            else -> {
                if (rows.size > 5)
                    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(),
                        label = { Text("搜索书名") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Hint("本机转换 · 96 kbps", Modifier.weight(1f))
                    if (visible.isNotEmpty()) {
                        val ids = visible.map { it.book.id }
                        val all = selected.containsAll(ids)
                        TextButton({ selected = if (all) selected - ids.toSet() else selected + ids }) {
                            Text(if (all) "取消全选" else if (search.isBlank()) "全选" else "全选结果")
                        }
                    }
                }
                if (visible.isEmpty()) Hint("未找到匹配的书籍")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 350.dp)) {
                    items(visible, key = { it.book.id }) { row ->
                        val book = row.book
                        val checked = book.id in selected
                        Row(
                            Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                                selected = if (it) selected + book.id else selected - book.id
                            }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked, null)
                            Column(Modifier.padding(start = 10.dp).weight(1f)) {
                                Heading(book.name, size = 15, limit = 3)
                                Hint("${row.choices.size} 章 · WAV ${row.wav.storageLabel()} · 可省约 ${row.savings.storageLabel()}")
                            }
                        }
                    }
                }
            }
        }
    }
}
