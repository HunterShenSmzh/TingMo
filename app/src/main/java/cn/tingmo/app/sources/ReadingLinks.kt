package cn.tingmo.app

// A reference to a book page, an explicitly named field or a fixed public URL,
// never an evaluation of the surrounding script.
private val storedBase =
    Regex(
        """\{\{\s*java\.put\(\s*["'](\w{1,36})["']\s*,\s*baseUrl\s*\)\s*;\s*["'](https://[^"'\s{}\\]{1,260})["']\s*;?\s*\}\}"""
    )
private val literalChoice =
    Regex(
        """@js:\s*try\s*\{\s*["'](https://[^"'\s\\]{1,400})["']\s*;?\s*\}\s*catch\s*\(\w{1,32}\)\s*\{\s*["']https://[^"'\s\\]{1,400}["']\s*;?\s*\}"""
    )
private val staticOption =
    Regex(
        """@js:\s*(['"])(https://[^"'\s\\]{1,480})\1(?:\s*\+\s*['"],\s*\{\s*"?webView"?\s*:\s*(?:true|false)\s*\}['"])?\s*;?"""
    )
private val urlNumber =
    Regex(
        """\{\{(?:String\(baseUrl\)|baseUrl|book\.getBookUrl\(\))\.match\(/(?:\(\\d\+\)(?:\.\$|\\/)?/\)\[1]|\\d\+\(\?=\\\.\)/\)\[0])\}\}"""
    )

private val declaredBody =
    Regex(
        """(?s)(\$\.[\w.-]{1,60})\s*@js:\s*(?:let|var|const)\s+(\w{1,32})\s*=\s*JSON\.stringify\(\s*(\{[^();]{1,800}\})\s*\)\s*;?\s*""" +
            """(?:let|var|const)\s+(\w{1,32})\s*=\s*\{\s*["']?method["']?\s*:\s*["']POST["']\s*,\s*["']?body["']?\s*:\s*\2\s*\}\s*;?\s*""" +
            """["'](https://[\w./-]{1,250}),["']\s*\+\s*JSON\.stringify\(\s*\4\s*\)\s*;?"""
    )
private val queryId = Regex("""\{\{baseUrl\.match\(/(\w{1,30})=\(\\d\+\)/\)\[1]\}\}""")
private val idResult = Regex("""([:\[]\s*)result(?=\s*[,}\]])""")
private val idKind = Regex("""([:\[]\s*)book\.kind(?=\s*[,}\]])""")

private fun String.literalPost(): String {
    val (field, _, raw, _, address) = declaredBody.matchEntire(this)?.destructured ?: return this
    val withId = idResult.replace(raw) { it.groupValues[1] + "{{" + field + "}}" }
    val body = idKind.replace(withId) { it.groupValues[1] + "\"{{var:bookKind}}\"" }
    return address + ",{\"method\":\"POST\",\"body\":" + body + "}"
}

internal class ReadingLinks(private val base: String, private val anonymous: Boolean) {
    var alias: String? = null
    val posts = mutableMapOf<String, String>()

    fun normalize(key: String, raw: String): String {
        if (raw.length !in 1..2400) return raw
        if (key == "chapterLink")
            raw.publicChapterTemplate()?.let {
                return it
            }
        var link =
            (literalChoice.matchEntire(raw)?.groupValues?.get(1)
                ?: staticOption.matchEntire(raw)?.groupValues?.get(2)
                ?: raw)
        if (key == "toc")
            link =
                storedBase.replace(link) {
                    alias = it.groupValues[1]
                    it.groupValues[2]
                }
        alias?.let { link = link.replace("@get:{" + it + "}", "{{bookUrl}}") }
        link =
            link.replace("{{source.getKey()}}", base).replace("{{book.kind}}", "{{var:bookKind}}")
        if (key == "toc") link = urlNumber.replace(link, "{{var:bookNumber}}")
        if (key == "chapterLink")
            link = queryId.replace(link.literalPost()) { "{{var:query_" + it.groupValues[1] + "}}" }
        compileReadingPost(link, anonymous)?.let {
            posts[key + "Post"] = it.format
            return it.template
        }
        return link
    }
}

// Convert a full numeric capture and URL concatenation. A conditional template
// is usable only when the discarded branch is explicitly marked as locked.
private val captureAssignment =
    Regex(
        """(?s)([^<>\r\n]{1,180})\s*<js>\s*(?:(?:let|var|const)\s+)?(\w{1,32})\s*=\s*result\.match\(/([^/\r\n]{1,180})/\)\s*;\s*(.{1,900}?)\s*</js>"""
    )
private val publicBranch =
    Regex(
        """(?s)if\s*\(\s*String\(chapter\.title\)\.indexOf\(['"](?:🔒|VIP|已锁定|付费)['"]\)\s*>\s*-1\s*\)\s*\{[^{}]{1,360}\}\s*else\s*\{([^{}]{1,420})\}"""
    )
private val literalSegment = Regex("""["']([/._?&a-zA-Z0-9=%:-]{1,260})["']""")
private val numericGroup = Regex("""(\w{1,32})\[([1-9])]""")

internal fun String.publicChapterTemplate(): String? {
    val (selector, variable, pattern, code) =
        captureAssignment.matchEntire(this)?.destructured ?: return null
    val token = "(\\d+)"
    if (
        token !in pattern ||
            !pattern.replace(token, "").matches(Regex("""[a-zA-Z0-9_.=&?-]{1,150}"""))
    )
        return null
    val branch = publicBranch.matchEntire(code)?.groupValues?.get(1) ?: code
    val expression =
        branch
            .trim()
            .removeSuffix(";")
            .trim()
            .removePrefix("result")
            .trim()
            .removePrefix("=")
            .trim()
    val chunks = expression.split('+')
    if (chunks.size !in 2..14) return null
    val replacement = StringBuilder()
    for (chunk in chunks) {
        val literal = literalSegment.matchEntire(chunk.trim())
        if (literal != null) replacement.append(literal.groupValues[1])
        else {
            val (name, index) = numericGroup.matchEntire(chunk.trim())?.destructured ?: return null
            if (name != variable || index.toInt() >= pattern.split(token).size) return null
            replacement.append('$').append(index)
        }
    }
    if (!replacement.startsWith("https://") || '$' in replacement.substring(8).substringBefore('/'))
        return null
    val fields = selector.trim().ruleParts("||").filter { it.endsWith("@href") }
    if (fields.isEmpty()) return null
    return fields.joinToString("||") { it + "##" + pattern + "##" + replacement + "###" }
}
