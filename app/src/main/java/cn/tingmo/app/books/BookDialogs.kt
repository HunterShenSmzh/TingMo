package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

@Composable
internal fun BookManagement(
    vm: Reader,
    b: Book,
    description: String?,
    shelf: ShelfIndex,
    close: () -> Unit,
    editBook: () -> Unit,
    editGroups: () -> Unit,
    requestRemoval: (Int) -> Unit,
) {
    Modal("管理书籍", { close() }) {
        Heading(b.name)
        var panel by remember { mutableIntStateOf(0) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ panel = 1 }, Modifier.weight(1f)) { Text("连续收听") }
            OutlinedButton({ panel = 2 }, Modifier.weight(1f)) { Text("缓存管理") }
        }
        if (panel == 1) ContinuousDialog(vm, b.id) { panel = 0 }
        if (panel == 2) CacheManager(vm, b) { panel = 0 }
        Hint("${b.format} · ${b.chars} 字 · ${b.count} 章")
        if (!description.isNullOrBlank()) Text(description.orEmpty())
        OutlinedButton(
            {
                close()
                editBook()
            },
            Modifier.fillMaxWidth(),
            enabled = description != null,
        ) {
            Text("编辑书籍资料")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                {
                    close()
                    editGroups()
                },
                Modifier.weight(1f),
            ) {
                Text("设置分组")
            }
            val pinned = b.id in shelf.pinned
            OutlinedButton(
                {
                    vm.run("更新置顶") {
                        vm.io { vm.db.pinBooks(setOf(b.id), !pinned) }
                        close()
                    }
                },
                Modifier.weight(1f),
            ) {
                Text(if (pinned) "取消置顶" else "置顶")
            }
        }
        var pronunciation by remember { mutableStateOf(false) }
        if (pronunciation) PronunciationDialog(vm, b, vm.data.series) { pronunciation = false }
        OutlinedButton({ pronunciation = true }, Modifier.fillMaxWidth()) { Text("读音词典") }
        BookTools(vm, b)
        SourceRefresh(vm, b)
        ChapterExport(vm, b)
        SizeLabel(vm.data.bill)
        Hint("本书估算费用  ${vm.data.bill.range}")
        OutlinedButton(
            {
                close()
                requestRemoval(1)
            },
            Modifier.fillMaxWidth(),
        ) {
            Text("清空本书音频")
        }
        TextButton(
            {
                close()
                requestRemoval(2)
            },
            Modifier.fillMaxWidth(),
        ) {
            Text("移出书架", color = colors.error)
        }
    }
}

@Composable
internal fun ChapterSelection(
    chapters: List<Chapter>,
    current: List<Chapter>,
    focus: Chapter,
    close: () -> Unit,
    apply: (List<Long>) -> Unit,
) {
    val initial = current.ifEmpty { listOf(focus) }
    var start by rememberSaveable { mutableStateOf(initial.first().no.toString()) }
    var end by rememberSaveable { mutableStateOf(initial.last().no.toString()) }
    var excluded by rememberSaveable {
        val ids = initial.map { it.id }.toSet()
        mutableStateOf(
            chapters
                .filter { it.no in initial.first().no..initial.last().no && it.id !in ids }
                .map { it.id }
        )
    }
    val range = (start.toIntOrNull() ?: 0)..(end.toIntOrNull() ?: 0)
    val valid = !range.isEmpty() && range.first >= 1 && range.last <= chapters.last().no
    val rows = if (valid) chapters.filter { it.no in range && it.chars > 0 } else emptyList()
    val chosen = rows.map { it.id }.filterNot { it in excluded }
    fun setRange(first: Int, last: Int) {
        start = first.toString()
        end = last.toString()
        excluded = emptyList()
    }
    SeriesForm(
        "选择章节",
        close,
        save = {
            MainButton("选好 ${chosen.size} 章", Modifier.fillMaxWidth(), chosen.isNotEmpty()) {
                apply(chosen)
            }
        },
    ) {
        val large = LocalDensity.current.fontScale > 1.35f
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                start,
                {
                    start = it.filter(Char::isDigit).take(6)
                    excluded = emptyList()
                },
                Modifier.weight(1f),
                label = { Text(if (large) "起始" else "起始序号") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            OutlinedTextField(
                end,
                {
                    end = it.filter(Char::isDigit).take(6)
                    excluded = emptyList()
                },
                Modifier.weight(1f),
                label = { Text(if (large) "结束" else "结束序号") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton({ setRange(focus.no, focus.no) }) { Text("第 ${focus.no} 章") }
            TextButton({ setRange(focus.no, minOf(focus.no + 4, chapters.last().no)) }) {
                Text("从这章起 5 章")
            }
            TextButton({ setRange(1, chapters.last().no) }) { Text("全选") }
        }
        when {
            !valid -> Hint("请输入 1 到 ${chapters.last().no} 之间的序号，结束序号不能小于起始序号。", tint = colors.error)
            rows.isEmpty() -> Hint("所选范围没有可朗读的文字。")
            else -> {
                val optional = rows.filter { it.isAppendix() }.map { it.id }
                if (optional.isNotEmpty())
                    Toggle("包括后记和附录", optional.all { it !in excluded }) { include ->
                        excluded =
                            if (include) excluded - optional.toSet()
                            else (excluded + optional).distinct()
                    }
                key(range) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 296.dp)) {
                        items(rows, key = { it.id }) { ch ->
                            val checked = ch.id !in excluded
                            Row(
                                Modifier.fillMaxWidth()
                                    .toggleable(checked, role = Role.Checkbox) {
                                        excluded = if (it) excluded - ch.id else excluded + ch.id
                                    }
                                    .heightIn(min = 50.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked, null, Modifier.padding(end = 12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "${ch.no}  ${ch.title}",
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        fontSize = 15.sp,
                                    )
                                    if (ch.done || ch.scripted || ch.isAppendix())
                                        Hint(
                                            if (ch.done) "已有录音"
                                            else if (ch.scripted) "已有台本" else "后记或附录"
                                        )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
