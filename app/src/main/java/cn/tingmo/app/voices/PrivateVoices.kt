package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import java.io.File

// Cloud cache replacement must never reset a user's local name or bring a removed voice back.
internal fun createVoiceLabels(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS voice_labels(
        owner TEXT NOT NULL,id TEXT NOT NULL,label TEXT NOT NULL DEFAULT '',
        hidden INTEGER NOT NULL DEFAULT 0 CHECK(hidden IN (0,1)), PRIMARY KEY(owner,id))"""
    )
}

// Save the identity while the original binding is still available. Later recasting
// must not turn an older voice back into a prompt or a numeric ID.
internal fun backfillVoiceLabels(db: SQLiteDatabase) {
    for (table in listOf("roles", "series_people")) {
        db.execSQL(
            """INSERT OR IGNORE INTO voice_labels(owner,id,label)
            SELECT p.owner,p.id,substr(min(r.name),1,50) FROM personal_voices p
            JOIN $table r ON p.id=r.voice WHERE r.name!=''
            GROUP BY p.owner,p.id"""
        )
    }
}

internal fun SQLiteDatabase.updateVoiceLabel(
    owner: String,
    id: String,
    label: String?,
    hidden: Boolean?,
) {
    val key = arrayOf<Any>(owner, id)
    execSQL("INSERT OR IGNORE INTO voice_labels(owner,id) VALUES(?,?)", key)
    if (label != null)
        execSQL(
            "UPDATE voice_labels SET label=? WHERE owner=? AND id=?",
            arrayOf<Any>(label.trim().take(50), owner, id),
        )
    if (hidden != null)
        execSQL(
            "UPDATE voice_labels SET hidden=? WHERE owner=? AND id=?",
            arrayOf<Any>(if (hidden) 1 else 0, owner, id),
        )
}

internal fun SQLiteDatabase.cachePrivateVoice(owner: String, v: Voice, label: String) {
    require(v.personal && v.id.isNotBlank())
    execSQL(
        "INSERT OR REPLACE INTO personal_voices VALUES(?,?,?,?,?)",
        arrayOf<Any>(owner, v.id, label.ifBlank { v.name }, v.status, v.sample),
    )
    if (label.isNotBlank()) updateVoiceLabel(owner, v.id, label, null)
}

internal fun privateName(id: String, name: String): String {
    val raw = name.trim()
    return raw.takeUnless {
        it.isBlank() ||
            it == id ||
            it.all(Char::isDigit) ||
            it == "null" ||
            (it.startsWith("Generated Voice ") &&
                it.substringAfter("Generated Voice ").matches(Regex("[0-9a-fA-F-]{32,36}")))
    } ?: "私有音色 · ${id.takeLast(6)}"
}

internal fun SQLiteDatabase.privateVoices(owner: String): List<Voice> {
    val entries =
        rawQuery(
                """SELECT p.id,p.name,p.status,p.sample,coalesce(l.label,''),coalesce(l.hidden,0)
        FROM personal_voices p LEFT JOIN voice_labels l ON p.owner=l.owner AND p.id=l.id
        WHERE p.owner=? ORDER BY p.rowid DESC""",
                arrayOf(owner),
            )
            .use { c ->
                buildList {
                    while (c.moveToNext()) add(
                        Voice(
                            c.getString(0),
                            c.getString(1),
                            sample = c.getString(3),
                            personal = true,
                            status = c.getString(2),
                            hidden = c.getInt(5) != 0,
                        ) to c.getString(4)
                    )
                }
            }
    if (entries.isEmpty()) return emptyList()
    // Older entries can contain prompt fragments. Recover actor labels from
    // actual bindings, including roles that only remain in a series profile.
    val refs = mutableMapOf<String, MutableList<Pair<String, String>>>()
    rawQuery(
            """SELECT r.voice,r.name,coalesce(s.title,b.name)
          FROM roles r JOIN books b ON b.id=r.book
          LEFT JOIN series_books v ON v.book=b.id LEFT JOIN series s ON s.id=v.sid
          JOIN personal_voices p ON p.id=r.voice AND p.owner=?
        UNION
        SELECT a.voice,a.name,s.title FROM series_people a JOIN series s ON a.sid=s.id
          JOIN personal_voices p ON p.id=a.voice AND p.owner=?""",
            arrayOf(owner, owner),
        )
        .use { c ->
            while (c.moveToNext()) refs
                .getOrPut(c.getString(0)) { mutableListOf() }
                .add(c.getString(1) to c.getString(2))
        }
    return entries.map { (voice, label) ->
        val uses = refs[voice.id].orEmpty()
        val name = label.ifBlank { uses.firstOrNull()?.first ?: privateName(voice.id, voice.name) }
        voice.copy(
            name = name,
            uses = uses.map { (role, book) -> if (role == name) book else "$role · $book" },
        )
    }
}

internal fun Voice.privateDetail(): String {
    val state =
        when (status) {
            "ACTIVE" -> if (hidden) "已移除" else "私有"
            "PENDING",
            "PROCESSING" -> "处理中"
            "FAILED" -> "创建失败"
            "UNKNOWN" -> "状态待确认"
            else -> status
        }
    return if (uses.isEmpty()) state
    else "$state · " + uses.joinToString(" / ", limit = 2, truncated = "…")
}

internal fun Voice.matchesVoice(query: String): Boolean {
    val word = query.trim()
    return word.isEmpty() ||
        listOf(id, name, tags, detail).any { it.contains(word, true) } ||
        uses.any { it.contains(word, true) }
}

/**
 * A role can be rebound while its old recording is still playable. In that case only the stored
 * prior voice fingerprint identifies the sound in the file.
 */
internal fun Library.privateVoiceClip(key: String, id: String): Recording? {
    if (id.isBlank() || key.isBlank()) return null
    return readableDatabase
        .rawQuery(
            """SELECT l.clip, l.size FROM lines l
        JOIN chapters c ON l.ch=c.id JOIN roles r ON r.book=c.book AND r.name=l.role
        WHERE l.clip!='' AND l.clip!=? AND l.duration BETWEEN 500 AND 15000 AND l.size>0
        AND c.hub_model='' AND c.breeze=0
        AND NOT EXISTS(SELECT 1 FROM production_solo s WHERE s.ch=c.id)
        AND EXISTS(SELECT 1 FROM personal_voices p WHERE p.owner=? AND p.id=?)
        AND ((l.prior_voice='' AND r.voice=?) OR l.prior_voice=?)
        ORDER BY abs(l.duration-4000),c.id,l.num LIMIT 8""",
            arrayOf(SILENT_CLIP, key.digest(), id, id, id.digest()),
        )
        .use { c ->
            while (c.moveToNext()) {
                val clip = recording(c.getString(0))
                if (clip.size == c.getLong(1)) return@use clip
            }
            null
        }
}
