package cn.tingmo.app

import androidx.compose.material3.*
import androidx.compose.runtime.*

internal val Options.narratorRef: String
    get() = if (usesFish || usesCustom && tts.requiresAudio) samples.narrators[voiceScope].orEmpty() else ""

internal fun Options.shelfNarrator(shelf: VoiceShelf): CustomVoice? {
    val ref = samples.narrators[voiceScope] ?: return null
    if (!usesFish && !(usesCustom && tts.requiresAudio)) return null
    val item = shelf.entry(ref)?.takeIf { shelf.selected(voiceScope, ref) } ?: return null
    return (if (usesFish) CustomVoice("", item.name) else tts.solo()).copy(
        ref = ref, transcript = item.words, sourceId = "shelf:$ref",
    )
}

@Composable
internal fun NarratorShelf(vm: Reader): CustomVoice? {
    val cfg = vm.draft
    val refs = cfg.samples.narrators
    val scope = cfg.voiceScope
    val selected = cfg.shelfNarrator(remember { VoiceShelf(vm.app) })
    fun set(value: String?) {
        val next = if (value == null) refs - scope else refs + (scope to value)
        vm.draft = cfg.copy(samples = cfg.samples.copy(narrators = next))
    }
    VoiceShelfPicker(vm, cfg, refs[scope].orEmpty()) { item ->
        if (cfg.usesFish && item.origin == "Fish")
            vm.draft = cfg.copy(fish = cfg.fish.copy(voice = item.id, title = item.name.take(80)),
                samples = cfg.samples.copy(narrators = refs - scope))
        else set(item.key)
    }
    if (scope in refs) {
        if (selected == null) Hint("旁白样音已失效，请重新选择。", tint = colors.error)
        TextButton({ set(null) }) { Text("清除旁白样音") }
    }
    return selected
}
