package cn.tingmo.app

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException

@Composable
internal fun rememberShelfIndex(vm: Reader): ShelfIndex {
    val rev by vm.db.changes.collectAsStateWithLifecycle()
    val result by
        produceState(ShelfIndex(loaded = false), rev) { value = vm.io { vm.db.shelfIndex() } }
    return result
}

@Composable
internal fun ShelfImportActions(
    vm: Reader,
    index: ShelfIndex,
    visible: Boolean,
    close: () -> Unit,
    paste: () -> Unit,
) {
    var encoding by rememberSaveable { mutableStateOf("自动") }
    var force by rememberSaveable { mutableStateOf(false) }
    var rememberTree by rememberSaveable { mutableStateOf(true) }
    var group by rememberSaveable { mutableLongStateOf(0L) }
    val prefs = vm.app.shelfPrefs()
    var saved by remember { mutableStateOf(prefs.getString("tree", null)?.let { Uri.parse(it) }) }
    val batch = vm.shelfImport
    val open =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) vm.pick(uri, encoding)
        }
    val many =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            batch.start(vm, encoding, uris, group = group)
        }
    val tree =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null)
                batch.start(
                    vm,
                    encoding,
                    tree = uri,
                    force = force,
                    group = group,
                    rememberTree = rememberTree,
                )
        }
    if (index.loaded && group != 0L && group !in index.groups)
        LaunchedEffect(index.groups) { group = 0 }
    if (visible) {
        var tab by rememberSaveable { mutableIntStateOf(0) }
        if (tab == 2) SourceTools(vm, close) { tab = it }
        else
            Modal("导入书籍", close) {
                Sections(listOf("单本", "批量", "书源"), tab, compact = true) { tab = it }
                if (tab == 0) {
                    MainButton(
                        "选择书籍文件",
                        Modifier.fillMaxWidth(),
                        vm.busy.isBlank(),
                        Icons.Rounded.FolderOpen,
                    ) {
                        close()
                        open.launch(arrayOf("*/*"))
                    }
                    OutlinedButton(
                        {
                            close()
                            paste()
                        },
                        Modifier.fillMaxWidth(),
                        shape = small,
                    ) {
                        Text("粘贴文本")
                    }
                    Hint("TXT、EPUB、DOCX、HTML、FB2、UMD、MOBI、AZW3、ZIP · 单文件最多 64 MB")
                }
                if (tab == 1) {
                    if (index.groups.isNotEmpty()) {
                        val ids = listOf(0L) + index.groups.keys
                        Hint("将本次导入的书加入分组")
                        Chips(listOf("不分组") + index.groups.values, ids.indexOf(group)) {
                            group = ids[it]
                        }
                    }
                    OutlinedButton(
                        {
                            close()
                            many.launch(arrayOf("*/*"))
                        },
                        Modifier.fillMaxWidth(),
                        enabled = !vm.working,
                        shape = small,
                    ) {
                        Text("多选文件")
                    }
                    OutlinedButton(
                        {
                            close()
                            tree.launch(saved)
                        },
                        Modifier.fillMaxWidth(),
                        enabled = !vm.working,
                        shape = small,
                    ) {
                        Text("选择文件夹并扫描")
                    }
                    saved?.let { previous ->
                        val label = runCatching {
                            DocumentsContract.getTreeDocumentId(previous).substringAfterLast('/')
                        }
                            .getOrNull()
                        Hint("上次目录 · ${label.orEmpty()}", limit = 2)
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MainButton(
                                if (force) "重新扫描" else "增量扫描",
                                Modifier.weight(1f),
                                !vm.working,
                            ) {
                                close()
                                batch.start(
                                    vm,
                                    encoding,
                                    tree = previous,
                                    group = group,
                                    force = force,
                                )
                            }
                            TextButton({
                                vm.app.saveTree(null)
                                saved = null
                            }) {
                                Text("忘记目录")
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("记住新选目录的访问权限", Modifier.weight(1f))
                        Switch(rememberTree, { rememberTree = it })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("强制重扫所有文件", Modifier.weight(1f))
                        Switch(force, { force = it })
                    }
                    Hint("包含子目录，默认跳过未变化的书。")
                }
                var more by remember { mutableStateOf(false) }
                TextButton({ more = !more }, Modifier.fillMaxWidth()) {
                    Text(if (encoding == "自动") "更多选项" else "TXT · $encoding")
                    Icon(if (more) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                }
                if (more) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Hint("TXT 编码", Modifier.weight(1f))
                        val formats =
                            listOf("自动", "GB18030", "UTF-8", "Big5", "UTF-16LE", "UTF-16BE")
                        var open by remember { mutableStateOf(false) }
                        Box {
                            OutlinedButton({ open = true }) {
                                Text(encoding)
                                Icon(Icons.Rounded.ArrowDropDown, null)
                            }
                            DropdownMenu(open, { open = false }) {
                                formats.forEach { value ->
                                    DropdownMenuItem(
                                        { Text(value) },
                                        {
                                            encoding = value
                                            open = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                    ExtraShelfActions(vm)
                }
            }
    }
    batch.state?.let { result ->
        val finish = {
            if (!result.running) {
                batch.dismiss()
                saved = prefs.getString("tree", null)?.let { Uri.parse(it) }
            }
        }
        val title =
            when {
                result.stopped -> "导入已停止"
                !result.running -> "导入结果"
                result.finding -> "正在查找书籍"
                else -> "正在导入"
            }
        AlertDialog(
            onDismissRequest = finish,
            title = { Heading(title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = gap) {
                    if (result.running) {
                        if (result.finding) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else
                            LinearProgressIndicator(
                                progress = {
                                    result.done.toFloat() / result.found.coerceAtLeast(1)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        Hint(result.name, limit = 2)
                    }
                    Hint(
                        if (result.finding) "已找到 ${result.found} 个文件"
                        else "已处理 ${result.done} / ${result.found} 个文件"
                    )
                    Heading("新增 ${result.added} 本 · 重复 ${result.duplicate} 本", size = 17)
                    Hint("跳过未变化 ${result.skipped} · 异常 ${result.failed}")
                    if (result.note.isNotEmpty()) Hint(result.note, tint = colors.secondary)
                    if (
                        !result.running &&
                            result.found == 0 &&
                            result.failed == 0 &&
                            !result.stopped
                    )
                        Hint("目录内没有找到支持的书籍。")
                    if (result.failed > 0) {
                        HorizontalDivider()
                        Hint(if (result.failed > 30) "仅显示前 30 条异常" else "异常记录", tint = colors.error)
                        result.errors.forEach { Hint(it) }
                    }
                }
            },
            confirmButton = {
                if (result.running) TextButton({ batch.cancel() }) { Text("停止 · 保留已导入") }
                else TextButton(finish) { Text("完成") }
            },
        )
    }
}

@Composable
internal fun ShelfGroups(vm: Reader, index: ShelfIndex, selection: Set<Long>, close: () -> Unit) {
    var editing by remember { mutableLongStateOf(0L) }
    var removing by remember { mutableLongStateOf(0L) }
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val ready = vm.busy.isBlank()
    fun change(op: () -> Unit, done: () -> Unit = {}) {
        vm.run("更新分组") {
            try {
                vm.io { op() }
                error = ""
                done()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.userMessage()
            }
        }
    }
    if (removing > 0L)
        Confirm(
            "删除分组？",
            "仅删除「${index.groups[removing].orEmpty()}」这个分组。保留书籍、进度、音频和其他分组。",
            "删除",
            { removing = 0 },
        ) {
            val id = removing
            removing = 0
            change({ vm.db.removeGroup(id) }) {
                if (editing == id) {
                    editing = 0
                    name = ""
                }
            }
        }
    Modal(if (selection.isEmpty()) "管理分组" else "分组 · 已选 ${selection.size} 本", close) {
        if (selection.isNotEmpty()) Hint("同一本书可以加入多个分组。选择下方分组后立即更新。")
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                name,
                { name = it.take(40) },
                Modifier.weight(1f),
                label = { Text(if (editing == 0L) "新分组名称" else "修改分组名称") },
                singleLine = true,
            )
            TextButton(
                {
                    val id = editing
                    val newName = name
                    change({ vm.db.saveGroup(id, newName) }) {
                        editing = 0
                        name = ""
                    }
                },
                enabled = ready && name.isNotBlank(),
            ) {
                Text(if (editing == 0L) "创建" else "保存")
            }
        }
        if (editing != 0L)
            TextButton({
                editing = 0
                name = ""
            }) {
                Text("取消重命名")
            }
        if (error.isNotBlank()) Hint(error, tint = colors.error)
        for ((id, title) in index.groups) {
            val members = index.labels.filterValues { id in it }.keys
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Heading("$title  ·  ${members.size}", Modifier.weight(1f), 16)
                Act(Icons.Rounded.Edit, "重命名$title", ready) {
                    editing = id
                    name = title
                }
                Act(Icons.Rounded.DeleteOutline, "删除分组$title", ready) { removing = id }
            }
            if (selection.isNotEmpty()) {
                val count = selection.count { it in members }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Hint("已加入 $count 本", Modifier.weight(1f))
                    TextButton(
                        { change({ vm.db.assignGroup(selection, id, true) }) },
                        enabled = ready && count < selection.size,
                    ) {
                        Text("加入")
                    }
                    TextButton(
                        { change({ vm.db.assignGroup(selection, id, false) }) },
                        enabled = ready && count > 0,
                    ) {
                        Text("移出")
                    }
                }
            }
        }
        MainButton("完成", Modifier.fillMaxWidth(), ready) { close() }
    }
}

@Composable
internal fun EditShelfBook(vm: Reader, b: Book, description: String, close: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(b.name) }
    var author by rememberSaveable { mutableStateOf(b.author) }
    var intro by rememberSaveable { mutableStateOf(description) }
    var cover by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf("") }
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
            if (it != null) cover = it.toString()
        }
    Modal("编辑书籍资料", close) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Cover(b)
            Column(Modifier.padding(start = 16.dp)) {
                TextButton({ pick.launch(arrayOf("image/*")) }) { Text("选择本地封面") }
                TextButton({ cover = "" }) { Text("改用文字封面") }
            }
        }
        if (cover != null) Hint(if (cover == "") "保存后使用文字封面" else "已选择新图片，保存后显示")
        OutlinedTextField(
            name,
            { name = it.take(160) },
            Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("书名") },
        )
        OutlinedTextField(
            author,
            { author = it.take(160) },
            Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("作者") },
        )
        OutlinedTextField(
            intro,
            { intro = it.take(4000) },
            Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 9,
            label = { Text("简介") },
        )
        if (error.isNotBlank()) Hint(error, tint = colors.error)
        MainButton("保存资料", Modifier.fillMaxWidth(), name.isNotBlank() && !vm.working) {
            val source = cover
            val values = Triple(name, author, intro)
            vm.run("保存资料") {
                try {
                    vm.io {
                        val hash = source?.let {
                            if (it.isBlank()) "" else saveShelfCover(vm.app, Uri.parse(it))
                        }
                        vm.db.editBook(b.id, values.first, values.second, values.third, hash)
                    }
                    close()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.userMessage()
                }
            }
        }
    }
}
