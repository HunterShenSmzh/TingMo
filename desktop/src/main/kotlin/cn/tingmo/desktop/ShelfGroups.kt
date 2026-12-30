package cn.tingmo.desktop

import java.sql.Connection
import org.json.JSONArray
import org.json.JSONObject

// Keep the original group_name as the primary group for schema-2 clients. Empty
// groups have their own lifetime, independent of the books assigned to them.
internal fun Connection.createShelfGroups() {
    createStatement().use { s ->
        s.execute(
            "CREATE TABLE IF NOT EXISTS shelf_groups(id INTEGER PRIMARY KEY,name TEXT NOT NULL UNIQUE)"
        )
        s.execute(
            """CREATE TABLE IF NOT EXISTS shelf_members(
            book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
            grp INTEGER NOT NULL REFERENCES shelf_groups(id) ON DELETE CASCADE,
            PRIMARY KEY(book,grp))"""
        )
        s.execute("CREATE INDEX IF NOT EXISTS shelf_member_group ON shelf_members(grp)")
        s.execute(
            """CREATE TABLE IF NOT EXISTS shelf_descriptions(
            book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,description TEXT NOT NULL)"""
        )
        s.execute(
            """INSERT OR IGNORE INTO shelf_groups(name)
            SELECT group_name FROM book_details WHERE group_name<>'' ORDER BY book"""
        )
        s.execute(
            """INSERT OR IGNORE INTO shelf_members(book,grp)
            SELECT d.book,g.id FROM book_details d JOIN shelf_groups g ON g.name=d.group_name"""
        )
    }
}

internal fun Connection.shelfGroups(): List<String> =
    createStatement().use { s ->
        s.executeQuery("SELECT name FROM shelf_groups ORDER BY id").use { r ->
            buildList { while (r.next()) add(r.getString(1)) }
        }
    }

internal fun Connection.shelfMemberships(id: Long?): Map<Long, List<String>> {
    val where = if (id == null) "" else "WHERE m.book=?"
    val groups = mutableMapOf<Long, MutableList<String>>()
    prepareStatement(
            """SELECT m.book,g.name FROM shelf_members m JOIN shelf_groups g ON m.grp=g.id
            LEFT JOIN book_details d ON m.book=d.book $where
            ORDER BY m.book,(g.name=d.group_name) DESC,m.grp"""
        )
        .use { s ->
            if (id != null) s.setLong(1, id)
            s.executeQuery().use { r ->
                while (r.next()) groups.getOrPut(r.getLong(1)) { mutableListOf() } += r.getString(2)
            }
        }
    return groups
}

private fun validateGroup(name: String) {
    require(
        name.length in 1..120 &&
            name !in setOf("全部", "未分组") &&
            name.none { it.isISOControl() } &&
            Charsets.UTF_8.newEncoder().canEncode(name)
    ) {
        "请输入 1 到 120 字的分组名称，不能使用系统分组名"
    }
}

private fun Connection.uniqueGroup(name: String, except: String = "") {
    validateGroup(name)
    prepareStatement("SELECT 1 FROM shelf_groups WHERE name=? COLLATE NOCASE AND name<>?").use {
        it.setString(1, name)
        it.setString(2, except)
        it.executeQuery().use { rows -> require(!rows.next()) { "分组名称已存在" } }
    }
}

// A legacy edit changes the primary label only. The explicit groups array is
// the only way to intentionally remove all memberships from a multi-group book.
internal fun JSONObject.editedGroups(before: List<String>): List<String> {
    if (has("fromGroups")) require(groupList("fromGroups") == before) { "书籍的分组已变化，请刷新后再试" }
    if (!isNull("groups")) {
        require(isNull("group")) { "请使用一种分组编辑方式" }
        return groupList("groups")
    }
    if (isNull("group")) return before
    val name = getString("group").trim()
    return (listOf(name).filter(String::isNotEmpty) + before.drop(1)).distinct()
}

private fun JSONObject.groupList(key: String): List<String> {
    val array = getJSONArray(key)
    require(array.length() <= 30000) { "所选分组过多" }
    val names = List(array.length()) { array.getString(it).trim() }
    require(names.all { it.isNotEmpty() } && names.distinct().size == names.size) { "分组为空或重复" }
    return names
}

internal fun Connection.writeMemberships(book: Long, names: List<String>) {
    prepareStatement("DELETE FROM shelf_members WHERE book=?").use {
        it.setLong(1, book)
        it.executeUpdate()
    }
    if (names.isEmpty()) return
    prepareStatement(
            "INSERT INTO shelf_members(book,grp) SELECT ?,id FROM shelf_groups WHERE name=?"
        )
        .use { insert ->
            insert.setLong(1, book)
            for (name in names) {
                insert.setString(2, name)
                if (insert.executeUpdate() == 0) {
                    uniqueGroup(name)
                    prepareStatement("INSERT INTO shelf_groups(name) VALUES(?)").use {
                        it.setString(1, name)
                        it.executeUpdate()
                    }
                    check(insert.executeUpdate() == 1)
                }
            }
        }
}

internal fun Connection.writeDescription(book: Long, value: String) {
    require(
        value.length <= 4000 && '\u0000' !in value && Charsets.UTF_8.newEncoder().canEncode(value)
    ) {
        "简介最多 4000 字，请检查是否含有无效字符"
    }
    val sql =
        if (value.isBlank()) "DELETE FROM shelf_descriptions WHERE book=?"
        else "INSERT OR REPLACE INTO shelf_descriptions(book,description) VALUES(?,?)"
    prepareStatement(sql).use {
        it.setLong(1, book)
        if (value.isNotBlank()) it.setString(2, value.trim())
        it.executeUpdate()
    }
}

internal fun Connection.editShelfGroup(params: JSONObject): JSONObject {
    val action = params.getString("groupAction")
    val name = params.getString("name").trim()
    require(!params.has("changes") && name.isNotBlank()) { "请选择有效的分组" }
    val sql =
        when (action) {
            "create" -> {
                uniqueGroup(name)
                "INSERT INTO shelf_groups(name) VALUES(?)"
            }
            "rename" -> {
                val to = params.getString("to").trim()
                uniqueGroup(to, name)
                "UPDATE shelf_groups SET name=? WHERE name=?"
            }
            "remove" -> "DELETE FROM shelf_groups WHERE name=?"
            else -> error("不支持的分组操作")
        }
    prepareStatement(sql).use {
        if (action == "rename") it.setString(1, params.getString("to").trim())
        it.setString(if (action == "rename") 2 else 1, name)
        require(it.executeUpdate() == 1) { "分组已变化，请刷新后再试" }
    }
    if (action != "create") {
        val primary =
            if (action == "rename") "?"
            else
                """coalesce((SELECT g.name FROM shelf_members m JOIN shelf_groups g ON m.grp=g.id
            WHERE m.book=book_details.book ORDER BY g.id LIMIT 1),'')"""
        prepareStatement("UPDATE book_details SET group_name=$primary WHERE group_name=?").use {
            if (action == "rename") it.setString(1, params.getString("to").trim())
            it.setString(if (action == "rename") 2 else 1, name)
            it.executeUpdate()
        }
    }
    return JSONObject().put("groups", JSONArray(shelfGroups()))
}

// Only run these aggregate queries on demand. In particular, opening a chapter
// or rendering the default recent shelf should never read every chapter body.
internal fun Connection.shelfMetric(key: String): JSONObject {
    val sql =
        when (key) {
            "length" -> "SELECT book,sum(length(body)) FROM chapters GROUP BY book"
            "ready" ->
                """SELECT book,count(*) FROM (
            SELECT c.book,c.chapter FROM cues c LEFT JOIN cue_recordings r
            ON c.book=r.book AND c.chapter=r.chapter AND c.id=r.cue
            LEFT JOIN cue_delivery d ON c.book=d.book AND c.chapter=d.chapter AND c.id=d.cue
            GROUP BY c.book,c.chapter HAVING count(*)=count(r.current) AND max(coalesce(d.pending,0))=0
            ) GROUP BY book"""
            else -> error("不支持的书架排序")
        }
    val values = JSONObject()
    createStatement().use { s ->
        s.executeQuery(sql).use { r ->
            while (r.next()) values.put(r.getLong(1).toString(), r.getLong(2))
        }
    }
    return JSONObject().put("values", values)
}
