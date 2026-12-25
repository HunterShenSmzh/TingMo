package cn.tingmo.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import org.json.JSONArray

internal fun Exception.sourceMessage() =
    when (this) {
        is IllegalArgumentException,
        is IllegalStateException -> message?.take(180) ?: "规则不适用，请检查配置"
        is SecurityException -> "访问被拒绝，请重新选择文件"
        else -> "未能完成操作，请检查站点、文件和本地存储"
    }

@Composable
internal fun SourceTools(vm: Reader, close: () -> Unit, selectTab: (Int) -> Unit) {
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val profiles by
        produceState<List<SourceProfile>?>(null, revision) {
            value = vm.io { vm.db.sourceProfiles() }
        }
    val enabled = profiles.orEmpty().filter { it.enabled }.map { it.rule }
    var selected by remember { mutableStateOf("") }
    val rule = enabled.firstOrNull { it.origin == selected } ?: enabled.firstOrNull()
    var keyword by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var manage by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf<SourceRule?>(null) }
    if (manage) {
        SourceManager(
            vm,
            onSaved = {
                selected = it
                manage = false
            },
        ) {
            manage = false
        }
        return
    }
    search?.let {
        SourceBrowse(vm, it, null, keyword.trim()) { search = null }
        return
    }
    Modal("导入书籍", close) {
        Sections(listOf("单本", "批量", "书源"), 2, compact = true, pick = selectTab)
        when {
            profiles == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            rule == null -> {
                val empty = profiles.isNullOrEmpty()
                Hint(if (empty) "暂无书源 · 支持 JSON 文件或粘贴导入" else "书源已全部停用")
                MainButton(
                    if (empty) "添加书源" else "管理书源",
                    Modifier.fillMaxWidth(),
                    icon = Icons.Rounded.Add,
                ) {
                    manage = true
                }
            }
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        if (enabled.size == 1) Heading(rule.name, size = 16, limit = 1)
                        else
                            TextButton({ menu = true }) {
                                Text(rule.name, maxLines = 1, modifier = Modifier.weight(1f, false))
                                Icon(Icons.Rounded.ArrowDropDown, "切换书源")
                            }
                        DropdownMenu(menu, { menu = false }) {
                            enabled.forEach { item ->
                                DropdownMenuItem(
                                    {
                                        Column {
                                            Text(item.name)
                                            Hint(item.origin)
                                        }
                                    },
                                    {
                                        selected = item.origin
                                        menu = false
                                    },
                                )
                            }
                        }
                    }
                    TextButton({ manage = true }) { Text("管理书源") }
                }
                fun submit() {
                    if (keyword.isNotBlank()) search = rule
                }
                OutlinedTextField(
                    keyword,
                    { keyword = it.take(100) },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("书名或作者") },
                    keyboardOptions =
                        androidx.compose.foundation.text.KeyboardOptions(
                            imeAction = androidx.compose.ui.text.input.ImeAction.Search
                        ),
                    keyboardActions =
                        androidx.compose.foundation.text.KeyboardActions(onSearch = { submit() }),
                )
                MainButton(
                    "搜索",
                    Modifier.fillMaxWidth(),
                    keyword.isNotBlank(),
                    Icons.Rounded.Search,
                    ::submit,
                )
                Hint("仅搜索 " + rule.origin)
            }
        }
    }
}

@Composable
fun SourceRefresh(vm: Reader, book: Book) {
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val data by
        produceState<Pair<SourceOrigin, SourceProfile?>?>(null, book.id, revision) {
            value = vm.io {
                val origin = vm.db.sourceOrigin(book.id)
                origin?.let { entry ->
                    entry to vm.db.sourceProfiles().firstOrNull { it.rule.origin == entry.host }
                }
            }
        }
    val (origin, profile) = data ?: return
    var manage by remember { mutableStateOf(false) }
    var browse by remember { mutableStateOf(false) }
    val enabled = profile?.enabled == true
    OutlinedButton({ if (enabled) browse = true else manage = true }, Modifier.fillMaxWidth()) {
        Text(if (enabled) "检查新章 · ${origin.host}" else "管理缺失或停用的书源 · ${origin.host}")
    }
    if (manage) SourceManager(vm) { manage = false }
    if (browse && profile != null)
        SourceBrowse(vm, profile.rule, SourceHit(origin.url, book.name, book.author)) {
            browse = false
        }
}

@Composable
private fun SourceManager(vm: Reader, onSaved: ((String) -> Unit)? = null, dismiss: () -> Unit) {
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val profiles by
        produceState<List<SourceProfile>?>(null, revision) {
            value = vm.io { vm.db.sourceProfiles() }
        }
    val scope = rememberCoroutineScope()
    var edit by remember { mutableStateOf<SourceRule?>(null) }
    var remove by remember { mutableStateOf<SourceRule?>(null) }
    var paste by remember { mutableStateOf(false) }
    var raw by remember { mutableStateOf("") }
    var review by remember { mutableStateOf<SourceImport?>(null) }
    var browse by remember { mutableStateOf<SourceRule?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val forbidden = vm.apiSecrets.filter { it.isNotBlank() }
    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.sourceMessage()
            } finally {
                busy = false
            }
        }
    }
    fun save(list: List<SourceRule>) {
        run {
            vm.io {
                require(
                    list.none { rule ->
                        rule.fields.values.any { value -> forbidden.any { value.contains(it) } }
                    }
                ) {
                    "规则中不能含有应用密钥"
                }
                vm.db.saveSourceProfiles(list)
            }
            paste = false
            review = null
            raw = ""
            message = "已保存 ${list.size} 个站点"
            list.firstOrNull()?.let { onSaved?.invoke(it.origin) }
        }
    }
    val open =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                run {
                    review = vm.io {
                        val data =
                            vm.app.contentResolver.openInputStream(uri)?.use {
                                it.readLimited(1024 * 1024)
                            } ?: error("文件不可读")
                        parseSourceProfiles(data.toString(Charsets.UTF_8))
                    }
                }
        }
    val export =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            if (uri != null)
                run {
                    val list = profiles.orEmpty()
                    vm.io {
                        val json = JSONArray()
                        list.forEach { json.put(it.rule.json()) }
                        val data = json.toString().toByteArray()
                        check(data.size <= 1024 * 1024) { "导出规则超过 1 MB" }
                        val out =
                            vm.app.contentResolver.openOutputStream(uri, "wt") ?: error("目标文件不可写")
                        out.use { it.write(data) }
                    }
                    message = "已导出 ${list.size} 个站点的规则"
                }
        }
    if (!paste && review == null && edit == null && browse == null)
        Modal(if (profiles.isNullOrEmpty()) "添加书源" else "书源管理", { if (!busy) dismiss() }) {
            Hint("听墨 JSON 或开源阅读基础 CSS · 同站 HTTPS 静态正文")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MainButton("粘贴 JSON", Modifier.weight(1f), !busy) {
                    message = ""
                    paste = true
                }
                OutlinedButton(
                    {
                        open.launch(
                            arrayOf("application/json", "text/*", "application/octet-stream")
                        )
                    },
                    Modifier.weight(1f),
                    enabled = !busy,
                ) {
                    Text("文件导入")
                }
            }
            Row(Modifier.fillMaxWidth()) {
                TextButton({ edit = SourceRule(emptyMap()) }, enabled = !busy) { Text("新建规则") }
                Spacer(Modifier.weight(1f))
                if (!profiles.isNullOrEmpty())
                    TextButton({ export.launch("听墨书源.json") }, enabled = !busy) { Text("导出规则") }
            }
            if (busy || profiles == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (message.isNotBlank()) Hint(message, tint = colors.secondary)
            if (!profiles.isNullOrEmpty())
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 410.dp)) {
                    items(profiles.orEmpty(), key = { it.rule.origin }) { profile ->
                        val rule = profile.rule
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Heading(rule.name, size = 16)
                                Hint(rule.origin, limit = 1)
                            }
                            Switch(
                                profile.enabled,
                                { enabled ->
                                    run { vm.io { vm.db.setSource(rule.origin, enabled) } }
                                },
                                enabled = !busy,
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                { browse = rule },
                                Modifier.weight(1f),
                                enabled = profile.enabled && !busy,
                            ) {
                                Text("搜索此站点")
                            }
                            Act(Icons.Rounded.Edit, "编辑${rule.name}", !busy) { edit = rule }
                            Act(Icons.Rounded.DeleteOutline, "删除${rule.name}", !busy) {
                                remove = rule
                            }
                        }
                    }
                }
        }
    if (paste && review == null)
        Modal(
            "粘贴书源",
            {
                if (!busy) {
                    paste = false
                    message = ""
                }
            },
        ) {
            OutlinedTextField(
                raw,
                { raw = it.take(1024 * 1024 + 1) },
                Modifier.fillMaxWidth(),
                minLines = 4,
                maxLines = 9,
                label = { Text("JSON 对象或数组") },
            )
            if (message.isNotBlank()) Hint(message, tint = colors.error)
            MainButton("核对规则", Modifier.fillMaxWidth(), !busy && raw.isNotBlank()) {
                run {
                    review = vm.io {
                        require(raw.toByteArray().size <= 1024 * 1024) { "书源 JSON 上限为 1 MB" }
                        parseSourceProfiles(raw)
                    }
                }
            }
        }
    edit?.let { current ->
        SourceEditor(current, profiles.orEmpty().map { it.rule.origin }.toSet(), { edit = null }) {
            rule ->
            edit = null
            save(listOf(rule))
        }
    }
    remove?.let { rule ->
        Confirm(
            "删除书源？",
            "移除「${rule.name}」的规则。保留已导入的书籍、音频和进度，重新导入同站点规则后可继续检查新章。",
            "删除",
            { remove = null },
        ) {
            remove = null
            run { vm.io { vm.db.setSource(rule.origin, null) } }
        }
    }
    review?.let { result ->
        Modal(
            "核对书源",
            {
                if (!busy) {
                    review = null
                    message = ""
                }
            },
        ) {
            Hint("${result.accepted.size} 个可导入 · ${result.errors.size} 个不支持 · 本地校验")
            result.accepted.forEach { item ->
                val update = profiles.orEmpty().any { it.rule.origin == item.origin }
                Hint((if (update) "覆盖 · " else "新增 · ") + item.name + " · " + item.origin)
            }
            result.errors.forEach { Hint(it, tint = colors.error) }
            if (message.isNotBlank()) Hint(message, tint = colors.error)
            MainButton(
                "确认导入",
                Modifier.fillMaxWidth(),
                !busy && result.accepted.isNotEmpty() && profiles != null,
            ) {
                save(result.accepted)
            }
        }
    }
    browse?.let { rule -> SourceBrowse(vm, rule, null) { browse = null } }
}

@Composable
private fun SourceEditor(
    original: SourceRule,
    hosts: Set<String>,
    close: () -> Unit,
    save: (SourceRule) -> Unit,
) {
    var fields by remember { mutableStateOf(original.fields) }
    var error by remember { mutableStateOf("") }
    fun assign(key: String, value: String) {
        fields = fields + (key to value)
    }
    val editing = original.name.isNotBlank()
    Modal(if (editing) "编辑书源" else "新建书源", close) {
        Hint("每个域名可保存一套规则。* 为必填。列表中的书名和链接选择器相对于列表项，链接读取 href，其他字段提取文字。")
        TextButton({
            fields =
                mapOf(
                    "items" to ".book",
                    "title" to "a",
                    "link" to "a",
                    "author" to ".author",
                    "bookTitle" to "h1",
                    "intro" to ".intro",
                    "chapters" to "#list a",
                    "body" to "#content",
                ) + fields.filterValues { it.isNotBlank() }
        }) {
            Text("用常见 CSS 结构填充空项")
        }
        for (field in sourceFields) {
            if (field.group.isNotBlank()) Heading(field.group, size = 16)
            OutlinedTextField(
                fields[field.key].orEmpty(),
                { assign(field.key, it.take(2048)) },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(field.label + if (field.required) " *" else "") },
            )
            if (field.key == "search") {
                Hint("网页编码")
                Chips(sourceCharsets, sourceCharsets.indexOf(fields["encoding"]).coerceAtLeast(0)) {
                    assign("encoding", sourceCharsets[it])
                }
            }
            if (field.key == "nextToc")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("反转目录顺序", Modifier.weight(1f))
                    Switch(fields["reverse"] == "true", { assign("reverse", it.toString()) })
                }
        }
        if (error.isNotBlank()) Hint(error, tint = colors.error)
        MainButton("校验并保存", Modifier.fillMaxWidth()) {
            try {
                val rule = SourceRule(fields.mapValues { it.value.trim() }).validate()
                if (editing) require(original.origin == rule.origin) { "更换域名请新建书源，已有书籍保留原站点关联" }
                else require(rule.origin !in hosts) { "该站点已有规则，请从列表中编辑" }
                save(rule)
            } catch (e: Exception) {
                error = e.sourceMessage()
            }
        }
    }
}
