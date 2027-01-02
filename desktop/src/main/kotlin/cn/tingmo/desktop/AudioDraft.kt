package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONObject

/**
 * One rendered (not a full operation history) draft per cue. Both hashes refer to immutable
 * recordings; a draft is not a live or previous take. The cue FK retires the draft if the
 * underlying script is removed, not when its recording is replaced or cleared.
 */
internal fun Connection.audioDraftTable() {
    createStatement().use {
        it.execute(
            """CREATE TABLE IF NOT EXISTS cue_audio_drafts(
                book INTEGER NOT NULL,chapter INTEGER NOT NULL,cue INTEGER NOT NULL,
                source TEXT NOT NULL,rendered TEXT NOT NULL,PRIMARY KEY(book,chapter,cue),
                FOREIGN KEY(book,chapter,cue) REFERENCES cues(book,chapter,id) ON DELETE CASCADE)"""
        )
        it.execute("CREATE INDEX IF NOT EXISTS audio_draft_source ON cue_audio_drafts(source)")
        it.execute("CREATE INDEX IF NOT EXISTS audio_draft_rendered ON cue_audio_drafts(rendered)")
    }
}

internal data class AudioDraft(val source: String, val rendered: String) {
    init {
        require(recordingVersion.matches(source) && recordingVersion.matches(rendered)) {
            "剪辑草稿版本无效"
        }
    }

    fun json(current: String?, pending: Boolean) =
        JSONObject()
            .put("source", source)
            .put("rendered", rendered)
            .put("stale", source != current || pending)
}

internal fun Connection.audioDraft(book: Long, chapter: Int, cue: Int): AudioDraft? =
    prepareStatement("SELECT source,rendered FROM cue_audio_drafts WHERE book=? AND chapter=? AND cue=?")
        .use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.setInt(3, cue)
            it.executeQuery().use { row ->
                if (row.next()) AudioDraft(row.getString(1), row.getString(2)) else null
            }
        }

internal fun Connection.saveAudioDraft(book: Long, chapter: Int, cue: Int, value: AudioDraft) {
    prepareStatement(
            """INSERT INTO cue_audio_drafts(book,chapter,cue,source,rendered) VALUES(?,?,?,?,?)
            ON CONFLICT(book,chapter,cue) DO UPDATE SET source=excluded.source,rendered=excluded.rendered"""
        )
        .use {
            it.setLong(1, book)
            it.setInt(2, chapter)
            it.setInt(3, cue)
            it.setString(4, value.source)
            it.setString(5, value.rendered)
            it.executeUpdate()
        }
}

internal fun Connection.discardAudioDraft(book: Long, chapter: Int, cue: Int) {
    prepareStatement("DELETE FROM cue_audio_drafts WHERE book=? AND chapter=? AND cue=?").use {
        it.setLong(1, book)
        it.setInt(2, chapter)
        it.setInt(3, cue)
        it.executeUpdate()
    }
}

internal fun Connection.draftVersions(book: Long?): Set<String> {
    val where = if (book == null) "" else " WHERE book=?1"
    return prepareStatement(
            "SELECT source FROM cue_audio_drafts$where UNION SELECT rendered FROM cue_audio_drafts$where"
        )
        .use {
            if (book != null) it.setLong(1, book)
            it.executeQuery().use { row ->
                buildSet {
                    while (row.next()) {
                        val version = row.getString(1)
                        require(recordingVersion.matches(version)) { "剪辑草稿版本无效" }
                        add(version)
                    }
                }
            }
        }
}
