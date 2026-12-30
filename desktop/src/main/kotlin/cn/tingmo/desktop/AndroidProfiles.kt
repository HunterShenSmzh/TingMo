package cn.tingmo.desktop

import java.sql.Connection
import java.sql.ResultSet
import java.text.Normalizer
import org.json.JSONArray
import org.json.JSONObject

private val privateText =
    Regex(
        """(?i)(?:[a-z]:[\\/]|\\\\|://|(?:^|\s)(?:bearer\s+|sk-|-----BEGIN [A-Z ]*PRIVATE KEY)|(?:token|api[_-]?key|password)\s*[:=])"""
    )
private val voiceId = Regex("""[\p{L}\p{N}_.-]{1,128}""")
private val syllables = Regex("[a-zv]+[1-4]?( [a-zv]+[1-4]?){0,23}")
private val names =
    mapOf(
        "male" to "男",
        "female" to "女",
        "neutral" to "中性",
        "unknown" to "",
        "child" to "儿童",
        "juvenile" to "少年",
        "adult" to "青年",
        "middle" to "中年",
        "elder" to "老年",
    )

internal fun portableText(raw: String, max: Int): String {
    if (raw.length > max || privateText.containsMatchIn(raw)) return ""
    return raw.trim()
}

private fun dictionary(raw: String): JSONArray {
    val rules = JSONArray()
    val words = mutableSetOf<String>()
    for (line in raw.lineSequence()) {
        if (rules.length() >= 200) break
        val word = portableText(line.substringBefore('='), 24)
        val value = line.substringAfter('=', "").trim()
        if (word.isBlank() || value.length > 120 || !syllables.matches(value) || !words.add(word))
            continue
        rules.put(JSONObject().put("from", word).put("to", value))
    }
    return rules
}

private fun ResultSet.actor(): JSONObject? {
    fun field(name: String, max: Int = 120) = portableText(getString(name), max)
    val role = field("name", 64)
    if (role.isBlank()) return null
    val aliases = mutableSetOf<String>()
    val raw = getString("aliases")
    if (raw.length <= 8192 && raw.startsWith('[')) {
        val list = runCatching { JSONArray(raw) }.getOrNull()
        if (list != null)
            for (i in 0 until minOf(32, list.length())) {
                val item = portableText(list.opt(i) as? String ?: "", 64)
                if (item.isNotBlank() && item != role) aliases += item
            }
    }
    val priority =
        when (getInt("priority")) {
            1 -> "主角"
            2 -> "配角"
            3 -> "客串"
            else -> if (getBoolean("lead")) "主角" else ""
        }
    val row =
        JSONObject()
            .put("role", role)
            .put("aliases", JSONArray(aliases))
            .put("style", field("style"))
            .put("priority", priority)
            .put("brief", field("brief", 400))
            .put("locked", getBoolean("locked"))
    for (key in listOf("gender", "age")) {
        val value = field(key, 16)
        row.put(key, names[value] ?: value)
    }
    val id = field("voice", 128)
    if (id != "null" && voiceId.matches(id)) row.put("voice", "在线 · " + id)
    return row
}

// Do not pass raw phone service configuration or device-specific voice routes to desktop.
// A preserved voice ID remains unusable until the user separately configures that voice.
internal fun Connection.mobileProfiles(archive: MobileArchive, summary: JSONObject) {
    val profiles = JSONArray()
    val bindings = JSONArray()
    val lexicon = JSONObject()
    val seriesRules = JSONArray()
    val settings = archive.preferences.optJSONObject("options")
    val global = dictionary(settings?.opt("dict") as? String ?: "")
    val seen = mutableSetOf<String>()
    var remaining = 4 * MOBILE_MB - global.toString().toByteArray().size - 1024
    var skipped = 0
    fun fits(row: Any): Boolean {
        val n = row.toString().toByteArray().size + 32
        if (n > remaining) {
            skipped++
            return false
        }
        remaining -= n
        return true
    }
    fun key(series: String, actor: JSONObject) =
        series +
            "\u0000" +
            Normalizer.normalize(actor.getString("role"), Normalizer.Form.NFKC).lowercase()
    createStatement().use { s ->
        s.executeQuery(
                """SELECT p.*,substr(s.title,1,80) AS series FROM m_series_people p
          JOIN m_series s ON p.sid=s.id WHERE EXISTS(SELECT 1 FROM m_series_books b WHERE b.sid=s.id)"""
            )
            .use { r ->
                while (r.next()) {
                    val actor = r.actor() ?: continue
                    val series = portableText(r.getString("series"), 80)
                    if (series.isBlank()) continue
                    actor
                        .put("series", series)
                        .put("identity", portableText(r.getString("traits"), 320))
                        .put("relation", portableText(r.getString("relations"), 320))
                        .put("manner", portableText(r.getString("habits"), 320))
                    val id = key(series, actor)
                    if (id !in seen && fits(actor)) {
                        profiles.put(actor)
                        seen += id
                    }
                }
            }
        s.executeQuery(
                """SELECT a.*,a.leadRole AS lead,d.series,l.book AS local FROM m_roles a
            JOIN book_details d ON d.book=a.book
            LEFT JOIN m_series_local l ON a.book=l.book AND a.name=l.name
            ORDER BY d.series,d.volume,a.book"""
            )
            .use { r ->
                while (r.next()) {
                    val actor = r.actor() ?: continue
                    val book = r.getLong("book")
                    val series = portableText(r.getString("series"), 80)
                    val id = key(series, actor)
                    // A volume-specific name must not become a shared profile on another volume.
                    if (series.isBlank() || r.getLong("local") != 0L) {
                        actor.put("book", book)
                        if (fits(actor)) profiles.put(actor)
                    } else if (id !in seen) {
                        actor.put("series", series)
                        if (fits(actor)) {
                            profiles.put(actor)
                            seen += id
                        }
                    }
                    if (actor.has("voice")) {
                        val binding =
                            JSONObject()
                                .put("book", book)
                                .put("role", actor.getString("role"))
                                .put("voice", actor.getString("voice"))
                                .put("locked", actor.getBoolean("locked"))
                                .put("brief", actor.getString("brief"))
                        if (fits(binding)) bindings.put(binding)
                    }
                }
            }
        s.executeQuery("SELECT d.book,d.dict FROM m_volume_dict d JOIN books b ON b.id=d.book")
            .use { r ->
                while (r.next()) {
                    val rules = dictionary(r.getString(2))
                    if (!rules.isEmpty && fits(rules)) lexicon.put(r.getString(1), rules)
                }
            }
        s.executeQuery("SELECT substr(title,1,80),dict FROM m_series").use { r ->
            while (r.next()) {
                val series = portableText(r.getString(1), 80)
                val rules = dictionary(r.getString(2))
                if (series.isNotEmpty() && !rules.isEmpty) {
                    val row = JSONObject().put("series", series).put("rules", rules)
                    if (fits(row)) seriesRules.put(row)
                }
            }
        }
        if (archive.includeSettings) {
            val labels = JSONArray()
            s.executeQuery("SELECT id,label,hidden FROM m_voice_labels LIMIT 10001").use { r ->
                while (r.next()) {
                    val id = portableText(r.getString(1), 128)
                    if (id == "null" || !voiceId.matches(id)) continue
                    if (labels.length() >= 10000) {
                        skipped++
                        break
                    }
                    labels.put(
                        JSONObject()
                            .put("id", id)
                            .put("label", portableText(r.getString(2), 50))
                            .put("hidden", r.getBoolean(3))
                    )
                }
            }
            summary.put("voiceLabels", labels)
        }
    }
    val state =
        JSONObject()
            .put("version", 1)
            .put("bindings", bindings)
            .put("profiles", profiles)
            .put("lexicon", lexicon)
            .put("global", global)
            .put("seriesRules", seriesRules)
    prepareStatement("INSERT INTO desktop_state(name,data) VALUES('casting',?)").use {
        it.setString(1, state.toString())
        it.executeUpdate()
    }
    summary
        .put("profiles", profiles.length())
        .put("bindings", bindings.length())
        .put("skippedProfiles", skipped)
}
