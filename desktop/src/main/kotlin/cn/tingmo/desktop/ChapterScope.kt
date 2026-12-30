package cn.tingmo.desktop

// Older imports have no EPUB semantics. Fall back to the title and short chapter text.
private val story =
    Regex(
        """^(?:第.{1,10}[章话節节幕回]|序章|序言|楔子|终章|終章|尾声|尾聲|番外|间章|間章|幕间|幕間|后记|後記|外传|外傳|prologue|chapter|epilogue)""",
        RegexOption.IGNORE_CASE,
    )
private val publishing =
    Regex(
        """ISBN[\s:：0-9-]*\d{3}|版权所有|版權所有|all rights reserved|©\s*\d{4}|未经许可|著作权人""",
        RegexOption.IGNORE_CASE,
    )
private val staff =
    Regex("""(?m)^\s*(?:录入|錄入|校对|校對|制作|製作|扫图|修图|排版|翻译|翻譯|责任编辑|出版发行|出版社|定价|印刷|发售日|出版日期)\s*[:：]""")
private val marketing = Regex("""扫码|掃碼|购买|購買|订购|訂購|发售|発売|上架|定价|新刊|立即阅读|https?://""")
private val byline = Regex("""作者\s*[:：]|插\s*[画畫图圖]|译者\s*[:：]|譯者\s*[:：]|著者""")
private val creditsPages = setOf("制作人员", "製作人員", "制作名单", "制作信息", "staff", "credits")
private val covers = setOf("封面", "封底", "扉页", "扉頁", "书名页", "cover", "title page")
private val copyrightPages =
    setOf("版权", "版权页", "版權頁", "出版信息", "出版資訊", "出版说明", "copyright", "colophon")
private val contentsPages = setOf("目录", "目次", "目錄", "contents", "table of contents")
private val adverts = setOf("广告", "廣告", "新刊推荐", "新书推荐", "新刊预告", "advertisement")

/** A blank reason keeps a chapter in automatic queues. Never change the original text or audio. */
internal fun extraReason(title: String, body: String, epubType: String = ""): String {
    if (body.length > 3000 || body.isBlank()) return ""
    val name = title.trim().trim('【', '】', '[', ']').trim().lowercase()
    if (story.containsMatchIn(name)) return ""
    val text = body.trim()
    if (text.any { it in "「『“」』”" }) return ""
    val creditsPage = name in creditsPages
    val cover = name in covers
    if ((creditsPage || cover || name == "标题") && byline.containsMatchIn(text)) {
        if (creditsPage || cover && text.length > 320) return "制作名单"
        if (text.length <= 320) return "封面与扉页"
    }
    val sentences = text.count { it in "。！？!?" } >= 2
    val kind = epubType.trim().lowercase()
    if (!sentences && (name in copyrightPages || kind in setOf("copyright-page", "colophon")))
        return "版权与出版信息"
    val rights = publishing.containsMatchIn(text)
    if (sentences && !rights) return ""
    val credits = staff.findAll(text).take(2).count()
    if (rights && credits >= 2) return "版权与出版信息"
    if (sentences) return ""
    if (name in contentsPages || kind == "toc") return "目录"
    if (
        text.length <= 320 &&
            (cover ||
                kind in setOf("cover", "titlepage", "halftitlepage") ||
                name == "标题" && text.contains('著'))
    )
        return "封面与扉页"
    if (creditsPage || credits >= 2 && text.length <= 600) return "制作名单"
    if (name in adverts && marketing.containsMatchIn(text)) return "广告"
    return ""
}
