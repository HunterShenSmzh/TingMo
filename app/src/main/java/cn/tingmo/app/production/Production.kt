package cn.tingmo.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase

// A resumed reviewed job may fill missing voices but must never rewrite the script or translation.
internal const val REVIEWED_AUDIO = 3
// Store this in production_jobs.mode so resuming after an interruption never enables analysis.
internal const val DIRECT_TEXT = 4

// Recheck the selected route after starting the foreground service. A stale
// confirmation must not send a book or a provider-specific voice to a new model.
internal fun Options.productionRoute(): String {
    val speech = when {
        usesHub -> listOf(hub.address, hub.modelId, hub.instance, hub.reference, hub.speaker)
        usesCustom -> listOf(tts.scope, tts.template, tts.voice)
        usesFish -> listOf("fish", fish.model.id, narratorRef.ifBlank { fish.voice }, fish.design.toString())
        else -> listOf("moss", template)
    }
    val text = if (textApi == TextApi.DEEPSEEK) model else chat.access.url + "|" + chat.model
    val source = if (importsSamples || autoHubReference || usesCustom && tts.requiresAudio) samples.sourceKey(this) else ""
    return (speech + listOf(textApi.name, text, source)).joinToString("\u0000").digest()
}

// Each queue owns one allowance. Outstanding reservations count even when requests run in parallel.
class Allowance(
    val cap: Double,
    initial: Double = 0.0,
    private val persist: (Double) -> Unit = {},
) {
    @Volatile
    var total = initial
        private set

    init {
        require(cap.isFinite() && cap >= 0 && initial.isFinite() && initial >= 0)
    }

    @Synchronized
    fun reserve(cost: Double): Double {
        require(cost.isFinite() && cost >= 0)
        check(cap == 0.0 || total + cost <= cap + 1e-9) {
            "本次预算 ${cap.yuan()} 不足。已用及预留 ${total.yuan()}，下一次请求需预留 ${cost.yuan()}。已保存进度"
        }
        val next = total + cost
        persist(next)
        total = next
        return cost
    }

    @Synchronized
    fun settle(held: Double, actual: Double) {
        require(held >= 0 && actual.isFinite() && actual >= 0)
        val next = (total - held).coerceAtLeast(0.0) + actual
        persist(next)
        total = next
    }
}

data class Production(val ahead: Int = 0, val cap: Double = 0.0, val voice: String = "", val textOnly: Boolean = false) {
    // One explicit request only. Never turn a later multi-role job into a solo recording.
    internal fun directText(cfg: Options) = copy(
        voice = if (cfg.externalVoice) "@hub" else voice.ifBlank { "@hub" },
        ahead = 0,
        textOnly = true,
    ).forPlayback(cfg)
    val solo
        get() = voice.isNotBlank()

    fun save(context: Context) {
        require(ahead in 0..5 && cap.isFinite() && cap in 0.0..10000.0 && (ahead == 0 || cap > 0))
        context
            .getSharedPreferences("production", 0)
            .edit()
            .putInt("ahead", ahead)
            .putString("cap", cap.toString())
            .putString("voice", voice)
            .apply()
    }

    fun expand(chapters: List<Chapter>, all: List<Chapter>): List<Chapter> {
        if (chapters.size != 1 || ahead == 0 || cap <= 0) return chapters
        val first = chapters.single()
        return chapters +
            all.filter {
                it.book == first.book &&
                    it.no > first.no &&
                    it.no <= first.no + ahead &&
                    !it.done &&
                    it.chars > 0
            }
    }

    companion object {
        fun read(ctx: Context) =
            ctx.getSharedPreferences("production", 0).let {
                Production(
                    it.getInt("ahead", 0).coerceIn(0, 5),
                    it.getString("cap", "")?.toDoubleOrNull() ?: 0.0,
                    it.getString("voice", "").orEmpty(),
                )
            }
    }
}

internal fun makeQueueTables(db: SQLiteDatabase) {
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS production_solo(ch INTEGER PRIMARY KEY REFERENCES chapters(id) ON DELETE CASCADE,voice TEXT NOT NULL,plain INTEGER NOT NULL)"
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS production_jobs(
          ch INTEGER REFERENCES chapters(id) ON DELETE CASCADE,ord INTEGER NOT NULL,
          mode INTEGER NOT NULL,only_cue INTEGER NOT NULL,run_order INTEGER NOT NULL DEFAULT -1,
          PRIMARY KEY(ch,mode,only_cue))"""
    )
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS playlist(ch INTEGER PRIMARY KEY REFERENCES chapters(id) ON DELETE CASCADE,ord INTEGER NOT NULL)"
    )
}

internal fun Library.soloInfo(ch: Long) =
    readableDatabase
        .rawQuery("SELECT voice,plain FROM production_solo WHERE ch=?", arrayOf(ch.toString()))
        .use {
            if (it.moveToFirst()) it.getString(0) to (it.getInt(1) > 0) else null
        }

internal fun Library.ensureVoice(snapshot: Chapter, cfg: Options, plain: Boolean) {
    val c = checkNotNull(chapter(snapshot.id)) { "章节已不存在" }
    val old = soloInfo(c.id)
    check(c.ready == 0 || c.sameEngine(cfg)) { "本章已使用 ${c.engineLabel}，请切回原模型或在台本页清除本章音频" }
    if (!c.sameEngine(cfg)) {
        writableDatabase.execSQL(
            "UPDATE chapters SET breeze=?,hub_model=? WHERE id=?",
            arrayOf<Any>(if (cfg.usesHub) 1 else 0, cfg.voiceScope, c.id),
        )
    }
    if (old?.first == cfg.singleVoice || old == null && cfg.singleVoice.isBlank()) return
    check(c.ready == 0 && (old?.second != true || cfg.singleVoice.isNotBlank())) {
        "本章已有其他模式的台本或缓存，请沿用原模式，或在章节页重置后制作"
    }
    if (cfg.singleVoice.isNotBlank()) {
        writableDatabase.execSQL(
            "INSERT OR REPLACE INTO production_solo VALUES(?,?,?)",
            arrayOf<Any>(c.id, cfg.singleVoice, if (plain || old?.second == true) 1 else 0),
        )
    } else writableDatabase.delete("production_solo", "ch=?", arrayOf(c.id.toString()))
}

internal fun upgradeJobs(db: SQLiteDatabase) {
    db.rawQuery("SELECT * FROM production_jobs LIMIT 0", null).use {
        if (it.getColumnIndex("run_order") >= 0) return
    }
    db.execSQL("ALTER TABLE production_jobs RENAME TO jobs_v15")
    makeQueueTables(db)
    db.execSQL(
        "INSERT INTO production_jobs(ch,ord,mode,only_cue) SELECT ch,ord,mode,only_cue FROM jobs_v15"
    )
    db.execSQL("DROP TABLE jobs_v15")
}

internal data class Waiting(val ids: List<Long>, val mode: Int, val cue: Int, val book: Long = 0)

internal fun Library.jobGroups(): List<Waiting> =
    readableDatabase
        .rawQuery(
            "SELECT ch,mode,only_cue,book FROM production_jobs JOIN chapters ON ch=id ORDER BY ord,ch,mode",
            null,
        )
        .use {
            val groups = linkedMapOf<Triple<Long, Int, Int>, MutableList<Long>>()
            while (it.moveToNext()) {
                val key = Triple(it.getLong(3), it.getInt(1), it.getInt(2))
                groups.getOrPut(key) { mutableListOf() }.add(it.getLong(0))
            }
            groups.map { (key, ids) -> Waiting(ids, key.second, key.third, key.first) }
        }

internal fun Library.jobs(): Waiting = jobGroups().firstOrNull() ?: Waiting(emptyList(), 2, 0)

internal fun Library.playlist(book: Long) =
    readableDatabase
        .rawQuery(
            "SELECT ch FROM playlist JOIN chapters c ON c.id=ch WHERE c.book=? ORDER BY ord",
            arrayOf(book.toString()),
        )
        .use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0)) }
        }

internal fun Library.playlist(book: Long, list: List<Long>) {
    val db = writableDatabase
    db.beginTransaction()
    try {
        val available = chapters(book).filter { it.done }.map { it.id }.toSet()
        require(available.containsAll(list))
        db.execSQL(
            "DELETE FROM playlist WHERE ch IN (SELECT id FROM chapters WHERE book=?)",
            arrayOf<Any>(book),
        )
        list.distinct().forEachIndexed { i, id ->
            db.execSQL("INSERT INTO playlist VALUES(?,?)", arrayOf<Any>(id, i))
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
    changed()
}

internal fun Library.nextPlayable(now: Chapter): Chapter? {
    val entries = playlist(now.book)
    val chapters = chapters(now.book)
    val i = entries.indexOf(now.id)
    if (i < 0) {
        if (now.no == chapters.lastOrNull()?.no) return volumeEdge(now.book, 1)?.takeIf { it.done }
        return chapters.firstOrNull { it.no == now.no + 1 && (it.done || it.makingAudio) }
    }
    val ready = chapters.filter { it.done }.associateBy { it.id }
    return entries.drop(i + 1).firstNotNullOfOrNull { ready[it] }
}
