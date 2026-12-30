package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONArray
import org.json.JSONObject

/** A series reorder is one transaction. Intermediate volume numbers may temporarily coincide. */
internal fun Connection.shelfEdit(params: JSONObject): JSONObject = transaction {
    if (params.has("groupAction")) return@transaction editShelfGroup(params)
    if (params.has("renameSeries"))
        return@transaction renameShelfSeries(params.getJSONObject("renameSeries"))
    if (params.has("dissolveSeries"))
        return@transaction dissolveShelfSeries(params.getJSONObject("dissolveSeries"))
    val changes = params.getJSONArray("changes")
    require(changes.length() in 1..30000) { "每次最多整理 3 万本书" }
    val ids = mutableSetOf<Long>()
    val assigned = mutableSetOf<Pair<String, Int>>()
    val detached = mutableSetOf<Long>()
    val changedSeries = mutableSetOf<String>()
    val updates = mutableListOf<ShelfUpdate>()
    prepareStatement(
            """SELECT b.title,d.author,d.group_name,d.series,d.volume,d.pinned,d.hidden
        FROM books b LEFT JOIN book_details d ON b.id=d.book WHERE b.id=?"""
        )
        .use { query ->
            for (i in 0 until changes.length()) {
                val row = changes.getJSONObject(i)
                val id = row.getLong("book")
                require(id > 0 && ids.add(id)) { "书籍无效或重复" }
                query.setLong(1, id)
                query.executeQuery().use { r ->
                    require(r.next()) { "书架已变化，请重新选择书籍" }
                    val oldSeries = r.getString(4).orEmpty()
                    val oldNumber = r.getInt(5)
                    if (row.has("fromSeries") || row.has("fromVolume"))
                        require(
                            row.getString("fromSeries") == oldSeries &&
                                row.getInt("fromVolume") == oldNumber
                        ) {
                            "系列归属或卷序已变化，请刷新后再试"
                        }
                    val title = row.shelfText("title", 160, r.getString(1))
                    require(title.isNotBlank()) { "书名不能为空" }
                    val series = row.shelfText("series", 120, oldSeries)
                    if (series != oldSeries) {
                        if (oldSeries.isNotBlank()) changedSeries += oldSeries
                        if (series.isNotBlank()) changedSeries += series
                    }
                    if (oldSeries.isNotBlank() && oldSeries != series) detached += id
                    val number =
                        if (series.isEmpty()) 0
                        else if (!row.has("volume")) oldNumber
                        else {
                            val value = row.getDouble("volume")
                            require(
                                value in 0.0..1_000_000.0 && value == value.toInt().toDouble()
                            ) {
                                "卷序必须为非负整数"
                            }
                            value.toInt()
                        }
                    if (series.isNotBlank() && (series != oldSeries || number != oldNumber))
                        assigned += series to number
                    val groups =
                        if (row.has("groups") || row.has("group"))
                            row.editedGroups(shelfMemberships(id)[id].orEmpty())
                        else null
                    val details =
                        BookDetails(
                            row.shelfText("author", 120, r.getString(2).orEmpty()),
                            if (groups == null) r.getString(3).orEmpty()
                            else groups.firstOrNull().orEmpty(),
                            series,
                            number,
                            if (row.has("pinned")) row.getBoolean("pinned") else r.getBoolean(6),
                            if (row.has("hidden")) row.getBoolean("hidden") else r.getBoolean(7),
                        )
                    updates +=
                        ShelfUpdate(
                            id,
                            title.takeIf { it != r.getString(1) },
                            details,
                            groups,
                            if (row.has("description")) row.shelfText("description", 4000, "")
                            else null,
                        )
                }
            }
        }
    prepareStatement("UPDATE books SET title=? WHERE id=?").use { rename ->
        prepareStatement(
                """INSERT INTO book_details(book,author,group_name,series,volume,pinned,hidden)
            VALUES(?,?,?,?,?,?,?) ON CONFLICT(book) DO UPDATE SET author=excluded.author,
            group_name=excluded.group_name,series=excluded.series,volume=excluded.volume,
            pinned=excluded.pinned,hidden=excluded.hidden"""
            )
            .use { update ->
                for ((book, title, d, groups, description) in updates) {
                    if (title != null) {
                        rename.setString(1, title)
                        rename.setLong(2, book)
                        rename.executeUpdate()
                    }
                    update.setLong(1, book)
                    update.setString(2, d.author)
                    update.setString(3, d.group)
                    update.setString(4, d.series)
                    update.setInt(5, d.volume)
                    update.setBoolean(6, d.pinned)
                    update.setBoolean(7, d.hidden)
                    update.executeUpdate()
                    if (groups != null) writeMemberships(book, groups)
                    if (description != null) writeDescription(book, description)
                }
            }
    }
    if (assigned.isNotEmpty())
        createStatement().use {
            it.executeQuery(
                    """SELECT series,volume FROM book_details WHERE series<>''
            GROUP BY series,volume HAVING count(*)>1"""
                )
                .use { row ->
                    while (row.next()) {
                        val key = row.getString(1) to row.getInt(2)
                        require(key !in assigned) { "《${key.first}》第 ${key.second} 卷已被占用，请调整卷序。" }
                    }
                }
        }
    val bindings = params.optJSONArray("bindings")
    if (detached.isNotEmpty() || bindings != null) rememberFolders(detached, bindings)
    JSONObject().put("count", updates.size).put("pausedSeries", pauseSeries(changedSeries))
}

// Keep a detachment in the same transaction as its membership change. Scan identities carry
// no native paths, and are only useful while the corresponding series still has members.
internal fun Connection.rememberFolders(removed: Set<Long>, add: JSONArray?) {
    val saved =
        createStatement().use {
            it.executeQuery("SELECT data FROM desktop_state WHERE name='folders'").use { row ->
                if (row.next()) JSONObject(row.getString(1)) else JSONObject()
            }
        }
    val omitted = removed.toMutableSet()
    saved.optJSONArray("detached")?.let { rows ->
        for (i in 0 until rows.length()) omitted += rows.getLong(i)
    }
    val titles = mutableSetOf<String>()
    createStatement().use {
        it.executeQuery("SELECT DISTINCT series FROM book_details WHERE series<>''").use { r ->
            while (r.next()) titles += r.getString(1)
        }
    }
    val stampPattern = Regex("[a-f0-9]{64}")
    val assignments = mutableMapOf<String, String>()
    for (rows in listOfNotNull(saved.optJSONArray("bindings"), add)) {
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val stamp = row.getString("stamp")
            val series = row.getString("series")
            require(stampPattern.matches(stamp)) { "目录标识无效" }
            if (series in titles) assignments[stamp] = series
        }
    }
    val entries = JSONArray()
    for ((stamp, title) in assignments) entries.put(
        JSONObject().put("stamp", stamp).put("series", title)
    )
    val json =
        JSONObject()
            .put("bindings", entries)
            .put("detached", JSONArray(omitted.toList()))
            .toString()
    require(json.toByteArray().size <= 4 * 1024 * 1024) { "扫描目录记录过多" }
    prepareStatement("INSERT OR REPLACE INTO desktop_state(name,data) VALUES('folders',?)").use {
        it.setString(1, json)
        it.executeUpdate()
    }
}

private data class ShelfUpdate(
    val book: Long,
    val title: String?,
    val details: BookDetails,
    val groups: List<String>?,
    val description: String?,
)

private fun JSONObject.shelfText(key: String, max: Int, old: String): String {
    if (!has(key)) return old
    val text = getString(key).trim()
    require(
        text.length <= max && '\u0000' !in text && Charsets.UTF_8.newEncoder().canEncode(text)
    ) {
        "资料过长或包含无效字符"
    }
    return text
}
