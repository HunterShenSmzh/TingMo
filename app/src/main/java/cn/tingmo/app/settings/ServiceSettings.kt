package cn.tingmo.app

import androidx.activity.compose.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

internal enum class ServicePart(val label: String) {
    TEXT("语言模型"), SPEECH("语音合成"), SAMPLE("角色样音来源"), IMMERSION("沉浸音效"),
}

@Composable
private fun ServiceCard(
    part: ServicePart,
    value: String,
    note: String,
    expanded: Boolean,
    show: (ServicePart) -> Unit,
    rate: @Composable () -> Unit,
    fields: @Composable () -> Unit,
) {
    Panel {
        Row(
            Modifier.fillMaxWidth()
                .clickable(role = Role.Button) { show(part) }
                .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Heading(part.label, size = 17)
                if (!expanded && note.isNotBlank()) Hint(note, limit = 2)
            }
            if (expanded) rate() else BoxWithConstraints {
                // Leave room for the title, the gap and the chevron. Balance long names on narrow screens.
                val title = with(LocalDensity.current) { (part.label.length * 18).sp.toDp() }
                val available = (maxWidth - title - 33.dp).coerceIn(90.dp, 168.dp)
                Text(value, Modifier.widthIn(max = available), fontSize = 14.sp, color = colors.primary,
                    style = LocalTextStyle.current.copy(lineBreak = LineBreak.Heading),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                null, Modifier.padding(start = 5.dp).size(20.dp), tint = colors.onSurfaceVariant)
        }
        if (expanded) fields()
    }
}

internal fun LazyListScope.serviceSettings(
    vm: Reader,
    cfg: Options,
    url: UriHandler,
    opened: ServicePart?,
    show: (ServicePart) -> Unit,
    openLab: () -> Unit,
    openTemplate: () -> Unit,
) {
    item {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val missing =
                vm.setupNeeds
                    ?.let { needs ->
                        buildList {
                            if (needs.script && !cfg.llmReady) add(cfg.llmName)
                            if (needs.speech && !cfg.speechReady)
                                add(
                                    when {
                                        cfg.usesFish -> "Fish Audio 密钥与旁白"
                                        cfg.usesMimo -> "小米 MiMo 密钥"
                                        cfg.usesCustom -> "自定义 TTS"
                                        cfg.usesHub -> "AudioCppHub"
                                        else -> "MOSS"
                                    }
                                )
                            if (needs.solo && !cfg.externalVoice) add("制作页的单音色")
                        }
                    }
                    .orEmpty()
            if (missing.isEmpty()) Hint(
                if (cfg.usesFish && cfg.fish.key.isNotBlank() && !cfg.speechReady)
                    "保存时连接 Fish 自动选旁白。"
                else "密钥本机加密，可随设置备份。",
                Modifier.weight(1f),
            )
            else {
                Icon(Icons.Rounded.Info, null, Modifier.size(18.dp), tint = colors.secondary)
                Spacer(Modifier.width(6.dp))
                Hint(
                    "配音前请配置 " + missing.joinToString("、"),
                    Modifier.weight(1f),
                    colors.onSurface,
                )
            }
        }
    }

    item {
        val model = when (cfg.textApi) {
            TextApi.DEEPSEEK -> if (cfg.model == FLASH) "Flash" else "V4 Pro"
            TextApi.MIMO -> cfg.mimo.modelLabel
            else -> cfg.chat.model
        }
        val status = when {
            cfg.llmReady -> "台本与翻译"
            cfg.textApi == TextApi.MIMO || cfg.textApi == TextApi.DEEPSEEK -> "未填密钥"
            else -> "待配置"
        }
        ServiceCard(ServicePart.TEXT, cfg.llmName, listOf(model, status).filter(String::isNotBlank).joinToString(" · "),
            opened == ServicePart.TEXT, show, { RateButton(vm, cfg.textRates()) }) { LanguageModelPanel(vm, cfg, url) }
    }
    item {
        // Count the same local, saved and preset choices as the voice picker. No cloud lookup.
        val saved = vm.options
        val voiceCount by produceState<Int?>(null, saved, vm.data.voices) {
            value = vm.io { runCatching { VoiceShelf(vm.app).catalog(vm.db, saved).size }.getOrNull() }
        }
        val service = when {
            cfg.usesMimo -> "小米 MiMo"
            cfg.usesFish -> "Fish Audio"
            cfg.usesHub -> "AudioCppHub"
            cfg.usesCustom -> "自定义"
            else -> "MOSS"
        }
        val model = when {
            cfg.usesMimo -> cfg.mimo.mode.label
            cfg.usesFish -> cfg.fish.model.label
            cfg.usesHub -> cfg.hub.model.label
            cfg.usesCustom -> cfg.tts.model
            else -> ""
        }
        val status = when {
            cfg.speechReady -> if (model.isBlank()) "正文朗读" else ""
            cfg.usesFish && cfg.fish.key.isNotBlank() -> "保存时选旁白"
            cfg.usesHub || cfg.provider === CustomSpeech -> "待配置"
            else -> "未填密钥"
        }
        val voiceInfo = voiceCount?.let { "音色库 $it 个" }.orEmpty()
        ServiceCard(ServicePart.SPEECH, service, listOf(model, status, voiceInfo).filter(String::isNotBlank).joinToString(" · "),
            opened == ServicePart.SPEECH, show, { RateButton(vm, cfg.speechRates()) }) {
            SpeechServicePanel(vm, cfg, url, openLab, openTemplate)
        }
    }
    item {
        val s = cfg.samples
        val note = when {
            cfg.importsSamples && cfg.provider === MossSpeech -> "自动注册至 MOSS"
            cfg.importsSamples -> "为新角色制样"
            cfg.provider === MossSpeech || cfg.usesFish -> ""
            cfg.narratorRef.isNotEmpty() && cfg.referenceSources.isEmpty() -> "旁白已选样音"
            cfg.usesCustom && cfg.tts.requiresAudio && cfg.referenceSources.isEmpty() -> "请选择制样模型"
            runCatching { s.validate(cfg) }.isFailure -> "待配置"
            s.fallback != null -> "备用 · ${s.fallback.label}"
            cfg.usesCustom && cfg.tts.requiresAudio || cfg.autoHubReference -> "为新角色制样"
            else -> ""
        }
        val label = when {
            cfg.usesFish && !cfg.importsSamples -> "Fish Audio"
            cfg.usesMimo && cfg.mimo.mode == MiMoMode.PRESET -> "MiMo 预置音色"
            cfg.provider === CustomSpeech && cfg.referenceSources.isEmpty() -> "未指定"
            else -> s.primary.label
        }
        ServiceCard(ServicePart.SAMPLE, label, note, opened == ServicePart.SAMPLE, show,
            { cfg.activeSampleRates()?.let { RateButton(vm, it) } }) {
            SampleSourcePanel(vm, cfg)
        }
    }
    item {
        val manager = vm.app.immersion
        val settings by manager.settings.collectAsState()
        val packs by manager.status.collectAsState()
        ServiceCard(
            ServicePart.IMMERSION,
            settings.arrangementLabel,
            manager.packSummary(packs),
            opened == ServicePart.IMMERSION,
            show,
            rate = {},
        ) {
            // The director uses the saved model, including while a service draft is open.
            ImmersionControls(manager, vm.options)
        }
    }
}

@Composable
private fun ModelTimeoutPicker(seconds: Int, change: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun label(value: Int) = when {
        value == 0 -> "默认"
        value % 60 == 0 -> "${value / 60} 分钟"
        else -> "$value 秒"
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        OutlinedButton({ open = true }, Modifier.fillMaxWidth(), shape = small) {
            Text("请求超时", Modifier.weight(1f), color = colors.onSurface)
            Text(label(seconds))
            Icon(Icons.Rounded.ExpandMore, null)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (duration in listOf(0, 60, 180, 300, 600, 900, 1800, MAX_MODEL_TIMEOUT_SECONDS)) {
                DropdownMenuItem(
                    text = { Text(label(duration)) },
                    trailingIcon = {
                        if (duration == seconds) Icon(Icons.Rounded.Check, "已选中", tint = colors.primary)
                    },
                    onClick = {
                        open = false
                        change(duration)
                    },
                )
            }
        }
    }
}

@Composable
private fun LanguageModelPanel(vm: Reader, cfg: Options, url: UriHandler) {
    WrappedChips(
        TextApi.entries.map { it.label },
        cfg.textApi.ordinal,
    ) {
        vm.draft = cfg.copy(textApi = TextApi.entries[it])
    }
    if (cfg.textApi == TextApi.MIMO) MiMoTextFields(vm)
    else if (cfg.textApi != TextApi.DEEPSEEK) key(cfg.textApi) { ChatFields(vm) }
    else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Hint("台本、翻译与声音描述", Modifier.weight(1f))
            TextButton({
                url.openUri("https://platform.deepseek.com/api_keys")
            }) {
                Text("获取密钥")
            }
        }
        ApiKeyField(cfg.llm, "DeepSeek") { vm.draft = cfg.copy(llm = it) }
        val models = listOf(FLASH, PRO_MODEL)
        Chips(listOf("Flash · 默认", "V4 Pro"), models.indexOf(cfg.model)) {
            vm.draft = cfg.copy(model = models[it])
        }
        OutlinedButton(
            { vm.save(1) },
            enabled = cfg.llm.isNotBlank() && vm.busy.isEmpty(),
            shape = small,
        ) {
            Text("保存并检查余额")
        }
    }
    ModelTimeoutPicker(cfg.llmTimeoutSeconds) { vm.draft = cfg.copy(llmTimeoutSeconds = it) }
}

@Composable
private fun SpeechServicePanel(
    vm: Reader,
    cfg: Options,
    url: UriHandler,
    openLab: () -> Unit,
    openTemplate: () -> Unit,
) {
    WrappedChips(
        listOf("MOSS", "Fish Audio", "AudioCppHub", "自定义", "小米 MiMo"),
        when {
            cfg.usesFish -> 1
            cfg.usesHub -> 2
            cfg.usesMimo -> 4
            cfg.usesCustom -> 3
            else -> 0
        },
    ) {
        val reader = when (it) {
            1 -> FishSpeech
            2 -> HubSpeech
            3 -> CustomSpeech
            4 -> MiMoSpeech
            else -> MossSpeech
        }
        vm.draft = cfg.selectReader(cfg.copy(provider = reader))
    }
    if (cfg.usesFish) FishServiceFields(vm)
    else if (cfg.usesMimo) MiMoSpeechFields(vm)
    else if (cfg.usesCustom) CustomServiceFields(vm)
    else if (cfg.usesHub) HubServiceFields(vm)
    else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Hint(
                "¥${cfg.prices.speech.price.decimal()} / 万字符",
                Modifier.weight(1f),
            )
            TextButton({
                url.openUri("https://platform.moss.cn/app/api-keys/")
            }) {
                Text("获取密钥")
            }
        }
        ApiKeyField(cfg.moss, "MOSS") { vm.draft = cfg.copy(moss = it) }
        Hint(
            "公用 ${vm.data.voices.count { !it.personal }}   ·   私有 ${vm.data.voices.count { it.personal && !it.hidden }}"
        )
        OutlinedButton(
            { vm.save(2) },
            shape = small,
            enabled = cfg.moss.isNotBlank() && vm.busy.isEmpty(),
        ) {
            Text("保存并同步音色")
        }
        OutlinedButton(openLab, Modifier.fillMaxWidth(), shape = small) { Text("声音工作室") }
        OutlinedButton(
            { openTemplate() },
            Modifier.fillMaxWidth(),
            shape = small,
        ) {
            Icon(Icons.Rounded.Code, null)
            Spacer(Modifier.width(8.dp))
            Text(if (cfg.template.isBlank()) "请求体模板 · 默认" else "请求体模板 · 自定义")
        }
    }
    ModelTimeoutPicker(cfg.ttsTimeoutSeconds) { vm.draft = cfg.copy(ttsTimeoutSeconds = it) }
}

@Composable
internal fun TemplateDialog(cfg: Options, dismiss: () -> Unit, accept: (String) -> Unit) {
    var body by remember { mutableStateOf(cfg.template.ifBlank { cfg.provider.defaultTemplate }) }
    val preview =
        remember(body, cfg.secrets, cfg.streaming, cfg.merge) {
            runCatching {
                require(cfg.secrets.none { it.isNotBlank() && body.contains(it.trim()) }) {
                    "请勿在模板中填写密钥"
                }
                val example = cfg.provider.preview(body)
                if ((cfg.streaming || cfg.merge) && cfg.provider === MossSpeech) {
                    val req =
                        MossSpeech.render(
                            Cue(1, "“我们走吧。”", "林夏", 8, 3),
                            "示例音色",
                            cfg.copy(template = body),
                        )
                    val input = req.body.getString("input")
                    val texts = if (cfg.merge) listOf(input, "“已经很晚了。”") else listOf(input)
                    MossSpeech.streaming(req, texts).body.toString(2)
                } else example
            }
        }
    Modal("MOSS 请求体", dismiss) {
        Hint(
            "编辑请求数据，地址与鉴权由应用管理。保留 {{input}} 和 {{voice_id}}，语言用 {{language}}。其他文本字段可引用 {{role}}、{{mood}}。"
        )
        Hint("请以同步 MP3 为基础模板。流式和合并请求会自动切换为 PCM，移除采样率和交付方式。情绪变量不会新增表演控制能力。")
        OutlinedTextField(
            body,
            { body = it.take(6000) },
            Modifier.fillMaxWidth(),
            shape = small,
            textStyle =
                androidx.compose.ui.text.TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                ),
            label = { Text("JSON 模板") },
            minLines = 6,
            maxLines = 12,
            isError = preview.isFailure,
        )
        if (preview.isSuccess) {
            Hint("本地预览 · 无网络请求", tint = colors.primary)
            Text(
                preview.getOrThrow(),
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 18.sp,
            )
        } else Hint(preview.exceptionOrNull()?.message ?: "无效请求体", tint = colors.error)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton({ body = cfg.provider.defaultTemplate }) { Text("恢复默认") }
            Spacer(Modifier.weight(1f))
            MainButton("应用到设置", Modifier.weight(2f), preview.isSuccess) {
                accept(if (body.trim() == cfg.provider.defaultTemplate) "" else body.trim())
            }
        }
        Hint("应用后请在设置页点保存。")
    }
}
