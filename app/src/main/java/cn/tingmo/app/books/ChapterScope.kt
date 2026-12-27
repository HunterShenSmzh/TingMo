package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase

internal val automationTables =
    listOf("chapter_extras", "book_unfiltered", "series_unfiltered", "shelf_detached")

internal fun createShelfAutomation(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS chapter_extras(
        ch INTEGER PRIMARY KEY REFERENCES chapters(id) ON DELETE CASCADE,reason TEXT NOT NULL)"""
    )
    for (table in listOf("book_unfiltered", "shelf_detached"))
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS $table(book INTEGER PRIMARY KEY REFERENCES books(id) ON DELETE CASCADE)"
        )
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS series_unfiltered(sid INTEGER PRIMARY KEY REFERENCES series(id) ON DELETE CASCADE)"
    )
    // Like shelf_scan, folder identities are local to this device. Never export paths.
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS shelf_folders(
        folder TEXT PRIMARY KEY,sid INTEGER NOT NULL REFERENCES series(id) ON DELETE CASCADE)"""
    )
}

private const val EXTRA_LIMIT = 3000
private val publishing =
    Regex("""ISBN[\s:：0-9-]*\d{3}|版权所有|版權所有|all rights reserved|©\s*\d{4}|未经许可|著作权人""", RegexOption.IGNORE_CASE)
private val staff =
    Regex("""(?m)^\s*(?:录入|錄入|校对|校對|制作|製作|扫图|修图|排版|翻译|翻譯|责任编辑|出版发行|出版社|定价|印刷|发售日|出版日期)\s*[:：]""")
private val story =
    Regex("""^(?:第.{1,10}[章话節节幕回]|序章|序言|楔子|终章|終章|尾声|尾聲|番外|间章|間章|幕间|幕間|后记|後記|外传|外傳|prologue|chapter|epilogue)""", RegexOption.IGNORE_CASE)
private val marketing = Regex("""扫码|掃碼|购买|購買|订购|訂購|发售|発売|上架|定价|新刊|立即阅读|https?://""")
private val byline = Regex("""作者\s*[:：]|插\s*[画畫图圖]|译者\s*[:：]|譯者\s*[:：]|著者""")
private val dialogue = Regex("""[「『“」』”]""")

/** Evidence must describe the entire chapter. Neither length nor a keyword in the story suffices. */
internal fun Part.extraReason(): String? {
    if (body.isBlank() || body.length > EXTRA_LIMIT) return null
    val title = name.trim().trim('【', '】', '[', ']').trim().lowercase()
    if (story.containsMatchIn(title)) return null
    val text = body.trim()
    val quoted = dialogue.containsMatchIn(text)
    val sentences = quoted || text.count { it in "。！？!?" } >= 2
    val rights = publishing.containsMatchIn(text)
    val credits = staff.findAll(text).take(2).count()
    val type = epubType.lowercase()
    val creditsPage = title in setOf("制作人员", "製作人員", "制作名单", "制作信息", "staff", "credits")
    val cover = title in setOf("封面", "封底", "扉页", "扉頁", "书名页", "cover", "title page")
    if (!quoted && byline.containsMatchIn(text)) {
        if (creditsPage || cover && text.length > 320) return "制作名单"
        if (text.length <= 320 && (cover || title == "标题")) return "封面与扉页"
    }
    if (title in setOf("版权", "版权页", "版權頁", "出版信息", "出版資訊", "出版说明", "copyright", "colophon") ||
        type in setOf("copyright-page", "colophon") || rights && credits >= 2
    ) {
        if (!sentences || rights && credits >= 2 && !quoted) return "版权与出版信息"
    }
    if (sentences) return null
    if (title in setOf("目录", "目次", "目錄", "contents", "table of contents") || type == "toc")
        return "目录"
    if (text.length <= 320 && (type in setOf("cover", "titlepage", "halftitlepage") ||
            cover ||
            title == "标题" && text.contains('著')))
        return "封面与扉页"
    if (creditsPage || credits >= 2 && text.length <= 600) return "制作名单"
    if (title in setOf("广告", "廣告", "新刊推荐", "新书推荐", "新刊预告", "advertisement") &&
        marketing.containsMatchIn(text)) return "广告"
    return null
}

internal fun classifyChapter(db: SQLiteDatabase, id: Long, part: Part) {
    val reason = part.extraReason() ?: return
    db.execSQL(
        "INSERT OR REPLACE INTO chapter_extras(ch,reason) VALUES(?,?)",
        arrayOf<Any>(id, reason),
    )
}

internal fun classifyExistingChapters(db: SQLiteDatabase) {
    db.rawQuery("SELECT id,title,body FROM chapters WHERE chars BETWEEN 1 AND $EXTRA_LIMIT", null)
        .use { rows ->
            while (rows.moveToNext()) {
                classifyChapter(db, rows.getLong(0), Part(rows.getString(1), rows.getString(2)))
            }
        }
}

internal fun Library.skipExtras(book: Long): Boolean {
    val series = seriesId(book)
    val sql =
        if (series == null) "SELECT 1 FROM book_unfiltered WHERE book=?"
        else "SELECT 1 FROM series_unfiltered WHERE sid=?"
    return readableDatabase.rawQuery(sql, arrayOf((series ?: book).toString())).use {
        !it.moveToFirst()
    }
}

internal fun Library.setSkipExtras(book: Long, skip: Boolean) {
    val series = seriesId(book)
    val (table, key) =
        if (series == null) "book_unfiltered" to "book" else "series_unfiltered" to "sid"
    val id = series ?: book
    if (skip) writableDatabase.delete(table, "$key=?", arrayOf(id.toString()))
    else writableDatabase.execSQL("INSERT OR IGNORE INTO $table($key) VALUES(?)", arrayOf<Any>(id))
    changed()
}

internal fun List<Chapter>.automaticScope(skip: Boolean) =
    if (skip) filter { it.extraReason.isEmpty() } else this
