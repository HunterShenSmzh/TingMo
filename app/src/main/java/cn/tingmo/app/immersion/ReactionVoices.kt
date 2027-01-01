package cn.tingmo.app

import org.json.JSONArray

/** Plans keep the action and an optional reference to a dialogue line, never a cast name.
 * Resolve on device so a corrected cast and an upgraded pack also apply to old chapters. */
internal val reactionActions = mapOf(
    "qg_x4" to "004", "qf_f015" to "015", "qf_f021" to "021", "qf_f022" to "022",
    "qf_f023" to "023", "qf_f024" to "024", "qf_f025" to "025", "qf_f031" to "031",
    "qf_f032" to "032", "qf_f033" to "033", "qf_f034" to "034", "qf_f035" to "035",
    "qf_f063" to "063", "qf_f084" to "084",
)

// Older effects include unrelated IDs such as qv_110.
internal val reactionTake = Regex("qv_[0-9]{3}_[mf][cjame]_[12]")
internal val reactionTerms = mapOf(
    "qf_f023" to listOf("深吸一口气", "深吸了一口气", "深深吸了口气", "深吸了口气", "深吸一口气息"),
    "qf_f024" to listOf("缓缓呼气", "缓缓吐出一口气", "长出一口气", "长长舒了口气", "松了一口气", "松了口气", "舒了一口气"),
    "qf_f033" to listOf("打了个喷嚏", "打了一个喷嚏", "憋了个喷嚏"),
    "qf_f034" to listOf("吸了吸鼻子", "抽了抽鼻子", "吸了下鼻子", "吸了吸鼻"),
    "qf_f035" to listOf("抽噎了两声", "哽咽了一下", "一声抽泣"),
)
internal val reactionLabels = mapOf(
    "qf_f023" to "深吸一口气", "qf_f024" to "缓缓呼气", "qf_f033" to "压住喷嚏",
    "qf_f034" to "吸鼻子", "qf_f035" to "哽咽气声",
)
private val ageCodes = mapOf("child" to "c", "juvenile" to "j", "adult" to "a", "middle" to "m", "elder" to "e")
private val tired = Regex("疲[惫倦劳乏]|精疲力[竭尽]|筋疲力尽|有气无力|累得|困倦|虚脱")
private val relieved = Regex("如释重负|松了?一?口气|放下心|卸下重担|释然|总算放心|舒了?一?口气")
private val notSubject = Regex("听见|听到|听着|看见|看着|看到|望着|目送|身旁的|身后的|面前的|背后的")
private val plural = Regex("一起|同时|一齐|齐声|两人|二人|众人|大家|他们|她们|分别|各自")
private val boundary = "，,。！？!?；;：:\n".toCharArray()
private val pronouns = setOf("我", "他", "她", "你", "我们", "他们", "她们")

internal class ReactionCast(load: () -> List<Actor>) {
    companion object { val Empty = ReactionCast { emptyList() } }

    private val byName by lazy {
        val names = mutableMapOf<String, Actor?>()
        for (actor in load()) {
            if (actor.name == NARRATOR) continue
            for (name in actor.aliases + actor.name) {
                if (name.isBlank() || name == NARRATOR || name in pronouns) continue
                // An alias shared by two roles cannot identify the performer.
                if (name !in names) names[name] = actor
                else if (names[name] != actor) names[name] = null
            }
        }
        names
    }

    private val candidates by lazy { byName.keys.sortedByDescending { it.length }.groupBy { it.first() } }

    private fun performer(prefix: String, reference: String?): Actor? {
        if (plural.containsMatchIn(prefix)) return null
        val hint = reference?.let { byName[it] ?: return null }
        val mentioned = mutableSetOf<Actor?>()
        var end = 0
        // Longest name wins when names overlap. Keep unknown profiles in the ambiguity check.
        for (i in prefix.indices) {
            if (i < end) continue
            val match = candidates[prefix[i]]?.firstOrNull { prefix.startsWith(it, i) } ?: continue
            mentioned += byName[match]
            end = i + match.length
        }
        if (mentioned.isEmpty()) {
            if (hint == null || ("她" in prefix && hint.gender != "female") ||
                ("他" in prefix && hint.gender != "male")) return null
            return hint
        }
        if (mentioned.size > 1) return hint?.takeIf { it in mentioned }
        val named = mentioned.single() ?: return null
        if (hint != null && hint != named) return null
        if (hint == null && (notSubject.containsMatchIn(prefix) ||
                prefix.substring(end).let { "她" in it || "他" in it || "我" in it })) return null
        return named
    }

    /** Null means silence. Never select the untyped sample on behalf of an unknown actor. */
    fun group(action: String, cue: Cue, fx: EffectLibrary, fraction: Double = 0.0,
              reference: String? = null, tone: String = ""): String? {
        val code = reactionActions[action] ?: return null
        if (!fx.hasReactions || cue.role != NARRATOR) return null
        val text = cue.text
        val anchor = kotlin.math.round(text.length * fraction).toInt().coerceIn(0, text.length)
        val terms = fx.tags[action].orEmpty()
        val pos = if (anchor > 0) anchor else terms.map { text.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: 0
        if (quotes.findAll(text).any { pos in it.range }) return null
        val start = text.lastIndexOfAny(boundary, pos - 1) + 1
        val stop = text.indexOfAny(boundary, pos).takeIf { it >= 0 } ?: text.length
        val clause = text.substring(start, stop)
        if (uncertainAction.containsMatchIn(clause) || hypothetical.containsMatchIn(clause) ||
            "无声" in clause || "忍住" in clause) return null
        val actor = performer(text.substring(start, pos), reference) ?: return null
        val sex = when (actor.gender) {
            "male" -> "m"
            "female" -> "f"
            else -> return null
        }
        val age = ageCodes[actor.age] ?: return null
        val number = when {
            code != "084" -> code
            tone == "relief" || relieved.containsMatchIn(clause) -> "024"
            tone == "tired" || tired.containsMatchIn(clause) -> "184"
            else -> code
        }
        return "qv_" + number + "_" + sex + age
    }

    fun resolve(plan: DirectorPlan, lines: List<Cue>, fx: EffectLibrary): DirectorPlan {
        if (plan.events.none { it.kind == "shots" && it.id in reactionActions }) return plan
        val previous = mutableMapOf<String, String>()
        val events = plan.events.mapNotNull { event ->
            if (event.kind != "shots" || event.id !in reactionActions) return@mapNotNull event
            val cue = lines.getOrNull(event.line) ?: return@mapNotNull null
            val who = if (event.who == 0) null else
                lines.getOrNull(event.who - 1)?.role?.takeIf { it != NARRATOR } ?: return@mapNotNull null
            val group = group(event.id, cue, fx, event.fraction, who, event.tone) ?: return@mapNotNull null
            val take = fx.reaction(group, previous) ?: return@mapNotNull null
            event.copy(id = take, who = 0, tone = "")
        }
        return DirectorPlan(events, plan.gaps)
    }
}

internal fun Library.reactionCast(book: Long) = ReactionCast {
    query("SELECT name,gender,age,aliases FROM roles WHERE book=?", book) {
        val names = JSONArray(getString(3))
        Actor(getString(0), getString(1), getString(2), aliases = List(names.length()) { names.getString(it) })
    }
}
