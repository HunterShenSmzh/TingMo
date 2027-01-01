package cn.tingmo.app

import java.util.Base64
import org.json.JSONArray

internal object SourcePageData {
    private val arrayStart = Regex("""\bnew\s+Array\s*\(""")

    /** Only an array of JSON string literals is allowed, with a single decoding pass. */
    fun embeddedPage(html: String): String {
        val mark = arrayStart.findAll(html).singleOrNull() ?: return html
        val from = mark.range.last + 1
        val end = html.indexOf(')', from)
        require(end > from && end - from <= 2 * 1024 * 1024) { "页面数据格式无效" }
        val source = html.substring(from, end)
        require(source.all { it.isWhitespace() || it.isLetterOrDigit() || it in "\",/+=" })
        val parts = sourceJson("[$source]") as JSONArray
        check(parts.length() in 1..8192)
        val joined = buildString {
            for (n in 0 until parts.length()) {
                val fragment = parts.get(n)
                require(fragment is String)
                append(fragment)
            }
        }
        val text = String(Base64.getDecoder().decode(joined), Charsets.UTF_8)
        require('<' in text && '\u0000' !in text) { "无法解析网页文本" }
        return text
    }
}
