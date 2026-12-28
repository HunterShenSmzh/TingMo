package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import androidx.core.content.contentValuesOf
import androidx.core.database.sqlite.transaction
import java.text.Normalizer

internal val seriesTables =
    listOf("series", "series_books", "series_people", "series_local", "volume_dict")

internal fun createSeriesTables(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS series(id INTEGER PRIMARY KEY AUTOINCREMENT,
        title TEXT NOT NULL UNIQUE,dict TEXT NOT NULL DEFAULT '')"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS series_books(
        book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
        sid INTEGER NOT NULL REFERENCES series(id) ON DELETE CASCADE,ord INTEGER NOT NULL,
        UNIQUE(sid,ord))"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS series_people(
        sid INTEGER NOT NULL REFERENCES series(id) ON DELETE CASCADE,
        name TEXT NOT NULL,gender TEXT NOT NULL,age TEXT NOT NULL,style TEXT NOT NULL,
        aliases TEXT NOT NULL,voice TEXT NOT NULL,locked INTEGER NOT NULL,priority INTEGER NOT NULL,
        lead INTEGER NOT NULL,brief TEXT NOT NULL,breeze TEXT NOT NULL,
        traits TEXT NOT NULL,relations TEXT NOT NULL,habits TEXT NOT NULL,PRIMARY KEY(sid,name))"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS series_local(
        book INTEGER NOT NULL REFERENCES series_books(book) ON DELETE CASCADE,
        name TEXT NOT NULL,PRIMARY KEY(book,name))"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS volume_dict(
        book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,dict TEXT NOT NULL)"""
    )
}

data class Series(val id: Long, val title: String, val books: List<Long>) {
    fun neighbor(book: Long, step: Int): Long? {
        val i = books.indexOf(book)
        return if (i < 0) null else books.getOrNull(i + step)
    }
}

internal data class VolumeTitle(val series: String, val number: Int)

private val volumePattern =
    Regex(
        """(?i)^(.+?)[\s_·.\-\[（(【]*(?:第\s*([零〇一二两三四五六七八九十百0-9]+)\s*[卷册部集]|(?:vol(?:ume)?\.?|卷)\s*([0-9]{1,3})(?![0-9])|([0-9]{1,3})\s*[卷册]|[\s_\-]+([0-9]{1,3})(?=[\s_\-:：.\]）)]|$))"""
    )

internal fun volumeTitle(name: String): VolumeTitle? =
    volumePattern.find(Normalizer.normalize(name.trim(), Normalizer.Form.NFKC))?.let(::parseVolume)

internal fun shelfCaption(name: String): VolumeCaption {
    if (name.length <= 12) return VolumeCaption(name)
    val normalized = Normalizer.normalize(name.trim(), Normalizer.Form.NFKC)
    val match = volumePattern.find(normalized) ?: return VolumeCaption(name)
    val volume = parseVolume(match) ?: return VolumeCaption(name)
    val subtitle = normalized.substring(match.range.last + 1)
        .trimStart(' ', '_', '·', '.', '-', ':', ']', ')', '】')
    return VolumeCaption(subtitle.ifBlank { volume.series }, volume.number)
}

private fun parseVolume(match: MatchResult): VolumeTitle? {
    val title = match.groupValues[1].trim(' ', '_', '-', '·', '.', '[', ']', '【', '】', '《', '》')
    if (title.isBlank()) return null
    val raw = match.groupValues.drop(2).first { it.isNotEmpty() }
    val number =
        raw.toIntOrNull()
            ?: run {
                var sum = 0
                var n = 0
                for (c in raw.replace('两', '二').replace('〇', '零')) {
                    if (c == '十' || c == '百') {
                        sum += maxOf(n, 1) * (if (c == '百') 100 else 10)
                        n = 0
                    } else n = n * 10 + "零一二三四五六七八九".indexOf(c)
                    if (sum + n > 999) return null
                }
                sum + n
            }
    return VolumeTitle(title, number)
}

internal fun seriesSuggestions(books: List<Book>, existing: List<Series>): List<Series> {
    val assigned = existing.flatMap { it.books }.toSet()
    val titles = books.associate { it.id to volumeTitle(it.name) }
    return books
        .filter { it.id !in assigned && titles[it.id] != null }
        .groupBy { titles.getValue(it.id)!!.series }
        .mapNotNull { (title, group) ->
            val current = existing.singleOrNull { it.title.equals(title, true) }
            val sorted = group.sortedBy { titles[it.id]?.number }.map { it.id }
            if (current == null && sorted.size < 2) return@mapNotNull null
            // Never reorder a sequence the reader already curated.
            if (current == null) Series(0, title, sorted)
            else current.copy(books = current.books + sorted)
        }
}

/** Keep a curated order when appending. For a new set, use volume numbers only if unambiguous. */
internal fun mergeVolumes(books: List<Book>, existing: List<Series>): Series {
    val ids = books.map { it.id }.distinct()
    require(ids.size >= 2) { "请至少选择两本书" }
    val members = ids.toSet()
    val targets = existing.filter { it.books.any(members::contains) }
    require(targets.size <= 1) { "选中的书分属不同系列，请先从原系列移出" }
    targets.singleOrNull()?.let { s ->
        return s.copy(books = (s.books + ids).distinct())
    }
    val numbered = seriesSuggestions(books, emptyList()).singleOrNull()
    val common =
        books
            .map { it.name }
            .reduce { a, b -> a.commonPrefixWith(b) }
            .trim(' ', '_', '-', '·', '.', '【', '《')
            .removeSuffix("第")
            .trim()
    val title =
        if (numbered?.books?.size == ids.size) numbered.title
        else common.takeIf { it.length >= 2 } ?: books.first().name
    val base = title.trim().take(80).ifBlank { "新系列" }
    val names = existing.map { it.title }.toSet()
    val unique =
        generateSequence(1) { it + 1 }
            .map {
                if (it == 1) base else base.take(80 - " ($it)".length) + " ($it)"
            }
            .first { it !in names }
    return Series(0, unique, numbered?.books?.takeIf { it.size == ids.size } ?: ids)
}

internal fun Library.allSeries(): List<Series> {
    val titles = linkedMapOf<Long, String>()
    val volumes = mutableMapOf<Long, MutableList<Long>>()
    readableDatabase
        .rawQuery(
            """SELECT s.id,s.title,v.book FROM series s LEFT JOIN series_books v
        ON v.sid=s.id ORDER BY s.id,v.ord""",
            null,
        )
        .use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                titles[id] = c.getString(1)
                if (!c.isNull(2)) volumes.getOrPut(id) { mutableListOf() }.add(c.getLong(2))
            }
        }
    return titles.map { (id, title) -> Series(id, title, volumes[id].orEmpty()) }
}

internal fun Library.seriesId(book: Long): Long? =
    readableDatabase
        .rawQuery("SELECT sid FROM series_books WHERE book=?", arrayOf(book.toString()))
        .use { if (it.moveToFirst()) it.getLong(0) else null }

internal fun Library.seriesFor(book: Long): Series? {
    val sid = seriesId(book) ?: return null
    return allSeries().firstOrNull { it.id == sid }
}

internal fun Library.volumeEdge(book: Long, step: Int): Chapter? {
    val target = seriesFor(book)?.neighbor(book, step) ?: return null
    val chapters = chapters(target)
    return if (step > 0) chapters.firstOrNull() else chapters.lastOrNull()
}

internal fun Library.saveSeries(value: Series): Long {
    val title = value.title.trim()
    val books = value.books
    require(title.length in 1..80 && books.isNotEmpty()) { "请填写系列名并至少选择一卷" }
    require(books.distinct().size == books.size) { "同一本书不能重复加入" }
    val sid = writableDatabase.transaction {
        val all = allSeries()
        require(all.none { it.id != value.id && it.title == title }) { "系列名已存在" }
        require(books.none { book -> seriesId(book)?.let { it != value.id } == true }) {
            "请先从原系列移出这本书"
        }
        val row = contentValuesOf("title" to title)
        val id =
            if (value.id == 0L) insertOrThrow("series", null, row)
            else {
                check(update("series", row, "id=?", arrayOf(value.id.toString())) == 1) { "系列不存在" }
                // Keep membership rows for retained books, including their local voice overrides.
                val old = all.single { it.id == value.id }
                val removed = old.books - books.toSet()
                rememberDetached(removed)
                for (book in removed) delete(
                    "series_books",
                    "book=?",
                    arrayOf(book.toString()),
                )
                execSQL("UPDATE series_books SET ord=-ord-1 WHERE sid=?", arrayOf<Any>(value.id))
                value.id
            }
        books.forEachIndexed { order, book ->
            if (
                update(
                    "series_books",
                    contentValuesOf("ord" to order),
                    "book=?",
                    arrayOf(book.toString()),
                ) == 0
            )
                execSQL(
                    "INSERT INTO series_books(book,sid,ord) VALUES(?,?,?)",
                    arrayOf<Any>(book, id, order),
                )
        }
        registerSeriesCast(id, books)
        id
    }
    changed()
    return sid
}

/** Moving a volume must not re-register the cast or replace any membership row. */
internal fun Library.reorderVolumes(original: Series, order: List<Long>) {
    require(order.size == original.books.size && order.toSet() == original.books.toSet()) {
        "卷序与系列不匹配"
    }
    if (original.books == order) return
    storeVolumeOrder(original, order)
}

/** Detach exactly one volume. Keep the series profile even when its last book leaves. */
internal fun Library.moveToShelf(original: Series, book: Long) {
    require(book in original.books) { "这本书不在该系列中" }
    storeVolumeOrder(original, original.books - book, book)
}

private fun Library.storeVolumeOrder(original: Series, order: List<Long>, detached: Long? = null) {
    writableDatabase.transaction {
        check(allSeries().find { it.id == original.id }?.books == original.books) {
            "系列已变化，请重新排列"
        }
        if (detached != null) {
            rememberDetached(listOf(detached))
            check(
                delete(
                    "series_books",
                    "sid=? AND book=?",
                    arrayOf(original.id.toString(), detached.toString()),
                ) == 1
            )
        }
        writeOrdinals(original.id, order)
    }
    changed()
}

// Keep membership rows and their local cast overrides. Stage positions to avoid UNIQUE(sid,ord).
private fun SQLiteDatabase.writeOrdinals(sid: Long, order: List<Long>) {
    execSQL("UPDATE series_books SET ord=-ord-1 WHERE sid=?", arrayOf<Any>(sid))
    for (i in order.indices) {
        check(
            update(
                "series_books",
                contentValuesOf("ord" to i),
                "sid=? AND book=?",
                arrayOf(sid.toString(), order[i].toString()),
            ) == 1
        )
    }
}

internal data class VolumeMove(
    val book: Long,
    val from: Series?,
    val to: Series,
    val index: Int,
    val opened: Boolean,
)

/**
 * Transfer the existing book and its local choices in one transaction, or change neither series.
 */
internal fun Library.moveVolume(move: VolumeMove): Series {
    val (book, from, to, index) = move
    require(to.id > 0 && from?.id != to.id && book !in to.books && index in 0..to.books.size)
    val result = to.copy(books = to.books.toMutableList().apply { add(index, book) })
    writableDatabase.transaction {
        val current = allSeries().associateBy { it.id }
        check(
            current[to.id] == to &&
                seriesId(book) == from?.id &&
                (from == null || current[from.id] == from && book in from.books)
        ) {
            "系列已变化，请重新拖动"
        }
        // Allocate a free ordinal even if earlier deletions left holes.
        val end =
            rawQuery(
                    "SELECT COALESCE(MAX(ord), -1)+1 FROM series_books WHERE sid=?",
                    arrayOf(to.id.toString()),
                )
                .use {
                    it.moveToFirst()
                    it.getLong(0)
                }
        val row = contentValuesOf("sid" to to.id, "ord" to end)
        if (from == null) {
            row.put("book", book)
            insertOrThrow("series_books", null, row)
        } else {
            check(
                update(
                    "series_books",
                    row,
                    "book=? AND sid=?",
                    arrayOf(book.toString(), from.id.toString()),
                ) == 1
            )
            writeOrdinals(from.id, from.books - book)
        }
        writeOrdinals(to.id, result.books)
        registerSeriesCast(to.id, result.books)
    }
    changed()
    return result
}

internal fun Library.dissolveSeries(id: Long) {
    writableDatabase.transaction {
        rememberDetached(allSeries().find { it.id == id }?.books.orEmpty())
        delete("series", "id=?", arrayOf(id.toString()))
    }
    changed()
}

internal data class SeriesStats(
    val read: Long,
    val total: Long,
    val cached: Int,
    val chapters: Int,
    val cost: Bill,
) {
    val fraction
        get() = if (total == 0L) 0f else (read.toDouble() / total).coerceIn(0.0, 1.0).toFloat()
}

internal fun Library.seriesStats(id: Long): SeriesStats {
    val db = readableDatabase
    val args = arrayOf(id.toString())
    val cost =
        db.rawQuery(
                """SELECT sum(minimum),sum(maximum),max(origin IN ('UNKNOWN','UNPRICED'))
        FROM ledger JOIN series_books v ON ledger.book=v.book WHERE v.sid=?""",
                args,
            )
            .use {
                it.moveToFirst()
                Bill(low = it.getDouble(0), high = it.getDouble(1), incomplete = it.getInt(2) > 0)
            }
    return db.rawQuery(
            """SELECT sum(CASE WHEN c.num<pos.num THEN c.chars WHEN c.id=r.ch
        THEN min(c.chars,max(0,r.anchor)) ELSE 0 END),sum(c.chars),sum(c.ready=c.total AND c.total>0),count(*)
        FROM series_books v JOIN chapters c ON c.book=v.book
        LEFT JOIN reading r ON r.book=v.book LEFT JOIN chapters pos ON pos.id=r.ch WHERE v.sid=?""",
            args,
        )
        .use {
            it.moveToFirst()
            SeriesStats(it.getLong(0), it.getLong(1), it.getInt(2), it.getInt(3), cost)
        }
}
