package cn.tingmo.app

import com.google.re2j.Pattern
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * A list starting with ':' in a reading rule can describe one record per match. Keep only the
 * captures, with a shared budget across all records.
 */
internal class RuleCaptures(expression: String) {
    private val pattern: Pattern

    init {
        require(
            expression.length in 1..900 &&
                expression.count { it == '(' } <= 32 &&
                !Regex("""\{\d""").containsMatchIn(expression)
        ) {
            "列表表达式过于复杂"
        }
        pattern =
            try {
                Pattern.compile(expression)
            } catch (_: com.google.re2j.PatternSyntaxException) {
                throw IllegalArgumentException("不支持该列表表达式")
            }
        require(pattern.matcher("").groupCount() in 1..24)
    }

    fun select(root: Any): List<CapturedRow> {
        val data =
            when (root) {
                is Element -> root.outerHtml()
                is JSONArray,
                is JSONObject -> root.toString()
                else -> return emptyList()
            }
        check(data.length <= 2 * 1024 * 1024) { "列表原文过长" }
        val matcher = pattern.matcher(data)
        var remaining = 2 * 1024 * 1024
        return buildList {
            while (matcher.find()) {
                check(size < 10000 && matcher.start() != matcher.end()) { "匹配项过多或匹配为空" }
                val values =
                    List(matcher.groupCount() + 1) { i ->
                        val length = matcher.end(i) - matcher.start(i)
                        remaining -= length
                        check(length <= 16384 && remaining >= 0) { "列表提取内容过多" }
                        matcher.group(i).orEmpty()
                    }
                add(CapturedRow(values))
            }
        }
    }
}

private val captureReference = Regex("""\$(\d{1,2})""")
private val captureFieldPattern = Regex("""(?:\$\d{1,2}){1,16}""")

internal fun String.isCaptureField() =
    length in 2..100 && startsWith("$") && matches(captureFieldPattern)

internal class CapturedRow(private val values: List<String>) {
    fun field(expression: String, link: Boolean): String {
        val out = StringBuilder()
        for (ref in captureReference.findAll(expression)) {
            val index = ref.groupValues[1].toInt()
            val s = values.getOrNull(index) ?: return ""
            check(out.length + s.length <= 16384) { "分组字段过长" }
            out.append(s)
        }
        val value = out.toString().trim()
        return if (!link && '<' in value) Jsoup.parseBodyFragment(value).text() else value
    }
}
