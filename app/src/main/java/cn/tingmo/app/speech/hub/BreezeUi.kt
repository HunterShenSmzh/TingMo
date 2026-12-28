package cn.tingmo.app

import android.media.MediaPlayer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.*

@Composable
internal fun HubServiceFields(vm: Reader) {
    val h = vm.draft.hub
    val model = h.model
    var advanced by remember { mutableStateOf(false) }
    var choose by remember { mutableStateOf(false) }
    var tools by remember { mutableStateOf(false) }
    var catalog by remember(h.address) { mutableStateOf<HubCatalog?>(null) }
    fun update(value: HubSettings) {
        vm.draft = vm.draft.selectReader(vm.draft.copy(hub = value))
    }
    OutlinedTextField(
        h.address,
        { update(h.atAddress(it.trim().take(128))) },
        Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text("服务器地址") },
        placeholder = { Text("局域网 IP:端口") },
    )
    Hint("HTTP 明文传输，仅连接可信内网。")
    Row(verticalAlignment = Alignment.CenterVertically) {
        Heading("朗读模型", Modifier.weight(1f), 16)
        TextButton(
            {
                vm.run("查询 Hub 目录") {
                    val result = vm.io { AudioCppHub(h.address).catalog() }
                    if (vm.draft.hub.address == h.address) catalog = result
                }
            },
            enabled = vm.busy.isEmpty() && h.address.isNotBlank(),
        ) {
            Text("刷新模型与实例")
        }
    }
    OutlinedButton({ choose = true }, Modifier.fillMaxWidth(), shape = small) {
        Text(model.label, Modifier.weight(1f))
        Text("切换")
    }
    Hint(model.hint)
    val ready = catalog?.instances.orEmpty().filter { it.modelId == model.id }
    if (catalog != null) {
        if (ready.isEmpty()) Hint("此模型暂无就绪实例，可先保存设置。")
        else
            WrappedChips(
                listOf("自动选择") + ready.map { it.name.ifBlank { it.id } + " " + it.backend },
                if (h.instance.isBlank()) 0
                else
                    ready
                        .indexOfFirst { it.id == h.instance || it.name == h.instance }
                        .let { if (it < 0) -1 else it + 1 },
            ) {
                update(h.copy(instance = ready.getOrNull(it - 1)?.id.orEmpty()))
            }
    }
    OutlinedTextField(
        h.instance,
        { update(h.copy(instance = it.take(128))) },
        Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text("实例名称或 ID · 留空自动选择") },
    )
    if (model.hasSeed || model.hasGuidance || model.extraKeys.isNotEmpty())
        TextButton({ advanced = true }) { Text(if (h.extra.isBlank()) "合成参数" else "合成参数 · 自定义") }
    OutlinedButton({ vm.save(3) }, Modifier.fillMaxWidth(), shape = small,
        enabled = vm.busy.isEmpty() && h.address.isNotBlank()) {
        Text("保存并检测连接")
    }
    if (vm.busy == "检查 audio.cpp Hub" || vm.busy == "查询 Hub 目录")
        LinearProgressIndicator(Modifier.fillMaxWidth())
    HorizontalDivider()
    OutlinedButton({ tools = true }, Modifier.fillMaxWidth(), shape = small) {
        Text("音频工具")
    }
    if (tools) HubTools(vm, h.address) { tools = false }
    if (choose)
        Modal("选择朗读模型", { choose = false }) {
            val online = catalog?.instances.orEmpty().map { it.modelId }.toSet()
            val listed =
                catalog?.models?.let { list ->
                    (0 until list.length()).map { list.getJSONObject(it).getString("id") }.toSet()
                }
            var query by remember { mutableStateOf("") }
            OutlinedTextField(
                query,
                { query = it.take(60) },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("搜索模型") },
            )
            val choices =
                HubModels.speech.filter {
                    it.label.contains(query.trim(), true) || it.id.contains(query.trim(), true)
                }
            if (choices.isEmpty()) Hint("没有匹配的朗读模型")
            for (item in choices.sortedByDescending { it.id in online }) {
                val status =
                    when {
                        item.id in online -> "就绪"
                        listed == null -> ""
                        item.id in listed -> "未启动"
                        else -> "目录未列出"
                    }
                Surface(
                    onClick = {
                        update(h.switchModel(item.id))
                        choose = false
                    },
                    shape = small,
                    color =
                        if (item.id == model.id) colors.primaryContainer
                        else colors.surfaceContainer,
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Heading(item.label, Modifier.weight(1f), 16)
                            if (status.isNotEmpty())
                                Hint(
                                    status,
                                    tint =
                                        if (item.id in online) colors.primary
                                        else colors.onSurfaceVariant,
                                )
                            if (item.id == model.id)
                                Icon(
                                    Icons.Rounded.Check,
                                    "已选中",
                                    Modifier.size(20.dp),
                                    tint = colors.primary,
                                )
                        }
                        Hint(item.hint)
                    }
                }
            }
        }
    if (advanced)
        Modal(model.label + " 参数", { advanced = false }) {
            var seed by remember { mutableStateOf(h.seed.toString()) }
            var guidance by remember { mutableStateOf(h.guidance.decimal()) }
            var extra by remember { mutableStateOf(h.extra) }
            if (model.hasSeed)
                OutlinedTextField(
                    seed,
                    { seed = it.take(10) },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("种子 · 0 至 2147483647") },
                )
            if (model.hasGuidance)
                OutlinedTextField(
                    guidance,
                    { guidance = it.take(8) },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("贴合强度 · 0 至 " + model.maxGuidance.decimal()) },
                )
            if (model.extraKeys.isNotEmpty()) {
                OutlinedTextField(
                    extra,
                    { extra = it.take(1200) },
                    Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 7,
                    label = { Text("附加参数 · JSON") },
                    placeholder = { Text("{}") },
                )
                var show by remember { mutableStateOf(false) }
                TextButton({ show = !show }) { Text(if (show) "收起参数说明" else "查看可用字段和范围") }
                if (show) Hint(model.extraHint)
            }
            val parsed = runCatching {
                val opts =
                    h.copy(
                        seed = seed.toIntOrNull() ?: -1,
                        guidance = guidance.toDoubleOrNull() ?: -1.0,
                        extra = extra,
                    )
                require(
                    opts.seed >= 0 &&
                        (!model.hasGuidance || opts.guidance in 0.0..model.maxGuidance)
                ) {
                    "种子或贴合强度超出范围"
                }
                opts.validateEmotion(model.validateExtra(extra))
                opts
            }
            parsed.exceptionOrNull()?.let { Hint(it.message.orEmpty(), tint = colors.error) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton({
                    seed = "0"
                    guidance = model.defaultGuidance.decimal()
                    extra = ""
                }) {
                    Text("恢复默认")
                }
                MainButton("应用到设置", Modifier.weight(1f), parsed.isSuccess) {
                    update(parsed.getOrThrow())
                    advanced = false
                }
            }
        }
}

@Composable
private fun HubReference(
    vm: Reader,
    h: HubSettings,
    ref: String,
    emotion: Boolean = false,
    save: (String) -> Unit,
) {
    val address = h.address
    val model = h.model
    if (!model.acceptsRef) return
    var importing by remember(address, model.id) { mutableStateOf(false) }
    if (!emotion && address.isNotBlank()) {
        val opt = (if (h == vm.draft.hub) vm.draft else vm.options).copy(provider = HubSpeech, hub = h)
        VoiceShelfPicker(vm, opt, ref) { save(it.key) }
    }
    if (ref.isBlank()) {
        if (address.isBlank()) Hint("请先填写服务器地址")
        OutlinedButton({ importing = true }, enabled = address.isNotBlank()) {
            Text(if (emotion) "选择情绪参考音" else if (model.autoReference) "指定参考音 · 可选" else "选择参考音")
        }
    } else {
        val server = remember(ref) { HubReferences(vm.app).serverId(ref) != null }
        if (VoiceShelf(vm.app).entry(ref) == null)
            Hint(if (server) "已选 Hub 音色库参考音" else "已选本机参考音，合成时上传到当前 Hub")
        Row {
            TextButton({ importing = true }) { Text("更换参考音") }
            TextButton({ save("") }) { Text("取消引用") }
        }
    }
    if (!importing) return
    var data by remember { mutableStateOf<ByteArray?>(null) }
    var library by remember { mutableStateOf<List<HubLibraryVoice>?>(null) }
    var selected by remember { mutableStateOf<HubLibraryVoice?>(null) }
    var words by remember { mutableStateOf("") }
    var state by remember { mutableStateOf("") }
    val launch =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                data = null
                selected = null
                words = ""
                library = null
                vm.run("检查参考音") {
                    try {
                        val pcm = vm.io {
                            val bytes =
                                vm.app.contentResolver.openInputStream(uri)?.use {
                                    it.readLimited(32 * 1024 * 1024)
                                } ?: error("无法读取音频")
                            hubPcm(bytes).also { it.checkSample() }
                        }
                        require(pcm.ms in 2000..20000) { "请选择 2 至 20 秒的参考音" }
                        state = "已选择 · ${pcm.ms/1000.0} 秒"
                        data = pcm.wav()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        state = e.userMessage()
                    }
                }
            }
        }
    Modal("使用参考音", { importing = false }) {
        Hint("仅使用有授权的录音。本机 WAV 需 2–20 秒，建议 5–10 秒。")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ launch.launch(arrayOf("audio/*")) }, enabled = vm.busy.isBlank()) {
                Text("本机 WAV")
            }
            OutlinedButton(
                {
                    data = null
                    selected = null
                    words = ""
                    state = ""
                    vm.run("查询音色库") {
                        library = vm.io { AudioCppHub(address).voices() }
                        if (library.isNullOrEmpty()) state = "音色库暂无可用录音"
                    }
                },
                enabled = vm.busy.isBlank(),
            ) {
                Text("查询 Hub 音色库")
            }
        }
        if (state.isNotEmpty()) Hint(state)
        val list = library.orEmpty()
        if (list.isNotEmpty() && selected == null) {
            var search by remember { mutableStateOf("") }
            if (list.size > 6)
                OutlinedTextField(
                    search,
                    { search = it.take(60) },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("搜索音色") },
                )
            val matches = list.filter {
                it.name.contains(search, true) || it.id.contains(search, true)
            }
            var limit by remember(search) { mutableIntStateOf(12) }
            if (matches.isEmpty()) Hint("未找到音色")
            matches.take(limit).forEach { v ->
                TextButton({
                    selected = v
                    words = if (model.acceptsTranscript) v.transcript else ""
                }) {
                    Text(v.name)
                }
            }
            if (matches.size > limit) TextButton({ limit += 12 }) { Text("显示更多") }
        }
        selected?.let { v ->
            Heading(v.name, size = 16)
            HubTry(vm, h, null, libraryId = v.id)
            TextButton({
                selected = null
                words = ""
            }) {
                Text("重新选择")
            }
        }
        if (model.acceptsTranscript)
            OutlinedTextField(
                words,
                { words = it.take(400) },
                Modifier.fillMaxWidth(),
                label = { Text(if (model.needsTranscript) "参考音逐字原文 · 必填" else "参考音逐字原文 · 可选") },
                minLines = 2,
            )
        Hint("试听或制作时将向 $address 发送所用参考音或音色库编号及原文。")
        MainButton(
            "使用参考音",
            Modifier.fillMaxWidth(),
            (data != null || selected != null) &&
                (!model.needsTranscript || words.isNotBlank()) &&
                vm.busy.isBlank(),
        ) {
            val id = selected?.id
            val bytes = data
            vm.run("保存参考音") {
                require(vm.apiSecrets.none { it.isNotBlank() && it in words }) { "请勿在原文中填写密钥" }
                save(
                    vm.io {
                        val store = HubReferences(vm.app)
                        if (id != null) store.server(address, id, words)
                        else store.add(address, checkNotNull(bytes), words)
                    }
                )
                importing = false
            }
        }
    }
}

@Composable
private fun HubTry(vm: Reader, settings: HubSettings, voice: HubVoice?, libraryId: String? = null, narrator: Boolean = false) {
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var state by remember { mutableStateOf("") }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var file by remember { mutableStateOf<File?>(null) }
    fun stop() {
        job?.cancel()
        player?.release()
        player = null
        file?.delete()
        file = null
        state = ""
    }
    DisposableEffect(settings, voice, libraryId) { onDispose { stop() } }
    if (job != null || player != null) TextButton({ stop() }) { Text("停止试听") }
    else
        OutlinedButton(
            {
                vm.app.deck?.pause()
                job = scope.launch {
                    try {
                        state = "连接 Hub…"
                        val cfg = (if (narrator) vm.draft else vm.options)
                            .copy(hub = settings, provider = HubSpeech)
                        val wave =
                            if (libraryId != null)
                                withContext(Dispatchers.IO) {
                                    hubPcm(AudioCppHub(settings.address).voiceAudio(libraryId))
                                }
                            else {
                                settings.validate()
                                cfg.validateApiSecrets()
                                require(vm.apiSecrets.none {
                                    it in checkNotNull(voice).prompt || it in settings.extra
                                }) { "请勿在音色参数中填写密钥" }
                                val session = HubSession(vm.app, settings)
                                session.configureSources(vm.app.api, cfg)
                                val preset = if (narrator && cfg.autoHubReference && voice?.ref?.isEmpty() == true)
                                    withContext(Dispatchers.IO) {
                                        session.auto.solo(language = if (settings.model.japaneseCaption) "Japanese" else "Chinese") {
                                            label -> scope.launch { state = label }
                                        }
                                    }
                                else checkNotNull(voice)
                                val req =
                                    HubSpeech.render(
                                        Cue(
                                            1,
                                            settings.model.sample,
                                            lang =
                                                settings.model.defaultLanguage.ifEmpty {
                                                    "Chinese"
                                                },
                                        ),
                                        preset.encode(),
                                        cfg,
                                    )
                                withContext(Dispatchers.IO) {
                                    session.speak(req) { label ->
                                        scope.launch { state = label }
                                    }
                                }
                            }
                        val tmp = File.createTempFile("breeze-", ".wav", vm.app.cacheDir)
                        file = tmp
                        withContext(Dispatchers.IO) { tmp.writeBytes(wave.wav()) }
                        val p = MediaPlayer()
                        player = p
                        p.setOnCompletionListener { stop() }
                        p.setOnErrorListener { _, _, _ ->
                            stop()
                            state = "试听播放失败"
                            true
                        }
                        p.setOnPreparedListener {
                            if (it === player) {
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
                        job = null
                    }
                }
            },
            enabled =
                (voice != null || libraryId != null) &&
                    settings.address.isNotBlank() &&
                    !vm.working,
        ) {
            Text(if (libraryId == null) "发送样句到 Hub 试听" else "试听库中原音")
        }
    if (state.isNotBlank()) Hint(state)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HubPresets(model: HubModel, selected: String, pick: (String) -> Unit) {
    if (model.voices.isEmpty()) return
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        model.voices.forEach { voice ->
            FilterChip(
                selected.ifEmpty { model.defaultVoice } == voice,
                { pick(voice) },
                { Text(voice) },
                shape = small,
            )
        }
    }
}

@Composable
internal fun HubVoiceSettings(vm: Reader) {
    val h = vm.draft.hub
    fun update(value: HubSettings) {
        vm.draft = vm.draft.selectReader(vm.draft.copy(hub = value))
    }
    Panel {
        val m = h.model
        Heading(m.label)
        Heading("旁白与单音色", size = 17)
        HubPresets(m, h.speaker) { update(h.copy(speaker = it)) }
        if (m.allowsPrompt)
            OutlinedTextField(
                h.narration,
                { update(h.copy(narration = it.take(600))) },
                Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 6,
                label = { Text(if (m.presetStyle) "说话风格" else "声音描述") },
            )
        HubReference(vm, h, h.reference) { update(vm.draft.hub.copy(reference = it)) }
        if (m.acceptsEmotionRef) {
            Heading("情绪参考音 · 可选", size = 16)
            Hint("覆盖所有角色的逐句情绪，不能同时用情绪文本或向量。")
            HubReference(vm, h, h.emotionRef, emotion = true) {
                update(vm.draft.hub.copy(emotionRef = it))
            }
        }
        if (vm.draft.autoHubReference) {
            val sample = vm.draft.samples
            when {
                sample.primary != SampleSource.HUB ->
                    Hint("新角色由${sample.primary.label}制样，上传到当前 Hub。")
                sample.hubModel.isNotBlank() ->
                    Hint("新角色优先用同服 ${HubModels.get(sample.hubModel).label} 制样。")
                else ->
                    Hint("新角色优先匹配 Hub 音色库，缺少时由同服模型制样。")
            }
        }
        HubTry(vm, h, h.solo(), narrator = true)
        if (m.allowsPrompt) {
            HorizontalDivider()
            Heading("新角色选声", size = 17)
            if (m.canPin) {
                Toggle("固定样音", h.pin) { update(h.copy(pin = it)) }
                Hint("旁白和主配角的样音跨章沿用。")
            }
            Toggle("${vm.draft.llmName} 拟写人物声音", h.describe) { update(h.copy(describe = it)) }
            if (h.describe)
                OutlinedTextField(
                    vm.draft.casting.direction,
                    {
                        vm.draft =
                            vm.draft.copy(casting = vm.draft.casting.copy(direction = it.take(400)))
                    },
                    Modifier.fillMaxWidth(),
                    label = { Text("音色偏好 · 与 MOSS 共用") },
                    minLines = 2,
                    maxLines = 5,
                )
            else Hint(
                if (m.presetStyle) "自动分配内置音色，已有绑定保留。"
                else "按角色资料生成描述，已有绑定保留。"
            )
        }
    }
}

@Composable
internal fun HubActorDialog(
    vm: Reader,
    actor: Actor,
    pick: ((String) -> Unit)? = null,
    data: PageData = vm.data,
    cfg: Options = vm.options,
    close: () -> Unit,
) {
    val model = cfg.hub.model
    val first = remember(actor, model.id) { HubVoice.forActor(actor, cfg.hub) }
    var name by remember { mutableStateOf(actor.name) }
    var aliases by remember { mutableStateOf(actor.aliases.joinToString("，")) }
    var rank by remember { mutableIntStateOf(actor.priority) }
    var prompt by remember { mutableStateOf(first.prompt) }
    var pin by remember { mutableStateOf(first.pin) }
    var speaker by remember { mutableStateOf(first.speaker.ifBlank { model.defaultVoice }) }
    var ref by remember { mutableStateOf(first.ref) }
    var pickedReference by remember { mutableStateOf(false) }
    var seed by remember { mutableStateOf(first.seed.toString()) }
    val other =
        data.people.filter { it.name != actor.name }.flatMap { it.aliases + it.name }.toSet()
    val alias = aliases.split('，', ',', '、').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val valid =
        (pick != null ||
            (name.isNotBlank() &&
                name.trim() !in other &&
                alias.size <= 16 &&
                alias.none { it in other || it.length > 20 }))
    val voice = runCatching {
        HubVoice(prompt.trim(), seed.toInt(), pin && model.canPin, ref, speaker,
            sourceId = if (pickedReference || pick != null) "" else first.sourceId,
            sampleLanguage = first.sampleLanguage,
        ).also {
            it.validateFor(model)
        }
    }
        .getOrNull()
    fun save(value: String) {
        if (pick != null) return pick(value)
        val book = data.book!!.id
        val next =
            actor
                .copy(name = name.trim(), aliases = alias, priority = rank)
                .withHubBinding(model.id, value)
        vm.change(book, { vm.db.changeActor(book, next) })
        close()
    }
    Modal(actor.name.ifBlank { "新角色" } + " · " + model.label, close) {
        if (actor.name.isEmpty())
            OutlinedTextField(
                name,
                { name = it.take(32) },
                Modifier.fillMaxWidth(),
                label = { Text("角色名") },
                singleLine = true,
            )
        if (pick == null && actor.name != NARRATOR) {
            Chips(rankNames, rank) { rank = it }
            OutlinedTextField(
                aliases,
                { aliases = it },
                Modifier.fillMaxWidth(),
                label = { Text("别名，逗号分隔") },
                singleLine = true,
            )
        }
        Hint(model.hint)
        HubPresets(model, speaker) { speaker = it }
        if (model.allowsPrompt)
            OutlinedTextField(
                prompt,
                { prompt = it.take(800) },
                Modifier.fillMaxWidth(),
                label = { Text(if (model.presetStyle) "说话风格" else "声音描述") },
                minLines = 2,
                maxLines = 6,
            )
        if (model.hasSeed)
            OutlinedTextField(
                seed,
                { seed = it.take(10) },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("声音种子") },
            )
        if (model.canPin && ref.isEmpty()) Toggle("生成并固定样音", pin) { pin = it }
        HubReference(vm, cfg.hub, ref) {
            pickedReference = true
            ref = it
        }
        val automatic = pick == null && cfg.autoHubReference && ref.isBlank() &&
            (model.autoReference || actor.hubBinding(model.id).isBlank() && voice == first)
        if (automatic) Hint("保存后，制作时会为该角色自动匹配音色。")
        else {
            if (model.autoReference && ref.isBlank())
                Hint(if (model.needsRef) "全系列手选时请指定参考音。未绑定角色在制作时会自动选声。"
                    else "不选参考音将为全系列固定使用模型默认声。")
            HubTry(vm, cfg.hub, voice)
        }
        if (!valid) Hint("请检查角色名和别名是否为空、超长或重复。", tint = colors.error)
        if (actor.appearances > 0 && actor.hubBinding(model.id) != voice?.encode())
            Hint("保存后可在角色卡片重配旧音频。")
        MainButton(
            if (automatic) "保存并自动选声" else if (pick == null) "保存音色" else "选用此音色",
            Modifier.fillMaxWidth(),
            valid &&
                (automatic || voice != null) &&
                !vm.working &&
                vm.apiSecrets.none { it.isNotBlank() && it in prompt },
        ) {
            save(if (automatic) "" else checkNotNull(voice).encode())
        }
        if (pick == null && actor.hubBinding(model.id).isNotBlank())
            TextButton({ save("") }, enabled = valid && !vm.working) {
                Text("清除绑定，下次自动选声")
            }
    }
}
