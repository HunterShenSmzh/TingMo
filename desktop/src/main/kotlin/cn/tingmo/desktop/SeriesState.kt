package cn.tingmo.desktop

import java.sql.Connection
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal fun Connection.shelfState(name: String): JSONObject? =
    prepareStatement("SELECT data FROM desktop_state WHERE name=?").use {
        it.setString(1, name)
        it.executeQuery().use { row -> if (row.next()) JSONObject(row.getString(1)) else null }
    }

internal fun Connection.saveShelfState(name: String, data: JSONObject) {
    val encoded = data.toString()
    require(encoded.toByteArray().size <= 4 * 1024 * 1024) { "工作区记录过多，请先清理后再操作。" }
    prepareStatement("INSERT OR REPLACE INTO desktop_state(name,data) VALUES(?,?)").use {
        it.setString(1, name)
        it.setString(2, encoded)
        it.executeUpdate()
    }
}

private fun JSONObject.seriesEntries(key: String): List<JSONObject> {
    if (!has(key)) return emptyList()
    val rows = getJSONArray(key)
    return List(rows.length()) { rows.getJSONObject(it) }
}

// Older desktop builds wrote the prior series title under "key". That name
// is protected in public workState writes. Normalize this one known field at
// its source while retaining the identity used for existing narrator bindings.
private fun JSONObject.seriesIdentities(): List<JSONObject> =
    seriesEntries("seriesKeys").map { old ->
        val stable = old.getString(if (old.has("stableId")) "stableId" else "key")
        JSONObject().put("series", old.getString("series")).put("stableId", stable)
    }

private fun newSeriesIdentity(series: String) =
    JSONObject().put("series", series).put("stableId", UUID.randomUUID().toString())

// An allowance follows a rename of the *entire* series, but membership changes must never
// silently grant paid access to a new book. Preserve usage for review and reauthorization.
internal fun Connection.pauseSeries(changed: Set<String>): Boolean {
    if (changed.isEmpty()) return false
    val state = shelfState("continuous") ?: return false
    val stale =
        state.seriesEntries("entries").filter {
            it.optString("series") in changed && it.optBoolean("enabled")
        }
    if (stale.isEmpty()) return false
    for (entry in stale) entry.put("enabled", false)
    saveShelfState("continuous", state)
    return true
}

// Called inside shelfEdit's transaction. An explicit rename never merges two series,
// detaches volumes, changes manual volume numbers or reassigns a narrator.
internal fun Connection.renameShelfSeries(request: JSONObject): JSONObject {
    val from = request.getString("from")
    val to = request.getString("to").trim()
    require(
        from.isNotBlank() &&
            from != to &&
            to.isNotBlank() &&
            to.length <= 120 &&
            to.none { it.isISOControl() } &&
            Charsets.UTF_8.newEncoder().canEncode(to)
    ) {
        "请输入不同的新系列名，最多 120 个字符。"
    }
    val bookIds = request.getJSONArray("books")
    require(bookIds.length() in 1..30000) { "请至少选择一卷。" }
    val expected = List(bookIds.length()) { bookIds.getLong(it) }.toSet()
    val collision = "新系列名已被占用，请换一个名称。"
    val stale = "系列成员已变化，请刷新后重试。"
    val members = mutableSetOf<Long>()
    prepareStatement("SELECT book,series FROM book_details WHERE series IN (?,?)").use {
        it.setString(1, from)
        it.setString(2, to)
        it.executeQuery().use { rows ->
            while (rows.next()) {
                require(rows.getString(2) != to) { collision }
                members += rows.getLong(1)
            }
        }
    }
    require(expected.size == bookIds.length() && expected == members) { stale }

    fun move(entries: List<JSONObject>) {
        require(entries.none { it.optString("series") == to }) { collision }
        entries.filter { it.optString("series") == from }.forEach { it.put("series", to) }
    }
    val cast = shelfState("casting") ?: JSONObject()
    move(cast.seriesEntries("profiles"))
    move(cast.seriesEntries("seriesRules"))
    // Historic provider registrations are keyed by the original series name. Keep that
    // identity across renames and reserve a fresh one if the old name is ever reused.
    val keys = cast.seriesIdentities()
    val prior = keys.filter { it.optString("series") == from }
    require(prior.size <= 1) { "系列音色标识重复，请先核对。" }
    val stable = prior.firstOrNull()?.getString("stableId") ?: from
    val keep = keys.filterNot { it.optString("series") == from || it.optString("series") == to }
    require(stable.isNotBlank() && keep.none { it.optString("stableId") == stable }) { collision }
    cast.put(
        "seriesKeys",
        JSONArray(keep)
            .put(JSONObject().put("series", to).put("stableId", stable))
            .put(newSeriesIdentity(from)),
    )
    saveShelfState("casting", cast)
    for ((name, field) in listOf("continuous" to "entries", "folders" to "bindings")) {
        val state = shelfState(name) ?: continue
        move(state.seriesEntries(field))
        saveShelfState(name, state)
    }
    changeSeriesScope(from, to)
    prepareStatement("UPDATE book_details SET series=? WHERE series=?").use {
        it.setString(1, to)
        it.setString(2, from)
        require(it.executeUpdate() == members.size) { stale }
    }
    return JSONObject().put("count", members.size)
}

// The whole action runs inside shelfEdit's transaction. In particular a failed
// state change must never leave detached books with their old shared permissions.
internal fun Connection.dissolveShelfSeries(request: JSONObject): JSONObject {
    val name = request.getString("name")
    val ids = request.getJSONArray("books")
    require(name.isNotBlank() && ids.length() <= 30000) { "系列名称或成员无效。" }
    val members = mutableSetOf<Long>()
    prepareStatement("SELECT book FROM book_details WHERE series=?").use {
        it.setString(1, name)
        it.executeQuery().use { rows ->
            while (rows.next()) members += rows.getLong(1)
        }
    }
    val stale = "系列成员已变化，请刷新后重试。"
    require(
        ids.length() == members.size && List(ids.length()) { ids.getLong(it) }.toSet() == members
    ) {
        stale
    }
    val cast = shelfState("casting") ?: JSONObject()
    var archived = false
    for (section in listOf("profiles", "seriesRules")) {
        val all = cast.seriesEntries(section)
        val kept = all.filterNot { it.optString("series") == name }
        if (kept.size != all.size) {
            archived = true
            cast.put(section, JSONArray(kept))
        }
    }
    require(members.isNotEmpty() || archived) { stale }
    val keys = cast.seriesIdentities().filterNot { it.optString("series") == name }
    cast.put("seriesKeys", JSONArray(keys).put(newSeriesIdentity(name)))
    saveShelfState("casting", cast)
    shelfState("continuous")?.let { state ->
        val entries = state.seriesEntries("entries").filterNot { it.optString("series") == name }
        saveShelfState("continuous", state.put("entries", JSONArray(entries)))
    }
    prepareStatement("UPDATE book_details SET series='',volume=0 WHERE series=?").use {
        it.setString(1, name)
        require(it.executeUpdate() == members.size) { stale }
    }
    rememberFolders(members, null)
    changeSeriesScope(name, null)
    return JSONObject().put("count", members.size)
}

private fun Connection.changeSeriesScope(from: String, to: String?) {
    val settings =
        createStatement().use {
            it.executeQuery("SELECT data FROM settings WHERE id=1").use { row ->
                if (row.next()) JSONObject(row.getString(1)) else null
            }
        }
    settings?.optJSONArray("unfilteredBooks")?.let { scopes ->
        for (i in scopes.length() - 1 downTo 0) {
            val scope = scopes.getString(i)
            require(to == null || scope != "series:$to") { "新系列名已被占用，请换一个名称。" }
            if (scope == "series:$from") {
                if (to == null) scopes.remove(i) else scopes.put(i, "series:$to")
            }
        }
        prepareStatement("UPDATE settings SET data=? WHERE id=1").use {
            it.setString(1, settings.toString())
            it.executeUpdate()
        }
    }
}
