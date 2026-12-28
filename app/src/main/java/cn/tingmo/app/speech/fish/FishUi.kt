package cn.tingmo.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

@Composable
internal fun FishServiceFields(vm: Reader) {
    val cfg = vm.draft
    val fish = cfg.fish
    val url = LocalUriHandler.current
    fun update(value: FishSettings) { vm.draft = vm.draft.copy(fish = value) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Hint(if (fish.key.isBlank()) "填入密钥后可连接和选声" else "与 Fish 制样共用密钥", Modifier.weight(1f))
        TextButton({ url.openUri("https://fish.audio/app/api-keys/") }) { Text("获取密钥") }
    }
    ApiKeyField(fish.key, "Fish Audio") { update(fish.copy(key = it.trim())) }
    var models by remember { mutableStateOf(false) }
    OutlinedButton({ models = true }, Modifier.fillMaxWidth(), shape = small) {
        Text(fish.model.label, Modifier.weight(1f))
        Icon(Icons.Rounded.ExpandMore, "选择语音模型")
    }
    if (models) Modal("Fish Audio 语音模型", { models = false }) {
        for (model in FishModel.entries) {
            Row(
                Modifier.fillMaxWidth().clickable {
                    update(fish.copy(model = model, design = fish.design && (!model.free || model == fish.model)))
                    models = false
                }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(model.label)
                    Hint(model.price)
                }
                if (model == fish.model) Icon(Icons.Rounded.Check, "当前模型", tint = colors.primary)
            }
        }
    }
    if (fish.design && !cfg.importsSamples) Hint("自动设计已开，每个新音色 ${fish.designUsd.decimal()} 美元。")
    val narrator = cfg.shelfNarrator(remember { VoiceShelf(vm.app) }) ?: fish.narrator()
    Hint("默认旁白 · " + if (cfg.autoFishSolo) cfg.samples.primary.label
        else if (narrator.id.isBlank() && !narrator.fishReference) "保存时自动选声" else narrator.fishLabel())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton({ vm.save(5) }, Modifier.weight(1f), shape = small,
            enabled = fish.key.isNotBlank() && vm.busy.isEmpty()) { Text("保存并连接") }
        FishPickerButton(vm, cfg, fish.narrator(), Modifier.weight(1f), "选旁白") {
            vm.draft = cfg.copy(fish = fish.copy(voice = it.id, title = it.prompt),
                samples = cfg.samples.copy(narrators = cfg.samples.narrators - fishScope))
        }
    }
}

@Composable
internal fun FishVoiceSettings(vm: Reader) {
    val cfg = vm.draft
    val fish = cfg.fish
    Heading("Fish Audio · 旁白")
    val selected = NarratorShelf(vm)
    FishVoiceChoice(vm, cfg, selected ?: fish.narrator()) { v ->
        vm.draft = cfg.copy(fish = fish.copy(voice = v.id, title = v.prompt),
            samples = cfg.samples.copy(narrators = cfg.samples.narrators - fishScope))
    }
    HorizontalDivider()
    if (cfg.importsSamples) {
        Hint("新角色 · " + cfg.samples.primary.label)
        return
    }
    Toggle("自动设计专属音色", fish.design) {
        vm.draft = cfg.copy(fish = fish.copy(design = it))
    }
    if (fish.design) {
        Hint("Fish 按角色名保存私有音色，同系列跨卷沿用。")
        Heading("设计范围", size = 16)
        WrappedChips(fishRanks, fish.designRank - 1) {
            vm.draft = cfg.copy(fish = fish.copy(designRank = it + 1))
        }
        Heading("每批最多新增", size = 16)
        val limits = listOf(1, 5, 10, 20, 50)
        WrappedChips(limits.map { "$it 个" }, limits.indexOf(fish.designLimit)) {
            vm.draft = cfg.copy(fish = fish.copy(designLimit = limits[it]))
        }
        Hint("设计成功每个 ${fish.designUsd.decimal()} 美元，上限 ${fish.designCost(fish.designLimit)}。拟写与朗读另计。", tint = colors.primary)
        if (fish.exchange.isEmpty()) Hint("人民币预算需在「本地费率」填写汇率。")
    } else Hint("设计每个 ${fish.designUsd.decimal()} 美元，免费朗读也收设计费。")
    Toggle(if (fish.design) "其余角色自动匹配公用音色" else "为新角色自动匹配公用音色", fish.auto) {
        vm.draft = cfg.copy(fish = fish.copy(auto = it))
    }
    Hint(if (fish.auto) "音色不足时暂停，已有绑定保留。" else "未设计或指定音色的角色沿用旁白。")
    SettingDetails("选声规则") {
        if (fish.design) Hint(if (cfg.llmReady) "缺少描述时由 ${cfg.llmName} 拟写。" else "缺少描述时使用角色资料。")
        if (fish.auto) Hint("按台词语言、性别和年龄匹配公用音色。")
        Hint("「角色与音色」可为单本书或全系列指定音色。")
    }
}

@Composable
internal fun FishVoiceChoice(
    vm: Reader, cfg: Options, voice: CustomVoice,
    actor: Actor = Actor(NARRATOR), book: Long = 0, set: (CustomVoice) -> Unit,
) {
    var designing by remember { mutableStateOf(false) }
    var cloning by remember { mutableStateOf(false) }
    val label = when {
        voice.id.isNotBlank() || voice.fishReference -> voice.fishLabel()
        cfg.importsSamples -> cfg.samples.primary.label
        actor.name == NARRATOR && book == 0L -> "留空保存时自动选旁白"
        actor.name == NARRATOR || !cfg.fish.design && !cfg.fish.auto -> "制作时沿用默认旁白"
        else -> "制作时自动选声"
    }
    Text(label, color = colors.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (cfg.fish.key.isBlank()) Hint("请先在「设置 → 服务」填写 Fish Audio 密钥。")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FishPickerButton(vm, cfg, voice, Modifier.weight(1f), "选择音色", set)
        OutlinedButton({ designing = true }, Modifier.weight(1f), shape = small,
            contentPadding = PaddingValues(horizontal = 3.dp),
            enabled = cfg.fish.key.isNotBlank() && !vm.working) { Text("设计音色") }
        OutlinedButton({ cloning = true }, Modifier.weight(1f), shape = small,
            contentPadding = PaddingValues(horizontal = 3.dp),
            enabled = cfg.fish.key.isNotBlank() && !vm.working) { Text("克隆音色") }
    }
    if (designing) FishDesignDialog(vm, cfg, actor, book, { designing = false }) {
        set(it)
        designing = false
    }
    if (cloning) FishCloneDialog(vm, cfg, actor, { cloning = false }) {
        set(it)
        cloning = false
    }
    if (!designing && !cloning && (fishId.matches(voice.id) || voice.fishReference)) CustomTry(vm, cfg, voice, actor.name)
}

@Composable
private fun FishPickerButton(
    vm: Reader, cfg: Options, voice: CustomVoice, modifier: Modifier,
    label: String, set: (CustomVoice) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, modifier, shape = small,
        contentPadding = PaddingValues(horizontal = 3.dp),
        enabled = cfg.fish.key.isNotBlank() && !vm.working) { Text(label) }
    if (open) FishPicker(vm, cfg, voice, { open = false }) {
        set(it)
        open = false
    }
}

@Composable
private fun FishPicker(
    vm: Reader, cfg: Options, initial: CustomVoice, close: () -> Unit, pick: (CustomVoice) -> Unit,
) {
    var selected by remember { mutableStateOf(initial) }
    var source by remember { mutableIntStateOf(0) }
    var page by remember { mutableIntStateOf(1) }
    var edit by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    val list = rememberLazyListState()
    var result by remember { mutableStateOf<FishPage?>(null) }
    var error by remember { mutableStateOf("") }
    val canSend = vm.apiSecrets.none { it.length >= 6 && it in edit }
    LaunchedEffect(source, query, page, refresh, cfg.fish.key) {
        result = null
        error = ""
        if (source == 2) return@LaunchedEffect
        try {
            result = vm.app.api.fish.voices(cfg.fish.key, query, source == 1, page)
            list.scrollToItem(0)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.userMessage() }
    }
    Modal("Fish Audio 音色库", close) {
        Sections(listOf("公用", "我的音色", "输入 ID"), source, compact = true) {
            source = it
            edit = ""
            query = ""
            page = 1
        }
        if (source == 2) {
            Field("音色 ID · 32 位", selected.id) {
                selected = CustomVoice(it.trim().take(64), "")
            }
            Field("音色名称（可选）", selected.prompt) {
                selected = selected.copy(prompt = it.trimStart().take(80))
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(edit, { edit = it.take(80) }, Modifier.weight(1f),
                    shape = small, singleLine = true, label = { Text("搜索音色") })
                TextButton({
                    query = edit.trim()
                    page = 1
                    refresh++
                }, enabled = canSend) { Text("搜索") }
            }
            if (!canSend) Hint("请勿在搜索框填写密钥。", tint = colors.error)
            val data = result
            when {
                error.isNotEmpty() -> {
                    Hint(error, tint = colors.error)
                    TextButton({ refresh++ }) { Text("重试") }
                }
                data == null -> Hint("读取音色中…")
                data.voices.isEmpty() -> Hint("本页没有可用的语音音色。")
                else -> LazyColumn(Modifier.heightIn(max = 260.dp).fillMaxWidth(), state = list) {
                    items(data.voices, key = { it.id }) { v ->
                        Row(Modifier.fillMaxWidth().clickable { selected = CustomVoice(v.id, v.name) }
                            .padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(v.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Hint(listOf(v.gender.zh(), v.age.zh(), v.id.takeLast(6)).joinToString(" · "))
                            }
                            if (v.id == selected.id) Icon(Icons.Rounded.Check, "选中", tint = colors.primary)
                        }
                        HorizontalDivider()
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                TextButton({ page-- }, enabled = page > 1 && data != null) { Text("上一页") }
                Hint("第 $page 页")
                TextButton({ page++ }, enabled = data?.more == true) { Text("下一页") }
            }
        }
        Hint("已选 · " + selected.fishLabel(), limit = 2)
        val valid = fishId.matches(selected.id) &&
            vm.apiSecrets.none { it.length >= 6 && (it in selected.id || it in selected.prompt) }
        if (valid) CustomTry(vm, cfg, selected, NARRATOR)
        MainButton("选用此音色", Modifier.fillMaxWidth(), valid) { pick(selected) }
    }
}
