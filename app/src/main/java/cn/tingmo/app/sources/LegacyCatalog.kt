package cn.tingmo.app

import okhttp3.HttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Element

internal fun SourceRule.catalogRows(doc: Any): List<Any> =
    selector("chapters")?.select(doc) ?: SourceFallback.rows(doc, true)

// Explicit volume and VIP selectors are evaluated first. Only infer unambiguous
// metadata in legacy rules. A heading or a download is never a readable URL.
internal fun SourceRule.catalogNotice(row: Any): String? {
    if (!legacy) return null
    if (row is JSONObject) {
        if (row.fields("isVolume", "is_volume").lowercase() in setOf("true", "1")) return "分卷"
        if (row.fields("isLocked", "is_locked").lowercase() in setOf("true", "1")) return "已锁定"
        if (row.fields("isVip", "is_vip").lowercase() in setOf("true", "1")) return "VIP"
        if (
            row.fields("isFree", "is_free").lowercase() in setOf("false", "0") ||
                row.optDouble("price", 0.0) > 0.0
        )
            return "付费"
    }
    if (row !is Element || "{{" in get("chapterLink")) return null
    if (row.hasAttr("download")) return "附件"
    if (row.hasAttr("href") || row.selectFirst("a[href]") != null) return null
    if (row.attr("aria-disabled") == "true") return "已锁定"
    if (row.normalName() in setOf("summary", "h2", "h3", "h4", "dt")) return "分卷"
    return null
}

/** For a page picker, consume the next option rather than repeatedly taking the first. */
internal fun SourceRule.nextCatalogPage(doc: Any, page: HttpUrl): String? {
    if (!legacy) return null
    if (doc !is Element || "option" !in get("nextToc")) return null
    val options =
        selector("nextToc")
            ?.select(doc)
            ?.filterIsInstance<Element>()
            ?.filter { it.normalName() == "option" && it.hasAttr("value") }
            .orEmpty()
    if (options.isEmpty()) return null
    val selected = options.indexOfFirst { it.hasAttr("selected") }
    val current =
        if (selected >= 0) selected
        else options.indexOfFirst { page.resolve(it.attr("value")) == page }
    if (current < 0) return null
    val next =
        options.drop(current + 1).firstOrNull { !it.hasAttr("disabled") }?.attr("value").orEmpty()
    return next
}
