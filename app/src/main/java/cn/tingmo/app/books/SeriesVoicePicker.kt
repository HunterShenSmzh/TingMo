package cn.tingmo.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal fun voiceLabel(cfg: Options, actor: Actor, voices: List<Voice>): String {
    val value = actor.binding(cfg.externalVoice, cfg.voiceScope)
    return when {
        value.isBlank() -> "待选声"
        cfg.usesFish -> CustomVoice.decode(value).fishLabel()
        cfg.usesCustom -> CustomVoice.forActor(actor, cfg.tts).id.ifBlank { "接口默认" }
        cfg.usesHub ->
            with(HubVoice.decode(value)) {
                when {
                    ref.isNotEmpty() -> "自选参考音"
                    speaker.isNotEmpty() -> speaker
                    pin -> "固定样音"
                    else -> cfg.hub.model.label
                }
            }
        else -> voices.firstOrNull { it.id == value }?.name ?: "已绑定 · ${value.takeLast(6)}"
    }
}

@Composable
internal fun SeriesVoicePicker(
    vm: Reader,
    series: Series,
    actor: Actor,
    voices: List<Voice>,
    close: () -> Unit,
) {
    val cfg = vm.options
    val scope = cfg.voiceScope
    val revision by vm.db.changes.collectAsStateWithLifecycle()
    val roles by
        produceState<List<SeriesVoiceTarget>?>(null, series.id, actor.name, revision) {
            value = vm.io { vm.db.seriesVoiceTargets(series.id, actor.name) }
        }
    val targets = roles.orEmpty().filterNot { it.role.designPending }
    val pending = roles.orEmpty().size - targets.size
    val local = targets.filter { it.independent }.map { it.book }.distinct().size
    var include by remember { mutableStateOf(false) }
    val count = targets.filter { include || !it.independent }.map { it.book }.distinct().size
    var choice by
        remember(actor.name, scope) { mutableStateOf(actor.binding(cfg.externalVoice, scope)) }
    val selected =
        if (cfg.externalVoice) actor.withHubBinding(scope, choice) else actor.copy(voice = choice)
    val label = voiceLabel(cfg, selected, voices)
    val preview = rememberVoicePreview(vm)
    var query by remember { mutableStateOf("") }
    var source by remember { mutableIntStateOf(0) }
    var external by remember { mutableStateOf(false) }
    var showId by remember { mutableStateOf(false) }
    val filtered =
        remember(voices, query, source) {
            voices.filter {
                !it.hidden &&
                    it.available &&
                    it.matchesVoice(query) &&
                    (source == 0 || it.personal == (source == 1))
            }
        }
    val picked = voices.firstOrNull { it.id == choice }
    SeriesForm(
        "${actor.name} · 全系列选声",
        close,
        save = {
            if (local > 0) Toggle("同时让 $local 卷独立音色改为跟随", include) { include = it }
            if (pending > 0) Hint("跳过 $pending 个设计结果待核对的角色。")
            if (roles != null) Hint("同步 $count 卷，后续新卷沿用。已录音频保留，需手动重配。")
            MainButton(
                "绑定全系列",
                Modifier.fillMaxWidth(),
                choice.isNotBlank() &&
                    !vm.working &&
                    vm.busy.isBlank() &&
                    roles != null &&
                    (cfg.externalVoice ||
                        (picked?.available != false &&
                            picked?.hidden != true &&
                            vm.apiSecrets.none { it.length >= 6 && it in choice })),
            ) {
                preview.stop()
                vm.run("设置系列音色") {
                    vm.io { vm.db.bindSeriesVoice(series.id, actor.name, scope, choice, include) }
                    close()
                    vm.say("已更新「${actor.name}」的系列音色")
                }
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "已选 · $label",
                Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = colors.primary,
            )
            if (!cfg.externalVoice)
                TextButton({ showId = !showId }) { Text(if (showId) "收起 ID" else "输入 ID") }
        }
        if (cfg.externalVoice) {
            OutlinedButton({ external = true }, Modifier.fillMaxWidth()) {
                Text("选择${cfg.engineName}音色")
            }
        } else {
            if (showId)
                OutlinedTextField(
                    choice,
                    { choice = it.trim().take(512) },
                    Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("MOSS 音色 ID") },
                )
            OutlinedTextField(
                query,
                { query = it },
                Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("搜索音色、年龄、风格") },
            )
            Chips(listOf("全部", "私有", "公用"), source) { source = it }
            if (preview.message.isNotBlank()) Hint(preview.message, tint = colors.primary)
            if (filtered.isEmpty()) Hint("暂无匹配音色。可在设置中同步音色库，或直接输入音色 ID。")
            key(query, source) {
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 330.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(filtered, key = { it.id }) { v ->
                        VoiceOption(v, choice, preview) {
                            choice = v.id
                            showId = false
                        }
                    }
                }
            }
        }
    }
    if (external) {
        val pick: (String) -> Unit = {
            choice = it
            external = false
        }
        if (cfg.usesHub) HubActorDialog(vm, selected, pick) { external = false }
        else CustomActorDialog(vm, selected, pick) { external = false }
    }
}
