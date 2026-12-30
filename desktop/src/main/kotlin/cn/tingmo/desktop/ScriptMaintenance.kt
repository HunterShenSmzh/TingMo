package cn.tingmo.desktop

import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.json.JSONArray
import org.json.JSONObject

internal fun Connection.scriptReview(
    params: JSONObject,
    textFor: (Long, Int) -> String,
): JSONObject {
    val book = params.getLong("book")
    require(book > 0) { "请选择书籍" }
    return when (params.getString("action")) {
        "issues" -> issuePage(book, params, textFor)
        "check" -> checkIssue(book, params, textFor)
        "chapters" -> scriptChapters(book)
        "planReset",
        "reset" -> changeScript(book, params, true)
        "planRename",
        "rename" -> changeScript(book, params, false)
        else -> throw IllegalArgumentException("不支持的台本操作")
    }
}

private fun Connection.scriptChapters(book: Long): JSONObject {
    val items = JSONArray()
    prepareStatement(
            """SELECT c.chapter,h.title,count(*),count(r.current),count(f.cue)
           FROM cues c JOIN chapters h ON c.book=h.book AND c.chapter=h.num
           LEFT JOIN cue_recordings r ON r.book=c.book AND r.chapter=c.chapter AND r.cue=c.id
           LEFT JOIN cue_flags f ON f.book=c.book AND f.chapter=c.chapter AND f.cue=c.id
           WHERE c.book=? GROUP BY c.chapter ORDER BY c.chapter"""
        )
        .use {
            it.setLong(1, book)
            it.executeQuery().use { r ->
                while (r.next()) items.put(
                    JSONObject()
                        .put("chapter", r.getInt(1))
                        .put("title", r.getString(2))
                        .put("lines", r.getInt(3))
                        .put("recorded", r.getInt(4))
                        .put("flags", r.getInt(5))
                )
            }
        }
    return JSONObject().put("chapters", items)
}

private fun JSONObject.chapterIds(): List<Int> {
    val selected = getJSONArray("chapters")
    require(selected.length() in 1..30000) { "请选择要重置的章节" }
    val ids =
        List(selected.length()) { i ->
            val n = selected.get(i)
            require(n is Number && n.toInt() in 1..30000 && n.toDouble() == n.toInt().toDouble()) {
                "章节序号无效"
            }
            n.toInt()
        }
    require(ids.distinct().size == ids.size) { "请勿重复选择章节" }
    return ids.sorted()
}

private fun JSONObject.roleField(name: String): String {
    val value = getString(name).trim()
    require(
        value.length in 1..64 &&
            value.none { it.isISOControl() } &&
            value.lastOrNull()?.isHighSurrogate() != true
    ) {
        "请填写 1 至 64 个字符的角色名"
    }
    return value
}

private fun MessageDigest.row(vararg data: Any?) {
    update(JSONArray(data.toList()).toString().toByteArray())
    update(10.toByte())
}

// Only integer chapter identifiers validated above are interpolated. All text is bound. The
// second phase compares every affected script and recording against the exact confirmed preview.
private fun Connection.changeScript(book: Long, p: JSONObject, reset: Boolean): JSONObject =
    transaction {
        val selected = if (reset) p.chapterIds() else emptyList()
        val old = if (reset) "" else p.roleField("from")
        val target = if (reset) "" else p.roleField("to")
        if (!reset) require(old != target) { "原角色和目标角色相同" }
        val series = bookSeries(book)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.row(book, series, old, target, reset)
        val affected = linkedSetOf<Int>()
        var count = 0
        var recorded = 0
        var previous = 0
        var flags = 0
        var revisions = 0
        var jumps = 0
        var targetCount = 0
        val selection =
            if (reset) "c.chapter IN (" + selected.joinToString(",") + ")" else "c.role=?"
        prepareStatement(
                """SELECT c.chapter,c.id,c.start,c.end,c.role,c.mood,c.pause,c.speech,c.checked,
            r.current,r.previous,f.updated,d.spec,d.pending,v.signature
           FROM cues c
           LEFT JOIN cue_recordings r ON r.book=c.book AND r.chapter=c.chapter AND r.cue=c.id
           LEFT JOIN cue_flags f ON f.book=c.book AND f.chapter=c.chapter AND f.cue=c.id
           LEFT JOIN cue_delivery d ON d.book=c.book AND d.chapter=c.chapter AND d.cue=c.id
           LEFT JOIN cue_reviews v ON v.book=c.book AND v.chapter=c.chapter AND v.cue=c.id
           WHERE c.book=? AND $selection ORDER BY c.chapter,c.id"""
            )
            .use {
                it.setLong(1, book)
                if (!reset) it.setString(2, old)
                it.executeQuery().use { r ->
                    while (r.next()) {
                        count++
                        affected += r.getInt(1)
                        if (r.getString(10) != null) recorded++
                        if (r.getString(11) != null) previous++
                        if (r.getString(12) != null) flags++
                        if (
                            r.getString(8).isNotBlank() ||
                                r.getBoolean(9) ||
                                r.getString(13) != null ||
                                r.getString(15) != null
                        )
                            revisions++
                        digest.row(*(1..15).map { r.getString(it) }.toTypedArray())
                    }
                }
            }
        require(count > 0 && (!reset || selected == affected.toList())) { "台本范围已变化，请重新选择" }
        var casting: JSONObject? = null
        var merging = false
        if (reset) {
            prepareStatement(
                    "SELECT seq,chapter,cue FROM listen_history WHERE book=? AND chapter IN (" +
                        selected.joinToString(",") +
                        ") ORDER BY seq"
                )
                .use {
                    it.setLong(1, book)
                    it.executeQuery().use { r ->
                        while (r.next()) {
                            jumps++
                            digest.row(r.getLong(1), r.getInt(2), r.getInt(3))
                        }
                    }
                }
        } else {
            targetCount =
                prepareStatement("SELECT count(*) FROM cues WHERE book=? AND role=?").use {
                    it.setLong(1, book)
                    it.setString(2, target)
                    it.executeQuery().use { r ->
                        r.next()
                        r.getInt(1)
                    }
                }
            val state = castState()
            digest.row(targetCount, state.toString())
            val result = renameActor(state, book, series, old, target, targetCount)
            casting = result.first
            merging = result.second
        }
        val revision = HexFormat.of().formatHex(digest.digest())
        val plan =
            JSONObject()
                .put("revision", revision)
                .put("chapters", JSONArray(affected))
                .put("lines", count)
                .put("recorded", recorded)
                .put("previous", previous)
                .put("flags", flags)
                .put("revisions", revisions)
                .put("jumps", jumps)
                .put("merge", merging)
                .put("targetCount", targetCount)
        if (p.getString("action").startsWith("plan")) return@transaction plan
        require(p.optBoolean("confirm") && p.optString("revision") == revision) {
            "台本、录音或角色已变化，请重新预览并确认"
        }
        if (reset) {
            // Cascades remove the selected cue references, marks, history and takes. The original
            // chapters, source offsets, bookmarks, other chapters and shared audio files survive.
            prepareStatement(
                    "DELETE FROM cues WHERE book=? AND chapter IN (" +
                        selected.joinToString(",") +
                        ")"
                )
                .use {
                    it.setLong(1, book)
                    check(it.executeUpdate() == count)
                }
        } else {
            prepareStatement("UPDATE cues SET role=?,checked=0 WHERE book=? AND role=?").use {
                it.setString(1, target)
                it.setLong(2, book)
                it.setString(3, old)
                check(it.executeUpdate() == count)
            }
            if (casting != null) {
                val text = casting.toString()
                require(text.toByteArray().size <= 4 * 1024 * 1024) { "角色资料过大，请先整理本书档案" }
                prepareStatement(
                        "INSERT OR REPLACE INTO desktop_state(name,data) VALUES('casting',?)"
                    )
                    .use {
                        it.setString(1, text)
                        it.executeUpdate()
                    }
            }
        }
        plan.put("changed", true)
    }

private fun JSONObject.copyFor(book: Long, target: String): JSONObject {
    val next = JSONObject(toString())
    next.remove("series")
    return next.put("book", book).put("role", target)
}

/**
 * Keep target voice choices on merge. Never rename a shared series actor or another volume's
 * binding. A local rename may use a copy of the original series profile for this book only.
 */
private fun renameActor(
    state: JSONObject,
    book: Long,
    series: String,
    from: String,
    to: String,
    count: Int,
): Pair<JSONObject?, Boolean> {
    val bindings = state.rows("bindings")
    val profiles = state.rows("profiles")
    fun JSONObject.local() = optLong("book") == book
    fun JSONObject.matches(name: String) = roleName(optString("role")) == roleName(name)
    val local = profiles.filter { it.local() }
    val shared = profiles.filter { series.isNotEmpty() && it.optString("series") == series }
    val source = local.firstOrNull { it.matches(from) } ?: shared.firstOrNull { it.matches(from) }
    val target = local.firstOrNull { it.matches(to) } ?: shared.firstOrNull { it.matches(to) }
    val existing = bindings.firstOrNull { it.local() && it.matches(to) }
    val previous = bindings.firstOrNull { it.local() && it.optString("role") == from }
    val merge =
        count > 0 ||
            target != null && target !== source ||
            existing != null && existing !== previous
    if (from == "旁白" || to == "旁白" || source == null && previous == null) return null to merge
    val newBindings = bindings.filterNot { it === previous }.toMutableList()
    if (
        previous != null &&
            (existing == null || existing === previous) &&
            (!merge || target?.optString("voice").isNullOrBlank())
    )
        newBindings.add(previous.copyFor(book, to))
    if (source != null) {
        val next = (target ?: source).copyFor(book, to)
        val names =
            (target?.aliases().orEmpty() + source.aliases() + from)
                .distinctBy { roleName(it) }
                .filter { roleName(it) != roleName(to) && it != "对白" && it != "旁白" }
        require(names.size <= 32) { "合并后别名超过 32 个，请先整理档案" }
        next.put("aliases", JSONArray(names))
        val other = profiles.filterNot { it.local() && (it === source || it === target) }
        val reserved = (listOf(to) + names).mapTo(hashSetOf()) { roleName(it) }
        for (actor in other.filter { it.local() }) {
            require((actor.aliases() + actor.optString("role")).none { roleName(it) in reserved }) {
                "修改后与「" + actor.optString("role") + "」的姓名或别名冲突，请先整理档案"
            }
        }
        state.put("profiles", JSONArray(other + next))
    }
    state.put("bindings", JSONArray(newBindings))
    return state to merge
}
