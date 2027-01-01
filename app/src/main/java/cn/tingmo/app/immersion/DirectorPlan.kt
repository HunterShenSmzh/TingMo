package cn.tingmo.app

import org.json.JSONArray
import org.json.JSONObject

private const val REVIEWED_LIBRARY = "7635a3d4be11f1e0a5fc6232d2ecd22772e402e639b8bd6dc9f4c56c35be3ac7"
private const val EXTENDED_LIBRARY = "0c37de3e6cc0f9bb68a13f314c785f4b7a4ca31662760b7e5d28ec02b326e830"

/** All dictionaries come from verified packs. The model never supplies a file name or URL. */
internal class DirectorLibrary(
    private val scores: ScoreLibrary,
    private val effects: EffectLibrary,
    private val ambience: Map<String, String>,
    private val personal: Map<String, PersonalSound> = emptyMap(),
) {
    constructor(scores: ScoreLibrary, effects: EffectLibrary, ambience: Boolean) :
        this(scores, effects, if (ambience) sceneNames else emptyMap())

    private val beds = ambience + effects.names.filterKeys { it in effects.loops }
    private val names = mapOf(
        "music" to scores.names,
        "beds" to beds,
        "shots" to effects.automaticNames.filterKeys { it !in effects.loops && it !in effects.stings },
        "stings" to effects.names.filterKeys { it in effects.stings },
    )
    // Each pack can be upgraded independently. Earlier paid plans still refer to the same IDs.
    private fun fingerprint(music: Int, fx: Int, env: Int) = names.entries.joinToString("/") { (kind, track) ->
        track.keys.filterNot {
            (kind == "shots" && it !in effects.names) ||
                (music < 4 && it.startsWith("bg_q_")) || (music < 3 && it.startsWith("bg_n_")) ||
                (env < 2 && it.startsWith("env_")) || (fx < 5 && it.startsWith("q")) ||
                (fx < 4 && it.substringBefore('_') in oldExpansion)
        }.joinToString(",")
    }.digest()
    private val oldExpansion = setOf("em", "bd", "fy", "wd")
    val fingerprint = fingerprint(4, 5, 2)
    // Full v1, v2 and earlier v3 plans have the same ordered action IDs. During
    // the reviewed v3 transition only, skip events whose audio was retired.
    val beforeReview = if (fingerprint == REVIEWED_LIBRARY || fingerprint == EXTENDED_LIBRARY)
        "08e0a5d52330142f2fcb0a3797f9a6c6ed7021a214b718b9701ce88992f1084e" else null
    val priorFingerprints by lazy {
        buildSet {
            // The expansion kept every reviewed ID. Reuse plans without pruning any events.
            if (fingerprint == EXTENDED_LIBRARY) add(REVIEWED_LIBRARY)
            for (m in 4 downTo 2) for (f in 5 downTo 3) for (a in 2 downTo 1)
                add(fingerprint(m, f, a))
            remove(fingerprint)
        }
    }
    val previousFingerprint by lazy { fingerprint(2, 3, 1).takeUnless { it == fingerprint } }

    fun contains(event: SoundEvent) = names[event.kind]?.containsKey(event.id) == true ||
        (event.kind == "shots" && reactionTake.matches(event.id) && event.id in effects.names) ||
        personal[event.id]?.kind == event.kind
    fun family(id: String) = effects.families[id]

    fun usable(settings: ImmersionSettings) =
        (settings.effects && names.getValue("shots").isNotEmpty()) ||
            (settings.scene == "auto" && "rain" in beds) ||
            (settings.extraLoops && settings.scene !in sceneIds && beds.keys.any(::isExtra)) ||
            (settings.score == "auto" && scores.names.isNotEmpty())

    fun prepare(lines: List<Cue>, memory: SoundMemory = SoundMemory()): DirectorPalette {
        val candidates = SoundSelection(effects, ambience, ambienceTags)
            .select(lines.map { it.text }, setOf(memory.scene), memory.recent)
        val selected = mapOf(
            "music" to scores.names,
            "beds" to candidates.beds.associateWith(beds::getValue),
            "shots" to candidates.shots.associateWith(effects.automaticNames::getValue),
            "stings" to candidates.stings.associateWith(effects.names::getValue),
        )
        return DirectorPalette(scores, selected, candidates.hints, memory, effects, names)
    }

    fun request(model: String, prompt: String, lines: List<Cue>) = prepare(lines).request(model, prompt, lines)
    fun request(cfg: Options, prompt: String, lines: List<Cue>) = prepare(lines).request(cfg, prompt, lines)

    // Old response fixtures used exact names without a selection step.
    fun parse(json: String, lines: List<Cue>) =
        DirectorPalette(scores, names, emptyMap(), SoundMemory(), effects, names).parse(json, lines)
}

/** A compact, request-local numbering. Only IDs from this snapshot may be scheduled. */
internal class DirectorPalette(
    private val scores: ScoreLibrary,
    private val names: Map<String, Map<String, String>>,
    private val hints: Map<String, String>,
    private val memory: SoundMemory,
    private val effects: EffectLibrary = EffectLibrary.Empty,
    private val catalog: Map<String, Map<String, String>> = names,
) {
    private val codes = names.values.flatMap { it.keys }.withIndex().associate { it.value to it.index + 1 }
    private val assets = codes.entries.associate { it.value to it.key }

    fun request(cfg: Options, prompt: String, lines: List<Cue>) =
        request(if (cfg.textApi == TextApi.DEEPSEEK) cfg.model else cfg.chat.model, prompt, lines)

    private fun continuity(): JSONObject {
        val prior = JSONObject()
        codes[memory.score]?.let { prior.put("上章尾曲", it) }
        codes[memory.scene]?.let { prior.put("上章环境", it) }
        val motifs = JSONObject()
        for ((role, score) in memory.themes) codes[score]?.let { motifs.put(role, it) }
        if (motifs.length() > 0) prior.put("角色配乐参考", motifs)
        val common = memory.recent.mapNotNull { codes[it] }
        if (common.isNotEmpty()) prior.put("近期多次使用", JSONArray(common))
        return prior
    }

    fun request(model: String, prompt: String, lines: List<Cue>): JSONObject {
        val data = JSONObject()
        for ((kind, tracks) in names) {
            val rows = tracks.map { (id, name) ->
                val info = scores.tracks[id]?.let {
                    if (it.seconds >= 120) "长配·" + it.mood else it.mood
                } ?: hints[id]
                "${codes.getValue(id)} $name" + if (info.isNullOrBlank()) "" else "·$info"
            }
            data.put(kind, rows.joinToString("|"))
        }
        continuity().takeIf { it.length() > 0 }?.let { data.put("前情参考", it) }
        val table = JSONArray()
        var time = 0L
        for ((i, cue) in lines.withIndex()) {
            val duration = cue.duration.takeIf { it > 0 } ?: (cue.text.length * 230L + 300L)
            table.put(JSONArray().put(i + 1).put(time / 1000.0).put(duration / 1000.0)
                .put(cue.role).put(cue.text))
            time += duration
        }
        data.put("台本_段号p起秒预计秒数角色原文", table)
        fun message(role: String, content: String) = JSONObject().put("role", role).put("content", content)
        return JSONObject().put("model", model)
            .put("thinking", JSONObject().put("type", "enabled"))
            .put("response_format", JSONObject().put("type", "json_object"))
            .put("max_tokens", 27000)
            .put("messages", JSONArray().put(message("system", prompt)).put(message("user", data.toString())))
    }

    fun parse(json: String, lines: List<Cue>): DirectorPlan {
        val result = JSONObject(json)
        val events = mutableListOf<SoundEvent>()
        var count = 0
        for ((kind, tracks) in names) {
            val list = result.optJSONArray(kind)
            if (list == null && kind == "stings" && !result.has(kind)) continue
            requireNotNull(list)
            require(list.length() <= 512)
            count += list.length()
            val ids = tracks.keys.groupBy { tracks.getValue(it) }
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val id = if (item.has("id")) {
                    val code = item.opt("id")?.toString()?.toIntOrNull()
                    assets[code]?.takeIf { it in tracks }
                } else ids[item.optString("name")]?.singleOrNull()
                if (id == null) continue
                val line = item.optInt("p", 0) - 1
                val text = lines.getOrNull(line)?.text?.takeIf { it.isNotBlank() } ?: continue
                val word = item.opt("a") as? String ?: continue
                val at = text.indexOf(word)
                if (at < 0 || word.length > 12 || (word.isNotEmpty() && text.lastIndexOf(word) != at)) continue
                val offset = item.optDouble("dt", 0.0)
                val depth = item.optInt("z", 2)
                if (offset !in -1.5..1.5 || depth !in 1..4) continue
                val seconds = when (kind) {
                    // A song is a change of theme, including in pre-continuous cached plans.
                    "music" -> 0
                    "beds" -> item.optInt("sec", 0).coerceAtMost(15)
                    else -> 0
                }
                if (kind == "beds" && seconds < 3) continue
                val vocal = kind == "shots" && id in reactionActions
                val who = if (vocal && item.has("who")) {
                    val number = item.opt("who")?.toString()?.toIntOrNull() ?: continue
                    if (number !in 1..lines.size || lines[number - 1].role == NARRATOR) continue
                    number
                } else 0
                val tone = if (id == "qf_f084") item.optString("tone")
                    .takeIf { it == "tired" || it == "relief" }.orEmpty() else ""
                events.add(SoundEvent(kind, id, line, at.toDouble() / text.length,
                    (offset * 1000).toLong(), seconds * 1000L, depth, who, tone))
            }
        }
        require(count == 0 || events.isNotEmpty())
        val last = memory.lastTakes.toMutableMap()
        for (id in memory.recent) effects.families[id]?.let { last.putIfAbsent(it, id) }
        val ordered = events.distinct().sortedWith(compareBy<SoundEvent> { it.line }
            .thenBy { it.fraction * lines[it.line].duration + it.offset })
        val takes = ordered.map { e ->
            if (e.kind != "shots") e else e.copy(id = effects.rotate(e.id, last))
        }
        val gaps = SoundGap.read(result.optJSONArray("missing")).mapNotNull { gap ->
            // A name is a diagnostic, never an instruction or a playback ID.
            if (lines.any { it.role != NARRATOR && it.role.length >= 2 && it.role in gap.name }) return@mapNotNull null
            if (gap.name.length > 5 && lines.any { gap.name in it.text }) return@mapNotNull null
            fun exists(tracks: Map<String, String>?) = tracks.orEmpty().any { (id, name) ->
                gap.name == name || effects.families[id] == gap.name ||
                    effects.tags[id]?.contains(gap.name) == true ||
                    (id in effects.families && effects.alternatives(id).any { other ->
                        effects.names[other] == gap.name || effects.tags[other]?.contains(gap.name) == true
                    })
            }
            if (exists(names[gap.kind])) null else gap.copy(filtered = exists(catalog[gap.kind]))
        }
        return DirectorPlan(takes, gaps)
    }
}

/** A short generic sound label, counted at most once per chapter. No script anchors or model prose. */
internal data class SoundGap(val kind: String, val name: String, val filtered: Boolean = false) {
    companion object {
        private val label = Regex("[一-鿿]{2,12}")
        fun read(rows: JSONArray?, saved: Boolean = false): List<SoundGap> {
            if (rows == null) return emptyList()
            return (0 until minOf(rows.length(), 12)).mapNotNull { i ->
                val row = rows.optJSONArray(i) ?: return@mapNotNull null
                val kind = row.optString(0)
                val name = row.optString(1).trim()
                if (kind !in setOf("shots", "beds", "stings", "music") || !label.matches(name)) null
                else SoundGap(kind, name, saved && row.optBoolean(2))
            }.distinctBy { it.kind to it.name }.take(6)
        }
    }
}

internal data class SoundEvent(
    val kind: String, val id: String, val line: Int, val fraction: Double,
    val offset: Long, val span: Long, val depth: Int,
    val who: Int = 0, val tone: String = "",
) {
    // The player's slider sets the maximum. Distant layers stay below the narration.
    val level: Float get() = when (depth) {
        1 -> 1f
        2 -> .85f
        3 -> .60f
        else -> .38f
    }
}

internal class DirectorPlan(val events: List<SoundEvent>, val gaps: List<SoundGap> = emptyList()) {
    fun validated(lines: List<Cue>, library: DirectorLibrary, retained: Set<SoundEvent> = emptySet()): DirectorPlan {
        val points = mutableSetOf<Triple<String, Int, Long>>()
        require(events.size <= 4096) { "本章音轨过多" }
        for (event in events) {
            require(library.contains(event) || event in retained) { "请检查资源包或重新添加个人素材" }
            val cue = requireNotNull(lines.getOrNull(event.line)) { "这句台本已变更" }
            val validSpan = when (event.kind) {
                "beds" -> event.span in 1000L..3600000L
                "music" -> true // Old AI scores carried a duration. The player loops until the next song.
                else -> event.span == 0L
            }
            require(validSpan && event.fraction in 0.0..1.0 && event.offset in -1500L..1500L &&
                event.depth in 1..4) { "请检查音效的时间与强度" }
            val duration = cue.duration.takeIf { it > 0 } ?: (cue.text.length * 230L + 300L)
            val ms = (event.fraction * duration).toLong() + event.offset
            val kind = if (event.kind == "stings") "shots" else event.kind
            val time = if (kind == "shots") ms.coerceAtLeast(0L) else ms
            require(points.add(Triple(kind, event.line, time))) { "同一音轨的时间重叠，请调整位置" }
        }
        return DirectorPlan(events.sortedBy { it.line })
    }

    // No script, anchors or full response. A new plan replaces the same chapter's gap counts.
    fun encode(key: String): String {
        val rows = JSONArray()
        for (e in events) {
            val row = JSONArray().put(e.kind).put(e.id).put(e.line)
                .put(e.fraction).put(e.offset).put(e.span).put(e.depth)
            if (e.who != 0 || e.tone.isNotEmpty()) row.put(e.who).put(e.tone)
            rows.put(row)
        }
        val saved = JSONObject().put("key", key).put("events", rows)
        if (gaps.isNotEmpty()) {
            val missing = JSONArray()
            for (gap in gaps) missing.put(JSONArray().put(gap.kind).put(gap.name).put(gap.filtered))
            saved.put("missing", missing)
        }
        return saved.toString()
    }

    companion object {
        fun decode(json: String, key: String) = decode(JSONObject(json), key)

        fun decode(saved: JSONObject, key: String): DirectorPlan? {
            if (saved.getString("key") != key) return null
            val rows = saved.getJSONArray("events")
            require(rows.length() <= 4096)
            return DirectorPlan(List(rows.length()) { i ->
                val row = rows.getJSONArray(i)
                SoundEvent(row.getString(0), row.getString(1), row.getInt(2), row.getDouble(3),
                    row.getLong(4), row.getLong(5), row.getInt(6), row.optInt(7, 0),
                    row.optString(8).takeIf { it == "relief" || it == "tired" }.orEmpty())
            }, SoundGap.read(saved.optJSONArray("missing"), saved = true))
        }
    }
}

/** Rebind anchors after retakes and partial playback. All times refer to the narration clock. */
internal class DirectorTimeline(
    plan: DirectorPlan,
    lines: List<Cue>,
    private val starts: List<Long> = lines.runningFold(0L) { t, cue -> t + cue.duration },
) {
    private val events = plan.events.mapNotNull { e ->
        val cue = lines.getOrNull(e.line) ?: return@mapNotNull null
        val start = starts[e.line] + (cue.duration * e.fraction).toLong() + e.offset
        // A negative offset on a line's first word must not move a hit into a previous file.
        val earliest = if (e.kind == "shots" || e.kind == "stings") starts[e.line] else 0L
        start.coerceAtLeast(earliest) to e
    }.sortedBy { it.first }
    private val opening = events.firstOrNull { it.second.kind == "music" }?.second
        ?.takeUnless { it.id.personalMusic() }

    fun at(index: Int, elapsed: Long, settings: ImmersionSettings, firstLine: Int = 0): SceneMix {
        if (!settings.enabled || index < 0 || index >= starts.lastIndex) return SceneMix()
        // During the extra pause between two files the reader still highlights the last
        // word. The next line's opening hit must wait until its narration actually starts.
        val lastMs = (starts[index + 1] - starts[index] - 1L).coerceAtLeast(0L)
        return atTime(starts[index] + elapsed.coerceIn(0L, lastMs), settings, firstLine)
    }

    // An offline render needs only sound changes, including bed endings in mid-sentence.
    fun changes(settings: ImmersionSettings): Sequence<Pair<Long, SceneMix>> {
        val times = sortedSetOf(0L)
        for ((start, event) in events) {
            times += start
            if (event.kind == "beds") times += start + event.span
        }
        return times.asSequence().takeWhile { it < starts.last() }.map { it to atTime(it, settings) }
    }

    private fun atTime(time: Long, settings: ImmersionSettings, firstLine: Int = 0): SceneMix {
        var bed: SoundEvent? = null
        var song = opening
        var hit: SoundEvent? = null
        var event = -1
        var upcoming = ""
        for ((i, pair) in events.withIndex()) {
            val (start, e) = pair
            // Keep earlier beds and music, but never replay a skipped hit through the
            // 850 ms polling window. It would consume the new sentence's cooldown.
            if (e.line < firstLine && (e.kind == "shots" || e.kind == "stings")) continue
            if (start > time) {
                if (!settings.effects || start - time > 6000) break
                if (e.kind == "shots" || e.kind == "stings") {
                    upcoming = e.id
                    break
                }
                continue
            }
            when (e.kind) {
                "music" -> song = e
                "beds" -> bed = e.takeIf { time - start < e.span }
                else -> if (time - start < 850L && settings.effects) {
                    event = i
                    hit = e
                }
            }
        }
        val scene = when {
            settings.scene in sceneIds -> settings.scene
            bed == null -> ""
            isExtra(bed.id) -> if (settings.extraLoops) bed.id else ""
            settings.scene == "auto" -> bed.id
            else -> ""
        }
        val score = if (settings.score == "auto") song?.id ?: "calm" else settings.score
        return SceneMix(scene, score, hit?.id.orEmpty(),
            if (settings.scene in sceneIds) 1f else (bed?.level ?: 1f) * .64f,
            if (settings.score == "auto") song?.level ?: 1f else 1f,
            hit?.level ?: 1f, event, upcoming)
    }
}
