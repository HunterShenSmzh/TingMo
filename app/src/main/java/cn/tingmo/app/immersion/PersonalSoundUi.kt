package cn.tingmo.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

@Composable
internal fun PersonalEntry(manager: Immersion) {
    var open by rememberSaveable { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.fillMaxWidth(), shape = small) {
        Icon(Icons.Rounded.LibraryMusic, null)
        Spacer(Modifier.width(8.dp))
        Text("我的配乐与音效")
    }
    if (open) PersonalDialog(manager) { open = false }
}

@Composable
internal fun PersonalDialog(manager: Immersion, close: () -> Unit) {
    val revision by manager.revision.collectAsState()
    val status by manager.soundStatus.collectAsState()
    val settings by manager.settings.collectAsState()
    val context = LocalContext.current.applicationContext
    val audition = remember(manager) { TrackAudition(context, manager) }
    DisposableEffect(audition) { onDispose { audition.close() } }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { audition.stop() }
    var music by rememberSaveable { mutableStateOf(true) }
    var removing by remember { mutableStateOf<PersonalSound?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) manager.importSound(it, music)
    }
    val entries = remember(revision, music) {
        manager.personal.values.filter { it.music == music }.sortedBy { it.name }
    }
    Modal("我的配乐与音效", close) {
        Sections(listOf("背景音乐", "动作音效"), if (music) 0 else 1) {
            audition.stop()
            music = it == 0
        }
        MainButton(if (music) "从手机添加配乐" else "从手机添加音效",
            Modifier.fillMaxWidth(), !status.busy) {
            audition.stop()
            picker.launch(arrayOf("audio/*"))
        }
        val duration = if (music) "10 分钟" else "60 秒"
        Hint("MP3、WAV 或 M4A 等手机可解码的音频，最长 $duration，最大 64 MB。请选用有权使用的素材。")
        Hint(if (music) "可设为固定配乐，或在章节中按句选用。按句播放时请把配乐设为自动匹配。"
            else "开启动作音效后，在「制作有声书 → 音效 → 添加音效」里选择台词和素材。")
        if (status.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (status.error.isNotEmpty()) Hint(status.error, tint = colors.error)
        if (!music && entries.isNotEmpty())
            ListenSwitch("启用动作音效", settings.effects) { manager.switchTrack(SoundPack.EFFECTS, it) }
        if (entries.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 302.dp)) {
            items(entries, key = { it.id }) { item ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    audition.Button(item.id, item.name)
                    Text(item.name, Modifier.weight(1f), maxLines = 2)
                    if (music) {
                        val fixed = settings.score == item.id
                        TextButton({
                            audition.stop()
                            manager.select(SoundPack.MUSIC, if (fixed) "auto" else item.id)
                            if (!fixed) manager.pureVoice(false)
                        }) { Text(if (fixed) "改回自动" else "设为配乐") }
                    }
                    Act(Icons.Rounded.DeleteOutline, "移除" + item.name, !status.busy) {
                        audition.stop()
                        removing = item
                    }
                }
            }
        }
        Hint("素材只在本机使用，不会发给模型。移除不会删除手机里的原文件。")
    }
    removing?.let { item ->
        Confirm("移除这份素材？", "引用「${item.name}」的音轨会静音。重新添加相同素材即可恢复。",
            "移除", { removing = null }) {
            removing = null
            manager.removeSound(item.id)
        }
    }
}
