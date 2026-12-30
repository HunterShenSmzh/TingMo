package cn.tingmo.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.sql.Connection
import java.sql.DriverManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * Use the same trusted initial schema for snapshots and settings-only libraries. The target name
 * remains unpublished until the shell has verified every asset.
 */
internal fun emptyBackupDatabase(file: File) {
    val path = file.toPath()
    require(path.isAbsolute && Files.notExists(path, NOFOLLOW_LINKS))
    val holder = Files.createTempDirectory(path.parent, ".schema-")
    val initial = holder.resolve("library.sqlite")
    try {
        Library(holder.toFile()).close()
        Files.move(initial, path)
    } finally {
        Files.deleteIfExists(initial)
        Files.deleteIfExists(holder)
    }
}

// Only durable book information travels with a library. In particular do not
// copy task plans, local scan directories, authorizations, endpoints or logs.
private val stateKeys =
    setOf(
        "version",
        "book",
        "books",
        "order",
        "bindings",
        "locked",
        "profiles",
        "role",
        "series",
        "voice",
        "profileId",
        "routeScope",
        "voiceRoutes",
        "reader",
        "primary",
        "fallback",
        "registerPrice",
        "discover",
        "nativeDesign",
        "identity",
        "relation",
        "manner",
        "aliases",
        "gender",
        "age",
        "style",
        "priority",
        "brief",
        "lexicon",
        "global",
        "seriesRules",
        "rules",
        "from",
        "to",
        "terms",
        "director",
        "scenes",
        "chapter",
        "event",
    )
private val privateValue =
    Regex(
        """(?i)(?:[a-z]:[\\/]|\\\\|://|(?:^|\s)(?:bearer\s+|sk-|-----BEGIN [A-Z ]*PRIVATE KEY)|(?:token|api[_-]?key|password)\s*=)"""
    )
private val numericKey = Regex("[0-9]{1,16}")

// Series identifiers keep pending casting results associated after a rename.
// Do not add "key" to the generic settings allow-list, even for old snapshots.
private fun portableSeriesKeys(items: JSONArray): JSONArray =
    JSONArray().apply {
        for (i in 0 until items.length()) {
            val row = items.optJSONObject(i) ?: continue
            val series = row.opt("series") as? String ?: continue
            val stable = (row.opt("stableId") ?: row.opt("key")) as? String ?: continue
            if (
                series.isBlank() ||
                    stable.isBlank() ||
                    privateValue.containsMatchIn(series) ||
                    privateValue.containsMatchIn(stable)
            )
                continue
            put(JSONObject().put("series", series).put("stableId", stable))
        }
    }

private fun project(value: Any, depth: Int = 0): Any {
    require(depth <= 20)
    return when (value) {
        is JSONObject ->
            JSONObject().apply {
                for (key in value.keySet()) if (key in stateKeys || numericKey.matches(key)) {
                    put(key, project(value.get(key), depth + 1))
                }
            }
        is JSONArray ->
            JSONArray().apply {
                for (i in 0 until value.length()) put(project(value.get(i), depth + 1))
            }
        is String -> if (privateValue.containsMatchIn(value)) "" else value
        else -> value
    }
}

private fun portableFilters(data: JSONObject): JSONObject {
    val rules = data.getJSONArray("rules")
    val clean = JSONArray()
    for (i in 0 until rules.length()) {
        val row = rules.getJSONObject(i)
        val pattern = row.getString("pattern")
        val replacement = row.getString("replacement")
        if (privateValue.containsMatchIn(pattern) || privateValue.containsMatchIn(replacement))
            continue
        clean.put(
            JSONObject()
                .put("pattern", pattern)
                .put("replacement", replacement)
                .put("flags", row.getInt("flags"))
        )
    }
    return JSONObject().put("enabled", data.optBoolean("enabled", true)).put("rules", clean)
}

internal fun Connection.copyBookState() {
    prepareStatement("INSERT INTO portable.desktop_state(name,data) VALUES(?,?)").use { insert ->
        createStatement().use { s ->
            s.executeQuery(
                    """SELECT name,data FROM main.desktop_state
                WHERE name IN ('casting','language','listenQueue','shelf','text-filters-0')
                OR name IN (SELECT 'text-filters-' || id FROM main.books)"""
                )
                .use { rows ->
                    while (rows.next()) {
                        val name = rows.getString(1)
                        val data = JSONObject(rows.getString(2))
                        val projected =
                            if (name.startsWith("text-filters-")) portableFilters(data)
                            else project(data)
                        if (name == "casting" && projected is JSONObject)
                            data.optJSONArray("seriesKeys")?.let {
                                projected.put("seriesKeys", portableSeriesKeys(it))
                            }
                        insert.setString(1, name)
                        insert.setString(2, projected.toString())
                        insert.executeUpdate()
                    }
                }
        }
    }
}

/** Shell-private restore operation. Only the new, unlaunched copy is writable. */
internal fun applyBackupSettings(params: JSONObject): JSONObject {
    val file = File(params.getString("path"))
    require(file.isAbsolute && file.name == "books.sqlite")
    if (params.optBoolean("create")) emptyBackupDatabase(file) else verifySnapshot(file)
    val settings = params.getJSONObject("settings").toString()
    val themes = JSONObject().put("themes", params.getJSONArray("themes")).toString()
    require(settings.toByteArray().size <= 1024 * 1024 && themes.toByteArray().size <= 1024 * 1024)
    DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { db ->
        db.transaction {
            db.createStatement().use { it.execute("PRAGMA trusted_schema=OFF") }
            db.prepareStatement("INSERT OR REPLACE INTO settings(id,data) VALUES(1,?)").use {
                it.setString(1, settings)
                it.executeUpdate()
            }
            db.prepareStatement(
                    "INSERT OR REPLACE INTO desktop_state(name,data) VALUES('themes',?)"
                )
                .use {
                    it.setString(1, themes)
                    it.executeUpdate()
                }
        }
    }
    verifySnapshot(file)
    return JSONObject().put("ok", true)
}
