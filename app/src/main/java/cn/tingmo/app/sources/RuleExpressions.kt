package cn.tingmo.app

// Only whole expressions from this grammar are translated at import time. Never
// execute rule code or pass unrecognized functions to a browser or a JS engine.
private val storedValue =
    Regex("""\{\{\s*(?:java\.get|book\.getVariable)\(\s*(['"])(\w{1,36})\1\s*\)\s*\}\}""")
private val selectedText = Regex("""java\.getString\(\s*(['"])([^'"{}]{1,130})\1\s*\)""")
private val parsedJson =
    Regex("""(?:JSON\.parse\(result\)|result)((?:\.[\w-]{1,60}|\[(?:\*|\d{1,5})]){1,12})""")
private val marker = Regex("""(?i)@js:|<js>""")
private val simpleTrim = Regex("""result(?:\.toString\(\))?\.trim\(\)""")
private val extract = Regex("""result\.match\(/((?:\\.|[^/\\\r\n]){1,360})/([im]{0,2})\)\[(\d)]""")
private val substitute =
    Regex(
        """result\.replace\(/((?:\\.|[^/\\\r\n]){1,360})/([gim]{0,3}),\s*(['"])([^'"\\\r\n]{0,160})\3\)"""
    )
private val identity = Regex("""(?i)<js>\s*result;?\s*</js>\s*(?=@@|@css:)""")
private val linkParts =
    Regex(
        """(?:(?:java\.put\(['"](\w{1,36})['"],\s*result\)\s*;\s*))?(['"])(https?://[^'"\s{}\\]{1,300}|/[^'"\s{}\\]{0,300})\2\s*\+\s*result(?:\s*\+\s*(['"])([^'"{}\s\\]{1,120})\4)?"""
    )
private val addId =
    Regex(
        """(\d{1,12})\s*\+\s*parseInt\(result\)\s*;?\s*</js>\s*((?:https?://|/)[^'"{}\s\\]{1,300})\{\{result\}\}([^\s'"{}\\]{0,100})"""
    )
private val valuePath = Regex("""\$\.[\w.-]{1,80}""")
private val alternateValues = Regex("""\{\{(\$\.[\w.-]{1,48}(?:\|\|\$\.[\w.-]{1,48}){1,2})\}\}""")

// Convert only complete, literal link expressions. Row values stay URL components.
internal fun String.declarativeLink(): String {
    if (length > 1800) return this
    val value = alternateValues.replace(this) { "{{pick:" + it.groupValues[1] + "}}" }
    val mark = marker.find(value) ?: return value
    val field = value.take(mark.range.first).trim()
    if (!valuePath.matches(field)) return value
    val expr =
        value.drop(mark.range.last + 1).trim().removeSuffix("</js>").trim().removeSuffix(";").trim()
    linkParts.matchEntire(expr)?.let {
        val (key, _, prefix, _, suffix) = it.destructured
        val bind = if (key.isBlank()) "" else "@put:{" + key + ":'" + field + "'}"
        return prefix.secureSourcePath() + "{{" + field + "}}" + suffix + bind
    }
    addId.matchEntire(expr)?.let {
        val (offset, prefix, suffix) = it.destructured
        return prefix.secureSourcePath() + "{{add:" + offset + ":" + field + "}}" + suffix
    }
    return value
}

private fun re2Source(pattern: String, flags: String): String {
    val modes = flags.replace("g", "")
    return (if (modes.isEmpty()) "" else "(?" + modes + ")") + pattern.replace("\\/", "/")
}

internal fun String.declarativeField(): String {
    if (length > 8000) return this
    val value =
        storedValue.replace(this) { "{{var:" + it.groupValues[2] + "}}" }.replace(identity, "")
    val mark = marker.find(value) ?: return value
    val before = value.take(mark.range.first).trim()
    val after =
        value
            .substring(mark.range.last + 1)
            .trim()
            .removeSuffix("</js>")
            .trim()
            .removeSuffix(";")
            .trim()
    if (before.isBlank()) {
        selectedText.matchEntire(after)?.let {
            return it.groupValues[2]
        }
        parsedJson.matchEntire(after)?.let {
            return "$" + it.groupValues[1]
        }
        if (after == "baseUrl" || after == "book.bookUrl")
            return if (after == "baseUrl") "{{baseUrl}}" else "{{bookUrl}}"
        val variable = storedValue.matchEntire("{{" + after + "}}")
        if (variable != null) return "{{var:" + variable.groupValues[2] + "}}"
        return value
    }
    if (simpleTrim.matches(after)) return before
    if ("##" in before) return value
    if (after.startsWith("##") && '<' !in after && '>' !in after && after.length <= 512)
        return before + after
    extract.matchEntire(after)?.let {
        val (pattern, flags, index) = it.destructured
        if ("##" !in pattern)
            return before + "##" + re2Source(pattern, flags) + "##$" + index + "###"
    }
    substitute.matchEntire(after)?.let {
        val (pattern, flags, _, replacement) = it.destructured
        if (
            "##" !in pattern &&
                "##" !in replacement &&
                !replacement.contains("{{") &&
                (flags.contains('g') || pattern.startsWith("^") || pattern.endsWith("$"))
        )
            return before + "##" + re2Source(pattern, flags) + "##" + replacement
    }
    return value
}
