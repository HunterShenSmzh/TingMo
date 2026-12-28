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
private fun SourceChoice(
    title: String,
    selected: SampleSource?,
    choices: List<SampleSource?>,
    select: (SampleSource?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.fillMaxWidth(), shape = small) {
        Text(title, Modifier.weight(1f), color = colors.onSurface)
        Text(selected?.label ?: "不启用")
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
                    Text(source?.label ?: "不启用", Modifier.padding(start = 12.dp))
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
    SourceChoice("首选来源", s.primary, SampleSource.entries) { source ->
        if (source != null) update(s.copy(primary = source, fallback = null))
    }
    if (s.primary != SampleSource.HUB) {
        val available = SampleSource.entries.filter { it != SampleSource.HUB && it != s.primary }
        SourceChoice("失败时改用", s.fallback, listOf(null) + available) {
            update(s.copy(fallback = it))
        }
        Hint("向所选接口发送固定样句、音色 ID 或匿名特征。样音交给正文模型，请确认授权和免费额度。")
    }
    when {
        cfg.usesCustom && cfg.tts.requiresAudio && s.primary == SampleSource.HUB ->
            Hint("正文需要参考音，请选择外部来源。", tint = colors.error)
        cfg.usesMimo && !cfg.tts.requiresAudio -> Hint("MiMo 仅在「参考音克隆」时使用样音。")
        cfg.provider == CustomSpeech && !cfg.custom.requiresAudio ->
            Hint("正文模板加入 {{reference_audio}} 即可使用样音，样句用 {{reference_text}}。")
        cfg.provider == CustomSpeech -> Hint("正文接口将接收 Base64 WAV。")
        !cfg.usesMimo && !(cfg.usesHub && cfg.hub.model.acceptsRef) -> Hint("当前朗读无需样音。")
    }
    @Composable
    fun fields(source: SampleSource) {
        when (source) {
            SampleSource.MIMO -> {
                MiMoKey(vm)
                Hint("MiMo V2.5 TTS 限时免费，以小米账单为准。")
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
                WrappedChips(listOf("自动选择") + helperModels.map { HubModels.get(it).label },
                    helperModels.indexOf(s.hubModel) + 1) {
                    update(s.copy(hubModel = helperModels.getOrNull(it - 1).orEmpty()))
                }
                Hint("优先使用所选模型，失败后尝试同一 Hub 其他就绪实例。")
            }
        }
    }
    key(s.primary) { fields(s.primary) }
    s.fallback?.let { source ->
        key(source) { SettingDetails("配置备用来源") { fields(source) } }
    }
    if (cfg.usesHub && s.primary != SampleSource.HUB) {
        SettingDetails("Hub 最后备用模型") { fields(SampleSource.HUB) }
    }
}
