package cn.tingmo.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.core.content.contentValuesOf
import androidx.core.database.sqlite.transaction
import java.text.Collator
import java.util.Locale

fun createShelfTables(db: SQLiteDatabase) {
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS shelf_groups(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL UNIQUE COLLATE NOCASE)"
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS shelf_members(book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,
        grp INTEGER NOT NULL REFERENCES shelf_groups(id) ON DELETE CASCADE,PRIMARY KEY(book,grp))"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS shelf_details(book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE,
        pinned INTEGER NOT NULL DEFAULT 0,description TEXT NOT NULL DEFAULT '')"""
    )
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS shelf_scan(uri TEXT PRIMARY KEY,modified INTEGER NOT NULL,bytes INTEGER NOT NULL,
        encoding TEXT NOT NULL,book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS shelf_scan_book ON shelf_scan(book)")
}

internal enum class ShelfOrder(val label: String) {
    RECENT("最近使用"),
    ADDED("加入时间"),
    NAME("书名"),
    AUTHOR("作者"),
    LENGTH("字数"),
    READY("已缓存章数"),
    MANUAL("手动排序"),
}

internal data class ShelfIndex(
    val groups: Map<Long, String> = emptyMap(),
    val labels: Map<Long, Set<Long>> = emptyMap(),
    val pinned: Set<Long> = emptySet(),
    val loaded: Boolean = true,
    val series: List<Series> = emptyList(),
) {
    fun arrange(
        all: List<Book>,
        group: Long,
        query: String,
        order: ShelfOrder,
        reverse: Boolean,
    ): List<Book> {
        val keyword = query.trim()
        val bySeries =
            if (keyword.isEmpty()) emptySet()
            else series.filter { it.title.contains(keyword, true) }.flatMap { it.books }.toSet()
        val matches = all.filter { b ->
            val belongs =
                when (group) {
                    -1L -> labels[b.id].isNullOrEmpty()
                    in groups -> labels[b.id]?.contains(group) == true
                    else -> true
                }
            belongs &&
                (b.name.contains(keyword, true) ||
                    b.author.contains(keyword, true) ||
                    b.id in bySeries)
        }
        val collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
        val sorter: Comparator<Book> =
            when (order) {
                ShelfOrder.MANUAL,
                ShelfOrder.RECENT ->
                    Comparator { _, _ -> 0 } // Library.books() is already in activity order.
                ShelfOrder.ADDED -> compareByDescending { it.id }
                ShelfOrder.NAME -> Comparator { a, b -> collator.compare(a.name, b.name) }
                ShelfOrder.AUTHOR -> Comparator { a, b -> collator.compare(a.author, b.author) }
                ShelfOrder.LENGTH -> compareByDescending { it.chars }
                ShelfOrder.READY -> compareByDescending { it.ready }
            }
        val sorted =
            matches.sortedWith(sorter).let {
                if (reverse && order != ShelfOrder.MANUAL) it.asReversed() else it
            }
        return sorted.sortedByDescending { it.id in pinned }
    }
}

internal fun Library.shelfIndex(): ShelfIndex {
    val groups = linkedMapOf<Long, String>()
    val labels = mutableMapOf<Long, MutableSet<Long>>()
    val pinned = mutableSetOf<Long>()
    readableDatabase.rawQuery("SELECT id,name FROM shelf_groups ORDER BY id", null).use { c ->
        while (c.moveToNext()) groups[c.getLong(0)] = c.getString(1)
    }
    readableDatabase.rawQuery("SELECT book,grp FROM shelf_members", null).use { c ->
        while (c.moveToNext()) labels.getOrPut(c.getLong(0)) { mutableSetOf() } += c.getLong(1)
    }
    readableDatabase.rawQuery("SELECT book FROM shelf_details WHERE pinned=1", null).use { c ->
        while (c.moveToNext()) pinned += c.getLong(0)
    }
    return ShelfIndex(groups, labels, pinned, series = allSeries())
}

private inline fun Library.modifyShelf(block: SQLiteDatabase.() -> Unit) {
    writableDatabase.transaction { block() }
    changed()
}

internal fun Library.saveGroup(group: Long, title: String) = modifyShelf {
    val name = title.trim()
    require(name.length in 1..40 && name !in setOf("全部", "未分组")) { "请输入 1 至 40 字的分组名称，不能使用系统分组名" }
    rawQuery("SELECT id FROM shelf_groups WHERE name=? AND id!=?", arrayOf(name, group.toString()))
        .use {
            require(!it.moveToFirst()) { "分组名称已存在" }
        }
    val cv = contentValuesOf("name" to name)
    if (group == 0L) insertOrThrow("shelf_groups", null, cv)
    else require(update("shelf_groups", cv, "id=?", arrayOf(group.toString())) == 1) { "分组已不存在" }
}

internal fun Library.removeGroup(group: Long) = modifyShelf {
    delete("shelf_groups", "id=?", arrayOf(group.toString()))
}

internal fun Library.assignGroup(ids: Set<Long>, group: Long, add: Boolean) = modifyShelf {
    ids.forEach { book ->
        if (group == 0L) execSQL("DELETE FROM shelf_members WHERE book=?", arrayOf<Any>(book))
        else if (add)
            execSQL(
                "INSERT OR IGNORE INTO shelf_members(book,grp) VALUES(?,?)",
                arrayOf<Any>(book, group),
            )
        else execSQL("DELETE FROM shelf_members WHERE book=? AND grp=?", arrayOf<Any>(book, group))
    }
}

internal fun Library.pinBooks(ids: Set<Long>, pin: Boolean) = modifyShelf {
    ids.forEach { book ->
        execSQL("INSERT OR IGNORE INTO shelf_details(book) VALUES(?)", arrayOf<Any>(book))
        execSQL(
            "UPDATE shelf_details SET pinned=? WHERE book=?",
            arrayOf<Any>(if (pin) 1 else 0, book),
        )
    }
}

internal fun Library.clearShelfBooks(ids: Set<Long>, remove: Boolean) {
    if (ids.isEmpty()) return
    modifyShelf {
        ids.forEach { book ->
            if (remove) execSQL("DELETE FROM books WHERE id=?", arrayOf<Any>(book))
            else {
                execSQL(
                    "DELETE FROM cue_history WHERE ch IN (SELECT id FROM chapters WHERE book=?)",
                    arrayOf<Any>(book),
                )
                execSQL(
                    "UPDATE lines SET clip='',duration=0,size=0,prior_voice='' WHERE ch IN (SELECT id FROM chapters WHERE book=?)",
                    arrayOf<Any>(book),
                )
                execSQL("UPDATE chapters SET ready=0,duration=0 WHERE book=?", arrayOf<Any>(book))
            }
        }
    }
    prune()
}

internal fun Library.description(book: Long) =
    readableDatabase
        .rawQuery(
            "SELECT description FROM shelf_details WHERE book=?",
            arrayOf(book.toString()),
        )
        .use { if (it.moveToFirst()) it.getString(0) else "" }

internal fun Library.editBook(
    book: Long,
    title: String,
    author: String,
    description: String,
    cover: String? = null,
) = modifyShelf {
    require(title.trim().length in 1..160 && author.length <= 160 && description.length <= 4000) {
        "请检查书籍资料长度"
    }
    execSQL(
        "UPDATE books SET name=?,author=? WHERE id=?",
        arrayOf<Any>(title.trim(), author.trim(), book),
    )
    execSQL("INSERT OR IGNORE INTO shelf_details(book) VALUES(?)", arrayOf<Any>(book))
    execSQL(
        "UPDATE shelf_details SET description=? WHERE book=?",
        arrayOf<Any>(description.trim(), book),
    )
    if (cover != null) {
        if (cover.isEmpty()) execSQL("DELETE FROM book_art WHERE book=?", arrayOf<Any>(book))
        else {
            require(cover.matches(Regex("[0-9a-f]{64}"))) { "封面无效" }
            execSQL(
                "INSERT OR REPLACE INTO book_art(book,cover) VALUES(?,?)",
                arrayOf<Any>(book, cover),
            )
        }
    }
}

internal fun saveShelfCover(context: Context, uri: Uri): String {
    return context.contentResolver.openInputStream(uri)?.use { storeBookImage(context, it) }
        ?: error("请选择小于 12 MB 的有效封面图片")
}
