package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import androidx.core.database.sqlite.transaction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun createProofTables(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS proofs(
        ch INTEGER NOT NULL,num INTEGER NOT NULL,stamp TEXT NOT NULL,PRIMARY KEY(ch,num),
        FOREIGN KEY(ch,num) REFERENCES lines(ch,num) ON DELETE CASCADE)"""
    )
    // A merged MP3/WAV hash alone cannot reveal whether a single line's pronunciation changed.
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS render_keys(
        ch INTEGER NOT NULL,num INTEGER NOT NULL,clip TEXT NOT NULL,stamp TEXT NOT NULL,
        PRIMARY KEY(ch,num),FOREIGN KEY(ch,num) REFERENCES lines(ch,num) ON DELETE CASCADE)"""
    )
}

private fun Library.needsTranslation(c: Chapter, lines: List<Cue>, rules: List<TextRule>) =
    c.listeningLanguage.enabled &&
        lines.any {
            !hasClip(it) &&
                !rules.silences(it) &&
                Translation.pending(it, c.listeningLanguage, rules) != null
        }

// Recheck both on opening the confirmation and at execution (including a recovered queue).
internal fun Library.checkReviewed(
    snapshot: Chapter,
    cfg: Options,
    people: List<Actor>? = null,
): List<Actor> {
    val c = checkNotNull(chapter(snapshot.id)) { "章节已移除" }
    val prefix = "第 ${c.no} 章"
    check(
        c.book == snapshot.book &&
            c.listeningLanguage == snapshot.listeningLanguage &&
            !c.languageConflict &&
            c.scripted
    ) {
        "${prefix}台本或语言有变化，请先完成分析"
    }
    val lines = lines(c.id)
    check(lines.size == c.total && lines.indices.all { lines[it].id == it + 1 }) {
        "${prefix}台本缺句，请先核对"
    }
    val rules = filters(c.book)
    check(!needsTranslation(c, lines, rules)) { "${prefix}译稿未完成，请先分析" }
    val solo = soloInfo(c.id)
    check(
        (solo?.second != true || cfg.singleVoice.isNotBlank()) &&
            (c.ready == 0 || c.sameEngine(cfg) && solo?.first.orEmpty() == cfg.singleVoice)
    ) {
        "${prefix}与当前配音模式不一致，请先核对设置"
    }
    if (cfg.singleVoice.isNotBlank()) return emptyList()
    val routing = roleRouting(c.book, cfg)
    val speakers =
        lines.filterNot { hasClip(it) || rules.silences(it, routing[it.role]) }.mapTo(hashSetOf()) { it.role }
    val missing =
        (people ?: cast(c.book)).filter {
            val reader = routing[it.name]
            it.name in speakers && it.binding(reader.externalVoice, reader.voiceScope).isBlank()
        }
    missing
            .firstOrNull { !routing[it.name].externalVoice && it.designPending }
            ?.let {
                error("$prefix · 「${it.name}」上次创建音色的结果不明，请先在声音工作室同步核对，避免重复创建。")
            }
    return missing.filter { routing[it.name].readerId == cfg.readerId }
}

internal data class ScriptPlace(val chapter: Long, val line: Int)

internal data class ProofItem(
    val place: ScriptPlace,
    val no: Int,
    val role: String,
    val text: String,
    val reason: String,
    val flagged: Boolean,
    val checked: Boolean,
    val stamp: String,
)

internal enum class ProofFilter(val label: String) {
    OPEN("待核对"),
    FLAG("随听标错"),
    PEOPLE("人物"),
    SOUND("表演与读音"),
    ALL("全部台词"),
    CHECKED("已核对"),
}

internal data class ProofList(
    val analyze: List<Long>,
    val total: Int,
    val open: Int,
    val flags: Int,
    val rows: List<ProofItem>,
    val matches: Int,
    val collisions: List<String>,
    val gaps: List<Long>,
)

internal const val PROOF_PAGE = 60

internal fun Library.acceptProof(item: ProofItem, checked: Boolean) {
    writableDatabase.transaction {
        val key = item.place
        if (checked) {
            execSQL(
                "INSERT OR REPLACE INTO proofs VALUES(?,?,?)",
                arrayOf<Any>(key.chapter, key.line, item.stamp),
            )
            if (item.flagged)
                delete(
                    "cue_flags",
                    "ch=? AND num=?",
                    arrayOf(key.chapter.toString(), key.line.toString()),
                )
        } else
            delete("proofs", "ch=? AND num=?", arrayOf(key.chapter.toString(), key.line.toString()))
    }
    changed()
}

private fun Library.accepted(chapter: Long) =
    readableDatabase
        .rawQuery("SELECT num,stamp FROM proofs WHERE ch=?", arrayOf(chapter.toString()))
        .use {
            buildMap { while (it.moveToNext()) put(it.getInt(0), it.getString(1)) }
        }

private fun overlappingNames(people: List<Actor>): List<String> {
    val names = linkedMapOf<String, MutableSet<String>>()
    people
        .filter { it.name != NARRATOR }
        .forEach { a ->
            (a.aliases + a.name)
                .filter { it.isNotBlank() }
                .forEach {
                    names.getOrPut(it) { linkedSetOf() }.add(a.name)
                }
        }
    return names.filterValues { it.size > 1 }.map { (k, v) -> "「$k」同时指向" + v.joinToString("、") }
}

private val opening = setOf('“', '「', '『', '‘', '"', '＂')
private val closing = setOf('”', '」', '』', '’', '"', '＂')

private fun Cue.concern(next: Cue?): String? {
    val quoted = text.firstOrNull() in opening
    if (quoted && next?.text?.firstOrNull() in opening && text.lastOrNull() !in closing)
        return "相邻引语可能切分不当"
    if (quoted && role == NARRATOR && text.any { it in "？！?!。" }) return "引语标为旁白，核对是否为对白"
    if (mood == 0 && (text.contains("！！") || text.contains("！？") || text.contains("?!")))
        return "强烈语气标为平静"
    if (mood == 2 && next?.text?.take(15)?.contains("低声") == true) return "语气与下文的低声提示可能不符"
    return null
}

internal fun ProofItem.key() = "${place.chapter}.${place.line}"

// One chapter at a time. Keep only a page of snippets, even for very long web novels.
internal suspend fun Library.proofList(
    book: Long,
    filter: ProofFilter = ProofFilter.OPEN,
    search: String = "",
    page: Int = 0,
): ProofList {
    val rules = filters(book)
    val cast = cast(book)
    val drafts = mutableListOf<Long>()
    val rows = mutableListOf<ProofItem>()
    val gaps = mutableListOf<Long>()
    val word = search.trim()
    var flags = 0
    var open = 0
    var count = 0
    var matches = 0
    for (ch in chapters(book)) {
        currentCoroutineContext().ensureActive()
        if (ch.chars == 0) continue
        val saved = if (ch.marked > 0) lines(ch.id) else emptyList()
        if (!ch.scripted || needsTranslation(ch, saved, rules)) drafts += ch.id
        if (saved.size != ch.marked || saved.indices.any { saved[it].id != it + 1 }) gaps += ch.id
        if (saved.isEmpty()) continue
        val marked = flaggedLines(ch.id)
        val reasons = CueReview.reasons(saved, cast)
        val accepted = accepted(ch.id)
        count += saved.size
        for ((i, cue) in saved.withIndex()) {
            val flagged = cue.id in marked
            val why = reasons[cue.id] ?: cue.concern(saved.getOrNull(i + 1)).orEmpty()
            val stamp = if (cue.id in accepted) proofStamp(cue, why) else ""
            val checked = !flagged && stamp.isNotEmpty() && accepted[cue.id] == stamp
            val unresolved = !checked && (flagged || why.isNotBlank())
            val sound = why.contains("语气") || why.contains("读音") || why.contains("时长")
            if (flagged) flags++
            if (unresolved) open++
            val include =
                when (filter) {
                    ProofFilter.OPEN -> unresolved
                    ProofFilter.FLAG -> flagged
                    ProofFilter.SOUND -> unresolved && sound
                    ProofFilter.PEOPLE ->
                        unresolved && why.isNotBlank() && !sound && !why.contains("切分")
                    ProofFilter.CHECKED -> checked
                    ProofFilter.ALL -> true
                }
            if (
                !include ||
                    word.isNotEmpty() &&
                        !cue.role.contains(word, true) &&
                        !cue.text.contains(word, true) &&
                        !cue.transcript.contains(word, true) &&
                        !ch.title.contains(word, true)
            )
                continue
            if (matches++ / PROOF_PAGE != page) continue
            val reason =
                listOfNotNull("随听标错".takeIf { flagged }, why.ifBlank { null }).joinToString(" · ")
            rows +=
                ProofItem(
                    ScriptPlace(ch.id, cue.id),
                    ch.no,
                    cue.role,
                    cue.text.take(140),
                    reason,
                    flagged,
                    checked,
                    stamp.ifBlank { proofStamp(cue, why) },
                )
        }
    }
    return ProofList(drafts, count, open, flags, rows, matches, overlappingNames(cast), gaps)
}

private fun proofStamp(cue: Cue, why: String) =
    (cue.copy(clip = "", duration = 0, size = 0).toString() + "|" + why).digest()
