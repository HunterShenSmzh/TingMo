package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import android.os.Bundle

// Local undo slot. A portable backup contains the current script and its accepted audio only.
internal fun createCueHistory(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS cue_history(
        ch INTEGER NOT NULL,num INTEGER NOT NULL,role TEXT,mood INTEGER,pause INTEGER,lang TEXT,
        clip TEXT NOT NULL,duration INTEGER,size INTEGER,speech TEXT,hints TEXT,
        target TEXT,words TEXT,fingerprint TEXT,prior_voice TEXT NOT NULL,
        model TEXT NOT NULL,language TEXT NOT NULL,solo TEXT NOT NULL,plain INTEGER NOT NULL,
        PRIMARY KEY(ch,num),FOREIGN KEY(ch,num) REFERENCES lines(ch,num) ON DELETE CASCADE)"""
    )
}

internal fun SQLiteDatabase.rememberRecording(ch: Long, id: Int) {
    execSQL(
        """INSERT OR REPLACE INTO cue_history
        SELECT l.ch,l.num,l.role,l.mood,l.pause,l.lang,l.clip,l.duration,l.size,l.speech,
        coalesce(m.hints,''),d.target,d.words,d.fingerprint,l.prior_voice,
        c.hub_model,coalesce(lang.mode,''),coalesce(s.voice,''),coalesce(s.plain,0) FROM lines l
        JOIN chapters c ON c.id=l.ch
        LEFT JOIN dub_chapters lang ON lang.ch=l.ch
        LEFT JOIN production_solo s ON s.ch=l.ch
        LEFT JOIN cue_meta m ON m.ch=l.ch AND m.num=l.num
        LEFT JOIN dub_lines d ON d.ch=l.ch AND d.num=l.num
        WHERE l.ch=? AND l.num=? AND l.clip!=''""",
        arrayOf<Any>(ch, id),
    )
}

internal fun SQLiteDatabase.clearHistory(ch: Long) {
    delete("cue_history", "ch=?", arrayOf(ch.toString()))
}

// A failed first render after changing settings can already have changed the empty
// chapter's engine and language. Undo must not mix those settings with an old clip.
internal fun Library.restoreRecordingMode(ch: Long, id: Int) {
    val db = writableDatabase
    check(db.inTransaction())
    val chapter = checkNotNull(chapter(ch))
    db.rawQuery(
            "SELECT model,language,solo,plain FROM cue_history WHERE ch=? AND num=?",
            arrayOf(ch.toString(), id.toString()),
        )
        .use {
            check(it.moveToFirst())
            val model = it.getString(0)
            val mode = it.getString(1)
            val voice = it.getString(2)
            if (
                chapter.hubModel == model &&
                    chapter.recordedLanguage.encode() == mode &&
                    soloInfo(ch)?.first.orEmpty() == voice
            )
                return
            check(chapter.ready == 0) { "本章已切换配音模式、引擎或语言，上版仅可试听" }
            val hub = if (model.isBlank() || customScopePattern.matches(model)) 0 else 1
            db.execSQL(
                "UPDATE chapters SET breeze=?,hub_model=? WHERE id=?",
                arrayOf<Any>(hub, model, ch),
            )
            db.execSQL("INSERT OR REPLACE INTO dub_chapters VALUES(?,?)", arrayOf<Any>(ch, mode))
            db.delete("production_solo", "ch=?", arrayOf(ch.toString()))
            if (voice.isNotBlank())
                db.execSQL(
                    "INSERT INTO production_solo VALUES(?,?,?)",
                    arrayOf<Any>(ch, voice, it.getInt(3)),
                )
        }
}

data class CueRevision(val before: Cue, val after: Cue) {
    init {
        require(before.id == after.id && before.text == after.text && before.start == after.start)
    }

    // Send only editable fields to the private service. Never modify the library to build a quote.
    internal fun bundle() =
        Bundle().apply {
            putString("source", before.toString().digest())
            putString("role", after.role)
            putString("speech", after.speech)
            putString("lang", after.lang)
            putInt("pause", after.pause)
            putInt("mood", after.mood)
            putString("hints", after.hints.encode())
        }

    companion object {
        internal fun read(original: Cue, args: Bundle): CueRevision {
            check(original.toString().digest() == args.getString("source")) { "台本已变化，请重新确认" }
            val role = checkNotNull(args.getString("role"))
            val speech = checkNotNull(args.getString("speech"))
            return CueRevision(
                original,
                original.copy(
                    role = role,
                    speech = speech,
                    lang = checkNotNull(args.getString("lang")),
                    pause = args.getInt("pause"),
                    mood = args.getInt("mood"),
                    hints = LineHints.read(checkNotNull(args.getString("hints"))),
                    dub =
                        original.dub?.takeIf { role == original.role && speech == original.speech },
                ),
            )
        }
    }
}
