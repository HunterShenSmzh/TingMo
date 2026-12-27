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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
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
    requestRemoval: () -> Unit,
) {
    var panel by remember(b.id) { mutableIntStateOf(0) }
    if (panel == 1) return ContinuousDialog(vm, b.id) { panel = 0 }
    if (panel == 2) return CacheManager(vm, b) { panel = 0 }
    Modal("管理书籍", { close() }) {
        val bill = vm.data.bill
        val large = LocalDensity.current.fontScale > 1.25f
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = gap) {
            Cover(b, 54)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Heading(b.name, size = 16, limit = 3)
                Hint("${b.format} · ${b.chars} 字 · ${b.count} 章")
            }
        }
        FlowRow(
            Modifier.fillMaxWidth().background(colors.surfaceContainerLow, small).padding(12.dp),
            maxItemsInEachRow = if (large) 1 else 2,
            horizontalArrangement = gap,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Hint("音频占用")
                Heading(bill.bytes.storageLabel(), size = 16)
            }
            Column(Modifier.weight(1f)) {
                Hint("本书估算费用")
                Heading(bill.range, size = 16, limit = 4)
            }
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            maxItemsInEachRow = if (large) 1 else 2,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BookShortcut("连续收听", Icons.Rounded.Headphones, Modifier.weight(1f),
                colors.primary, colors.onPrimary) { panel = 1 }
            BookShortcut("缓存管理", Icons.Rounded.Folder, Modifier.weight(1f),
                colors.secondary.copy(alpha = .14f), colors.secondary) { panel = 2 }
        }
        var pronunciation by remember { mutableStateOf(false) }
        if (pronunciation) PronunciationDialog(vm, b, vm.data.series) { pronunciation = false }
        Column {
            val pinned = b.id in shelf.pinned
            Row(
                Modifier.fillMaxWidth().background(
                    if (pinned) colors.primaryContainer else Color.Transparent, small
                ).toggleable(pinned, enabled = vm.busy.isBlank(), role = Role.Switch) { value ->
                    vm.run("更新置顶") {
                        vm.io { vm.db.pinBooks(setOf(b.id), value) }
                    }
                }.padding(horizontal = 10.dp).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = gap,
            ) {
                val tint = if (pinned) colors.primary else colors.onSurface
                Icon(Icons.Rounded.PushPin, null, Modifier.size(20.dp), tint)
                Text(if (pinned) "已置顶" else "置顶", Modifier.weight(1f), color = tint, fontSize = 15.sp)
                Switch(pinned, null)
            }
            BookOption("编辑书籍资料", Icons.Rounded.Edit, enabled = description != null) {
                close()
                editBook()
            }
            BookOption("设置分组", Icons.Rounded.Category) {
                close()
                editGroups()
            }
            if (!description.isNullOrBlank()) Hint(description, Modifier.padding(10.dp))
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            BookOption("读音词典", Icons.Rounded.RecordVoiceOver) { pronunciation = true }
            BookTools(vm, b)
            SourceRefresh(vm, b)
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ChapterExport(vm, b)
            TextButton(
                {
                    close()
                    requestRemoval()
                },
                Modifier.fillMaxWidth(),
            ) {
                Text("移出书架", color = colors.error)
            }
        }
    }
}

@Composable
private fun BookShortcut(
    label: String, icon: ImageVector, modifier: Modifier,
    background: Color, foreground: Color, click: () -> Unit,
) {
    Surface(onClick = click, modifier = modifier, shape = small, color = background, contentColor = foreground) {
        Row(
            Modifier.heightIn(min = 52.dp).padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, Modifier.size(21.dp))
            Text(label, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
    }
}

@Composable
internal fun BookOption(label: String, icon: ImageVector, enabled: Boolean = true, click: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = click)
            .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = gap,
    ) {
        Icon(icon, null, Modifier.size(20.dp), colors.secondary)
        Text(label, Modifier.weight(1f), fontSize = 15.sp,
            color = if (enabled) colors.onSurface else colors.onSurfaceVariant)
        Icon(Icons.Rounded.ChevronRight, null, Modifier.size(19.dp), colors.onSurfaceVariant)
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
                                    if (ch.done || ch.scripted || ch.extraReason.isNotEmpty() || ch.isAppendix())
                                        Hint(
                                            if (ch.done) "已有录音"
                                            else if (ch.scripted) "已有台本"
                                            else ch.extraReason.ifEmpty { "后记或附录" }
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
