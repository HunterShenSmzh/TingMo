package cn.tingmo.app

import org.jsoup.Jsoup
import org.jsoup.nodes.Element

// Legado indexes address matches in the current scope, not CSS sibling positions.
private val bracketIndex = Regex("""\[(!?[\d ,，:-]{1,190})]$""")
private val rowSelection = Regex(""":rows\((!?[\d ,，:-]{1,190})\)$""")
private val indexSuffix = Regex("""([.!])(-?\d{1,5}(?::-?\d{1,5}){0,29})$""")
private val stepPattern = Regex("""(.+?):(pick|omit)\((-?\d{1,5}(?::-?\d{1,5}){0,29})\)$""")
private val labelPattern = Regex(""":label\(([\p{L}\p{N} _-]{1,30})\)""")
private val attrPattern =
    Regex(
        """:read\((title|content|value|owntext|textnodes|alt|href|src|datetime|onclick|data-[a-z0-9_-]+)\)$"""
    )
private val cssPrefix = Regex("^@?css:", RegexOption.IGNORE_CASE)
private val legacyOperand = Regex("""(class|id|tag|text)\.([\p{L}\p{N}_-]+)(?:\.[\p{L}\p{N}_-]+)+""")

internal fun legacySelector(raw: String, href: Boolean = false, list: Boolean = false): String {
    if (raw.isBlank()) return ""
    val input = raw.trim().removePrefix("@@")
    val explicitCss = cssPrefix.containsMatchIn(input)
    val value = input.replaceFirst(cssPrefix, "").trim().removePrefix("@")
    if (href && value == "@href" || !list && !href && value in setOf("@text", "@html")) return ""
    val parts = value.ruleParts("@").map { it.trim() }.toMutableList()
    val attr = parts.last().lowercase()
    val read =
        !list &&
            ((!href &&
                attr in
                    setOf(
                        "title",
                        "content",
                        "value",
                        "owntext",
                        "textnodes",
                        "alt",
                        "datetime",
                        "href",
                        "src",
                    )) ||
                (attr.startsWith("data-") ||
                    href && attr in setOf("content", "value", "src", "onclick")))
    if (
        !list &&
            (read ||
                if (href) attr == "href" else attr in setOf("text", "textnodes", "html", "all"))
    )
        parts.removeAt(parts.lastIndex)
    val result = StringBuilder()
    parts.forEachIndexed { i, token ->
        val indexed = bracketIndex.find(token)
        val normalized = token.removeSuffix(indexed?.value.orEmpty()).replace(".!", "!")
        val suffix = if (indexed == null) indexSuffix.find(normalized) else null
        val step = if (suffix == null) normalized else normalized.take(suffix.range.first)
        // Legado's named operators read the first operand after the dot.
        // Further selector steps use @. Explicit CSS keeps its compound classes.
        val item =
            if (explicitCss) step
            else legacyOperand.matchEntire(step)?.let { it.groupValues[1] + "." + it.groupValues[2] }
                ?: step
        require(
            (item.isNotBlank() || indexed != null || suffix != null) &&
                item !in setOf("src", "href", "content", "owntext", "value", "title")
        ) {
            "不支持此索引或提取属性"
        }
        val css =
            when {
                explicitCss -> item
                item.startsWith("class.") ->
                    "." + item.drop(6).trim().split(Regex("\\s+")).joinToString(".")
                item.startsWith("id.") -> "#" + item.drop(3)
                item.isEmpty() || item == "children" -> ":children"
                item.startsWith("tag.") -> item.drop(4)
                item.startsWith("text.") -> ":label(" + item.drop(5) + ")"
                else -> item
            }
        if (i > 0)
            result.append(
                if (
                    suffix != null ||
                        indexed != null ||
                        result.endsWith(")") ||
                        result.endsWith(":children") ||
                        css.startsWith(":")
                )
                    '@'
                else ' '
            )
        result.append(css)
        if (indexed != null) result.append(":rows(").append(indexed.groupValues[1]).append(')')
        if (suffix != null && !(suffix.value == ".0" && !list && i == parts.lastIndex)) {
            result.append(if (suffix.value.startsWith("!")) ":omit(" else ":pick(")
            result.append(suffix.groupValues[2]).append(')')
        }
    }
    if (read) result.append(":read(").append(attr).append(')')
    return result.toString()
}

private data class SourceStep(
    val css: String,
    val indexes: RowIndexes?,
    val label: String?,
)

internal class SourceSelector(value: String, private val field: String) {
    private fun invalid(): Nothing = throw IllegalArgumentException("$field 不支持该规则，请使用基础 CSS 选择器")

    val attr = attrPattern.find(value)?.groupValues?.get(1)
    private val steps: List<SourceStep>

    init {
        val path = value.replace(attrPattern, "")
        if (
            value.length > 220 ||
                path.count { it == '@' } > 5 ||
                path.count { it == ',' } > 5 ||
                path.count { it == '[' } > 6 ||
                "~=" in path ||
                "##" in path ||
                path.count { it == ' ' || it == '>' } > 18
        )
            invalid()
        steps =
            if (path.isEmpty()) emptyList()
            else
                path.ruleParts("@").map { token ->
                    val range = Regex(""":range\((-?\d{1,5}):(-?\d{1,5})\)$""").find(token)
                    val rows = rowSelection.find(token)
                    val index = stepPattern.matchEntire(token)
                    val raw =
                        index?.groupValues?.get(1)
                            ?: token.removeSuffix((range ?: rows)?.value.orEmpty())
                    val label = labelPattern.matchEntire(raw)?.groupValues?.get(1)
                    val css = if (label == null) raw else "a"
                    val simple =
                        css.replace(
                                Regex(""":nth-(?:last-)?(?:child|of-type)\(n\)"""),
                                "x",
                            )
                            .replace(
                                Regex(
                                    """\[[\w-]+(?:[\^$*]?=)(['"])[\p{L}\p{N} _.:@/&|,+=#%-]{1,100}\1]"""
                                ),
                                "x",
                            )
                            .replace(
                                Regex(""":(?:contains|containsOwn)\([\p{L}\p{N} _：-]{1,36}\)"""),
                                "x",
                            )
                            .replace(Regex("""\[[\w-]+=['"][\w:-]{1,80}['"]]"""), "x")
                            .replace(
                                Regex(
                                    """:(?:lt|gt|eq)\(\d{1,4}\)|:nth-(?:last-)?(?:child|of-type)\((?:\d{0,3}n[+-]?)?\d{1,4}\)|:not\((?:[#.\w-]{1,50}|\[[\w-]{1,40}])\)|:(?:first|last)-child|:children"""
                                ),
                                "x",
                            )
                    if (
                        css.isBlank() ||
                            simple.any { !it.isLetterOrDigit() && it !in " #.-_>+[]*=^$'\",~" }
                    )
                        invalid()
                    try {
                        if (css != ":children") Jsoup.parse("").select(css)
                    } catch (_: Exception) {
                        invalid()
                    }
                    SourceStep(
                        css,
                        when {
                            rows != null -> RowIndexes(rows.groupValues[1])
                            range != null ->
                                RowIndexes(range.groupValues[1] + ":" + range.groupValues[2])
                            index != null ->
                                RowIndexes(
                                    (if (index.groupValues[2] == "omit") "!" else "") +
                                        index.groupValues[3].replace(':', ',')
                                )
                            else -> null
                        },
                        label,
                    )
                }
    }

    fun select(root: Element): List<Element> {
        var current = listOf(root)
        for ((i, step) in steps.withIndex()) {
            // Cap intermediate fan-out before descending again into a document.
            if (i > 0) check(current.size <= 256) { "选择器中间结果过多，请缩小范围" }
            val next = linkedSetOf<Element>()
            var cost = 0
            for (parent in current) {
                val found =
                    if (step.css == ":children") parent.children() else parent.select(step.css)
                cost += found.size
                check(cost <= 100000) { "选择器结果过多" }
                val rows =
                    if (step.label == null) found
                    else found.filter { it.text().contains(step.label) }
                next.addAll(step.indexes?.apply(rows) ?: rows)
            }
            current = next.toList()
        }
        return current
    }
}
