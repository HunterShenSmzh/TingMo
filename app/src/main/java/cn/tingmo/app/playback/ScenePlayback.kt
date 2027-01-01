package cn.tingmo.app

import androidx.media3.common.Player
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine

/**
 * Temporary TTS has no saved script. Keep the same sentence boundaries as the reading highlight.
 */
internal class SpokenScenes(parts: List<EngineChunk>) {
    private val offsets = IntArray(parts.size)
    val cues: List<Cue> = buildList {
        for ((index, part) in parts.withIndex()) {
            offsets[index] = size
            var start = 0
            for (step in part.steps) {
                add(Cue(size + 1, part.text.substring(start, step.end).trim()))
                start = step.end
            }
        }
    }

    fun index(chunk: Int, step: Int) = offsets[chunk] + step
}

/**
 * A partial cache can begin in the middle of an established scene. Never put the unrecorded prefix
 * in the player's queue or shift media item indices.
 */
internal class SceneChapter(
    val chapter: Chapter? = null,
    val continued: Boolean = false,
    private val prefix: List<Cue> = emptyList(),
    chunks: List<EngineChunk>? = null,
    private val script: List<Cue> = emptyList(),
    private val allowModel: Boolean = true,
) {
    val chapterId = chapter?.id ?: chunks?.firstOrNull()?.steps?.firstOrNull()?.span?.chapter
    private val speech by lazy { chunks?.let(::SpokenScenes) }
    private var tail: List<Cue>? = null
    private var full = emptyList<Cue>()
    private var checked: Triple<Int, Int, Boolean>? = null
    private var plan: DirectorPlan? = null
    var manual = false
        private set
    @Volatile var hasEvents = false
        private set
    private var bound: List<Cue>? = null
    private var directorTimeline: DirectorTimeline? = null

    fun directed(point: ScenePosition, settings: ImmersionSettings, catalog: Immersion): SceneMix? {
        val ch = chapter ?: return null
        if (script.isEmpty()) return null
        val version = Triple(catalog.revision.value, catalog.director.revision.value, allowModel && settings.directed)
        if (version != checked) {
            // A chapter started while it was still being marked can have a short initial script.
            val complete = if (!ch.scripted || script.size < ch.total || prefix.size + point.lines.size > script.size)
                catalog.director.currentLines(ch) else script
            val saved = catalog.director.cachedSource(ch, complete, includeModel = version.third)
            manual = saved?.first == PlanSource.MANUAL
            plan = saved?.second
            hasEvents = plan != null
            checked = version
            bound = null
        }
        val saved = plan ?: return null
        if (bound !== point.lines) {
            directorTimeline = DirectorTimeline(saved, prefix + point.lines)
            bound = point.lines
        }
        return directorTimeline?.at(prefix.size + point.index, point.elapsed, settings, prefix.size + point.firstLine)
    }

    fun follows(last: SceneChapter?): Boolean {
        val previous = last?.chapter ?: return false
        val next = chapter ?: return false
        return continued && next.book == previous.book && next.no == previous.no + 1
    }

    fun at(
        timeline: SceneTimeline,
        lines: List<Cue>,
        index: Int,
        step: Int,
        settings: ImmersionSettings,
    ): SceneMix {
        speech?.let {
            return timeline.at(it.cues, it.index(index, step), settings)
        }
        if (prefix.isEmpty()) return timeline.at(lines, index, settings)
        if (tail !== lines) {
            full = prefix + lines
            tail = lines
        }
        val mix = timeline.at(full, prefix.size + index, settings)
        // Leading silence may highlight -1. Keep the prefix's ambience, never its action.
        return if (index < 0 && mix.shot.isNotEmpty()) mix.copy(shot = "") else mix
    }
}

internal class ScenePosition(
    val source: SceneChapter,
    val lines: List<Cue>,
    val index: Int,
    val step: Int,
    val elapsed: Long = 0L,
    val firstLine: Int = 0,
) {
    val action = ActionPoint(source.chapterId, lines.getOrNull(index)?.id ?: index, step)
}

internal fun SceneMix.sceneEnabled(settings: ImmersionSettings): Boolean =
    if (isExtra(scene)) settings.extraLoops else settings.scene.isNotEmpty()

/** The cricket recording has a pronounced high-frequency peak. */
internal fun SceneMix.sceneGain(settings: ImmersionSettings, narration: Float): Float =
    when {
        scene == "wind" -> settings.sceneVolume * narration * bedLevel * .42f
        scene == "night" -> settings.sceneVolume * narration * bedLevel * .65f
        else -> settings.sceneVolume * narration * bedLevel
    }

/**
 * Both listening paths feed their actual foreground playhead here. Only resolve text when enabled,
 * off the UI thread. A seek, pause or download can supersede a pending lookup.
 */
internal class ScenePlayback(
    private val app: TingMo,
    private val player: Player,
    private val scope: CoroutineScope,
    private val resolve: (String) -> File? = app.immersion::file,
    openAction: ((File, Float, () -> Unit) -> ActionClip)? = null,
    private val activity: VoiceActivity = VoiceActivity(),
    openLoop: (File, () -> Unit) -> SceneLoop = { file, failed ->
        localSceneLoop(app, file, failed)
    },
) : Player.Listener, AutoCloseable {
    private val catalog = app.immersion
    private val background = SceneLayer(scope, ::report, openLoop)
    private val music = MusicLayer(scope, ::report, openLoop)
    private val output = ActionOutput(app)
    private val actions = ActionPlayer(changed = ::report, open = openAction ?: output::play)
    private val position = MutableStateFlow<ScenePosition?>(null)
    private var resolved: ScenePosition? = null
    private var page: SceneChapter? = null
    private var mix = SceneMix()
    private var activeShot = ""
    val hasEvents get() = page?.hasEvents == true && catalog.settings.value.enabled
    private var reported = SceneMix()
    private var wait: Job? = null
    private var seeking = false
    private val envelope = DuckEnvelope()
    private var duckJob: Job? = null

    // Only animate gain. Never seek, reselect a track, decode, or refresh a timeline on this timer.
    private fun updateDucking(settings: ImmersionSettings) {
        if (settings.duck == 0 && !activity.enabled && duckJob == null && envelope.gain == 1f) return
        // Effects can include optional loops. A shot alone has nothing to attenuate.
        val playing = player.isPlaying && settings.enabled && (
            (settings.score.isNotEmpty() && settings.scoreVolume > 0f &&
                mix.score.isNotEmpty() && resolve(mix.score) != null) ||
            (mix.sceneEnabled(settings) && settings.sceneVolume > 0f &&
                mix.scene.isNotEmpty() && resolve(mix.scene) != null)
        )
        activity.enabled = playing && settings.duck > 0
        if (!playing) {
            duckJob?.cancel()
            duckJob = null
            return
        }
        if (duckJob?.isActive == true || !activity.enabled && envelope.gain == 1f) return
        duckJob = scope.launch {
            var step = 16
            while (isActive) {
                val depth = catalog.settings.value.duck
                val value = envelope.step(activity.speaking, depth, step)
                background.duck(value)
                music.duck(value)
                if (depth == 0 && !envelope.moving) break
                step = if (envelope.moving) 16 else 40
                delay(step.toLong())
            }
        }
    }
    private val monitor = scope.launch {
        val timeline = SceneTimeline()
        var source: SceneChapter? = null
        var revision = catalog.revision.value
        combine(position, catalog.settings, catalog.revision, catalog.director.revision) { point, settings, version, _ ->
                Triple(point, settings, version)
            }
            .collect { (point, settings, version) ->
                if (revision != version) {
                    revision = version
                    actions.stop()
                    background.refresh(resolve(mix.scene))
                    music.refresh(resolve(mix.score))
                }
                if (point == null || !settings.enabled) {
                    source = null
                    timeline.clear()
                    silence()
                    return@collect
                }
                if (page !== point.source || seeking) return@collect
                if (!settings.effects) actions.stop()
                if (!mix.sceneEnabled(settings)) background.clear()
                if (settings.score.isEmpty()) music.clear()
                val next =
                    withContext(Dispatchers.IO) {
                        val sheet = point.source
                        try {
                            if (sheet !== source) {
                                val book = sheet.chapter?.book ?: sheet.chapterId?.let { app.db.chapter(it)?.book }
                                timeline.cast = book?.let(catalog.director::reactionCast) ?: ReactionCast.Empty
                                val follows = sheet.follows(source)
                                val prior = if (follows) timeline.last() else SceneMix()
                                val saved =
                                    sheet.chapterId?.let { id ->
                                        runCatching { app.db.previousScene(id) }.getOrNull()
                                    } ?: SceneMix()
                                timeline.carry(
                                    SceneMix(
                                        saved.scene.ifEmpty { prior.scene },
                                        saved.score.ifEmpty { prior.score },
                                    ),
                                    follow = follows,
                                )
                                source = sheet
                            }
                            timeline.useEffects(
                                if (settings.effects || settings.extraLoops) catalog.effects else EffectLibrary.Empty
                            )
                            timeline.scores = catalog.music.names.keys.ifEmpty { scoreIds }
                            timeline.expandedAmbience = catalog.file("env_thunder") != null
                            sheet.directed(point, settings, catalog)
                                ?: sheet.at(timeline, point.lines, point.index, point.step, settings)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            SceneMix()
                        }
                    }
                if (
                    page === point.source &&
                        !seeking && position.value === point &&
                        settings == catalog.settings.value &&
                        version == catalog.revision.value
                ) {
                    resolved = point
                    // Keep local matches sparse for scene inheritance. Only fill the audible track.
                    mix = if (settings.score == "auto" && next.score.isEmpty())
                        next.copy(score = "calm") else next
                    sync()
                }
            }
    }

    init {
        player.addListener(this)
    }

    fun open(source: SceneChapter?) {
        actions.reset()
        seeking = false
        if (source == null || !source.follows(page)) silence()
        else {
            actions.stop()
            resolved = null
        }
        page = source
        if (source == null) position.value = null
    }

    fun point(
        lines: List<Cue>, index: Int, step: Int = 0, elapsed: Long = 0L, mediaIndex: Int = index,
    ) {
        val source = page ?: return
        val old = position.value
        if (
            !seeking && old != null &&
                old.source === source &&
                old.lines === lines &&
                old.index == index &&
                old.step == step &&
                (!hasEvents || old.elapsed / 120 == elapsed / 120)
        )
            return
        // The highlighted line can lag behind the seek target during its lead-in.
        // Carry the boundary through later ticks, even if the first lookup is superseded.
        val firstLine = when {
            lines.isEmpty() -> 0 // Temporary speech uses chunk and step indices.
            seeking || old == null || old.source !== source -> mediaIndex.coerceAtLeast(0)
            else -> old.firstLine
        }
        seeking = false
        val next = ScenePosition(source, lines, index, step, elapsed, firstLine)
        if (old?.action != next.action && mix.event == null) actions.stop()
        position.value = next
    }

    /** Invalidate even a tap at the current position, where Media3 may not report a move. */
    fun beginSeek() {
        // onEvents can run before the new playhead arrives. Do not consume the old hit.
        seeking = true
        resolved = null
        actions.reset()
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (
            reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
        ) beginSeek()
    }

    override fun onEvents(player: Player, events: Player.Events) = sync()

    private fun report() {
        val active =
            SceneMix(
                if (background.playing) mix.scene else "",
                if (music.playing) mix.score else "",
                if (actions.playing) activeShot else "",
            )
        if (active == reported) return
        if (active == SceneMix()) catalog.nowPlaying.compareAndSet(reported, active)
        else catalog.nowPlaying.value = active
        reported = active
    }

    private fun sync() {
        if (page == null) return
        val settings = catalog.settings.value
        updateDucking(settings)
        if (!settings.effects) {
            actions.stop()
            output.warm(null)
        }
        if (!settings.enabled) return
        if (
            !player.playWhenReady ||
                player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
        ) {
            actions.stop()
            wait?.cancel()
            wait = null
            background.pause()
            music.pause()
            report()
            return
        }
        if (!player.isPlaying) {
            // A brief decoder handoff between sentences must not cut a just-started sound.
            // Seeks, pauses and focus loss stop it immediately via their own paths.
            if (wait == null) {
                wait = scope.launch {
                    delay(700)
                    actions.stop()
                    background.select(null, mix.sceneGain(settings, player.volume))
                    music.select(null, settings.scoreVolume * player.volume)
                    report()
                }
            }
            return
        }
        wait?.cancel()
        wait = null
        val point = resolved
        if (settings.effects && point != null && point === position.value) {
            val file = if (mix.shot.isEmpty() || point.index < point.firstLine) null else resolve(mix.shot)
            val event = mix.event
            val level = settings.effectsVolume * player.volume
            // The trigger window is shorter than many of the actual sound files.
            if (event == null || event >= 0) activeShot = mix.shot
            when {
                event == null -> actions.play(point.action, file, level)
                event >= 0 -> actions.play(ActionPoint(point.source.chapterId, -1, event), file,
                    level, mix.shotLevel, manual = point.source.manual)
                else -> actions.adjust(level)
            }
            output.warm(mix.upcoming.takeIf { it.isNotEmpty() }?.let(resolve))
        }
        if (mix.sceneEnabled(settings))
            background.select(resolve(mix.scene), mix.sceneGain(settings, player.volume))
        else background.clear()
        music.select(resolve(mix.score), settings.scoreVolume * player.volume * mix.scoreLevel)
        report()
    }

    private fun silence() {
        activity.enabled = false
        duckJob?.cancel()
        duckJob = null
        wait?.cancel()
        wait = null
        resolved = null
        actions.stop()
        output.warm(null)
        mix = SceneMix()
        background.clear()
        music.clear()
        report()
    }

    override fun close() {
        player.removeListener(this)
        monitor.cancel()
        open(null)
        output.close()
    }
}
