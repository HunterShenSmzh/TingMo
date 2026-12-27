package cn.tingmo.app

import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import androidx.core.database.sqlite.transaction

internal const val HISTORY_LIMIT = 30
internal val jumpChoices = listOf(5, 10, 15, 30, 60)

internal fun SharedPreferences.jumpSeconds(forward: Boolean) =
    getInt(if (forward) "forwardSeconds" else "backSeconds", 10).takeIf { it in jumpChoices } ?: 10

internal fun createListeningTables(db: SQLiteDatabase) {
    // A script reset invalidates both the saved jumps and the review flags.
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS listen_history(
        id INTEGER PRIMARY KEY, ch INTEGER NOT NULL, num INTEGER NOT NULL, ms INTEGER NOT NULL,
        FOREIGN KEY(ch,num) REFERENCES lines(ch,num) ON DELETE CASCADE)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS listen_ch ON listen_history(ch,num)")
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS cue_flags(
        ch INTEGER NOT NULL, num INTEGER NOT NULL, created INTEGER NOT NULL, PRIMARY KEY(ch,num),
        FOREIGN KEY(ch,num) REFERENCES lines(ch,num) ON DELETE CASCADE)"""
    )
}

internal data class ListeningPoint(
    val chapter: Long,
    val line: Int,
    val offset: Long,
    val title: String,
    val text: String,
)

// Record explicit jumps only. Media3 emits a transition on every sentence.
internal fun Library.rememberJump(s: Listening) {
    val offset = (s.time - s.starts[s.index]).coerceIn(0L, s.current.duration)
    writableDatabase.transaction {
        execSQL(
            """INSERT INTO listen_history(ch,num,ms) SELECT l.ch,l.num,?
            FROM lines l JOIN chapters c ON l.ch=c.id WHERE l.ch=? AND l.num=? AND c.book=?""",
            arrayOf<Any>(offset, s.ch.id, s.current.id, s.book.id),
        )
        execSQL(
            """DELETE FROM listen_history WHERE id IN (
            SELECT h.id FROM listen_history h JOIN chapters c ON c.id=h.ch
            WHERE c.book=? ORDER BY h.id DESC LIMIT -1 OFFSET $HISTORY_LIMIT)""",
            arrayOf<Any>(s.book.id),
        )
    }
}

internal fun Library.flagCue(ch: Long, line: Int, flagged: Boolean) {
    if (flagged)
        writableDatabase.execSQL(
            "INSERT OR IGNORE INTO cue_flags(ch,num,created) VALUES(?,?,?)",
            arrayOf<Any>(ch, line, System.currentTimeMillis()),
        )
    else
        writableDatabase.delete(
            "cue_flags",
            "ch=? AND num=?",
            arrayOf(ch.toString(), line.toString()),
        )
    changed()
}

internal fun Library.flaggedLines(chapter: Long): Set<Int> =
    readableDatabase
        .rawQuery("SELECT num FROM cue_flags WHERE ch=?", arrayOf(chapter.toString()))
        .use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getInt(0)) } }

internal fun Library.listeningPoints(book: Long, flags: Boolean): List<ListeningPoint> {
    val sql =
        if (flags) "SELECT ch,num,0 AS ms,created AS seq FROM cue_flags"
        else "SELECT ch,num,ms,id AS seq FROM listen_history"
    return readableDatabase
        .rawQuery(
            """SELECT p.ch,p.num,p.ms,c.title,substr(l.source,1,100)
        FROM ($sql) p JOIN chapters c ON p.ch=c.id JOIN lines l ON l.ch=p.ch AND l.num=p.num
        WHERE c.book=? ORDER BY p.seq DESC""",
            arrayOf(book.toString()),
        )
        .use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        ListeningPoint(
                            cursor.getLong(0),
                            cursor.getInt(1),
                            cursor.getLong(2),
                            cursor.getString(3),
                            cursor.getString(4),
                        )
                    )
                }
            }
        }
}
