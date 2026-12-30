package cn.tingmo.app

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** A user-opened recording can predate the sound tracks. Never interrupt auto-advance or previews. */
@Composable
internal fun ChapterSoundOffer(vm: Reader, s: Listening, canShow: Boolean): Boolean {
    val ch = s.ch
    val manager = vm.app.immersion
    val director = manager.director
    val settings by manager.settings.collectAsStateWithLifecycle()
    val packs by manager.status.collectAsStateWithLifecycle()
    val states by director.status.collectAsStateWithLifecycle()
    val change by director.revision.collectAsStateWithLifecycle()
    val packChange by manager.revision.collectAsStateWithLifecycle()
    val ai = settings.arrange && vm.options.llmReady
    var answered by rememberSaveable(ch.id, ai) { mutableStateOf(false) }
    if (answered || !canShow || vm.showJobs || vm.confirm.isNotEmpty() ||
        !settings.enabled || !s.canPrefetch || s.autoAdvanced || !ch.done || !ch.scripted ||
        ch.makingAudio || states[ch.id] == "编排中" || packs.values.any { it.busy } ||
        packs.values.none { it.bytes > 0L }) return false
    val offer by key(ch.id, change, packChange, ai, settings.effects, settings.score, settings.scene,
        settings.extraLoops) {
        produceState(false) {
            value = vm.io {
                val current = vm.db.chapter(ch.id)
                current?.book == ch.book && current.done && !current.makingAudio &&
                    director.needsPlan(current, vm.db.lines(ch.id), ai)
            }
        }
    }
    if (!offer) return false
    AlertDialog(
        onDismissRequest = { answered = true },
        title = { Heading(if (ai) "用 AI 编排本章音效？" else "为本章匹配音效？") },
        text = {
            Text(if (ai) "将本章台本发送至 ${vm.options.soundModelLabel} 编排，另计用量。"
                else "使用本机素材，保留原有配音。")
        },
        dismissButton = { TextButton({ answered = true }) { Text("暂不添加") } },
        confirmButton = {
            TextButton({
                answered = true
                if (ai) director.arrange(ch, vm.options) else director.matchLocally(ch)
            }) { Text(if (ai) "现在生成" else "开始匹配") }
        },
    )
    return true
}
