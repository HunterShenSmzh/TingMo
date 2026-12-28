package cn.tingmo.app

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONObject

internal const val ALL_AHEAD = 6

internal data class ListeningPlan(
    val advance: Boolean = true,
    val generate: Boolean = false,
    val ahead: Int = 2,
    val volumes: Boolean = true,
    val series: Boolean = false,
    val cap: Double = 0.0,
    val spent: Double = 0.0,
) {
    val enabled get() = advance && generate
    val across get() = enabled && volumes && series
}

// Never export a permission to spend to another device. A restored row ID alone is not an identity.
internal class ListeningPlans(context: Context, private val db: Library) {
    private val prefs = context.getSharedPreferences("continuous", Context.MODE_PRIVATE)

    private fun bookKey(book: Long): String =
        db.readableDatabase.rawQuery("SELECT identity FROM books WHERE id=?", arrayOf("$book")).use {
            check(it.moveToFirst()) { "书籍已移除" }
            "book.$book." + it.getString(0).digest()
        }

    private fun owner(book: Long): String {
        val sid = db.seriesId(book)
        if (sid != null) {
            val saved = prefs.getString("series.$sid", null)
            if (saved != null) {
                val origin = saved.split('.').getOrNull(1)?.toLongOrNull()
                if (origin != null && db.seriesId(origin) == sid && bookKey(origin) == saved)
                    return saved
            }
        }
        return bookKey(book)
    }

    fun read(book: Long): ListeningPlan {
        val key = owner(book)
        val json = prefs.getString(key, null)?.let { JSONObject(it) } ?: return ListeningPlan()
        val sid = db.seriesId(book)
        return ListeningPlan(
            json.optBoolean("advance", true),
            json.optBoolean("generate"),
            json.optInt("ahead", 2).coerceIn(1, ALL_AHEAD),
            json.optBoolean("volumes", true),
            sid != null && prefs.getString("series.$sid", null) == key,
            json.optDouble("cap", 0.0),
            spent(key),
        )
    }

    private fun spent(key: String) =
        Double.fromBits(prefs.getLong("$key.used", 0)).coerceAtLeast(0.0)

    fun save(book: Long, plan: ListeningPlan, reset: Boolean = false) {
        require(plan.ahead in 1..ALL_AHEAD && plan.cap in 0.0..10000.0)
        val sid = db.seriesId(book)
        val old = owner(book)
        val key = if (plan.across) old else bookKey(book)
        val json = JSONObject()
            .put("advance", plan.advance)
            .put("generate", plan.enabled)
            .put("ahead", plan.ahead)
            .put("volumes", plan.volumes)
            .put("cap", plan.cap)
        prefs.edit(commit = true) {
            if (sid != null) {
                if (plan.across) putString("series.$sid", key) else remove("series.$sid")
            }
            putString(key, json.toString())
            if (reset) remove("$key.used")
            else if (old != key) {
                // Leaving a series from a later volume must not silently reset
                // the cumulative ceiling shown on the settings screen.
                putLong("$key.used", maxOf(spent(old), spent(key)).toBits())
            }
        }
        db.changed()
    }

    fun allowance(book: Long, target: Long = book): Allowance {
        val key = owner(book)
        val plan = read(book)
        check(plan.enabled && (book == target || plan.across && owner(target) == key)) {
            "本卷不在自动合成范围内，请检查连续收听设置"
        }
        var last = plan.spent
        return Allowance(plan.cap, plan.spent) { value ->
            // Reserve on the synthesis worker before the network call, including after process death.
            check(last == spent(key) && owner(book) == key && read(book) == plan.copy(spent = last) &&
                (book == target || owner(target) == key)) {
                "自动合成设置或用量已变化，请重新开始收听"
            }
            check(prefs.edit().putLong("$key.used", value.toBits()).commit()) { "无法保存自动合成用量" }
            last = value
        }
    }
}

internal data class NextChapters(
    val list: List<Chapter>,
    val custom: Boolean = false,
    val nextVolume: Boolean = false,
)

// Explicit playlists contain only completed chapters and never imply permission to make others.
internal fun Library.following(ch: Chapter, plan: ListeningPlan, delta: Int = 1): NextChapters {
    val queue = playlist(ch.book)
    val pos = queue.indexOf(ch.id)
    val all = chapters(ch.book)
    if (pos >= 0) {
        val ready = all.filter { it.done }.associateBy { it.id }
        val ids = if (delta > 0) queue.drop(pos + 1) else queue.take(pos).asReversed()
        return NextChapters(ids.mapNotNull(ready::get), custom = true)
    }
    val rest = if (delta > 0) all.filter { it.no > ch.no } else all.filter { it.no < ch.no }.asReversed()
    val skip = skipExtras(ch.book)
    val playable = rest.automaticScope(skip).filter { it.chars > 0 || it.done }
    if (playable.isNotEmpty() || !plan.volumes) return NextChapters(playable)
    val series = seriesFor(ch.book) ?: return NextChapters(emptyList())
    val order = if (delta > 0) series.books else series.books.asReversed()
    for (other in order.drop(order.indexOf(ch.book) + 1)) {
        val volumes = chapters(other).automaticScope(skip).filter { it.chars > 0 || it.done }
        if (volumes.isNotEmpty())
            return NextChapters(if (delta > 0) volumes else volumes.asReversed(), nextVolume = true)
    }
    return NextChapters(emptyList())
}

internal data class AutoCursor(val chapter: Long, val first: Int = 1, val limit: Int = Int.MAX_VALUE)
internal data class AutoTarget(val chapter: Chapter, val first: Int)

// Only look as far ahead as requested. A cached chapter counts towards the window.
internal fun Library.bufferTarget(cursor: AutoCursor, plan: ListeningPlan): AutoTarget? {
    if (!plan.enabled) return null
    val current = chapter(cursor.chapter) ?: return null
    if (!current.done && current.chars > 0) {
        val from = cursor.first.coerceAtLeast(1)
        if (from == 1 || !current.scripted || lines(current.id).drop(from-1).any { !hasClip(it) })
            return AutoTarget(current, from)
    }
    val queue = playlist(current.book).toSet()
    if (current.id in queue) return null
    var left = minOf(cursor.limit, if (plan.ahead == ALL_AHEAD) Int.MAX_VALUE else plan.ahead)
    if (left <= 0) return null
    val series = if (plan.across) seriesFor(current.book) else null
    val books = series?.books?.dropWhile { it != current.book } ?: listOf(current.book)
    val skip = skipExtras(current.book)
    for (id in books) {
        val order = if (id == current.book) queue else playlist(id).toSet()
        for (ch in chapters(id).automaticScope(skip)) {
            if (id == current.book && ch.no <= current.no || ch.chars <= 0 && !ch.done) continue
            if (left-- <= 0) return null
            if (!ch.done) return AutoTarget(ch, 1)
            if (ch.id in order) return null
        }
    }
    return null
}

internal fun SharedPreferences.chapterButtons() = getBoolean("chapterButtons", false)
internal fun SharedPreferences.rewindSeconds() = getInt("resumeRewind", 0).coerceIn(0, 15)
internal fun sleepGain(remaining: Long, enabled: Boolean) =
    if (!enabled) 1f else (remaining / 10000f).coerceIn(.03f, 1f)
