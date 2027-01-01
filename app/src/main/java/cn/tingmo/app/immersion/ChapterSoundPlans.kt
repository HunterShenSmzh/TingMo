package cn.tingmo.app

import android.util.AtomicFile
import java.io.File

/** Manual edits do not depend on which packs are installed today, or on the voice used for a retake. */
internal enum class PlanSource(val folder: String, val label: String) {
    MANUAL("sound-edits", "手动编排"),
    MODEL("sound-plans", "已编排"),
    LOCAL("sound-local", "本地编排"),
}

internal class ChapterSoundPlans(private val root: File) {
    private fun file(id: Long, source: PlanSource) = AtomicFile(File(root, "${source.folder}/$id.json"))

    // Keep the original v1 AI digest. No script text or voice data is written to these files.
    fun available(id: Long, source: PlanSource): Boolean = file(id, source).baseFile.length() in 1..524288

    fun key(ch: Chapter, lines: List<Cue>, library: DirectorLibrary, source: PlanSource) =
        key(ch, lines, library.fingerprint, source)

    private fun key(ch: Chapter, lines: List<Cue>, fingerprint: String, source: PlanSource) = buildString {
        val manual = source == PlanSource.MANUAL
        if (manual) append("edit1/").append(ch.book)
        else append("v1/").append(ch.book).append('/').append(fingerprint)
        for (cue in lines) {
            append('|').append(cue.id)
            if (!manual) append('/').append(cue.role.length).append(':').append(cue.role)
            append('/').append(cue.text.length).append(':').append(cue.text)
        }
    }.digest()

    fun read(ch: Chapter, lines: List<Cue>, source: PlanSource, library: DirectorLibrary): DirectorPlan? {
        val json = snapshot(ch.id, source) ?: return null
        val current = key(ch, lines, library, source)
        return runCatching {
            val saved = org.json.JSONObject(json)
            val actual = saved.getString("key")
            if (actual == current) return DirectorPlan.decode(saved, current)
            if (source != PlanSource.MANUAL && library.beforeReview?.let { key(ch, lines, it, source) } == actual) {
                val plan = DirectorPlan.decode(saved, actual) ?: return null
                return DirectorPlan(plan.events.filter(library::contains), plan.gaps)
            }
            if (source == PlanSource.MANUAL ||
                library.priorFingerprints.none { actual == key(ch, lines, it, source) }) return null
            DirectorPlan.decode(saved, actual)?.takeIf { it.events.all(library::contains) }
        }.getOrNull()
    }

    fun modelChapters(): Sequence<Long> =
        File(root, PlanSource.MODEL.folder).listFiles().orEmpty().asSequence()
            .filter { it.extension == "json" }.mapNotNull { it.nameWithoutExtension.toLongOrNull() }

    @Synchronized
    private fun snapshot(id: Long, source: PlanSource): String? = runCatching {
        val data = file(id, source)
        if (data.baseFile.length() !in 1..524288) return null
        String(data.readFully(), Charsets.UTF_8)
    }.getOrNull()

    fun read(id: Long, source: PlanSource, key: String): DirectorPlan? = runCatching {
        DirectorPlan.decode(snapshot(id, source) ?: return null, key)
    }.getOrNull()

    @Synchronized
    fun write(id: Long, source: PlanSource, key: String, plan: DirectorPlan) {
        val bytes = plan.encode(key).toByteArray()
        require(bytes.size <= 524288) { "本章音效过多" }
        val data = file(id, source)
        val stream = data.startWrite()
        try {
            stream.write(bytes)
            data.finishWrite(stream)
        } catch (e: Exception) {
            data.failWrite(stream)
            throw e
        }
    }

    @Synchronized
    fun discardManual(id: Long) = file(id, PlanSource.MANUAL).delete()
}

/** Snapshot the same local matches as normal playback. A sustained bed is one editable event. */
internal fun Immersion.localPlan(lines: List<Cue>): DirectorPlan {
    val fx = effects
    val tracks = music.names.keys
    val settings = ImmersionSettings(scene = "auto", score = "auto", effects = true)
    val timeline = SceneTimeline(rawActions = true).apply {
        useEffects(fx)
        scores = tracks
        expandedAmbience = file("env_thunder") != null
    }
    val events = mutableListOf<SoundEvent>()
    var score = ""
    var bed = ""
    var first = 0
    var length = 0L
    fun finishBed() {
        if (bed.isNotBlank()) events += SoundEvent("beds", bed, first, 0.0, 0,
            length.coerceIn(1000L, 3600000L), 2)
        length = 0L
    }
    for ((i, cue) in lines.withIndex()) {
        val mix = timeline.at(lines, i, settings)
        val theme = mix.score.ifEmpty { "calm" }
        if (theme in tracks && theme != score) {
            events += SoundEvent("music", theme, i, 0.0, 0, 0, 1)
            score = theme
        }
        val next = mix.scene.takeIf { it in fx.loops || (it in sceneIds && file(it) != null) }.orEmpty()
        if (bed != next || length >= 3600000L) {
            finishBed()
            bed = next
            first = i
        }
        length += cue.duration.takeIf { it > 0 } ?: (cue.text.length * 230L + 300L)
        if (mix.shot.isNotBlank()) {
            val kind = if (mix.shot in fx.stings) "stings" else "shots"
            events += SoundEvent(kind, mix.shot, i, 0.0, 0, 0, 1)
        }
    }
    finishBed()
    return DirectorPlan(events.sortedBy { it.line })
}
