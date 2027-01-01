package cn.tingmo.app

import com.google.re2j.Pattern
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

// RE2/J is used only for rule-supplied expressions. Limit both match count and output growth.
internal class SourceReplacement(raw: String) {
    private val find: Pattern
    private val replacement = raw.substringAfter("##", "").substringBefore("##")
    private val first = raw.endsWith("###")

    init {
        val expression = raw.substringBefore("##")
        require(
            expression.length in 1..1500 &&
                expression.count { it == '{' || it == '(' } <= 48 &&
                replacement.length <= 300 &&
                replacement.count { it == '$' } <= 8 &&
                !expression.contains(Regex("""\{\d"""))
        ) {
            "替换规则过于复杂"
        }
        find = Pattern.compile(expression)
    }

    fun apply(input: String): String {
        if (input.isEmpty()) return ""
        require(input.length <= 524288)
        val matcher = find.matcher(input)
        val out = StringBuilder()
        var count = 0
        var start = 0
        while (matcher.find()) {
            check(++count <= 10000) { "文本匹配次数过多" }
            if (!first) out.append(input, start, matcher.start())
            var i = 0
            while (i < replacement.length) {
                val ch = replacement[i++]
                if (ch == '$' && i < replacement.length && replacement[i] in '0'..'9') {
                    val n = replacement[i++] - '0'
                    if (n <= matcher.groupCount()) out.append(matcher.group(n).orEmpty())
                } else out.append(ch)
            }
            check(out.length <= 524288) { "文本替换结果过长" }
            start = matcher.end()
            if (first) return out.toString().trim()
        }
        if (first) return ""
        if (count == 0) return input
        check(out.length + input.length - start <= 524288) { "文本替换结果过长" }
        return out.append(input, start, input.length).toString().trim()
    }
}

private fun String.encodeLinkPart() = java.net.URLEncoder.encode(this, "UTF-8").replace("+", "%20")

private val variable = Regex("""\{\{([^{}]{1,160})\}\}""")
private val offsetValue = Regex("""add:(\d{1,12}):(\$\.[\w.-]{1,80})""")
private val allowedXPathFunctions =
    setOf("contains", "starts-with", "text", "position", "last", "normalize-space")
private val xpathFunction = Regex("""([\w:.-]+)\s*\(""")

// Legado can append a request option by replacing the end of the URL. It is not
// part of the href. Do not accept arbitrary JS, headers or other request options.
private val webViewOption =
    Regex("""##\$##,\s*\{\s*(['"]?)webView\1\s*:\s*(?:true|false)\s*\}\s*$""")

internal fun String.withoutWebViewOption(): String = replace(webViewOption, "")

private class PatternPart(val raw: String, field: String) {
    private val captures = raw.takeIf { it.startsWith("@groups:") }?.drop(8)?.let(::RuleCaptures)
    private val parts = if (captures == null) raw.ruleParts("##", 2) else listOf("")
    private val dataPath =
        if (parts.first().startsWith("$") && !parts.first().contains("{{"))
            parts.first().ruleParts("@@", 2)
        else listOf(parts.first())
    private val htmlSource = if (dataPath.size == 2) SourceJsonPath(dataPath.first()) else null
    private val path = dataPath.last()
    private val change = parts.getOrNull(1)?.let(::SourceReplacement)
    private val captureField = path.isCaptureField()
    private val json =
        if (path.startsWith("$") && !path.contains("{{") && !captureField) SourceJsonPath(path)
        else null
    private val xpath = path.takeIf { it.startsWith("/") || it.startsWith("./") }
    private val template = path.contains("{{")
    private val subRules = mutableMapOf<String, SourcePattern>()
    private val offsets = mutableMapOf<String, Long>()
    private val params =
        if (template)
            variable.findAll(path).associate {
                val name = it.groupValues[1]
                name to
                    if (name.startsWith("$")) SourceJsonPath(name)
                    else if (name.startsWith("quoted:$")) SourceJsonPath(name.drop(7))
                    else if (name.startsWith("add:")) {
                        val (offset, child) =
                            requireNotNull(offsetValue.matchEntire(name)).destructured
                        offsets[name] = offset.toLong()
                        SourceJsonPath(child)
                    } else if (name.startsWith("pick:")) {
                        val nested = name.drop(5)
                        require(nested.isNotBlank() && nested.none { it in "{}" })
                        subRules[name] = SourcePattern(nested, field)
                        null
                    } else {
                        require(
                            name == "baseUrl" ||
                                name == "bookUrl" ||
                                name.matches(Regex("""var:\w{1,36}"""))
                        ) {
                            "不支持动态参数"
                        }
                        null
                    }
            }
        else emptyMap()
    private val css =
        if (
            path.isNotEmpty() &&
                path != ":rowHtml" &&
                !captureField &&
                json == null &&
                (xpath == null || template) &&
                !template
        )
            SourceSelector(path, field)
        else null

    init {
        require(path.length <= 640 && !path.contains("@js:", true) && !path.contains("<js", true))
        if (template) {
            require(params.size in 1..10 && variable.replace(path, "").none { it in "{}<>" })
            path.publicTemplate()
        }
        if (css?.attr == "onclick") require(change != null) { "事件属性只能用于静态匹配" }
        if (xpath != null && !template) {
            require(
                path.length <= 200 &&
                    path.count { it == '/' } <= 20 &&
                    path.count { it == '[' } <= 5 &&
                    path.count { it == '(' } <= 6 &&
                    path.none { it in "{}$|;" } &&
                    xpathFunction.findAll(path).all { it.groupValues[1] in allowedXPathFunctions }
            ) {
                "不支持此 XPath"
            }
            Jsoup.parse("")
                .selectXpath(path.substringBeforeLast("/@", path).removeSuffix("/text()"))
        }
    }

    fun select(root: Any): List<Any> =
        when {
            captures != null -> captures.select(root)
            htmlSource != null -> {
                val values = htmlSource.select(root)
                require(values.size <= 256 && css != null) { "网页片段数量或规则不支持" }
                var bytes = 0
                buildList {
                    for (value in values) {
                        val html = jsonText(value)
                        bytes += html.length
                        require(bytes <= 524288) { "网页片段过长" }
                        if (html.isNotBlank())
                            addAll(css.select(Jsoup.parseBodyFragment(html).body()))
                        require(size <= 32000) { "网页片段匹配过多" }
                    }
                }
            }
            json != null -> json.select(root)
            root is Element && xpath != null && !template -> {
                val expr = xpath.substringBeforeLast("/@", xpath).removeSuffix("/text()")
                root
                    .selectXpath(
                        if (expr.startsWith("//") && root.parent() != null)
                            "descendant-or-self::" + expr.drop(2)
                        else expr
                    )
                    .toList()
            }
            root is Element && css != null -> css.select(root)
            path.isBlank() || template -> listOf(root)
            else -> emptyList()
        }

    fun text(root: Any, href: Boolean, address: String, vars: Map<String, String>): String {
        val text =
            if (href && path == ":rowHtml" && change != null && root is Element) {
                val rawHtml = root.outerHtml()
                require(rawHtml.length <= 524288)
                rawHtml
            } else if (captureField) (root as? CapturedRow)?.field(path, href).orEmpty()
            else if (template) {
                var absent = false
                val value =
                    variable.replace(path) { match ->
                        val id = match.groupValues[1]
                        val sub = subRules[id]
                        val v =
                            when {
                                sub != null -> sub.text(root, false, address, vars)
                                id == "baseUrl" -> address
                                id == "bookUrl" -> vars["bookUrl"].orEmpty()
                                id.startsWith("var:") -> vars[id.drop(4)].orEmpty()
                                else -> {
                                    val data = jsonText(params[id]?.select(root)?.firstOrNull())
                                    val offset = offsets[id]
                                    if (id.startsWith("quoted:") && data.length <= 3072)
                                        org.json.JSONObject.quote(data).drop(1).dropLast(1)
                                    else if (offset == null) data
                                    else if (
                                        data.length in 1..16 &&
                                            data.all { it in '0'..'9' } &&
                                            data.toLong() <= 9007199254740991L - offset
                                    )
                                        (data.toLong() + offset).toString()
                                    else ""
                                }
                            }
                        if (v.isBlank() || v.length > 3072) absent = true
                        if (
                            href &&
                                id != "baseUrl" &&
                                id != "bookUrl" &&
                                !(sub != null && match.range.first == 0) &&
                                !(id.startsWith("var:") && match.value == path)
                        )
                            v.take(3072).encodeLinkPart()
                        else v.take(3072)
                    }
                if (absent) "" else value
            } else {
                val nodes = select(root)
                val attr = css?.attr ?: xpath?.substringAfterLast("/@", "")?.ifEmpty { null }
                val node =
                    if (attr != null && attr !in setOf("owntext", "textnodes"))
                        nodes.firstOrNull { it is Element && it.attr(attr).isNotBlank() }
                    else nodes.firstOrNull()
                if (node == null) return ""
                if (node !is Element) jsonText(node)
                else
                    when (attr) {
                        "owntext" -> node.ownText()
                        "textnodes" -> node.directText()
                        null ->
                            if (href)
                                node.attr("href").ifBlank {
                                    node.selectFirst("a[href]")?.attr("href").orEmpty()
                                }
                            else node.text()
                        else -> node.attr(attr)
                    }
            }
        return change?.apply(text.trim()) ?: text.trim()
    }

    private fun Element.directText() =
        textNodes().map { it.text().trim() }.filter { it.isNotBlank() }.joinToString("\n")

    fun segments(root: Any, address: String, vars: Map<String, String>): List<String> {
        if (template) return listOf(text(root, false, address, vars)).filter { it.isNotBlank() }
        val selected = select(root)
        check(selected.size <= 10000) { "正文区域匹配过多" }
        val unique = selected.toHashSet()
        val parts = mutableListOf<String>()
        var size = 0
        for (node in selected) {
            val text =
                if (node is Element) {
                    if (node.parents().any { it in unique }) continue
                    when (val attr = css?.attr) {
                        "textnodes" -> node.directText()
                        "owntext" -> node.ownText()
                        null -> node.paragraphs()
                        else -> node.attr(attr)
                    }
                } else {
                    val value = jsonText(node)
                    if ("<p" in value || "<br" in value)
                        Jsoup.parseBodyFragment(value).body().paragraphs()
                    else value
                }
            if (text.isNotBlank()) {
                size += text.length + 1
                require(size <= 524289) { "正文超过处理上限" }
                parts += text
            }
        }
        return if (change == null) parts
        else listOf(change.apply(parts.joinToString("\n"))).filter { it.isNotBlank() }
    }
}

internal class SourcePattern(value: String, field: String) {
    private val alternatives: List<List<List<PatternPart>>>

    init {
        require(value.length <= 5200 && value.count { it == '|' || it == '&' } <= 120)
        val paths = if (value.startsWith("@groups:")) listOf(value) else value.ruleParts("||")
        require(paths.size <= 8)
        var count = 0
        alternatives = paths.map { path ->
            (if (path.startsWith("@groups:")) listOf(path) else path.ruleParts("&&")).map { sequence
                ->
                (if (sequence.startsWith("@groups:")) listOf(sequence)
                    else sequence.ruleParts("%%"))
                    .map {
                        require(++count <= 12) { "规则分支过多" }
                        PatternPart(it, field)
                    }
            }
        }
    }

    private fun <T> collect(extract: (PatternPart) -> List<T>): List<T> {
        for (group in alternatives) {
            val out = mutableListOf<T>()
            for (sequence in group) {
                val lists = sequence.map(extract).filter { it.isNotEmpty() }
                if (lists.isEmpty()) continue
                if (lists.size == 1) out.addAll(lists.first())
                else
                    for (i in lists.first().indices) for (list in lists) list.getOrNull(i)?.let {
                        out.add(it)
                    }
                require(out.size <= 100000) { "匹配项过多" }
            }
            if (out.isNotEmpty()) return out
        }
        return emptyList()
    }

    fun select(root: Any): List<Any> = collect { it.select(root) }

    fun text(root: Any, href: Boolean, address: String, vars: Map<String, String>): String =
        collect { part ->
            listOf(part.text(root, href, address, vars)).filter { it.isNotBlank() }
        }
        .joinToString("")
        .trim()

    fun content(root: Any, address: String = "", vars: Map<String, String> = emptyMap()): String {
        var size = 0
        return collect { part ->
                part.segments(root, address, vars).also { strings ->
                    size += strings.sumOf { it.length + 1 }
                    check(size <= 524289) { "正文超过处理上限" }
                }
            }
            .joinToString("\n")
            .trim()
    }
}
