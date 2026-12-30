package cn.tingmo.desktop

import cn.tingmo.app.SourceRule
import java.sql.Connection

private val publicQueryKeys =
    setOf(
        "id",
        "bid",
        "cid",
        "book",
        "bookid",
        "book_id",
        "chapter",
        "chapterid",
        "chapter_id",
        "articleid",
        "article_id",
        "novelid",
        "novel_id",
        "p",
        "page",
    )
private val numericId = Regex("[0-9]{1,18}")
private val privatePart =
    Regex(
        "(?:^|[^a-z])(?:user(?:s|id)?|uid|account|me|profile|member(?:s|id)?|login|private|password|access|auth(?:orization)?|token|key|apikey|session(?:id)?|cookie|secret|signature|sign|sid|email)(?:$|[^a-z])"
    )
private val opaqueId = Regex("[A-Za-z0-9_-]{32,}")
private val readableSegment = Regex("[\\p{L}\\p{M}\\p{N}_.~-]{0,160}")

/**
 * Persist public catalog identifiers only. Reuse the reader's domain and HTTPS policy without
 * making a request. Fail closed for unknown query parameters, opaque identifiers and user paths.
 */
internal fun portableSourceLink(host: String, url: String): Boolean {
    if (host.length !in 3..253 || url.length !in 1..3072) return false
    return runCatching {
            val rule = SourceRule(mapOf("base" to "https://$host/"))
            if (rule.origin != host) return false
            val resource = rule.link(rule.base, url)
            if (resource.toString() != url || resource.querySize > 4) return false
            if (
                resource.queryParameterNames.any { key ->
                    key.lowercase() !in publicQueryKeys ||
                        !numericId.matches(
                            resource.queryParameterValues(key).singleOrNull().orEmpty()
                        )
                }
            )
                return false
            resource.pathSegments.all { part ->
                readableSegment.matches(part) &&
                    !privatePart.containsMatchIn(part.lowercase()) &&
                    !opaqueId.containsMatchIn(part)
            }
        }
        .getOrDefault(false)
}

/**
 * Never copy a rule, local path or HTTP capability. Preserve an association only when every chapter
 * is mapped exactly once. Keeping a partial catalog would move old scripts under the wrong chapter
 * on the next update. Unsafe links leave that book readable offline.
 */
internal fun Connection.copySourceLinks(mobile: Boolean) {
    val destination = if (mobile) "" else "portable."
    val sourceBooks = if (mobile) "m_source_books" else "main.source_books"
    val metadata = if (mobile) "b.title,d.author" else "s.title,s.author"
    val entries =
        if (mobile)
            "SELECT c.num AS chapter,e.link FROM m_chapters c LEFT JOIN m_source_entries e ON e.ch=c.id WHERE c.book=? ORDER BY c.num"
        else
            "SELECT c.num AS chapter,e.link FROM main.chapters c LEFT JOIN main.source_entries e ON e.book=c.book AND e.chapter=c.num WHERE c.book=? ORDER BY c.num"
    val books =
        """SELECT s.book,s.host,s.link,$metadata
        FROM (SELECT *,count(*) OVER(PARTITION BY book) AS by_book,
             count(*) OVER(PARTITION BY host,link) AS by_link FROM $sourceBooks) s
        JOIN books b ON b.id=s.book LEFT JOIN book_details d ON d.book=b.id
        WHERE by_book=1 AND by_link=1"""
    prepareStatement(entries).use { chapters ->
        prepareStatement(
                "INSERT INTO ${destination}source_books(book,host,link,title,author) VALUES(?,?,?,?,?)"
            )
            .use { add ->
                prepareStatement(
                        "INSERT INTO ${destination}source_entries(book,chapter,link) SELECT ?,chapter,link FROM ($entries)"
                    )
                    .use { insert ->
                        createStatement().use { statement ->
                            statement.executeQuery(books).use { rows ->
                                while (rows.next()) {
                                    val id = rows.getLong(1)
                                    val host = rows.getString(2)
                                    val url = rows.getString(3)
                                    val title = rows.getString(4)
                                    val author = rows.getString(5).orEmpty()
                                    if (
                                        title.isBlank() ||
                                            title.length > 160 ||
                                            author.length > 120 ||
                                            !portableSourceLink(host, url)
                                    )
                                        continue
                                    chapters.setLong(1, id)
                                    val valid =
                                        chapters.executeQuery().use checkLinks@{ row ->
                                            var number = 0
                                            var last = ""
                                            while (row.next()) {
                                                val link =
                                                    row.getString(2) ?: return@checkLinks false
                                                if (
                                                    ++number > 30000 ||
                                                        row.getInt(1) != number ||
                                                        link != last &&
                                                            !portableSourceLink(host, link)
                                                )
                                                    return@checkLinks false
                                                last = link
                                            }
                                            number > 0
                                        }
                                    if (!valid) continue
                                    add.setLong(1, id)
                                    add.setString(2, host)
                                    add.setString(3, url)
                                    add.setString(4, title)
                                    add.setString(5, author)
                                    add.executeUpdate()
                                    insert.setLong(1, id)
                                    insert.setLong(2, id)
                                    insert.executeUpdate()
                                }
                            }
                        }
                    }
            }
    }
}
