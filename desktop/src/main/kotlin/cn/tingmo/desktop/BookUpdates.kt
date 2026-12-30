package cn.tingmo.desktop

import cn.tingmo.app.Importer
import cn.tingmo.app.Part
import cn.tingmo.app.SourceRule
import java.io.File
import java.sql.Connection
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Only the native source browser can invoke this service. A renderer receives book numbers and
 * chapter ordinals; neither stored links nor absolute file names are accepted from it.
 */
internal class BookUpdates(
    private val db: Connection,
    private val dir: File,
    private val journal: BookJournal,
    private val art: ChapterArt,
) {
    init {
        db.createStatement().use {
            it.execute(
                """CREATE TABLE IF NOT EXISTS source_books(
                   book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
                   host TEXT NOT NULL,link TEXT NOT NULL,title TEXT NOT NULL,author TEXT NOT NULL,
                   UNIQUE(host,link))"""
            )
            it.execute(
                """CREATE TABLE IF NOT EXISTS source_entries(
                   book INTEGER NOT NULL, chapter INTEGER NOT NULL, link TEXT NOT NULL,
                   PRIMARY KEY(book,chapter),
                   FOREIGN KEY(book,chapter) REFERENCES chapters(book,num) ON DELETE CASCADE)"""
            )
        }
    }

    fun execute(params: JSONObject): JSONObject =
        when (params.getString("action")) {
            "subscriptions" -> subscriptions()
            "origin" -> origin(params.getLong("book"))
            "lookup" -> {
                val id = find(params.getString("host"), params.getString("url"))
                if (id == null) JSONObject() else origin(id)
            }
            "network" -> network(params)
            "inspect",
            "merge",
            "copy" -> localEdition(db, dir, journal, art, params)
            else -> throw IllegalArgumentException("不支持的书籍更新方式")
        }

    private fun subscriptions(): JSONObject {
        val books = JSONArray()
        db.createStatement().use {
            it.executeQuery(
                    """SELECT s.book,s.host,b.title,count(DISTINCT e.link)
                    FROM source_books s JOIN books b ON b.id=s.book
                    JOIN source_entries e ON e.book=s.book
                    LEFT JOIN book_details d ON d.book=s.book
                    WHERE coalesce(d.hidden,0)=0 GROUP BY s.book ORDER BY s.book DESC"""
                )
                .use { row ->
                    while (row.next()) books.put(
                        JSONObject()
                            .put("id", row.getLong(1))
                            .put("host", row.getString(2))
                            .put("title", row.getString(3))
                            .put("count", row.getInt(4))
                    )
                }
        }
        return JSONObject().put("books", books)
    }

    private fun find(host: String, url: String): Long? =
        db.prepareStatement("SELECT book FROM source_books WHERE host=? AND link=?").use {
            it.setString(1, host)
            it.setString(2, url)
            it.executeQuery().use { row -> if (row.next()) row.getLong(1) else null }
        }

    private fun links(book: Long): List<String> =
        db.prepareStatement("SELECT link FROM source_entries WHERE book=? ORDER BY chapter").use {
            it.setLong(1, book)
            it.executeQuery().use { row -> buildList { while (row.next()) add(row.getString(1)) } }
        }

    private fun origin(book: Long): JSONObject =
        db.prepareStatement("SELECT host,link,title,author FROM source_books WHERE book=?")
            .use {
                it.setLong(1, book)
                it.executeQuery().use { row ->
                    require(row.next()) { "此书未关联书源" }
                    JSONObject()
                        .put("book", book)
                        .put("host", row.getString(1))
                        .put("url", row.getString(2))
                        .put("title", row.getString(3))
                        .put("author", row.getString(4))
                }
            }
            .put("links", JSONArray(links(book).distinct()))

    private fun network(input: JSONObject): JSONObject {
        val host = input.getString("host")
        val rule = SourceRule(mapOf("base" to "https://$host/"))
        require(host == rule.origin) { "书源站点不匹配" }
        fun localLink(url: String): String {
            require(rule.link(rule.base, url).toString() == url) { "章节链接不属于当前站点" }
            return url
        }
        val url = localLink(input.getString("url"))
        val title = input.getString("title").trim().bounded(160)
        val author = input.optString("author").trim().bounded(120)
        val order = input.getJSONArray("order")
        val entries = input.getJSONArray("entries")
        val allowReorder = input.optBoolean("allowReorder")
        require(
            title.isNotEmpty() &&
                order.length() in 1..30000 &&
                entries.length() in 0..100 &&
                (entries.length() > 0 || allowReorder)
        ) {
            "每次请选择 1 至 100 章"
        }
        val rank = mutableMapOf<String, Int>()
        for (i in 0 until order.length()) {
            val key = order.getString(i)
            require(key.length in 1..3072 && rank.put(key, i) == null) { "目录含重复链接，请检查书源规则" }
        }
        val existing = find(host, url)
        require(input.optLong("book", 0L) == (existing ?: 0L)) { "本地书架已变化，请重新检查目录" }
        val saved = existing?.let { links(it) }.orEmpty()
        val have = saved.toSet()
        val known = saved.mapNotNull { rank[it] }
        require(saved.isEmpty() || known.isNotEmpty()) { "站点已更换全部章节链接，无法安全合并，请另存" }
        val reorder = known.zipWithNext().any { it.first > it.second }
        require(!reorder || (allowReorder && known.size == saved.size)) {
            "站点调整了原有目录，需核对全部已存章节地址后再调整顺序。"
        }
        // Split parts share a single URL. Stable sorting keeps every part in its original order.
        // Unknown links can be retained during gap filling, but cannot be placed in a permutation.
        val previous =
            if (reorder) saved.indices.sortedBy { rank.getValue(saved[it]) }
            else saved.indices.toList()
        if (existing != null) {
            val prior = origin(existing)
            require(
                prior.getString("title") == title &&
                    (author.isEmpty() ||
                        prior.getString("author").let { it.isEmpty() || it == author })
            ) {
                "站点的书名或作者已发生变化，请核对后另存"
            }
        }
        val moves = IntArray(saved.size)
        val fresh = mutableListOf<RemotePart>()
        var index = 0
        var last = -1
        var characters = 0
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val position = entry.getInt("index")
            require(position in 0 until order.length() && position > last) { "所选章节顺序不正确" }
            last = position
            val link = localLink(order.getString(position))
            if (link in have) continue
            val body = entry.getString("body")
            val name = entry.getString("title").trim().bounded(120)
            characters += body.length
            require(
                name.isNotEmpty() &&
                    body.isNotBlank() &&
                    body.length <= 256 * 1024 &&
                    characters <= 2_000_000
            ) {
                "正文或章名过长，请减少所选章节"
            }
            // A removed remote URL remains on the bookshelf in its original relative position.
            while (index < saved.size && (rank[saved[previous[index]]] ?: -1) < position) {
                moves[previous[index]] = index + fresh.size + 1
                index++
            }
            val parts = Importer.text(name, body, custom = Regex("(?!)")).parts
            for ((n, part) in parts.withIndex()) {
                val heading = if (n == 0) name else name.bounded(105) + " · " + (n + 1)
                fresh += RemotePart(index + fresh.size + 1, Part(heading, part.body), link)
            }
        }
        while (index < saved.size) {
            moves[previous[index]] = index + fresh.size + 1
            index++
        }
        require(saved.size + fresh.size <= 30000) { "书籍已达到 3 万节上限" }
        if (fresh.isEmpty() && !reorder) {
            require(existing != null) { "没有可导入的正文。" }
            return JSONObject().put("id", existing).put("changed", false)
        }
        return db.transaction {
            val id =
                existing
                    ?: db.newEdition(
                        journal,
                        title,
                        author,
                        "书源 · $host",
                        "source-" + UUID.randomUUID(),
                    )
            if (existing == null)
                db.prepareStatement(
                        "INSERT INTO source_books(book,host,link,title,author) VALUES(?,?,?,?,?)"
                    )
                    .use {
                        it.setLong(1, id)
                        it.setString(2, host)
                        it.setString(3, url)
                        it.setString(4, title)
                        it.setString(5, author)
                        it.executeUpdate()
                    }
            if (existing == null) {
                val intro = input.optString("intro").replace("\u0000", "").trim().bounded(4000)
                if (intro.isNotEmpty()) db.writeDescription(id, intro)
            }
            db.moveChapters(id, moves)
            db.prepareStatement("INSERT INTO source_entries(book,chapter,link) VALUES(?,?,?)").use {
                for ((num, part, link) in fresh) {
                    db.addChapter(id, num, part)
                    it.setLong(1, id)
                    it.setInt(2, num)
                    it.setString(3, link)
                    it.executeUpdate()
                }
            }
            JSONObject().put("id", id).put("changed", true).put("added", fresh.size)
        }
    }
}

private data class RemotePart(val number: Int, val part: Part, val link: String)

internal fun String.bounded(max: Int) = take(validOffset(this, max))

internal fun Connection.newEdition(
    journal: BookJournal,
    title: String,
    author: String,
    format: String,
    fingerprint: String,
): Long {
    val id =
        prepareStatement(INSERT_BOOK_SQL + " RETURNING id").use {
            it.setString(1, title)
            it.setString(2, format)
            it.setString(3, fingerprint)
            it.executeQuery().use { row ->
                check(row.next())
                row.getLong(1)
            }
        }
    if (author.isNotBlank()) journal.putDetails(id, BookDetails(author = author.bounded(120)))
    return id
}

internal fun Connection.addChapter(book: Long, number: Int, part: Part) {
    prepareStatement("INSERT INTO chapters(book,num,title,body) VALUES(?,?,?,?)").use {
        it.setLong(1, book)
        it.setInt(2, number)
        it.setString(3, part.name)
        it.setString(4, part.body)
        it.executeUpdate()
    }
    rememberUnits(book, number, part.body.length)
    if (part.epubType.isNotBlank())
        prepareStatement("INSERT INTO chapter_types(book,chapter,kind) VALUES(?,?,?)").use {
            it.setLong(1, book)
            it.setInt(2, number)
            it.setString(3, part.epubType.bounded(80))
            it.executeUpdate()
        }
}

/** Move stable rows, never copy/delete a chapter. Defer composite FK checks only until commit. */
internal fun Connection.moveChapters(book: Long, moves: IntArray) {
    val first = moves.indices.firstOrNull { moves[it] != it + 1 } ?: return
    require(moves.all { it in 1..30000 } && moves.toSet().size == moves.size) {
        "新目录顺序不兼容，已保留原书"
    }
    val refs =
        listOf(
            "chapters",
            "reading",
            "positions",
            "bookmarks",
            "cues",
            "cue_recordings",
            "recording_scripts",
            "cue_delivery",
            "studio_positions",
            "listening",
            "listen_history",
            "cue_flags",
            "cue_reviews",
            "sound_plans",
            "bookmark_notes",
            "chapter_art",
            "chapter_types",
            "source_entries",
        ) + if (hasCompressionIndex()) listOf("mp3_pending") else emptyList()
    createStatement().use {
        it.execute("PRAGMA defer_foreign_keys=ON")
        it.execute(
            "CREATE TEMP TABLE IF NOT EXISTS update_moves(old INTEGER PRIMARY KEY, dest INTEGER NOT NULL)"
        )
        it.execute("DELETE FROM temp.update_moves")
    }
    prepareStatement("INSERT INTO temp.update_moves(old,dest) VALUES(?,?)").use {
        for (index in first until moves.size) {
            it.setInt(1, index + 1)
            it.setInt(2, moves[index])
            it.addBatch()
        }
        it.executeBatch()
    }
    for (table in refs) {
        val key = if (table == "chapters") "num" else "chapter"
        prepareStatement("UPDATE $table SET $key=-$key WHERE book=? AND $key>=?").use {
            it.setLong(1, book)
            it.setInt(2, first + 1)
            it.executeUpdate()
        }
        prepareStatement(
                "UPDATE $table SET $key=(SELECT dest FROM temp.update_moves WHERE old=-$key) WHERE book=? AND $key<0"
            )
            .use {
                it.setLong(1, book)
                it.executeUpdate()
            }
    }
    val language = shelfState("language") ?: return
    val info = language.optJSONObject("books")?.optJSONObject(book.toString()) ?: return
    val scenes = info.optJSONArray("scenes") ?: return
    val updated =
        List(scenes.length()) { i ->
                val scene = scenes.getJSONObject(i)
                val number = scene.getInt("chapter")
                require(number in 1..moves.size) { "章节前情指向不存在的章节，请先核对。" }
                scene.put("chapter", moves[number - 1])
            }
            .sortedBy { it.getInt("chapter") }
    info.put("scenes", JSONArray(updated))
    saveShelfState("language", language)
}
