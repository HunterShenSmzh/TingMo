package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONObject

// A take without routing data predates mode tracking. Keep its audio-only undo path.
internal fun Connection.checkRestoreMode(
    book: Long,
    chapter: Int,
    cue: Int,
    current: String?,
    previous: String,
) {
    if (current == null) return
    val records = mutableMapOf<String, JSONObject>()
    prepareStatement(
            """SELECT version,routing FROM recording_scripts
 WHERE book=? AND chapter=? AND cue=? AND version IN (?,?) AND routing<>''"""
        )
        .use { s ->
            s.setLong(1, book)
            s.setInt(2, chapter)
            s.setInt(3, cue)
            s.setString(4, current)
            s.setString(5, previous)
            s.executeQuery().use { r ->
                while (r.next()) {
                    val route = JSONObject(r.getString(2))
                    if (route.optString("voice").isNotBlank()) records[r.getString(1)] = route
                }
            }
        }
    val now = records[current] ?: return
    val before = records[previous] ?: return
    fun compatible(): Boolean {
        val single = now.optBoolean("solo") || now.optBoolean("direct")
        if (
            now.optBoolean("direct") != before.optBoolean("direct") ||
                now.optBoolean("solo") != before.optBoolean("solo")
        )
            return false
        if (single && now.optString("voice") != before.optString("voice")) return false
        val online = now.optString("voice").startsWith("在线 · ")
        if (online != before.optString("voice").startsWith("在线 · ")) {
            // Undo or redo only the exact pair created by a chapter upgrade.
            // Never permit a general cross-engine swap or a translated take.
            val cloud = if (online) now else before
            val local = if (online) before else now
            return !single &&
                !local.optBoolean("mobileSolo") &&
                local.optString("profileId").isEmpty() &&
                local.optString("routeScope").isEmpty() &&
                cloud.optString("localVersion") == (if (online) previous else current) &&
                cloud.optJSONObject("delivery")?.has("translation") != true &&
                (local.optString("language").isEmpty() ||
                    local.optString("language") == cloud.optString("language"))
        }
        if (now.optString("language") != before.optString("language")) return false
        // Windows voices share the local engine. Legacy profile labels were display-only.
        if (!now.optString("voice").startsWith("在线 · ")) return true
        return listOf("profileId", "routeScope").all { now.optString(it) == before.optString(it) }
    }
    if (compatible()) return
    prepareStatement(
            """SELECT 1 FROM cue_recordings r LEFT JOIN cue_delivery d
 ON r.book=d.book AND r.chapter=d.chapter AND r.cue=d.cue
 WHERE r.book=? AND r.chapter=? AND r.current IS NOT NULL AND coalesce(d.pending,0)=0 LIMIT 1"""
        )
        .use { s ->
            s.setLong(1, book)
            s.setInt(2, chapter)
            s.executeQuery().use { r -> require(!r.next()) { "本章已更换配音模式、引擎或语言，上一版仅可试听。" } }
        }
}

// Called inside the recording swap transaction. Prior libraries may have no snapshot for a take.
internal fun Connection.saveRecordingScript(
    book: Long,
    chapter: Int,
    cue: Int,
    version: String,
    old: String?,
    restore: Boolean,
    editAudio: Boolean,
    routing: String,
): Boolean {
    fun execute(sql: String) =
        prepareStatement(sql).use { s ->
            s.setLong(1, book)
            s.setInt(2, chapter)
            s.setInt(3, cue)
            s.setString(4, version)
            if ("?5" in sql) s.setString(5, old)
            if ("?6" in sql) s.setString(6, routing)
            s.executeUpdate()
        }
    val scope = "book=?1 AND chapter=?2 AND cue=?3"
    execute(
        "DELETE FROM recording_scripts WHERE $scope AND version<>?4 AND (?5 IS NULL OR version<>?5)"
    )
    val columns = "role,mood,pause,checked,speech"
    if (restore)
        return execute(
            """UPDATE cues SET ($columns)=(SELECT $columns FROM recording_scripts WHERE $scope AND version=?4)
        WHERE book=?1 AND chapter=?2 AND id=?3
        AND EXISTS(SELECT 1 FROM recording_scripts WHERE $scope AND version=?4)"""
        ) == 1
    val insert =
        "INSERT OR REPLACE INTO recording_scripts(book,chapter,cue,version,$columns,routing) SELECT ?1,?2,?3,?4,$columns,"
    if (
        !editAudio ||
            execute(insert + "routing FROM recording_scripts WHERE $scope AND version=?5") == 0
    ) {
        execute(insert + "?6 FROM cues WHERE book=?1 AND chapter=?2 AND id=?3")
    }
    return false
}
