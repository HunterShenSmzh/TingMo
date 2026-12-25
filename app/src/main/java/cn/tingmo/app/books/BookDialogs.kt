package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.font.*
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
internal fun BatchProduction(vm: Reader, b: Book, chapters: List<Chapter>, close: () -> Unit) {
    Modal("批量制作", { close() }) {
        chapters.firstOrNull()?.let { LanguageChoice(vm, it) }
        val first = chapters.firstOrNull { it.chars > 0 && !it.done }?.no ?: 1
        var start by remember { mutableStateOf(first.toString()) }
        var end by remember { mutableStateOf(minOf(first + 4, b.count).toString()) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                start,
                { start = it.filter(Char::isDigit).take(6) },
                Modifier.weight(1f),
                label = { Text("起始序号") },
                singleLine = true,
            )
            OutlinedTextField(
                end,
                { end = it.filter(Char::isDigit).take(6) },
                Modifier.weight(1f),
                label = { Text("结束序号") },
                singleLine = true,
            )
        }
        val range = (start.toIntOrNull() ?: 0)..(end.toIntOrNull() ?: 0)
        val eligible =
            if (range.first >= 1 && range.last <= b.count)
                chapters.filter { it.no in range && it.chars > 0 && !it.done }
            else emptyList()
        val optional = eligible.filter { it.isAppendix() }
        var excluded by remember(b.id) { mutableStateOf(emptySet<Long>()) }
        val targets = eligible.filterNot { it.id in excluded }
        if (optional.isNotEmpty()) {
            Hint("后记与附录")
            LazyColumn(Modifier.heightIn(max = 208.dp)) {
                items(optional, key = { it.id }) { ch ->
                    val checked = ch.id !in excluded
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            excluded = if (checked) excluded + ch.id else excluded - ch.id
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked, null, Modifier.padding(12.dp))
                        Text("${ch.no}  ${ch.title}", maxLines = 2, fontSize = 14.sp)
                    }
                }
            }
        }
        val skipped = chapters.count { it.no in range && (it.done || it.chars == 0) }
        Hint(
            if (targets.isEmpty()) "请选择 1 到 ${b.count} 之间尚未完成的章节。"
            else "共 ${targets.size} 章" + if (skipped > 0) " · 跳过 $skipped 章纯图或已完成内容" else ""
        )
        MainButton("生成离线音频", Modifier.fillMaxWidth(), targets.isNotEmpty()) {
            close()
            vm.prepare(targets, expand = false)
        }
        OutlinedButton(
            {
                close()
                vm.prepare(targets, 1)
            },
            Modifier.fillMaxWidth(),
            enabled = targets.isNotEmpty(),
        ) {
            Text(
                if (targets.firstOrNull()?.listeningLanguage?.enabled == true) "仅生成译稿" else "仅生成台本"
            )
        }
    }
}
