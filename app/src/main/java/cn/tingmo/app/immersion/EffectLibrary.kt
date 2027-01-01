package cn.tingmo.app

/** The extension index and the matching vocabulary live in the optional download. */
internal const val EFFECT_INDEX = "effects.tsv"
internal const val EXPANDED_EFFECT_DIGEST =
    "b35fbf83b913fcfac58c22b93c8937fd23d275f19b91e4904318d13ef47f3927"
internal const val CURATED_EFFECT_DIGEST = "340c44bf2fcde2375e8b5fd1c205a374da65d4c6854985dbea75f63dca4fac7e"
internal const val V6_EFFECT_DIGEST = "03623fab681c496390ff60a769af602eeaba54f73a2a8220cf9298dbc45f706e"
internal const val PREVIEW_EFFECT_DIGEST = "6b346d2d5b21732350ed365c5b8f85520959c8dd7cd82e3d8c8797c9e537ec88"
internal const val PRE_REVIEW_EFFECT_DIGEST = "40fd6b4b8c0d2879fa64775a07c965c387378b2832d791556a3e2a78c0d0e3e3"
internal const val REVIEWED_EFFECT_DIGEST = "1d07e3b09285ba9ad4f7e12fed9a0e6c26877703a089e480fa93cf012874a801"
internal const val EFFECT_DIGEST = "37fc7ea6c47f954b9a81f3fa5952a245ba357d8e65fdbec56f56654424694639"
internal const val STING_EFFECT_DIGEST =
    "5a0399c196ecb1d4d19cef06818d53776aa9990d67a1bd5ae81b14784cc48a40"
internal const val STEREO_EFFECT_DIGEST =
    "18c67b9e9863c52165af2027d63a5a17155c78149b84822ff91bfa801ce75391"
internal const val LEGACY_EFFECT_DIGEST =
    "6ee54a640fcd9a52bfe42d768edd75d993918854d52f6b48baec397101133c3b"
internal val effectId = Regex("(?:wx|md|sf|nt|dx|sx|rx|ax|mx|nx|ux|lx|bd|em|fy|wd|q[cfbwhgvt])_[a-z0-9_]{1,48}")

internal fun isExtra(id: String) = effectId.matches(id)

internal class EffectLibrary
private constructor(
    val names: Map<String, String>,
    val hashes: Map<String, String>,
    private val phrases: Map<Char, List<Pair<String, String>>>,
    val loops: Set<String>,
    val stings: Set<String> = emptySet(),
    val tags: Map<String, List<String>> = emptyMap(),
    val categories: Map<String, String> = emptyMap(),
    val durations: Map<String, Int> = emptyMap(), // Milliseconds, available from v4.
    val descriptions: Map<String, String> = emptyMap(),
    val families: Map<String, String> = emptyMap(),
) {
    // Only interchangeable recordings share a family. Different surfaces and intensities
    // stay separate even if their names contain the same verb.
    private val variants = families.keys.groupBy { families.getValue(it) }
    // Expose voice-specific recordings in the manual picker only. The director selects an action.
    val automaticNames = names.filterKeys { !reactionTake.matches(it) } +
        reactionLabels.filterKeys { it in tags && it !in names }
    val hasReactions = names.keys.any(reactionTake::matches)

    fun reaction(group: String, previous: MutableMap<String, String>): String? {
        val first = variants[group]?.firstOrNull() ?: return null
        return rotate(first, previous)
    }

    fun alternatives(id: String): List<String> = variants[families[id]] ?: listOf(id)

    /** One counter per gesture. Resolve before playback so seeking repeats exactly the same take. */
    fun rotate(id: String, previous: MutableMap<String, String>): String {
        val group = families[id] ?: return id
        val takes = variants.getValue(group)
        val last = previous[group]
        val next = if (last == null) id else takes[(takes.indexOf(last) + 1) % takes.size]
        previous[group] = next
        return next
    }

    // Prefer a concrete long phrase to a common verb at the same position.
    fun match(text: String, loop: Boolean): String? {
        for (i in text.indices) {
            val words = phrases[text[i]] ?: continue
            for ((phrase, id) in words) {
                if ((id in loops) == loop && text.startsWith(phrase, i)) return id
            }
        }
        return null
    }

    companion object {
        val Empty = EffectLibrary(emptyMap(), emptyMap(), emptyMap(), emptySet())

        fun parse(text: String): EffectLibrary {
            val names = linkedMapOf<String, String>()
            val hashes = mutableMapOf<String, String>()
            val loops = mutableSetOf<String>()
            val stings = mutableSetOf<String>()
            val words = mutableMapOf<String, String>()
            val tags = mutableMapOf<String, List<String>>()
            val categories = mutableMapOf<String, String>()
            val durations = mutableMapOf<String, Int>()
            val descriptions = mutableMapOf<String, String>()
            val families = mutableMapOf<String, String>()
            val sha = Regex("[0-9a-f]{64}")
            for (line in text.lineSequence().filter { it.isNotEmpty() }) {
                val columns = line.split('\t')
                require(columns.size == 5 || columns.size == 7 || columns.size == 9)
                val (id, hash, kind, name, phrases) = columns
                require(isExtra(id) && id !in names && name.length in 1..32 && sha.matches(hash))
                require(kind == "shot" || kind == "loop" || kind == "sting")
                if (columns.size >= 7) {
                    val ms = columns[6].toInt()
                    require(columns[5].length in 1..32 && ms in 1..120000)
                    categories[id] = columns[5]
                    durations[id] = ms
                }
                if (columns.size == 9) {
                    val description = columns[7]
                    val group = columns[8]
                    require(description.length in 1..48 && '|' !in description)
                    descriptions[id] = description
                    if (group.isNotEmpty()) {
                        require(kind == "shot" && group.length <= 24 && '|' !in group)
                        families[id] = group
                    }
                }
                if (kind == "sting") stings.add(id)
                if (kind == "loop") loops.add(id)
                names[id] = name
                hashes[id] = hash
                if (reactionTake.matches(id)) {
                    require(kind == "shot" && phrases.isEmpty() && families[id] == id.substringBeforeLast('_'))
                }
                val terms = if (phrases.isEmpty() && id in families) emptyList() else phrases.split('|')
                tags[id] = terms
                for (tag in terms) {
                    require(tag.length in 2..64 && tag !in words)
                    words[tag] = id
                }
            }
            require(names.size in 1..2400)
            // A cast-specific take can outlive the generic recording. Keep the verb in
            // the automatic vocabulary, without a file, picker entry or generic fallback.
            for ((id, terms) in reactionTerms) {
                if (id in names) continue
                val prefix = "qv_" + reactionActions.getValue(id) + "_"
                if (names.keys.none { it.startsWith(prefix) && reactionTake.matches(it) }) continue
                tags[id] = terms.filter { words.putIfAbsent(it, id) == null }
            }
            require(families.keys.groupBy { families.getValue(it) }.values.all { group ->
                if (group.any(reactionTake::matches)) group.all(reactionTake::matches)
                else group.any { !tags[it].isNullOrEmpty() }
            })
            return EffectLibrary(
                names,
                hashes,
                words.toList().sortedByDescending { it.first.length }.groupBy { it.first.first() },
                loops,
                stings,
                tags,
                categories,
                durations,
                descriptions,
                families,
            )
        }
    }
}
