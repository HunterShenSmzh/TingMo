package cn.tingmo.app

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

private val toolLanguages =
    mapOf(
        "auto" to "自动",
        "zh" to "中文",
        "en" to "英语",
        "ja" to "日语",
        "ko" to "韩语",
        "yue" to "粤语",
        "da" to "丹麦语",
        "en-US" to "美式英语",
        "da-DK" to "丹麦语",
    )

@Composable
private fun ToolChoice(label: String, choices: List<String>, index: Int, change: (Int) -> Unit) {
    var show by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ show = true }, Modifier.fillMaxWidth()) {
            Text(label + "  ·  " + (choices.getOrNull(index) ?: "请选择"), Modifier.weight(1f))
            Text("▾")
        }
        DropdownMenu(show, { show = false }) {
            choices.forEachIndexed { i, value ->
                DropdownMenuItem(
                    text = { Text(value) },
                    onClick = {
                        show = false
                        change(i)
                    },
                )
            }
        }
    }
}

@Composable
private fun ToolRecording(vm: Reader, label: String, uri: Uri?, set: (Uri?) -> Unit) {
    val open =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { value ->
            if (value != null) set(value)
        }
    val filename by
        produceState("", uri) {
            value =
                if (uri == null) ""
                else
                    withContext(Dispatchers.IO) {
                        runCatching {
                                val key = OpenableColumns.DISPLAY_NAME
                                vm.app.contentResolver
                                    .query(uri, arrayOf(key), null, null, null)
                                    ?.use {
                                        if (it.moveToFirst())
                                            it.getString(it.getColumnIndexOrThrow(key))
                                        else null
                                    }
                            }
                            .getOrNull()
                            .orEmpty()
                            .filterNot(Char::isISOControl)
                            .take(80)
                            .ifBlank { "已选音频" }
                    }
        }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton({ open.launch(arrayOf("audio/*")) }, Modifier.weight(1f)) {
            Text(if (uri == null) "选择" + label + " WAV" else label + " · " + filename, maxLines = 2)
        }
        if (uri != null) TextButton({ set(null) }) { Text("移除") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HubTools(vm: Reader, address: String, close: () -> Unit) {
    val hub = remember(address) { runCatching { AudioCppHub(address) }.getOrNull() }
    val scope = rememberCoroutineScope()
    var group by rememberSaveable { mutableStateOf("asr") }
    var index by rememberSaveable { mutableIntStateOf(0) }
    val models = hubToolModels.getValue(group)
    val model = models[index]
    var instances by remember(address) { mutableStateOf<List<HubInstance>?>(null) }
    var selectedId by remember(address, model.id) { mutableStateOf("") }
    val choices = instances.orEmpty().filter { it.modelId == model.id }
    val selected =
        if (selectedId.isEmpty()) choices.firstOrNull()
        else choices.firstOrNull { it.id == selectedId }

    var input by remember(model.id) { mutableStateOf(HubToolInput(model)) }
    var source by remember(model.id) { mutableStateOf<Uri?>(null) }
    var reference by remember(model.id) { mutableStateOf<Uri?>(null) }
    var advanced by remember(model.id) { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var leave by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    var issue by remember { mutableStateOf("") }
    var pending by rememberSaveable(address, model.id) { mutableStateOf("") }
    var result by remember { mutableStateOf<HubToolResult?>(null) }
    val endpoint = hub?.origin?.toString()?.trimEnd('/').orEmpty()
    fun run(label: String, action: suspend (AudioCppHub) -> Unit) {
        if (hub == null || job != null) return
        status = label
        issue = ""
        job = scope.launch {
            try {
                action(hub)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is HubTaskEnded) pending = ""
                issue = e.userMessage()
            } finally {
                status = ""
                job = null
            }
        }
    }
    fun submitOrReceive() {
        run("检查输入") { client ->
            if (pending.isEmpty()) {
                val task = input
                val instance = checkNotNull(selected)
                val sourceUri = source
                val refUri = reference
                val secrets = vm.apiSecrets
                require(secrets.none { it.isNotBlank() && (it in task.text || it in task.extra) }) {
                    "请勿在文本或参数中填写密钥"
                }
                pending =
                    withContext(Dispatchers.IO) {
                        fun read(uri: Uri) =
                            vm.app.contentResolver.openInputStream(uri)?.use {
                                it.readLimited(32 * 1024 * 1024)
                            } ?: error("无法读取所选 WAV")
                        task.submit(client, instance, sourceUri?.let(::read), refUri?.let(::read)) {
                            status = it
                        }
                    }
            }
            result = receiveHubTool(client, model, pending) { status = it }
            pending = ""
        }
    }
    Modal("Hub 音频工具", { if (job != null || pending.isNotEmpty()) leave = true else close() }) {
        val output = result
        if (output != null) {
            Heading(model.label)
            HubToolsOutput(vm, model.id, output)
            OutlinedButton({ result = null }, Modifier.fillMaxWidth()) { Text("返回工具") }
            return@Modal
        }
        if (job != null || pending.isNotEmpty()) {
            Heading(model.label)
            if (pending.isNotEmpty()) Hint("任务 " + pending)
            if (job != null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint(status)
                TextButton({
                    job?.cancel()
                    issue =
                        if (pending.isNotEmpty()) "已停止等待，服务器任务可能仍在继续" else "已中止本地操作。若已提交，请先核对服务器任务"
                }) {
                    Text(if (pending.isNotEmpty()) "停止等待" else "取消")
                }
            } else {
                MainButton("继续取回结果", Modifier.fillMaxWidth(), hub != null) { submitOrReceive() }
                TextButton({
                    pending = ""
                    issue = ""
                }) {
                    Text("放弃取回，返回工具")
                }
            }
            if (issue.isNotEmpty()) Hint(issue, tint = colors.error)
            return@Modal
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            maxItemsInEachRow = 3,
        ) {
            for ((kind, label) in hubToolGroups) FilterChip(
                selected = kind == group,
                onClick = {
                    if (kind != group) {
                        index = 0
                        group = kind
                        issue = ""
                    }
                },
                label = { Text(label) },
                shape = small,
                border = null,
                colors =
                    FilterChipDefaults.filterChipColors(
                        containerColor = colors.surfaceContainer,
                        labelColor = colors.onSurfaceVariant,
                        selectedContainerColor = colors.primaryContainer,
                        selectedLabelColor = colors.onPrimaryContainer,
                    ),
            )
        }
        if (models.size > 1) {
            ToolChoice(
                "模型",
                models.map { m ->
                    val count = instances?.count { it.modelId == m.id } ?: 0
                    m.label + if (count > 0) " · " + count + " 就绪" else ""
                },
                index,
            ) {
                index = it
                issue = ""
            }
        } else Heading(model.label)
        if (input.vevo) {
            ToolChoice(
                "任务",
                hubVevoRoutes.values.toList(),
                hubVevoRoutes.keys.indexOf(input.route),
            ) {
                input = input.copy(route = hubVevoRoutes.keys.elementAt(it))
            }
            Hint("可用任务取决于实例。请按任务提供参考音、原音和文本。")
        } else Hint(model.hint)
        if (hub == null) Hint("请在设置中填写 Hub 局域网地址。仍可浏览工具。")
        else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Hint(endpoint, Modifier.weight(1f))
                TextButton({
                    instances = null
                    run("查找就绪实例") { instances = it.instances() }
                }) {
                    Text(if (instances == null) "查找实例" else "刷新实例")
                }
            }
            if (instances != null && choices.isEmpty()) Hint("当前模型没有就绪实例")
            if (choices.isNotEmpty() && selected == null) Hint("上次选择的实例已离线，请重新选择")
            if (choices.isNotEmpty())
                ToolChoice(
                    "实例",
                    choices.map {
                        it.name.ifBlank { it.id } +
                            (if (it.name.isNotBlank()) " · " + it.id else "") +
                            " " +
                            it.backend
                    },
                    choices.indexOfFirst { it.id == selected?.id },
                ) {
                    selectedId = choices[it].id
                }
        }
        if (model.languages.size > 1)
            ToolChoice(
                "语种",
                model.languages.map { toolLanguages[it] ?: it },
                model.languages.indexOf(input.language),
            ) {
                input = input.copy(language = model.languages[it])
            }
        if (input.allowsSource)
            ToolRecording(vm, if (input.needsSource) "原音" else "原音（可选）", source) { source = it }
        if (model.needsRef) ToolRecording(vm, "参考音", reference) { reference = it }
        if (input.allowsSource || model.needsRef) Hint("WAV · 每份最多 32 MB")
        if (input.allowsText)
            OutlinedTextField(
                input.text,
                { input = input.copy(text = it) },
                Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 6,
                label = {
                    Text(
                        when (model.task) {
                            "align" -> "逐字原文"
                            "gen" -> "英文提示词"
                            "asr" -> "识别上下文（可选）"
                            else -> if (input.needsText) "文本" else "文本（可选）"
                        }
                    )
                },
            )
        if (model.id == "stable_audio") {
            val duration =
                remember(input.extra) {
                    runCatching { model.options(input.extra).getInt("duration_seconds") }
                        .getOrNull()
                }
            if (duration != null) Hint("生成时长 " + duration + " 秒 · 在高级参数中调整 duration_seconds")
        }
        if (model.extraKeys.isNotEmpty()) {
            TextButton({ advanced = !advanced }) {
                Text(
                    if (advanced) "收起参数"
                    else "高级参数" + if (input.extra.isNotBlank()) " · 已调整" else ""
                )
            }
            if (advanced) {
                Hint(model.extraHint)
                OutlinedTextField(
                    input.extra,
                    { input = input.copy(extra = it) },
                    Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 6,
                    label = { Text("options · JSON") },
                    placeholder = { Text(model.options("").toString()) },
                )
            }
        }
        val problem =
            remember(input, source, reference) {
                runCatching { input.request(source != null, reference != null) }
                    .exceptionOrNull()
                    ?.message
            }
        if (problem != null) Hint(problem)
        if (issue.isNotEmpty()) Hint(issue, tint = colors.error)
        MainButton(
            "确认任务",
            Modifier.fillMaxWidth(),
            hub != null && selected != null && problem == null,
        ) {
            confirm = true
        }
    }
    if (confirm && selected != null) {
        val files =
            listOfNotNull(
                source?.let { "原音" },
                reference?.let { "参考音" },
                input.text.takeIf { it.isNotBlank() }?.let { "文本" },
            )
        val name = if (input.vevo) hubVevoRoutes.getValue(input.route) else model.label
        val target =
            if (selected.name.isBlank()) selected.id else selected.name + " · " + selected.id
        Confirm(
            "发送到 Hub？",
            name +
                " · " +
                target +
                "\n" +
                endpoint +
                "\n\n将发送" +
                files.joinToString("、") +
                "和任务参数。服务器可能保留副本，请确认素材已获授权。" +
                (if (hub?.origin?.isHttps == false) "当前使用明文 HTTP。" else ""),
            "发送并处理",
            { confirm = false },
        ) {
            confirm = false
            submitOrReceive()
        }
    }
    if (leave)
        Confirm(
            "退出工具？",
            "本机将停止等待，已提交的任务仍可能在服务器上运行。",
            "退出",
            { leave = false },
        ) {
            job?.cancel()
            close()
        }
}
