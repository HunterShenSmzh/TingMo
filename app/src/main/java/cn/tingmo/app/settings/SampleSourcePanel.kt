package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun SourceChoice(
    title: String,
    selected: SampleSource?,
    choices: List<SampleSource?>,
    nativeFish: Boolean = false,
    preferred: SampleSource? = null,
    select: (SampleSource?) -> Unit,
) {
    fun name(source: SampleSource?) = if (nativeFish && source == SampleSource.FISH) "Fish Audio" else source?.label ?: "不启用"
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.fillMaxWidth(), shape = small) {
        Text(title, Modifier.weight(1f), color = colors.onSurface)
        Text(name(selected))
        Icon(Icons.Rounded.ExpandMore, null)
    }
    if (open) Modal(title, { open = false }) {
        Column(Modifier.selectableGroup()) {
            choices.forEach { source ->
                Row(
                    Modifier.fillMaxWidth().selectable(
                        selected = selected == source,
                        role = Role.RadioButton,
                        onClick = {
                            open = false
                            if (source != selected) select(source)
                        },
                    ).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected == source, onClick = null)
                    Text(name(source), Modifier.padding(start = 12.dp).weight(1f))
                    if (preferred != null && source == preferred) Hint("推荐", tint = colors.primary)
                }
            }
        }
    }
}

@Composable
internal fun SampleSourcePanel(vm: Reader, cfg: Options) {
    val s = cfg.samples
    fun update(next: SampleSettings) { vm.draft = vm.draft.copy(samples = next) }
    fun custom(next: CustomTts) { update(s.copy(custom = next)) }
    val choices = SampleSource.entries.sortedBy { it != cfg.recommendedSource }
    SourceChoice("首选来源", s.primary, choices, nativeFish = cfg.usesFish, preferred = cfg.recommendedSource.takeUnless { cfg.provider === CustomSpeech }) { source ->
        if (source != null) vm.draft = cfg.chooseSamples(source)
    }
    when {
        cfg.provider === MossSpeech && !cfg.importsSamples -> {
            Toggle("自动设计专属音色", cfg.casting.enabled) {
                vm.draft = cfg.copy(casting = cfg.casting.copy(enabled = it))
            }
            return
        }
        cfg.usesFish && !cfg.importsSamples -> {
            Toggle("自动设计专属音色 · 付费", cfg.fish.design) {
                vm.draft = cfg.copy(fish = cfg.fish.copy(design = it))
            }
            return
        }
        cfg.usesHub && !cfg.hub.model.acceptsRef -> {
            if (s.primary != cfg.recommendedSource) Hint("该朗读模型不接收参考音", tint = colors.error)
            return
        }
        cfg.provider === CustomSpeech && !cfg.custom.requiresAudio ->
            Hint("正文模板需要 {{reference_audio}}")
        cfg.usesMimo && !cfg.tts.requiresAudio -> return
    }
    SourceChoice("失败时改用", s.fallback, listOf(null) + choices.filter { it != s.primary }) {
        vm.draft = cfg.chooseSamples(s.primary, it)
    }
    @Composable
    fun hubAddress() {
        Field("制样 Hub 地址", s.designerAddress) {
            val next = s.copy(designerAddress = it.trim())
            vm.draft = cfg.copy(samples = next).chooseSamples(s.primary, s.fallback)
        }
        if (s.designerAddress.isBlank() && cfg.hub.address.isNotBlank()) Hint("默认 ${cfg.hub.address}")
    }
    @Composable
    fun fields(source: SampleSource) {
        when (source) {
            SampleSource.MOSS -> {
                ApiKeyField(cfg.moss, "MOSS 共用") { vm.draft = vm.draft.copy(moss = it.trim()) }
            }
            SampleSource.BREEZE, SampleSource.OMNI, SampleSource.QWEN, SampleSource.QWEN_PRESET,
            SampleSource.IRODORI -> {
                hubAddress()
            }
            SampleSource.MIMO -> {
                MiMoKey(vm)
            }
            SampleSource.FISH -> {
                ApiKeyField(cfg.fish.key, "Fish 共用") {
                    vm.draft = vm.draft.copy(fish = vm.draft.fish.copy(key = it.trim()))
                }
                val models = FishModel.entries.filter { it.free }
                WrappedChips(models.map { it.label }, models.indexOf(s.fishModel)) {
                    update(s.copy(fishModel = models[it]))
                }
                SettingDetails("指定音色 ID") {
                    Field("Fish 音色 ID · 每行一个", s.fishIds, 2) { update(s.copy(fishIds = it)) }
                    Hint("留空按语言选公用音色，需读取权限。")
                }
            }
            SampleSource.CUSTOM -> {
                val c = s.custom
                AccessFields(c.access, "样音接口完整地址 · POST") { custom(c.copy(access = it)) }
                Field("样音模型 ID", c.model) { custom(c.copy(model = it.trim())) }
                SettingDetails("音色 ID、模板与返回格式") {
                    Field("样音音色 ID · 每行一个，可留空", c.voicePool, 2) { custom(c.copy(voicePool = it)) }
                    Field("样音请求体 · JSON", c.template, 4) { custom(c.copy(template = it)) }
                    Hint("{{input}} 固定样句，{{model}} 模型，{{voice}} 音色 ID，{{prompt}} 声音描述，{{role}} 匿名角色编号。")
                    Field("样音 Base64 路径 · 二进制留空", c.response) { custom(c.copy(response = it.trim())) }
                }
                Hint("需同步返回 2 至 20 秒的 WAV 或 MP3。第三方计费请自行核实。")
            }
            SampleSource.HUB -> {
                if (!cfg.usesHub || s.primary == SampleSource.HUB) hubAddress()
                @Composable
                fun priority() {
                    WrappedChips(listOf("自动选择") + helperModels.map { HubModels.get(it).label },
                        helperModels.indexOf(s.hubModel) + 1) {
                        update(s.copy(hubModel = helperModels.getOrNull(it - 1).orEmpty()))
                    }
                }
                if (source in s.sources) {
                    val label = s.hubModel.takeIf { it.isNotBlank() }?.let { HubModels.get(it).label } ?: "自动"
                    SettingDetails("优先模型 · $label") { priority() }
                } else priority()
            }
        }
    }
    key(s.primary) { fields(s.primary) }
    s.fallback?.let { source ->
        key(source) {
            SettingDetails("配置备用来源") {
                cfg.sampleRates(source)?.let { RateButton(vm, it) }
                fields(source)
            }
        }
    }
    if (cfg.usesHub && SampleSource.HUB !in s.sources && !cfg.usesNativeHub) {
        SettingDetails("Hub 最后备用模型") { fields(SampleSource.HUB) }
    }
}
