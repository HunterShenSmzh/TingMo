package cn.tingmo.app

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

internal val ImmersionSettings.arrangementLabel: String
    get() = if (directed) "已开启" else "已关闭"

private fun Immersion.count(pack: SoundPack) = when (pack) {
    SoundPack.AMBIENCE -> installedScenes().size
    SoundPack.EFFECTS -> effects.names.size
    SoundPack.MUSIC -> music.names.size
}

internal fun Immersion.packSummary(packs: Map<SoundPack, PackStatus>): String =
    SoundPack.entries.filter { (packs[it]?.bytes ?: 0L) > 0L }.joinToString(" · ") {
        val label = when (it) {
            SoundPack.AMBIENCE -> "环境"
            SoundPack.MUSIC -> "配乐"
            SoundPack.EFFECTS -> "音效"
        }
        "$label ${count(it)}"
    }.ifEmpty { "环境音 · 背景音乐 · 音效" }

@Composable
internal fun PlayerMix(
    manager: Immersion,
    listening: Listening,
    cfg: Options,
    dismiss: () -> Unit,
) {
    val settings by manager.settings.collectAsState()
    val packs by manager.status.collectAsState()
    val current by manager.nowPlaying.collectAsState()
    val revision by manager.revision.collectAsState()
    val personal = remember(revision) { manager.personal }
    val state by manager.director.status.collectAsState()
    Modal("声音混合", dismiss) {
        ListenSwitch("纯人声", settings.pureVoice, manager::pureVoice)
        if (!settings.pureVoice) {
            for (pack in listOf(SoundPack.EFFECTS, SoundPack.MUSIC, SoundPack.AMBIENCE)) {
                val loops = pack == SoundPack.AMBIENCE && manager.effects.loops.isNotEmpty()
                if (!loops && (packs[pack]?.bytes ?: 0L) == 0L && personal.values.none { it.pack == pack }) continue
                val enabled = manager.selected(pack).isNotEmpty() || (loops && settings.extraLoops)
                val title = if (pack == SoundPack.EFFECTS) "音效" else pack.title
                val name = when (pack) {
                    SoundPack.MUSIC -> personal[current.score]?.name ?: manager.music.names[current.score]
                    SoundPack.AMBIENCE -> sceneNames[current.scene] ?: manager.effects.names[current.scene]
                    SoundPack.EFFECTS -> personal[current.shot]?.name ?: manager.effects.names[current.shot]
                }
                Column {
                    SoundSwitch(title, enabled, if (enabled) name else null) {
                        manager.switchTrack(pack, it)
                    }
                    if (enabled) VolumeControl(manager, settings, pack, title)
                }
            }
        }
        if (!settings.pureVoice) DuckControl(manager, settings)
        if (settings.arrange && listening.canPrefetch && listening.ch.scripted) {
            val label = state[listening.ch.id].orEmpty()
            val pending = label == "编排中"
            val ready = label == PlanSource.MODEL.label || label == PlanSource.MANUAL.label
            Row(verticalAlignment = Alignment.CenterVertically) {
                val hint = when {
                    ready || pending -> label
                    !cfg.llmReady -> "请先配置语言模型"
                    label.isBlank() || label == PlanSource.LOCAL.label -> "${cfg.soundModelLabel} · 另计用量"
                    else -> label
                }
                Hint(hint, Modifier.weight(1f), limit = 2)
                if (!pending && !ready && cfg.llmReady) {
                    TextButton({ manager.director.arrange(listening.ch) }) { Text("编排本章") }
                }
            }
        }
        HorizontalDivider()
        ImmersionEntry(manager, cfg)
    }
}

@Composable
internal fun ImmersionEntry(manager: Immersion, cfg: Options) {
    var show by rememberSaveable { mutableStateOf(false) }
    val settings by manager.settings.collectAsState()
    Row(
        Modifier.fillMaxWidth().clickable { show = true }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("沉浸音效", Modifier.weight(1f))
        Hint(settings.arrangementLabel)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
    }
    if (show) ImmersionDialog(manager, cfg) { show = false }
}

@Composable
internal fun ImmersionDialog(manager: Immersion, cfg: Options, close: () -> Unit) {
    Modal("沉浸音效", close) { ImmersionControls(manager, cfg) }
}

@Composable
internal fun ImmersionControls(manager: Immersion, cfg: Options) {
    val settings by manager.settings.collectAsState()
    val packs by manager.status.collectAsState()
    val archive by manager.archiveStatus.collectAsState()
    val revision by manager.revision.collectAsState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) manager.importArchive(uri)
    }
    val installed = packs.values.any { it.bytes > 0 }
    val busy = archive.busy || packs.values.any { it.busy }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Heading(packs.bundleVersion()?.let { "资源包 $it" } ?: "资源包", size = 16)
        Spacer(Modifier.weight(1f))
        if (busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        else {
            TextButton(
                onClick = {
                    picker.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                },
                modifier = Modifier.semantics { contentDescription = if (installed) "更换资源包" else "导入资源包" },
            ) { Text(if (installed) "更换" else "导入") }
            if (BuildConfig.SOUND_BASE.isNotEmpty())
                FilledTonalButton(manager::downloadArchive) { Text("下载") }
        }
    }
    if (archive.error.isNotEmpty()) Hint(archive.error, tint = colors.error)
    PersonalEntry(manager)
    if (settings.pureVoice) ListenSwitch("纯人声", true, manager::pureVoice)
    Column {
        SoundSwitch(
            "AI 编排", settings.directed,
            if (cfg.llmReady) cfg.soundModelLabel else "待配置语言模型",
            manager::direct,
        )
        if (settings.directed && cfg.llmReady) Hint("发送整章台本，另计用量")
    }
    for (pack in SoundPack.entries) {
        HorizontalDivider()
        key(revision, pack) {
            SoundControls(manager, pack, settings, packs[pack] ?: PackStatus(), archive.busy)
        }
    }
    HorizontalDivider()
    DuckControl(manager, settings)
    var showGaps by rememberSaveable { mutableStateOf(false) }
    TextButton({ showGaps = true }) { Text("音效缺口统计") }
    if (showGaps) SoundGaps(manager.director) { showGaps = false }
}

@Composable
private fun SoundGaps(director: SoundDirector, close: () -> Unit) {
    val revision by director.revision.collectAsState()
    val counts by produceState<List<Pair<SoundGap, Int>>?>(null, director, revision) {
        value = director.gapCounts()
    }
    var limit by remember { mutableIntStateOf(30) }
    Modal("音效缺口", close) {
        val items = counts
        when {
            items == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            items.isEmpty() -> Hint("暂无 AI 编排反馈")
            else -> {
                for ((gap, count) in items.take(limit)) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 40.dp)) {
                        Text(gap.name, Modifier.weight(1f))
                        Hint(if (gap.filtered) "未入选 · ${count} 章" else "待补 · ${count} 章")
                    }
                }
                if (items.size > limit) TextButton({ limit += 30 }) { Text("查看更多") }
            }
        }
    }
}

@Composable
private fun DuckControl(manager: Immersion, settings: ImmersionSettings) {
    Column {
        Heading("背景音闪避", size = 16)
        Sections(listOf("关闭", "轻", "中", "强"), settings.duck, compact = true) { manager.duck(it) }
        Hint("有人声时平滑调低配乐和环境音，长停顿时渐恢复。动作音效保持原音量。")
    }
}

@Composable
private fun SoundSwitch(title: String, checked: Boolean, detail: String?, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = change)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title)
        Hint(detail.orEmpty(), Modifier.weight(1f).padding(horizontal = 10.dp), limit = 1)
        Switch(checked, null)
    }
}

@Composable
private fun SoundControls(
    manager: Immersion,
    pack: SoundPack,
    settings: ImmersionSettings,
    status: PackStatus,
    importing: Boolean,
) {
    val title = pack.title
    val id = manager.selected(pack)
    val enabled = id.isNotEmpty()
    val installed = status.bytes > 0 || manager.hasPersonal(pack)
    val choose = installed && enabled && !status.busy && pack != SoundPack.EFFECTS
    Column {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow = maxWidth < (275 * LocalDensity.current.fontScale).dp
            Column {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Heading(title, size = 16)
                        if (installed) {
                            val unit = if (pack == SoundPack.MUSIC) "首" else "种"
                            Hint("${manager.count(pack) + manager.personal.values.count { it.pack == pack }} $unit")
                        }
                    }
                    when {
                        installed -> {
                            if (choose && !narrow) TrackPicker(manager, pack, id)
                            Switch(
                                enabled,
                                { active ->
                                    if (pack == SoundPack.EFFECTS) {
                                        manager.select(pack, if (active) "auto" else "")
                                        if (active && settings.pureVoice) manager.pureVoice(false)
                                    } else manager.switchTrack(pack, active)
                                },
                                Modifier.semantics { contentDescription = "启用$title" },
                            )
                            if (status.bytes > 0 && !importing && !status.busy) PackMenu(manager, pack, status.bytes)
                        }
                        else -> Hint(if (importing || status.busy) "校验中" else "未安装")
                    }
                }
                if (choose && narrow) TrackPicker(manager, pack, id)
            }
        }
        if (status.error.isNotBlank()) Hint(status.error, tint = colors.error)
        if (installed && enabled && !status.busy) VolumeControl(manager, settings, pack, title)
    }
}

@Composable
private fun PackMenu(manager: Immersion, pack: SoundPack, bytes: Long) {
    val title = pack.title
    var managing by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    Box {
        Act(Icons.Rounded.MoreVert, "管理$title") { managing = true }
        DropdownMenu(managing, { managing = false }) {
            Hint(Formatter.formatShortFileSize(LocalContext.current, bytes), Modifier.padding(horizontal = 16.dp))
            DropdownMenuItem(
                text = { Text("移除") },
                onClick = { managing = false; removing = true },
                modifier = Modifier.semantics { contentDescription = "移除$title" },
                leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) },
            )
        }
    }
    if (removing) Confirm("移除$title？", "需要时可重新添加。", "移除", { removing = false }) {
        removing = false
        manager.remove(pack)
    }
}

@Composable
private fun TrackPicker(manager: Immersion, pack: SoundPack, id: String) {
    var expanded by remember { mutableStateOf(false) }
    val music = pack == SoundPack.MUSIC
    val tracks = if (music) manager.songs() else manager.installedScenes()
    val label = if (music) "选择曲目" else "选择环境音"
    Box {
        TextButton(
            { expanded = true },
            Modifier.widthIn(max = 112.dp).semantics { contentDescription = label },
            contentPadding = PaddingValues(horizontal = 6.dp),
        ) {
            Text(tracks[id] ?: "自动匹配", Modifier.weight(1f, fill = false), maxLines = 1,
                overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
            Icon(Icons.Rounded.ArrowDropDown, null, Modifier.size(20.dp))
        }
        DropdownMenu(expanded, { expanded = false }, Modifier.heightIn(max = 360.dp)) {
            fun select(key: String) {
                manager.select(pack, key)
                expanded = false
            }
            DropdownMenuItem(
                text = { Text("自动匹配") }, onClick = { select("auto") },
                trailingIcon = { if (id == "auto") Icon(Icons.Rounded.Check, null) },
            )
            for ((key, name) in tracks) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(name)
                            if (music) manager.music.tracks[key]?.let { Hint(it.mood, limit = 1) }
                        }
                    },
                    onClick = { select(key) },
                    trailingIcon = { if (id == key) Icon(Icons.Rounded.Check, null) },
                )
            }
        }
    }
}

@Composable
private fun VolumeControl(manager: Immersion, settings: ImmersionSettings, pack: SoundPack, title: String) {
    val volume = when (pack) {
        SoundPack.EFFECTS -> settings.effectsVolume
        SoundPack.AMBIENCE -> settings.sceneVolume
        SoundPack.MUSIC -> settings.scoreVolume
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Hint("音量")
        InkSlider(
            volume,
            { manager.setVolume(pack, it) },
            Modifier.weight(1f).padding(horizontal = 12.dp).semantics { contentDescription = title + "音量" },
            valueRange = 0f..1f,
        )
        Text("${(volume * 100).roundToInt()}%", color = colors.primary, fontSize = 14.sp)
    }
}
