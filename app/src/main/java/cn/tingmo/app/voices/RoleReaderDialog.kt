package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier

internal enum class BindingState(val label: String) {
    MANUAL("手动"), AUTO("自动"), EMPTY("未绑定"), LEGACY("已绑定")
}

internal fun PageData.bindingState(actor: Actor, cfg: Options): BindingState {
    val scope = cfg.voiceScope
    val value = actor.binding(cfg.externalVoice, scope)
    if (value.isBlank()) return BindingState.EMPTY
    val origin = origins[actor.name]?.firstOrNull { it.scope == scope && it.stamp == value.digest() }
    return when {
        origin != null -> if (origin.manual) BindingState.MANUAL else BindingState.AUTO
        !cfg.externalVoice && !actor.locked -> BindingState.AUTO
        !cfg.externalVoice && voices.any { it.id == value && !it.personal } -> BindingState.MANUAL
        cfg.usesHub -> with(HubVoice.decode(value)) {
            when {
                sourceId.isNotBlank() -> BindingState.AUTO
                ref.isNotBlank() -> BindingState.MANUAL
                else -> BindingState.LEGACY
            }
        }
        else -> BindingState.LEGACY
    }
}

internal val Options.readerLabel: String get() = if (usesHub) hub.model.label else engineName

@Composable
internal fun RoleReaderDialog(vm: Reader, book: Long, actor: Actor, saved: RoleReader?, close: () -> Unit) {
    val base = vm.options
    var enabled by remember { mutableStateOf(saved != null) }
    var choice by remember { mutableStateOf(saved ?: RoleReader.initial(base.readerId, base)) }
    var models by remember { mutableStateOf(false) }
    val cfg = choice.resolve(base)
    val error = if (!enabled) null else runCatching {
        require(choice.matches(base)) { "自定义接口已更改，请重新选择" }
        cfg.validateRoleReader(actor.name)
    }.exceptionOrNull()?.let { (it as? Exception)?.userMessage() ?: "请检查朗读服务" }
    Modal(actor.name + " · 朗读模型", close) {
        Toggle("独立朗读模型", enabled) { enabled = it }
        if (enabled) {
            val services = listOf("MOSS", "Fish Audio", "AudioCppHub", "自定义", "MiMo")
            val index = when {
                cfg.usesFish -> 1
                cfg.usesHub -> 2
                cfg.usesMimo -> 4
                cfg.usesCustom -> 3
                else -> 0
            }
            WrappedChips(services, index) {
                choice = RoleReader.initial(when (it) {
                    1 -> "fish:" + base.fish.model.name
                    2 -> "hub:" + base.hub.modelId
                    3 -> base.custom.scope
                    4 -> "mimo:" + base.mimo.mode.name
                    else -> "moss"
                }, base)
            }
            val list = when {
                cfg.usesHub -> HubModels.speech.map { "hub:" + it.id to it.label }
                cfg.usesFish -> FishModel.entries.map { "fish:" + it.name to it.label }
                cfg.usesMimo -> MiMoMode.entries.map { "mimo:" + it.name to it.label }
                else -> emptyList()
            }
            if (list.isNotEmpty()) {
                OutlinedButton({ models = true }, Modifier.fillMaxWidth(), shape = small) {
                    Text(list.first { it.first == choice.model }.second, Modifier.weight(1f))
                    Icon(Icons.Rounded.ExpandMore, "选择朗读模型")
                }
                if (models) Modal("朗读模型", { models = false }) {
                    for ((id, label) in list) TextButton({
                        choice = RoleReader.initial(id, base)
                        models = false
                    }, Modifier.fillMaxWidth()) { Text(label) }
                }
            } else if (cfg.usesCustom) Hint(cfg.custom.label)
            if (cfg.usesHub && cfg.hub.model.acceptsRef || cfg.usesCustom && cfg.tts.requiresAudio ||
                cfg.provider === MossSpeech || cfg.usesFish) {
                val choices = SampleSource.entries.sortedBy { it != cfg.recommendedSource }
                SourceChoice("样音来源", cfg.samples.primary, choices, cfg.usesFish, cfg.recommendedSource) {
                    choice = RoleReader(choice.model, it)
                }
                if (cfg.importsSamples || cfg.autoHubReference || cfg.usesCustom) {
                    SourceChoice("失败时改用", cfg.samples.fallback, listOf(null) + choices.filter { it != cfg.samples.primary }) {
                        choice = RoleReader(choice.model, cfg.samples.primary, it)
                    }
                }
            }
            if (error != null) Hint(error, tint = colors.error)
        } else Hint("跟随默认 · " + base.readerLabel)
        MainButton("保存", Modifier.fillMaxWidth(), !vm.working && error == null) {
            val next = choice.takeIf { enabled }
            vm.change(book, { vm.db.setRoleReader(book, actor.name, next, base) })
            close()
        }
    }
}

@Composable
internal fun EditRoleVoice(vm: Reader, actor: Actor, data: PageData, close: () -> Unit) {
    val cfg = data.readers[actor.name]?.resolve(vm.options) ?: vm.options
    when {
        cfg.usesHub -> HubActorDialog(vm, actor, data = data, cfg = cfg, close = close)
        cfg.usesCustom || cfg.usesFish -> CustomActorDialog(vm, actor, data = data, cfg = cfg, close = close)
        else -> ActorDialog(vm, actor, data, cfg = cfg, close = close)
    }
}
