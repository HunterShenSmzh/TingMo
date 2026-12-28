package cn.tingmo.app

import android.media.MediaPlayer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.*

@Composable
internal fun Field(
    title: String,
    value: String,
    lines: Int = 1,
    number: Boolean = false,
    change: (String) -> Unit,
) {
    OutlinedTextField(
        value,
        change,
        Modifier.fillMaxWidth(),
        shape = small,
        label = { Text(title) },
        singleLine = lines == 1,
        minLines = lines,
        maxLines = if (lines == 1) 1 else 10,
        keyboardOptions =
            KeyboardOptions(keyboardType = if (number) KeyboardType.Decimal else KeyboardType.Text),
    )
}

@Composable
internal fun SettingDetails(title: String, content: @Composable () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton({ open = !open }) {
        Text(title)
        Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            if (open) "收起" else "展开")
    }
    if (open) content()
}

@Composable
internal fun AccessFields(a: ApiAccess, label: String, update: (ApiAccess) -> Unit) {
    Field(label, a.url) { update(a.address(it.trim())) }
    if (a.url.startsWith("http:", true)) Hint("局域网 HTTP 为明文传输，请只连接可信设备。")
    OutlinedTextField(
        a.key,
        { update(a.copy(key = it.trim())) },
        Modifier.fillMaxWidth(),
        singleLine = true,
        shape = small,
        label = { Text("密钥 · ${if(a.auth=="Bearer") "Bearer" else a.keyHeader} · 可留空") },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
    SettingDetails("鉴权与请求头") {
        WrappedChips(apiAuth, apiAuth.indexOf(a.auth)) { update(a.method(apiAuth[it])) }
        if (a.auth == "自定请求头")
            Field("密钥请求头名称", a.header) { update(a.copy(header = it.trim(), key = "")) }
        Hint("Bearer 自动加前缀，其余原样发送。更改地址或鉴权后需重新填写密钥。")
        Field("额外请求头 · JSON 对象", a.headers, 2) { update(a.copy(headers = it)) }
        Hint("例如 {\"X-Region\":\"east\"}。这里仅填公开参数。")
    }
}

@Composable
internal fun ChatFields(vm: Reader) {
    val type = vm.draft.textApi
    val open = type == TextApi.OPENAI
    val c = vm.draft.chat
    fun update(next: ChatEndpoint) {
        vm.draft = if (open) vm.draft.copy(openAi = next) else vm.draft.copy(anthropic = next)
    }
    Hint(if (open) "Chat Completions · 非流式" else "Messages · 非流式")
    AccessFields(c.access, "基础地址或完整接口地址") { update(c.copy(access = it)) }
    val path =
        remember(type, c.access.url) { runCatching { c.endpoint(type).toString() }.getOrNull() }
    Hint(path ?: (if (open) "例 https://api.openai.com/v1" else "例 https://api.anthropic.com/v1"))
    Field("模型 ID", c.model) { update(c.copy(model = it.trim())) }
    SettingDetails("请求选项") {
        if (open) {
            Toggle("JSON 对象模式", c.jsonMode) { update(c.copy(jsonMode = it)) }
            Toggle("使用 max_completion_tokens", c.modernLimit) { update(c.copy(modernLimit = it)) }
        } else Field("anthropic-version", c.version) { update(c.copy(version = it.trim())) }
        Toggle("发送 temperature", c.temperature) { update(c.copy(temperature = it)) }
        Field("输出 Token 上限 · 默认自动", c.limit, number = true) { update(c.copy(limit = it.trim())) }
        Hint("输出需为单个 JSON 对象。上限过低可能截断台本。")
    }
    OutlinedButton(
        { vm.save(4) },
        enabled = vm.busy.isBlank() && c.model.isNotBlank() && path != null,
        shape = small,
    ) {
        Text("保存并测试")
    }
    Hint("测试将发送固定样例，可能计费。")
}

@Composable
internal fun CustomServiceFields(vm: Reader) {
    val c = vm.draft.custom
    fun update(next: CustomTts) {
        vm.draft = vm.draft.copy(custom = next)
    }
    AccessFields(c.access, "完整语音接口地址 · POST") { update(c.copy(access = it)) }
    Field("模型 ID · 可留空", c.model) { update(c.copy(model = it.trim())) }
    Field("默认音色 ID · 可留空", c.voice) { update(c.copy(voice = it.trim())) }
    var editor by remember { mutableStateOf(false) }
    SettingDetails("模板与返回格式") {
        OutlinedButton({ editor = true }, shape = small) { Text("请求体模板与预览") }
        Field("Base64 字段路径 · 二进制留空", c.response) { update(c.copy(response = it.trim())) }
        Hint("同步返回 MP3 / WAV 或 JSON 内的 Base64 音频，如 data.0.audio。每句最多 8 MB。")
    }
    if (editor)
        TemplateEditor(vm, c, { editor = false }) {
            update(c.copy(template = it))
            editor = false
        }
    if (c.requiresAudio) Hint("试听会制样，并将样音发给正文接口。")
    val voice = if (c.requiresAudio) NarratorShelf(vm) else null
    CustomTry(vm, vm.draft, voice ?: c.solo(), "旁白")
}

@Composable
private fun TemplateEditor(vm: Reader, c: CustomTts, close: () -> Unit, apply: (String) -> Unit) {
    var raw by remember { mutableStateOf(c.template) }
    val sample =
        remember(raw, c, vm.apiSecrets) {
            runCatching {
                vm.draft.copy(custom = c.copy(template = raw)).validateApiSecrets()
                c.copy(template = raw).previewBody().toString(2)
            }
        }
    Modal("自定义请求体", close) {
        Hint("填写 JSON 对象。正文 {{input}} 仅出现一次，放在双引号里。")
        Row {
            TextButton({ raw = ENGINE_TEMPLATE }) { Text("基础示例") }
            TextButton({ raw = RICH_TEMPLATE }) { Text("带情绪与停顿") }
        }
        TextButton({ raw = REFERENCE_TEMPLATE }) { Text("参考音与样句") }
        OutlinedTextField(
            raw,
            { raw = it },
            Modifier.fillMaxWidth(),
            shape = small,
            label = { Text("POST · application/json") },
            textStyle =
                LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
            minLines = 6,
            maxLines = 14,
        )
        SettingDetails("可用占位符") {
            Hint("长按可复制。单独使用保留数据类型，拼进句子时转成文本。")
            SelectionContainer {
                Text(
                    """正文  {{input}} 或 {{text}}
模型  {{model}}   音色 ID  {{voice}} 或 {{voice_id}}
参考音  {{reference_audio}}（Base64 WAV）
对应样句  {{reference_text}}
角色  {{role}} 或 {{speaker}}   旁白判断  {{is_narrator}}
音色描述  {{prompt}}   人物风格  {{style}}
性别  {{gender}}   年龄段  {{age}}
情绪  {{mood}} 或 {{emotion}}   编号  {{mood_id}}
语言  {{language}} (Chinese)   {{lang}} (zh)
语速  {{speed}}   音调  {{pitch}}   句子编号  {{cue_id}}
句尾毫秒  {{pause_ms}}   句中停顿数组  {{pauses}}
读音数组  {{readings}}""",
                    fontSize = 14.sp,
                )
            }
        }
        Heading("样例预览 · 本地", size = 16)
        sample.getOrNull()?.let {
            SelectionContainer { Text(it, fontSize = 13.sp, fontFamily = FontFamily.Monospace) }
        }
        sample.exceptionOrNull()?.let { Hint(it.message ?: "请检查模板", tint = colors.error) }
        MainButton("应用模板", Modifier.fillMaxWidth(), sample.isSuccess) { apply(raw) }
    }
}

@Composable
internal fun CustomVoiceSettings(vm: Reader) {
    val c = vm.draft.custom
    fun update(next: CustomTts) {
        vm.draft = vm.draft.copy(custom = next)
    }
    Panel {
        Heading("自定义 TTS")
        Field("默认音色 ID", c.voice) { update(c.copy(voice = it.trim())) }
        if (c.hasVoiceId && !c.requiresAudio) {
            Field("多角色音色 ID · 每行一个", c.voicePool, 2) { update(c.copy(voicePool = it)) }
            Hint("默认音色优先，其他音色按顺序分配。")
        }
        val voice = if (c.requiresAudio) NarratorShelf(vm) else null
        Field("默认声音描述", c.prompt, 2) { update(c.copy(prompt = it.take(2000))) }
        if ("{{prompt}}" in c.template)
            Toggle("${vm.draft.llmName} 拟写主配角声音", c.describe) {
                update(c.copy(describe = it))
            }
        else Hint("模板中加入 {{prompt}} 后可自动拟写声音描述。")
        Hint("仅影响单音色和新角色，已绑定音色沿用。")
        for (speed in listOf(true, false)) {
            val value = if (speed) c.speed else c.pitch
            Text((if (speed) "语速" else "音调") + "  " + value.decimal())
            Slider(
                value.toFloat(),
                { v ->
                    val next = kotlin.math.round(v * 100.0) / 100.0
                    update(if (speed) c.copy(speed = next) else c.copy(pitch = next))
                },
                valueRange = 0.25f..2f,
            )
        }
        CustomTry(vm, vm.draft, voice ?: c.solo(), NARRATOR)
    }
}

@Composable
internal fun CustomActorDialog(
    vm: Reader,
    actor: Actor,
    pick: ((String) -> Unit)? = null,
    data: PageData = vm.data,
    cfg: Options = vm.options,
    close: () -> Unit,
) {
    val first = remember(actor, cfg.voiceScope) {
        if (cfg.usesFish) actor.fishVoice() ?: if (pick == null) CustomVoice("", "") else cfg.fish.narrator()
        else CustomVoice.forActor(actor, cfg.tts)
    }
    var name by remember { mutableStateOf(actor.name) }
    var aliases by remember { mutableStateOf(actor.aliases.joinToString("，")) }
    var rank by remember { mutableIntStateOf(actor.priority) }
    var v by remember { mutableStateOf(first) }
    val other =
        data.people.filter { it.name != actor.name }.flatMap { it.aliases + it.name }.toSet()
    val alias = aliases.split('，', ',', '、').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val valid =
        (pick != null ||
            (name.isNotBlank() &&
                name.trim() !in other &&
                alias.size <= 16 &&
                alias.none { it in other || it.length > 20 })) &&
            vm.apiSecrets.none {
                it.length >= 6 && (it in v.id || it in v.prompt || it in name || it in aliases)
            }
    fun save(value: String) {
        if (pick != null) return pick(value)
        val book = data.book!!.id
        val next =
            actor
                .copy(name = name.trim(), aliases = alias, priority = rank)
                .withHubBinding(cfg.voiceScope, value)
        vm.change(book, { vm.db.changeActor(book, next) })
        close()
    }
    Modal(actor.name.ifBlank { "新角色" } + " · " + cfg.engineName, close) {
        if (actor.name.isEmpty()) Field("角色名", name) { name = it.take(32) }
        if (pick == null && actor.name != NARRATOR) {
            Chips(rankNames, rank) { rank = it }
            Field("别名，逗号分隔", aliases) { aliases = it }
        }
        if (cfg.usesFish) {
            VoiceShelfPicker(vm, cfg, v.ref) { item ->
                v = if (item.origin == "Fish") CustomVoice(item.id, item.name)
                else CustomVoice("", item.name, ref = item.key, transcript = item.words, sourceId = "shelf:" + item.key)
            }
            FishVoiceChoice(vm, cfg, v, actor.copy(name = name.trim()),
                if (pick == null) data.book?.id ?: 0L else 0L) { v = it }
        } else {
            if (cfg.tts.requiresAudio) {
                VoiceShelfPicker(vm, cfg, v.ref) { item ->
                    v = v.copy(ref = item.key, transcript = item.words, sourceId = "shelf:" + item.key)
                }
                if (v.ref.isNotBlank()) TextButton({
                    v = v.copy(ref = "", transcript = "", sourceId = "")
                }) { Text("改用自动制样") }
            } else Hint(cfg.tts.label + " · 按接口地址和模型分别绑定")
            if (cfg.usesMimo && cfg.mimo.mode == MiMoMode.PRESET)
                WrappedChips(mimoVoices, mimoVoices.indexOf(v.id)) { v = v.copy(id = mimoVoices[it]) }
            else if (!cfg.usesMimo && cfg.tts.hasVoiceId) Field("音色 ID", v.id) { v = v.copy(id = it.trim().take(512)) }
            Field("声音描述", v.prompt, 2) { v = v.copy(prompt = it.take(2000)) }
        }
        if (!valid) Hint("请检查角色名和别名，勿填写密钥。", tint = colors.error)
        else if (!cfg.usesFish) CustomTry(vm, cfg, v, name.trim())
        val automatic = cfg.usesFish && pick == null && v.id.isBlank() && !v.fishReference
        if (actor.appearances > 0 && !automatic && actor.hubBinding(cfg.voiceScope) != v.encode())
            Hint("保存后可在角色卡片重配旧音频。")
        MainButton(
            if (automatic) "保存角色" else if (pick == null) "保存音色" else "选用此音色",
            Modifier.fillMaxWidth(),
            valid && !vm.working && (automatic || !cfg.usesFish || fishId.matches(v.id) || v.fishReference),
        ) {
            save(if (automatic) "" else v.encode())
        }
        if (pick == null && actor.hubBinding(cfg.voiceScope).isNotBlank())
            TextButton({ save("") }, enabled = valid && !vm.working) { Text("清除此接口的绑定") }
    }
}

@Composable
internal fun CustomTry(vm: Reader, cfg: Options, voice: CustomVoice, name: String) {
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var file by remember { mutableStateOf<File?>(null) }
    var state by remember { mutableStateOf("") }
    fun stop() {
        job?.cancel()
        job = null
        player?.release()
        player = null
        file?.delete()
        file = null
        state = ""
    }
    DisposableEffect(cfg.tts, cfg.fish, cfg.samples, voice, name) { onDispose { stop() } }
    if (job != null || player != null) TextButton({ stop() }) { Text("停止试听") }
    else
        OutlinedButton(
            {
                job =
                    scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            cfg.validateApiSecrets()
                            if (cfg.usesFish) cfg.fish.validate() else cfg.tts.validate()
                            val provider = if (cfg.usesFish) FishSpeech else if (cfg.usesMimo) MiMoSpeech else CustomSpeech
                            var selected = voice
                            var trial = if (cfg.usesFish) cfg.copy(sampleStore = CustomReferences(vm.app)) else cfg
                            if (!cfg.usesFish && cfg.tts.requiresAudio) {
                                cfg.samples.validate(cfg)
                                val store = CustomReferences(vm.app)
                                trial = cfg.copy(sampleStore = store)
                                if (!store.available(cfg.voiceScope, voice.ref)) {
                                    state = "制作试听参考音…"
                                    selected = withContext(Dispatchers.IO) {
                                        store.make(vm.app.api, trial, Actor(name), "Chinese", voice, emptyList()) {}
                                    }
                                }
                            }
                            val req =
                                provider.render(
                                    Cue(1, "你好，今天的故事就从这里开始。", name, 1),
                                    selected.encode(),
                                    trial,
                                )
                            state = "合成样句…"
                            val bytes = provider.synthesize(vm.app.api, req, trial)
                            val wav = bytes.decodeToString(0, 4) == "RIFF"
                            val tmp =
                                File.createTempFile(
                                    "custom-",
                                    if (wav) ".wav" else ".mp3",
                                    vm.app.cacheDir,
                                )
                            file = tmp
                            withContext(Dispatchers.IO) {
                                tmp.writeBytes(if (wav) hubPcm(bytes).wav() else bytes)
                            }
                            val p = MediaPlayer()
                            player = p
                            p.setOnCompletionListener { if (it === player) stop() }
                            p.setOnErrorListener { who, _, _ ->
                                if (who === player) {
                                    stop()
                                    state = "试听播放失败"
                                }
                                true
                            }
                            p.setOnPreparedListener {
                                if (it === player) {
                                    vm.app.deck?.pause()
                                    state = "正在试听"
                                    it.start()
                                }
                            }
                            p.setDataSource(tmp.path)
                            p.prepareAsync()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            stop()
                            state = e.userMessage()
                        } finally {
                            if (job == coroutineContext[Job]) job = null
                        }
                    }
                job?.start()
            },
            enabled = !vm.working && if (cfg.usesFish) cfg.fish.key.isNotBlank() && (fishId.matches(voice.id) || voice.fishReference)
                else if (cfg.usesMimo) cfg.mimo.key.isNotBlank() else cfg.tts.access.url.isNotBlank(),
        ) {
            Text(when {
                cfg.usesFish && cfg.fish.model.free -> "试听样句 · 免费模型"
                cfg.usesMimo && !cfg.tts.requiresAudio -> "发送样句试听 · 限时免费"
                else -> "发送样句试听 · 可能计费"
            })
        }
    if (state.isNotBlank()) Hint(state)
}
