package cn.tingmo.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

/** A text anchor, independent of the decoder's lifetime and millisecond timing adjustments. */
internal data class SoundLabel(val fraction: Double, val name: String) {
    fun anchor(text: String): Int {
        if (text.isEmpty()) return 0
        var at = (fraction * text.length).roundToInt().coerceIn(text.indices)
        while (at < text.lastIndex && text[at].isWhitespace()) at++
        while (at > 0 && text[at].isWhitespace()) at--
        return if (at > 0 && text[at].isLowSurrogate() && text[at - 1].isHighSurrogate()) at - 1 else at
    }
}

internal typealias SoundLabels = Map<Int, List<SoundLabel>>

internal data class LabelSource(val directed: Boolean, val assets: Int, val plans: Int)

@Composable
internal fun Immersion.labelSource(): LabelSource? {
    val mix by settings.collectAsStateWithLifecycle()
    val assets = revision.collectAsStateWithLifecycle().value
    if (!mix.enabled || !mix.effects || effects.names.isEmpty() && !hasPersonal(SoundPack.EFFECTS)) return null
    val plans by director.revision.collectAsStateWithLifecycle()
    return LabelSource(mix.directed, assets, plans)
}

/** Key by cue ID so a partially cached player queue keeps the full chapter's anchors. */
internal fun DirectorPlan.labels(lines: List<Cue>, name: (String) -> String?): SoundLabels {
    val labels = mutableMapOf<Int, MutableList<SoundLabel>>()
    for (event in events) {
        if (event.kind != "shots" && event.kind != "stings") continue
        val line = lines.getOrNull(event.line) ?: continue
        val title = name(event.id)?.takeIf { it.isNotBlank() } ?: continue
        val label = if (reactionTake.matches(event.id)) title.substringBefore('·') else title
        labels.getOrPut(line.id) { mutableListOf() }.add(SoundLabel(event.fraction, label))
    }
    return labels
}

/** Called on the layout worker. Reading and scrolling never start an arrangement request. */
internal fun Immersion.labels(chapter: Chapter, lines: List<Cue>, directed: Boolean): SoundLabels {
    if (lines.isEmpty()) return emptyMap()
    val plan = director.editable(chapter, lines, includeModel = directed)
    return plan.labels(lines) { id -> personal[id]?.name ?: effects.names[id] }
}
