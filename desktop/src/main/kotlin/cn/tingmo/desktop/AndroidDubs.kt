package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONObject

private val mobileLanguages =
    setOf("Chinese", "English", "Japanese", "Korean", "French", "German", "Spanish", "Russian")

/** A book can have new defaults while its earlier chapters retain their original language. */
internal data class MobileTargets(val narrator: String, val dialogue: String) {
    // Validate the machine proposal independently. It can be kept underneath a manual override.
    // It never represents an authorization, a verified fingerprint or a billable operation.
    fun draft(role: String, speech: String, target: String?, words: String?): String? {
        if (speech.isNotBlank() || target.isNullOrEmpty() || words.isNullOrBlank()) return null
        if (target != (if (role == "旁白") narrator else dialogue)) return null
        return words.takeIf { portableText(it, 1000).isNotEmpty() }
    }
}

internal fun mobileTargets(mode: String?): MobileTargets? {
    if (mode == null || mode.length !in 2..17 || '|' !in mode) return null
    val narrator = mode.substringBefore('|')
    val dialogue = mode.substringAfter('|')
    if (narrator.isNotEmpty() && narrator !in mobileLanguages) return null
    if (dialogue.isNotEmpty() && dialogue !in mobileLanguages) return null
    return MobileTargets(narrator, dialogue)
}

internal fun Connection.mobileLanguagesByBook(): JSONObject {
    val result = JSONObject()
    createStatement().use { s ->
        s.executeQuery(
                """SELECT d.book,d.mode FROM m_dub_books d JOIN books b ON b.id=d.book
                JOIN reading r ON r.book=b.id ORDER BY r.visited DESC,b.id"""
            )
            .use { r ->
                var size = 0
                while (r.next()) {
                    val mode = mobileTargets(r.getString(2)) ?: continue
                    val id = r.getString(1)
                    val row =
                        JSONObject().put("narrator", mode.narrator).put("dialogue", mode.dialogue)
                    size += id.length + row.toString().length + 4
                    if (size > 48 * 1024) break
                    result.put(id, row)
                }
            }
    }
    return result
}
