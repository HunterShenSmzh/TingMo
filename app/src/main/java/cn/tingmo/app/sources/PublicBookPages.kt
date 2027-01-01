package cn.tingmo.app

import okhttp3.HttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Element

// A single result can be a book page instead of a list. Never invent a
// link for a failed list row, a search box, or an unrelated recommendation.
internal fun SourceRule.directResult(
    doc: Any,
    url: HttpUrl,
    word: String,
    bookValues: (Any) -> Map<String, String>,
): SourceHit? {
    val root = selector("init")?.select(doc)?.singleOrNull() ?: doc
    if (
        root is JSONObject &&
            (!root.optBoolean("success", true) ||
                root.fields("error", "errorMessage", "errMsg").isNotBlank())
    )
        return null
    val vars = bookValues(root) + ("bookUrl" to url.toString())
    fun meta(property: String) =
        (doc as? Element)
            ?.select("meta[property=$property]")
            ?.singleOrNull()
            ?.attr("content")
            ?.trim()
            .orEmpty()
    fun single(key: String): String {
        val path = selector(key) ?: return ""
        if (path.select(root).size != 1) return ""
        return path.text(root, false, url.toString(), vars).trim()
    }
    val declared = meta("og:novel:book_name")
    val title = single("bookTitle").ifBlank { declared }
    if (title.isBlank() || title.length > 160) return null
    val author = single("bookAuthor").ifBlank { meta("og:novel:author") }.take(160)
    if (author.isBlank() && declared.isBlank() && selector("chapters")?.select(doc).isNullOrEmpty())
        return null
    if (!word.split(Regex("\\s+")).all { title.contains(it, true) || author.contains(it, true) })
        return null
    return SourceHit(url.toString(), title, author, vars = vars)
}
