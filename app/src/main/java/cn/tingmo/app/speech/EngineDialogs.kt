package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.*

@Composable
fun EngineMini(vm: Reader) {
    val speech = vm.speech
    val state = speech.status ?: return
    Surface(color = colors.primaryContainer, shape = small, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    val label =
                        when {
                            state.error.isNotEmpty() -> "朗读失败"
                            state.finished -> "已读完"
                            state.paused -> "已暂停"
                            state.loading -> "准备朗读"
                            else -> "正在朗读"
                        }
                    Heading("$label · ${state.progress}", size = 15, limit = 1)
                    Hint(state.title, limit = 1)
                }
                if (state.error.isNotEmpty()) {
                    Act(Icons.Rounded.Refresh, "重试本段") { speech.retry() }
                    if (state.index + 1 < state.count)
                        TextButton({ speech.retry(true) }) { Text("跳过") }
                } else if (!state.finished) {
                    Act(
                        if (state.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        if (state.paused) "继续朗读" else "暂停朗读",
                        click = speech::toggle,
                    )
                }
                Act(
                    if (state.finished) Icons.Rounded.Close else Icons.Rounded.Stop,
                    if (state.finished) "关闭朗读条" else "停止朗读",
                    click = speech::stop,
                )
            }
            if (state.error.isNotEmpty()) Hint(state.error, tint = colors.error)
            if (!state.finished) Hint(state.excerpt, limit = 1)
        }
    }
}

@Composable
internal fun EngineDialog(
    vm: Reader,
    words: Filtered,
    chapter: Long,
    title: String,
    onStart: () -> Unit = {},
    continuous: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val store = remember { EngineStore(vm.app) }
    var cfg by remember { mutableStateOf(store.load()) }
    var settings by remember { mutableStateOf(false) }
    val host =
        remember(cfg) { if (cfg.http) runCatching { cfg.endpoint().host }.getOrNull() else "" }
    val parts by
        produceState<List<EngineChunk>?>(null, words, chapter, cfg.chunk) {
            value = null
            value =
                withContext(Dispatchers.Default) {
                    words.chunks(chapter, cfg.chunk.coerceIn(40, 1000))
                }
        }
    if (settings) {
        EngineSettings(vm) {
            cfg = store.load()
            settings = false
        }
        return
    }
    Modal(title, onDismiss) {
        if (continuous != null) {
            OutlinedButton(continuous, Modifier.fillMaxWidth()) { Text("连续收听与自动合成") }
            HorizontalDivider()
        }
        EngineMini(vm)
        val active = vm.speech.status?.finished == false
        Heading(if (cfg.http) "自定义 HTTP 语音" else "系统文字转语音")
        if (host == null) Hint("接口地址已失效，请重新配置", tint = colors.error)
        else if (cfg.http) {
            Hint("确认开始后将向 $host 逐段发送正文，可能产生费用。会提前加载下一段，暂停或停止前发送的请求可能仍计费。")
        } else {
            Hint(cfg.voice.ifBlank { "引擎默认音色" } + " · ${cfg.language} · ${cfg.speed} 倍速", limit = 2)
            Hint("由手机上的语音引擎处理，部分引擎和音色需要联网。")
        }
        val ready = parts
        if (ready == null) Hint("正在分段…")
        else if (ready.isEmpty()) Hint("这部分没有可朗读的文字")
        else {
            Hint("${ready.sumOf { it.text.characters() }} 字 · ${ready.size} 段 · 仅临时播放")
            Hint(ready.first().text, limit = 3)
        }
        MainButton(
            if (active) "替换当前朗读" else "开始朗读",
            Modifier.fillMaxWidth(),
            host != null && !ready.isNullOrEmpty(),
            Icons.Rounded.PlayArrow,
        ) {
            vm.speech.begin(title, ready.orEmpty(), cfg, book = vm.data.book?.id ?: 0L)
            if (vm.route.page == Screen.Read) {
                vm.session.apply {
                    auto = false
                    follow = true
                    menu = false
                    panel = ""
                }
                onDismiss()
                onStart()
            }
        }
        OutlinedButton({ settings = true }, Modifier.fillMaxWidth()) { Text("选择引擎与音色") }
        if (active) TextButton(onDismiss, Modifier.fillMaxWidth()) { Text("收起 · 继续朗读") }
    }
}

@Composable
private fun EngineField(label: String, value: String, update: (String) -> Unit) {
    OutlinedTextField(
        value,
        update,
        Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(label) },
    )
}

@Composable
private fun SystemFields(vm: Reader, cfg: EngineConfig, change: (EngineConfig) -> Unit) {
    val engines by
        produceState<List<EngineChoice>>(emptyList()) {
            value =
                withContext(Dispatchers.IO) {
                    runCatching { systemEngines(vm.app) }.getOrDefault(emptyList())
                }
        }
    val choices = listOf(EngineChoice("", "系统默认")) + engines
    val selected = choices.indexOfFirst { it.id == cfg.engine }
    Chips(choices.map { it.label }, selected) {
        change(cfg.copy(engine = choices[it].id, voice = ""))
    }
    if (selected < 0) Hint("之前选中的系统服务不可用，请重新选择", tint = colors.error)
    if (engines.isEmpty()) Hint("若设备没有可用引擎，请先在系统设置中安装文字转语音服务和所需语音包。")
    Hint("音色 · ${cfg.voice.ifBlank { "随引擎" }}", limit = 2)
    val scope = rememberCoroutineScope()
    var loading by remember(cfg.engine, cfg.language) { mutableStateOf(false) }
    var voices by remember(cfg.engine, cfg.language) { mutableStateOf<List<EngineChoice>?>(null) }
    var error by remember(cfg.engine, cfg.language) { mutableStateOf("") }
    OutlinedButton(
        {
            loading = true
            error = ""
            scope.launch {
                try {
                    val list = systemVoices(vm.app, cfg.engine, cfg.language)
                    if (list.isEmpty()) error = "引擎没有提供该语种的音色列表，可尝试引擎默认音色。" else voices = list
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    error = "系统语音服务不可用，请检查已安装的引擎。"
                } finally {
                    loading = false
                }
            }
        },
        Modifier.fillMaxWidth(),
        enabled = !loading,
    ) {
        Text(if (loading) "正在连接…" else "选择系统音色")
    }
    if (cfg.voice.isNotEmpty()) TextButton({ change(cfg.copy(voice = "")) }) { Text("恢复引擎默认音色") }
    if (error.isNotEmpty()) Hint(error, tint = colors.error)
    voices?.let { list ->
        var query by remember { mutableStateOf("") }
        Modal("选择音色", { voices = null }) {
            EngineField("搜索名称或语种", query) { query = it }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                items(list.filter { it.label.contains(query, true) }) { item ->
                    TextButton(
                        {
                            change(cfg.copy(voice = item.id))
                            voices = null
                        },
                        Modifier.fillMaxWidth(),
                    ) {
                        Text(item.label)
                    }
                }
            }
        }
    }
}

@Composable
fun EngineSettings(vm: Reader, onDismiss: () -> Unit) {
    val store = remember { EngineStore(vm.app) }
    val original = remember { store.load() }
    var cfg by remember { mutableStateOf(original) }
    var token by remember { mutableStateOf("") }
    var remove by remember { mutableStateOf(false) }
    var chunk by remember { mutableStateOf(cfg.chunk.toString()) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val forbidden = vm.apiSecrets
    fun config(): EngineConfig {
        val draft = cfg.copy(language = cfg.language.trim(), chunk = chunk.toIntOrNull() ?: 0)
        if (draft.http)
            return draft.copy(
                url = cfg.url.trim(),
                model = cfg.model.trim(),
                apiVoice = cfg.apiVoice.trim(),
                response = cfg.response.trim(),
                template = cfg.template.trim(),
            )
        return original.copy(
            http = false,
            engine = cfg.engine,
            voice = cfg.voice,
            language = draft.language,
            speed = cfg.speed,
            pitch = cfg.pitch,
            chunk = draft.chunk,
        )
    }
    Modal("朗读引擎", { if (!saving) onDismiss() }) {
        Chips(listOf("系统 TTS", "自定义 HTTP"), if (cfg.http) 1 else 0) {
            cfg = cfg.copy(http = it == 1)
            error = ""
        }
        if (cfg.http) {
            Hint("仅使用你指定的 HTTPS 接口发送 JSON。请核对目标服务的数据政策和价格。不会自动携带应用中的其他密钥。")
            EngineField("HTTPS 接口地址", cfg.url) {
                cfg =
                    cfg.copy(
                        url = it.take(2048),
                        metering = EngineMeter.NONE,
                        unitPrice = "",
                        billingLabel = "",
                    )
                token = ""
                remove = false
            }
            Hint("鉴权头 · Bearer 使用 Authorization，其他选项直接写入对应头部。")
            Chips(engineAuth, engineAuth.indexOf(cfg.auth)) {
                if (cfg.auth != engineAuth[it]) {
                    cfg = cfg.copy(auth = engineAuth[it])
                    token = ""
                    remove = false
                }
            }
            val saved = store.hasKey(cfg)
            OutlinedTextField(
                token,
                {
                    token = it.take(2048)
                    remove = false
                },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(if (saved && !remove) "专用密钥 · 留空沿用" else "专用密钥 · 可选") },
                visualTransformation = PasswordVisualTransformation(),
            )
            if (saved)
                TextButton({
                    token = ""
                    remove = !remove
                }) {
                    Text(if (remove) "撤销移除" else "移除已保存密钥")
                }
            if (store.hasKey(original) && (!saved || remove)) Hint("保存后会移除原接口的密钥。")
            EngineField("模型 · 可选", cfg.model) { cfg = cfg.copy(model = it.take(200)) }
            EngineField("音色 ID · 可选", cfg.apiVoice) { cfg = cfg.copy(apiVoice = it.take(200)) }
            OutlinedTextField(
                cfg.template,
                { cfg = cfg.copy(template = it.take(8000)) },
                Modifier.fillMaxWidth(),
                minLines = 5,
                maxLines = 12,
                label = { Text("POST 请求体 · JSON") },
            )
            Hint(
                "{{input}} 插入正文，必须出现一次。可用 {{voice}}、{{model}}、{{language}}。独立的 \"{{speed}}\" 和 \"{{pitch}}\" 会转为数值。"
            )
            TextButton({ cfg = cfg.copy(template = ENGINE_TEMPLATE) }) { Text("恢复模板") }
            EngineField("Base64 音频路径 · 可选", cfg.response) {
                cfg = cfg.copy(response = it.take(128))
            }
            Hint("直接返回 MP3、WAV、AAC 等音频时留空。JSON 响应可填 data.audio 或 data.0.audio。单段最大 8 MB。")
            Heading("朗读费用", size = 16)
            Sections(EngineMeter.entries.map { it.title }, cfg.metering.ordinal) {
                val mode = EngineMeter.entries[it]
                if (mode != cfg.metering) cfg = cfg.copy(metering = mode, unitPrice = "")
            }
            if (cfg.metering != EngineMeter.NONE) {
                EngineField("${cfg.metering.label}（元）", cfg.unitPrice) {
                    cfg = cfg.copy(unitPrice = it.take(18))
                }
                EngineField("统计名称 · 可选", cfg.billingLabel) {
                    cfg = cfg.copy(billingLabel = it.take(40))
                }
                Hint("成功返回的音频按段计入用量，包含预加载。统计名称随账目备份。")
            }
        } else SystemFields(vm, cfg) { cfg = it }
        EngineField("语种，例如 zh-CN、ja-JP、en-US", cfg.language) {
            cfg = cfg.copy(language = it.take(32), voice = "")
        }
        Hint("语速 · ${cfg.speed} 倍")
        InkSlider(
            cfg.speed,
            { cfg = cfg.copy(speed = (it * 10).roundToInt() / 10f) },
            valueRange = .5f..2f,
            steps = 14,
        )
        Hint("音高 · ${cfg.pitch} 倍")
        InkSlider(
            cfg.pitch,
            { cfg = cfg.copy(pitch = (it * 10).roundToInt() / 10f) },
            valueRange = .5f..2f,
            steps = 14,
        )
        EngineField("每段字数上限 · 40 至 1000", chunk) { chunk = it.filter(Char::isDigit).take(4) }
        if (cfg.http) {
            OutlinedButton(
                {
                    try {
                        val chosen = config()
                        chosen.validate(forbidden, token.trim())
                        preview = renderEngineJson(chosen, "一段示例文字。").toString(2)
                        error = ""
                    } catch (e: IllegalArgumentException) {
                        error = e.message ?: "请检查设置"
                    }
                },
                Modifier.fillMaxWidth(),
            ) {
                Text("预览 JSON · 不发送")
            }
        }
        if (error.isNotBlank()) Hint(error, tint = colors.error)
        MainButton("保存朗读设置", Modifier.fillMaxWidth(), !saving) {
            saving = true
            error = ""
            val chosen = config()
            val credential =
                when {
                    !chosen.http -> null
                    remove -> ""
                    else -> token.trim().takeIf { it.isNotEmpty() }
                }
            scope.launch {
                try {
                    vm.io { store.save(chosen, credential, forbidden) }
                    onDismiss()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message ?: "保存失败，请检查配置"
                } finally {
                    saving = false
                }
            }
        }
    }
    if (preview.isNotEmpty()) Modal("预览请求体", { preview = "" }) { Text(preview) }
}
