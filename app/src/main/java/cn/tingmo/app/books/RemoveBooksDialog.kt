package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun RemoveBooksDialog(
    vm: Reader,
    books: List<Book>,
    close: () -> Unit,
    complete: () -> Unit,
) {
    val ids = books.mapTo(mutableSetOf()) { it.id }
    val targets by
        produceState<List<BookOriginal>?>(null, ids) {
            value = vm.io {
                vm.db
                    .originals(ids)
                    .distinctBy { it.document }
                    .filter { vm.app.canRemoveOriginal(it) }
            }
        }
    var originals by remember(ids) { mutableStateOf(false) }
    val files = targets.orEmpty()
    val removing = originals && files.isNotEmpty()
    val title =
        if (books.size == 1) "移出《" + books.first().name + "》？" else "移出 " + books.size + " 本书？"
    AlertDialog(
        onDismissRequest = close,
        title = { Heading(title) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("清除听墨内的正文、进度、笔记、角色、台本和音频。保留累计用量。")
                if (books.size > 1)
                    Hint(books.joinToString("、", limit = 6, truncated = "…") { it.name })
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth()
                        .toggleable(originals, enabled = files.isNotEmpty(), role = Role.Checkbox) {
                            originals = it
                        }
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(originals, null, enabled = files.isNotEmpty())
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "同时删除原文件" + if (files.size > 1) "（" + files.size + " 个）" else "",
                        color =
                            when {
                                removing -> colors.error
                                files.isEmpty() -> colors.onSurfaceVariant
                                else -> colors.onSurface
                            },
                    )
                }
                when {
                    targets == null -> Hint("正在核对原文件…")
                    files.isEmpty() -> Hint("没有可删除的原文件，仅移出书架。")
                    removing -> {
                        Hint("以下原文件将一并删除，无法在听墨内恢复。", tint = colors.error)
                        Text(files.joinToString("\n") { it.name })
                    }
                    else -> Hint(if (files.size == 1) "保留原文件  " + files.first().name else "保留所有原文件")
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (vm.working) {
                        vm.say("请先等待当前任务结束")
                        return@TextButton
                    }
                    val selected = if (removing) files.toSet() else emptySet()
                    close()
                    if (vm.app.listening.value?.book?.id in ids) vm.app.deck?.close()
                    vm.run("移出书架") {
                        val result = vm.io { vm.db.removeBooks(vm.app, ids, selected) }
                        ids.forEach { vm.preferences.forgetBook(it) }
                        complete()
                        vm.say(result.message)
                    }
                },
                enabled = ids.isNotEmpty() && !vm.working,
            ) {
                Text(if (removing) "移出并删除原文件" else "移出书架", color = colors.error)
            }
        },
        dismissButton = { TextButton(close) { Text("取消") } },
    )
}
