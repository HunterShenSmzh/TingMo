package cn.tingmo.app

import java.io.File

internal val SoundPack.exportBit get() = 1 shl ordinal

internal fun Immersion.exportLayers(): Int {
    var mask = 0
    if (installedScenes().isNotEmpty() || effects.loops.isNotEmpty()) mask = mask or SoundPack.AMBIENCE.exportBit
    if (music.names.isNotEmpty() || hasPersonal(SoundPack.MUSIC)) mask = mask or SoundPack.MUSIC.exportBit
    if (hasPersonal(SoundPack.EFFECTS) || effects.names.keys.any { it !in effects.loops }) mask = mask or SoundPack.EFFECTS.exportBit
    return mask
}

// Export is independent of live mute switches. Keep chosen tracks, depth and mixer gains.
internal fun ImmersionSettings.forExport(mask: Int): ImmersionSettings {
    val beds = mask and SoundPack.AMBIENCE.exportBit != 0
    val music = mask and SoundPack.MUSIC.exportBit != 0
    val shots = mask and SoundPack.EFFECTS.exportBit != 0
    return copy(
        scene = if (beds) scene.ifEmpty { "auto" } else "",
        score = if (music) score.ifEmpty { "auto" } else "",
        effects = shots,
        mixAmbience = beds,
        pureVoice = false,
    )
}

internal fun Immersion.exportMix(mask: Int): ExportMix? {
    if (mask == 0) return null
    val version = revision.value
    check(mask and exportLayers() == mask) { "音效资源已变化，请重新选择" }
    val settings = settings.value.forExport(mask)
    check((!settings.effects || settings.effectsVolume > 0f) &&
        (!settings.extraLoops || settings.sceneVolume > 0f) &&
        (settings.score.isEmpty() || settings.scoreVolume > 0f)) { "所选音轨已静音，请先调整音量" }
    return ExportMix(
        settings, effects, music.names.keys, file("env_thunder") != null,
        lookup = { id ->
            check(revision.value == version) { "音效资源已变化，请重新导出" }
            file(id)
        },
        castFor = director::reactionCast,
        saved = { chapter, lines -> director.cachedSource(chapter, lines) },
    )
}

internal data class MixSpan(
    val id: String,
    val layer: SoundPack,
    val start: Long,
    val end: Long,
    val gain: Float,
    val attack: Long,
    val release: Long,
)

/** Per-export state. Never starts a model request, writes a plan or changes playback switches. */
internal class ExportMix(
    private val settings: ImmersionSettings,
    effects: EffectLibrary,
    private val scores: Set<String>,
    expanded: Boolean,
    private val lookup: (String) -> File?,
    private val castFor: (Long) -> ReactionCast = { ReactionCast.Empty },
    private val saved: (Chapter, List<Cue>) -> Pair<PlanSource, DirectorPlan>?,
) {
    private var previous: Chapter? = null
    private val local = SceneTimeline().apply {
        useEffects(if (settings.effects || settings.extraLoops) effects else EffectLibrary.Empty)
        this.scores = scores
        expandedAmbience = expanded
    }
    var used = false
        private set

    fun spans(
        chapter: Chapter, cues: List<Cue>, starts: List<Long>, inherited: SceneMix,
    ): List<MixSpan> {
        val end = starts.last()
        val plan = saved(chapter, cues)
        val follow = previous?.let { it.book == chapter.book && it.no + 1 == chapter.no } == true
        val prior = if (follow) local.last() else SceneMix()
        local.carry(SceneMix(inherited.scene.ifEmpty { prior.scene }, inherited.score.ifEmpty { prior.score }), follow)
        if (previous?.book != chapter.book) local.cast = castFor(chapter.book)
        previous = chapter
        val changes = if (plan == null) {
            cues.indices.asSequence().map { starts[it] to local.at(cues, it, settings) }
        } else DirectorTimeline(plan.second, cues, starts).changes(settings)
        val tracks = mutableListOf<MixSpan>()
        val active = mutableMapOf<SoundPack, Int>()
        fun change(layer: SoundPack, at: Long, id: String, gain: Float) {
            val index = active[layer]
            val music = layer == SoundPack.MUSIC
            val shot = layer == SoundPack.EFFECTS
            if (index != null) {
                val last = tracks[index]
                if (!shot && id == last.id && last.gain == gain) return
                val tail = when {
                    shot || last.id == id -> 0L
                    music -> 1200L
                    else -> 400L
                }
                val stop = minOf(end, at + tail)
                tracks[index] = last.copy(end = stop,
                    release = if (shot) 5L else minOf(tail, stop - at))
                active.remove(layer)
            }
            if (id.isBlank() || at >= end || gain <= 0f) return
            val attack = when {
                shot -> 0L
                index == null -> 800L
                tracks[index].id == id -> 0L
                music -> 1200L
                else -> 400L
            }
            active[layer] = tracks.size
            tracks += MixSpan(id, layer, at, end, gain.coerceAtMost(1f), attack, if (shot) 5 else 350)
        }
        var lastHit = -1500L
        var consumed = -1
        for ((time, point) in changes) {
            val song = if (point.score.isEmpty() && settings.score == "auto") "calm" else point.score
            // A library containing only personal tracks has no default song.
            val music = if (song == "calm" && song !in scores) "" else song
            change(SoundPack.MUSIC, time, music, settings.scoreVolume * point.scoreLevel)
            change(SoundPack.AMBIENCE, time, point.scene, point.sceneGain(settings, 1f))
            if (point.shot.isEmpty() || point.event == consumed) continue
            consumed = point.event ?: -1
            if (plan?.first != PlanSource.MANUAL && time - lastHit < 1500L) continue
            change(SoundPack.EFFECTS, time, point.shot, settings.effectsVolume * point.shotLevel)
            lastHit = time
        }
        return tracks.filter { it.end > it.start }
    }

    fun render(
        db: Library, chapter: Chapter, lines: List<Cue>, starts: List<Long>, voice: File, tick: () -> Unit,
    ) {
        val tracks = spans(chapter, lines, starts, db.previousScene(chapter.id))
        if (tracks.isEmpty()) return
        mixTracks(voice, tracks, tick, settings.duck) { id ->
            val source = checkNotNull(lookup(id)) { "缺少音效素材，请检查资源包或重新添加个人素材" }
            if (personalKey.matches(id)) TrackSamples(source)
            else TrackSamples(ArchiveAudio.samples(source, voice.parentFile))
        }
        used = true
    }
}
