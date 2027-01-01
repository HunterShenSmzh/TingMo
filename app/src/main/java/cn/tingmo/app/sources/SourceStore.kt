package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import androidx.core.content.contentValuesOf
import androidx.core.database.sqlite.transaction
import java.util.UUID
import org.json.JSONObject

fun createSourceTables(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS source_profiles(host TEXT PRIMARY KEY,title TEXT NOT NULL,
        content TEXT NOT NULL,enabled INTEGER NOT NULL DEFAULT 1)"""
    )
    // Detached books retain their links if the user removes a rule and later reimports it.
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS source_books(book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
        host TEXT NOT NULL,link TEXT NOT NULL,UNIQUE(host,link))"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS source_entries(ch INTEGER PRIMARY KEY REFERENCES chapters(id) ON DELETE CASCADE,
        link TEXT NOT NULL)"""
    )
}

internal data class SourceProfile(val rule: SourceRule, val enabled: Boolean)

internal data class SourceOrigin(val host: String, val url: String)

internal fun Library.sourceProfiles(): List<SourceProfile> =
    readableDatabase
        .rawQuery("SELECT host,content,enabled FROM source_profiles ORDER BY title", null)
        .use { c ->
            buildList {
                while (c.moveToNext()) {
                    // Rules are verified on import and by the client before a request. Avoid
                    // compiling
                    // every selector again whenever an unrelated book emits a library change.
                    val profile =
                        runCatching {
                            val json = JSONObject(c.getString(1))
                            val originalHttp = json.remove("_httpOrigin") as? String ?: ""
                            val enabled = json.remove("_httpAllowed") == true
                            json.remove("_redirectHosts") // Obsolete local per-domain grants.
                            SourceRule(
                                    json.keys().asSequence().associateWith { json.optString(it) },
                                    declaredHttpHost = originalHttp,
                                    httpEnabled = enabled,
                                )
                                .also {
                                    check(it.origin == c.getString(0))
                                }
                        }
                            .getOrNull() ?: continue
                    add(SourceProfile(profile, c.getInt(2) == 1))
                }
            }
        }

internal fun Library.saveSourceProfiles(list: List<SourceRule>) {
    list.forEach { it.validate() }
    writableDatabase.transaction {
        list.forEach { item ->
            val values =
                contentValuesOf(
                    "host" to item.origin,
                    "title" to item.name,
                    "content" to item.localSourceJson().toString(),
                )
            if (update("source_profiles", values, "host=?", arrayOf(item.origin)) == 0)
                insertOrThrow("source_profiles", null, values)
        }
        rawQuery("SELECT count(*) FROM source_profiles", null).use { c ->
            check(c.moveToFirst() && c.getInt(0) <= SOURCE_PROFILES) { "最多保存 $SOURCE_PROFILES 个站点" }
        }
    }
    changed()
}

private fun SourceRule.localSourceJson() =
    json().also {
        if (canChooseHttp) it.put("_httpOrigin", declaredHttpHost)
        if (httpEnabled) it.put("_httpAllowed", true)
    }

internal fun Library.setSourceHttp(rule: SourceRule, allowed: Boolean) {
    require(rule.canChooseHttp)
    updateSourceAccess(rule, rule.copy(httpEnabled = allowed))
}

private fun Library.updateSourceAccess(rule: SourceRule, next: SourceRule) {
    writableDatabase.transaction {
        val current = sourceProfiles().singleOrNull { it.rule.origin == rule.origin }?.rule
        check(current == rule) { "书源已变化，请重新确认" }
        val updated = next.validate()
        update(
            "source_profiles",
            contentValuesOf("content" to updated.localSourceJson().toString()),
            "host=?",
            arrayOf(rule.origin),
        )
    }
    changed()
}

internal fun Library.setSource(host: String, enabled: Boolean?) {
    if (enabled == null) writableDatabase.delete("source_profiles", "host=?", arrayOf(host))
    else
        writableDatabase.update(
            "source_profiles",
            contentValuesOf("enabled" to if (enabled) 1 else 0),
            "host=?",
            arrayOf(host),
        )
    changed()
}

internal fun Library.sourceOrigin(book: Long): SourceOrigin? =
    readableDatabase
        .rawQuery("SELECT host,link FROM source_books WHERE book=?", arrayOf(book.toString()))
        .use { c ->
            if (c.moveToFirst()) SourceOrigin(c.getString(0), c.getString(1)) else null
        }

private fun SQLiteDatabase.sourceId(rule: SourceRule, url: String): Long? =
    rawQuery("SELECT book FROM source_books WHERE host=? AND link=?", arrayOf(rule.origin, url))
        .use { c ->
            if (c.moveToFirst()) c.getLong(0) else null
        }

internal fun Library.sourceDownloaded(rule: SourceRule, url: String): Pair<Long?, Set<String>> {
    val book = readableDatabase.sourceId(rule, url) ?: return null to emptySet()
    return book to
        readableDatabase
            .rawQuery(
                """SELECT DISTINCT e.link FROM source_entries e
        JOIN chapters c ON c.id=e.ch WHERE c.book=?""",
                arrayOf(book.toString()),
            )
            .use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(0)) }
            }
}

private fun SQLiteDatabase.newSourceBook(rule: SourceRule, info: SourceHit): Long {
    val book =
        insertOrThrow(
            "books",
            null,
            contentValuesOf(
                "name" to info.title.take(160),
                "author" to info.author.take(160),
                "format" to "书源 · ${rule.origin}",
                "identity" to "source-" + UUID.randomUUID(),
                "recent" to System.currentTimeMillis(),
            ),
        )
    insertOrThrow(
        "source_books",
        null,
        contentValuesOf("book" to book, "host" to rule.origin, "link" to info.url),
    )
    if (info.intro.isNotBlank())
        insertOrThrow(
            "shelf_details",
            null,
            contentValuesOf("book" to book, "description" to info.intro.take(4000)),
        )
    val narrator = Actor(NARRATOR, style = "沉稳")
    insertOrThrow(
        "roles",
        null,
        contentValuesOf(
            "book" to book,
            "name" to narrator.name,
            "gender" to narrator.gender,
            "age" to narrator.age,
            "style" to narrator.style,
            "aliases" to "[]",
            "voice" to "",
            "locked" to 0,
        ),
    )
    return book
}

/**
 * One remote chapter commits as a unit. Never replace a chapter ID or invalidate its scripts and
 * notes.
 */
internal fun Library.storeSourceEntry(
    rule: SourceRule,
    info: SourceHit,
    entry: SourceEntry,
    text: String,
    order: Map<String, Int>,
): Long {
    require(text.isNotBlank() && text.length <= 256 * 1024) { "正文长度不符合要求" }
    require(
        rule.readingAddress(info.url).toString() == info.url &&
            rule.readingAddress(entry.url).toString() == entry.url
    )
    val index = order.getValue(entry.url)
    val parts = Importer.text(entry.title, text, custom = Regex("^$")).parts
    val result = writableDatabase.transaction {
        val book = sourceId(rule, info.url) ?: newSourceBook(rule, info)
        val ids = arrayOf(book.toString())
        val size =
            rawQuery("SELECT COUNT(*) FROM chapters WHERE book=?", ids).use { c ->
                c.moveToFirst()
                c.getInt(0)
            }
        var position = size + 1
        rawQuery(
                """SELECT c.num,e.link FROM chapters c JOIN source_entries e ON e.ch=c.id
            WHERE c.book=? ORDER BY c.num""",
                ids,
            )
            .use { c ->
                while (c.moveToNext()) {
                    val url = c.getString(1)
                    if (url == entry.url) return@transaction book
                    if ((order[url] ?: -1) > index) position = minOf(position, c.getInt(0))
                }
            }
        require(size + parts.size <= 30000) { "书籍已达到 3 万章上限" }
        if (position <= size) {
            // Renumber via a disjoint range to satisfy UNIQUE(book,num) at every step.
            execSQL(
                "UPDATE chapters SET num=-num WHERE book=? AND num>=?",
                arrayOf<Any>(book, position),
            )
            execSQL(
                "UPDATE chapters SET num=-num+? WHERE book=? AND num<0",
                arrayOf<Any>(parts.size, book),
            )
        }
        parts.forEachIndexed { i, part ->
            val title = if (i == 0) entry.title else entry.title.take(108) + " · ${i+1}"
            val ch =
                insertOrThrow(
                    "chapters",
                    null,
                    contentValuesOf(
                        "book" to book,
                        "num" to position + i,
                        "title" to title.take(120),
                        "body" to part.body,
                        "chars" to part.body.length,
                    ),
                )
            classifyChapter(this, ch, part.copy(name = title))
            insertOrThrow("source_entries", null, contentValuesOf("ch" to ch, "link" to entry.url))
        }
        book
    }
    changed()
    return result
}
