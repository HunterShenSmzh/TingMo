package cn.tingmo.app

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler

private val modelLabels = listOf("2.6 Flash", "2.6 Pro", "2.6 Pro 极速")
internal val MiMoSettings.modelLabel: String
    get() = modelLabels.getOrNull(mimoTextModels.keys.indexOf(textModel)) ?: textModel

@Composable
internal fun MiMoKey(vm: Reader) {
    var editing by remember { mutableStateOf(false) }
    val current = vm.draft.mimo.key
    OutlinedButton({ editing = true }, shape = small) {
        Text(if (current.isBlank()) "填写 MiMo 共用密钥" else "MiMo 共用密钥 · 已填写")
    }
    if (editing) {
        val url = LocalUriHandler.current
        var key by remember { mutableStateOf(current) }
        Modal("MiMo 共用密钥", { editing = false }) {
            Hint("文字、朗读和制样共用按量密钥。")
            ApiKeyField(key, "MiMo") { key = it.trim() }
            val error = runCatching { vm.draft.mimo.copy(key = key).validate() }.exceptionOrNull()
            if (error != null) Hint(error.message.orEmpty(), tint = colors.error)
            TextButton({ url.openUri("https://mimo.mi.com/platform/docs/zh-CN/price") }) {
                Text("查看小米官方计费")
            }
            MainButton("应用到设置", Modifier.fillMaxWidth(), error == null) {
                vm.draft = vm.draft.copy(mimo = vm.draft.mimo.copy(key = key))
                editing = false
            }
        }
    }
}

@Composable
internal fun MiMoTextFields(vm: Reader) {
    val m = vm.draft.mimo
    MiMoKey(vm)
    val ids = mimoTextModels.keys.toList()
    WrappedChips(modelLabels, ids.indexOf(m.textModel)) {
        vm.draft = vm.draft.copy(mimo = m.copy(textModel = ids[it]))
    }
    val c = m.chat
    SettingDetails("查看文字单价") {
        Hint("每百万 Token 输入 ¥${c.input}，缓存命中 ¥${c.cached}，输出 ¥${c.output}。")
    }
    OutlinedButton({ vm.save(4) }, enabled = m.key.isNotBlank() && !vm.working, shape = small) {
        Text("保存并测试")
    }
    Hint("测试会发送固定样例，按文字计费。")
}

@Composable
internal fun MiMoSpeechFields(vm: Reader) {
    val cfg = vm.draft
    val m = cfg.mimo
    Hint("V2.5 TTS 限时免费，文字另计，以小米账单为准。")
    MiMoKey(vm)
    WrappedChips(MiMoMode.entries.map { it.label }, m.mode.ordinal) {
        val mode = MiMoMode.entries[it]
        val sources = if (mode == MiMoMode.CLONE && cfg.samples.primary == SampleSource.HUB)
            cfg.samples.copy(primary = SampleSource.MIMO) else cfg.samples
        vm.draft = cfg.copy(mimo = m.copy(mode = mode), samples = sources)
    }
    when (m.mode) {
        MiMoMode.PRESET -> {
            Hint("选择旁白，其他角色自动分配。")
            WrappedChips(mimoVoices, mimoVoices.indexOf(m.voice)) {
                vm.draft = cfg.copy(mimo = m.copy(voice = mimoVoices[it]))
            }
        }
        MiMoMode.DESIGN -> Hint("逐句设计。跨卷固定声线可用「参考音克隆」。")
        MiMoMode.CLONE ->
            if (cfg.samples.primary == SampleSource.HUB)
                Hint("请在「服务」选择外部样音来源。", tint = colors.error)
            else Hint("样音来自${cfg.samples.primary.label}，随每句正文发给 MiMo，请确认授权。")
    }
    Field(if (m.mode == MiMoMode.DESIGN) "旁白音色描述" else "朗读风格 · 可留空", m.direction, 2) {
        vm.draft = cfg.copy(mimo = m.copy(direction = it.take(1200)))
    }
    CustomTry(vm, cfg, cfg.tts.solo(), NARRATOR)
}
