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
import androidx.compose.runtime.saveable.rememberSaveable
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
    SourceFileActions(vm, book.id)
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
internal fun SourceManager(vm: Reader, onSaved: ((String) -> Unit)? = null, dismiss: () -> Unit) {
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val profiles by
        produceState<List<SourceProfile>?>(null, revision) {
            value = vm.io { vm.db.sourceProfiles() }
        }
    val scope = rememberCoroutineScope()
    var edit by remember { mutableStateOf<SourceRule?>(null) }
    var remove by remember { mutableStateOf<SourceRule?>(null) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var paste by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf(false) }
    var subscribe by remember { mutableStateOf(false) }
    var feeds by remember { mutableStateOf(false) }
    var subscriptions by remember { mutableStateOf(vm.sourceFeeds.subscriptions()) }
    var raw by remember { mutableStateOf("") }
    var review by remember { mutableStateOf<SourceImport?>(null) }
    var httpPrompt by remember { mutableStateOf<SourceRule?>(null) }
    var browse by remember { mutableStateOf<SourceRule?>(null) }
    var busy by remember { mutableStateOf(false) }
    var download by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf("") }
    val forbidden = vm.apiSecrets.filter { it.isNotBlank() }
    fun run(canCancel: Boolean = false, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        scope.launch {
            if (canCancel) download = coroutineContext.job
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.sourceMessage()
            } finally {
                download = null
                busy = false
            }
        }
    }
    fun save(list: List<SourceRule>) {
        run {
            vm.io {
                vm.sourceFeeds.save(list, raw.takeIf { link && paste && subscribe }, forbidden)
            }
            subscriptions = vm.sourceFeeds.subscriptions()
            link = false
            subscribe = false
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
                                it.readLimited(SOURCE_BYTES)
                            } ?: error("文件不可读")
                        parseSourceProfiles(data.toString(Charsets.UTF_8), anonymous = true)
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
                        check(data.size <= SOURCE_BYTES) { "导出规则超过 4 MB" }
                        val out =
                            vm.app.contentResolver.openOutputStream(uri, "wt") ?: error("目标文件不可写")
                        out.use { it.write(data) }
                    }
                    message = "已导出 ${list.size} 个站点的规则"
                }
        }
    if (scanning) {
        SourceQrDialog(vm, { scanning = false }) { result ->
            scanning = false
            message = ""
            subscribe = false
            when (result) {
                is ScannedSource.Link -> {
                    raw = result.address
                    link = true
                    paste = true
                    if (result.upgraded) message = "已将 HTTP 换为 HTTPS，请核对网址"
                }
                is ScannedSource.Rules -> {
                    raw = ""
                    link = false
                    paste = false
                    review = result.batch
                }
            }
        }
        return
    }
    if (feeds) {
        Modal(
            "更新订阅",
            {
                if (!busy) {
                    feeds = false
                    message = ""
                }
            },
        ) {
            Hint("每天首次进入找书时检查更新，只更新已订阅的同域站点。取消订阅会保留书源和书籍。")
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (message.isNotBlank()) Hint(message)
            download?.let { task -> TextButton({ task.cancel() }) { Text("取消下载") } }
            if (subscriptions.isEmpty()) Hint("暂无订阅。通过链接导入时可以开启自动更新。")
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                items(subscriptions.keys.toList()) { address ->
                    Heading("${subscriptions[address]?.size} 个站点", size = 16)
                    Hint(address, limit = 3)
                    Row {
                        TextButton(
                            {
                                run(canCancel = true) {
                                    message = vm.io { vm.sourceFeeds.refresh(forbidden, address) }
                                }
                            },
                            enabled = !busy,
                        ) {
                            Text("立即更新")
                        }
                        TextButton(
                            {
                                run {
                                    vm.io { vm.sourceFeeds.unsubscribe(address) }
                                    subscriptions = vm.sourceFeeds.subscriptions()
                                }
                            },
                            enabled = !busy,
                        ) {
                            Text("取消订阅")
                        }
                    }
                }
            }
        }
        return
    }
    if (!paste && review == null && edit == null && browse == null)
        Modal(if (profiles.isNullOrEmpty()) "添加书源" else "书源管理", { if (!busy) dismiss() }) {
            Hint("听墨或阅读 3.0 规则 · 每份最多 500 条、4 MB")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MainButton("链接导入", Modifier.weight(1f), !busy, Icons.Rounded.Link) {
                    message = ""
                    raw = ""
                    subscribe = false
                    link = true
                    paste = true
                }
                MainButton("扫码导入", Modifier.weight(1f), !busy, Icons.Rounded.QrCodeScanner) {
                    message = ""
                    scanning = true
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    {
                        message = ""
                        raw = ""
                        link = false
                        subscribe = false
                        paste = true
                    },
                    Modifier.weight(1f),
                    enabled = !busy,
                ) {
                    Text("粘贴 JSON")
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
                if (subscriptions.isNotEmpty())
                    TextButton(
                        {
                            feeds = true
                            message = ""
                        },
                        enabled = !busy,
                    ) {
                        Text("更新订阅")
                    }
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
                                Hint(rule.summary, limit = 2)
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
                            if (rule.canChooseHttp)
                                TextButton(
                                    onClick = {
                                        if (rule.httpEnabled)
                                            run { vm.io { vm.db.setSourceHttp(rule, false) } }
                                        else httpPrompt = rule
                                    },
                                    enabled = !busy,
                                ) {
                                    Text(if (rule.httpEnabled) "停用 HTTP" else "允许 HTTP")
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
            if (link) "链接导入" else "粘贴书源",
            {
                if (!busy) {
                    paste = false
                    message = ""
                }
            },
        ) {
            OutlinedTextField(
                raw,
                { raw = it.take(if (link) 3073 else SOURCE_BYTES + 1) },
                Modifier.fillMaxWidth(),
                minLines = if (link) 2 else 4,
                maxLines = 9,
                label = { Text(if (link) "HTTPS 书源文件网址" else "JSON 对象或数组") },
                enabled = !busy,
            )
            if (link) {
                Hint("支持原始文件直链和 GitHub 文件页。请勿填写带账号或密钥的网址。")
                if (
                    raw.contains("github.com/", true) ||
                        raw.contains("raw.githubusercontent.com/", true)
                )
                    Hint("GitHub 文件页和无法直连的原始文件会通过 api.github.com 获取。")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(subscribe, { subscribe = it }, enabled = !busy)
                    Hint("订阅所选站点，每隔 24 小时进入找书时自动更新")
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            download?.let { task -> TextButton({ task.cancel() }) { Text("取消下载") } }
            if (message.isNotBlank()) Hint(message, tint = colors.error)
            MainButton("核对规则", Modifier.fillMaxWidth(), !busy && raw.isNotBlank()) {
                run(canCancel = link) {
                    review = vm.io {
                        if (link) fetchSourceProfiles(raw, forbidden)
                        else parseSourceProfiles(raw, anonymous = true)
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
    httpPrompt?.let { rule ->
        Confirm(
            "允许此站点使用 HTTP？",
            "「${rule.name}」原本声明使用 HTTP。允许后，${rule.origin} 的搜索词、书名和阅读内容可能被他人查看或篡改。此授权只保存在本机，可随时停用。",
            "允许明文请求",
            { httpPrompt = null },
        ) {
            httpPrompt = null
            run { vm.io { vm.db.setSourceHttp(rule, true) } }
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
            run {
                vm.io { vm.sourceFeeds.remove(rule.origin) }
                subscriptions = vm.sourceFeeds.subscriptions()
            }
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
            val hosts =
                remember(profiles) { profiles.orEmpty().mapTo(mutableSetOf()) { it.rule.origin } }
            var chosen by
                remember(result) {
                    mutableStateOf(
                        result.accepted
                            .filterNot { it.review || it.searchOnly }
                            .map { it.origin }
                            .toSet()
                    )
                }
            val variants = remember(result) { mutableStateMapOf<String, SourceRule>() }
            val rows = result.accepted.map { variants[it.origin] ?: it }
            if (rows.isNotEmpty()) {
                Hint("找书和阅读会自动跟随跨域跳转。明文 HTTP 可能暴露搜索词和正文。")
                val limited = rows.count { it.searchOnly }
                val assisted = rows.count { it.assisted && !it.searchOnly }
                if (result.alternatives.isNotEmpty())
                    Hint("含 ${result.alternatives.values.sumOf{it.size}} 条同站备选，可切换。每站只保存一条。")
                Hint(
                    "按规则转换 ${result.accepted.size-assisted-limited} · 辅助识别 $assisted · 仅搜索 $limited。尚未联网验证。"
                )
                if (rows.any { it.review || it.searchOnly })
                    Hint("另有关联域名、POST、自动表单、去除身份信息或仅搜索的书源默认不选，请核对后勾选。")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Hint("已选 ${chosen.size} 个站点", Modifier.weight(1f))
                    TextButton({ chosen = result.accepted.map { it.origin }.toSet() }) {
                        Text("全选")
                    }
                    TextButton({ chosen = emptySet() }) { Text("清空") }
                }
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                items(rows, key = { it.origin }) { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            item.origin in chosen,
                            {
                                chosen = if (it) chosen + item.origin else chosen - item.origin
                            },
                            enabled = !busy,
                        )
                        Column(Modifier.weight(1f)) {
                            Heading(item.name, size = 15)
                            Hint((if (item.origin in hosts) "覆盖 · " else "新增 · ") + item.summary)
                            (result.variantNotes[item] ?: result.warnings[item.origin])
                                ?.takeIf { it.isNotBlank() }
                                ?.let { Hint(it, tint = colors.secondary) }
                            result.alternatives[item.origin]?.let { others ->
                                val options =
                                    listOf(result.accepted.first { it.origin == item.origin }) +
                                        others
                                val index = options.indexOf(item)
                                TextButton(
                                    {
                                        val next = options[(index + 1) % options.size]
                                        variants[item.origin] = next
                                        if (next.review || next.searchOnly)
                                            chosen = chosen - item.origin
                                    },
                                    enabled = !busy,
                                ) {
                                    Text("切换同站规则  ${index+1}/${options.size}")
                                }
                            }
                        }
                    }
                }
                items(result.errors) {
                    Hint(it, Modifier.padding(vertical = 4.dp), tint = colors.error)
                }
            }
            if (message.isNotBlank()) Hint(message, tint = colors.error)
            MainButton(
                "确认导入",
                Modifier.fillMaxWidth(),
                !busy && chosen.isNotEmpty() && profiles != null,
            ) {
                save(rows.filter { it.origin in chosen })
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
                {
                    assign(
                        field.key,
                        it.take(
                            when (field.key) {
                                "discover" -> 16384
                                "form" -> 4096
                                else -> 2048
                            }
                        ),
                    )
                },
                Modifier.fillMaxWidth(),
                singleLine = field.key != "discover",
                maxLines = if (field.key == "discover") 5 else 1,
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
                val trimmed = fields.mapValues { it.value.trim() }
                val verified =
                    if (
                        "detailHost" in trimmed &&
                            fixedBookHost(trimmed["link"].orEmpty()) != trimmed["detailHost"]
                    )
                        trimmed - "detailHost"
                    else trimmed
                val rule = SourceRule(verified).validate()
                if (editing) require(original.origin == rule.origin) { "更换域名请新建书源，已有书籍保留原站点关联" }
                else require(rule.origin !in hosts) { "该站点已有规则，请从列表中编辑" }
                save(rule)
            } catch (e: Exception) {
                error = e.sourceMessage()
            }
        }
    }
}
