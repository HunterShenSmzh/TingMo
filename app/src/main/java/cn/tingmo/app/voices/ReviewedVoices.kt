package cn.tingmo.app

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal val voiceOrder = compareBy<Actor> { it.rank }.thenByDescending { it.appearances }

// Forecast in queue order. Execution uses the same split for the unbound speakers of each
// chapter, after accounting for voices created by earlier chapters of this batch.
internal class ReviewedVoices {
    private val seen = mutableSetOf<String>()
    val designs = linkedSetOf<String>()
    val publicVoices = linkedSetOf<String>()
    val prompts = linkedSetOf<String>()
    var unpicked = 0
        private set

    var overLimit = 0
        private set

    var unavailable = 0
        private set

    fun include(missing: List<Actor>, cfg: Options, created: Int = 0) {
        if (cfg.singleVoice.isNotBlank() || cfg.importsSamples) return
        for (actor in missing.sortedWith(voiceOrder)) {
            if (!seen.add(actor.name)) continue
            if (cfg.usesFish) {
                if (actor.name == NARRATOR) continue
                if (cfg.fish.shouldDesign(actor)) {
                    if (created + designs.size < cfg.fish.designLimit) {
                        designs += actor.name
                        if (actor.brief.isBlank() && cfg.llmReady) prompts += actor.name
                        continue
                    }
                    overLimit++
                }
                if (cfg.fish.auto) publicVoices += actor.name
                continue
            }
            if (cfg.externalVoice) {
                if (cfg.useVoicePrompt(actor)) prompts += actor.name
                continue
            }
            when (cfg.casting.mode(actor)) {
                VoiceMode.MANUAL -> unpicked++
                VoiceMode.PUBLIC -> Unit
                VoiceMode.CUSTOM ->
                    when {
                        created + designs.size >= cfg.casting.limit.coerceIn(1, 50) -> overLimit++
                        cfg.provider.designer == null || (actor.brief.isBlank() && !cfg.llmReady) ->
                            unavailable++
                        else -> {
                            designs += actor.name
                            if (actor.brief.isBlank()) prompts += actor.name
                            continue
                        }
                    }
            }
            publicVoices += actor.name
        }
    }
}

private fun Options.useVoicePrompt(actor: Actor): Boolean {
    if (actor.name == NARRATOR || actor.rank > 2 || !llmReady) return false
    return when {
        usesCustom -> tts.describe && "{{prompt}}" in tts.template
        usesHub ->
            hub.describe &&
                hub.model.allowsPrompt &&
                (actor.brief.isBlank() || hub.model.japaneseCaption || hub.model.presetStyle)
        else -> false
    }
}

internal suspend fun Library.externalVoiceBriefs(
    api: Cloud,
    ch: Chapter,
    cfg: Options,
    missing: List<Actor>,
    cast: List<Actor>,
    lines: List<Cue>,
    report: (String) -> Unit,
): Map<String, String> {
    val briefs = mutableMapOf<String, String>()
    val people = missing.filter { cfg.useVoicePrompt(it) }
    for (batch in people.chunked(VoiceDirector.BATCH)) {
        report("${cfg.llmName} 拟写音色 · ${batch.size} 人")
        try {
            briefs +=
                api.describe(batch.map { VoiceDirector.context(it, lines) }, cast, cfg) {
                    spend(ch.book, it)
                }
        } catch (_: MarkError) {
            report("声音描述不完整，沿用当前语音服务的默认选声")
        }
    }
    return briefs
}

internal suspend fun Library.reviewedVoices(chapters: List<Chapter>, cfg: Options): ReviewedVoices {
    val cast = cast(chapters.first().book)
    val plan = ReviewedVoices()
    for (ch in chapters) {
        currentCoroutineContext().ensureActive()
        plan.include(checkReviewed(ch, cfg, cast), cfg)
    }
    return plan
}
