package cn.tingmo.app

import okhttp3.HttpUrl
import org.json.JSONObject

// Translate a literal JSON array map. Both URLs, the array path, the item
// variable and the assigned field must come from the imported expressions.
private val catalogUrl =
    Regex("""@js:\s*["'](https://[^"'\s{}\\]{1,250})["']\s*\+\s*(\w{1,36})\s*;?""")
private val mappedList =
    Regex(
        """@js:\s*JSON\.parse\(result\)\.([\w.]{1,80})\.map\(\s*function\s*\(\s*(\w{1,32})\s*\)\s*\{\s*""" +
            """\2\.(\w{1,32})\s*=\s*["'](https://[^"'\s{}\\]{1,250})["']\s*\+\s*(\w{1,36})\s*\+\s*""" +
            """["']([/_-])["']\s*\+\s*\2\.(\w{1,32})\s*\+\s*["']([/.\w-]{0,12})["']\s*;\s*return\s+\2\s*;?\s*\}\s*\)\s*;?"""
    )

// Recognize a declared numeric extraction without executing it. Both expressions
// must refer to the same local variable. Extra code invalidates the conversion.
private val numberDeclaration =
    Regex(
        """@js:\s*(?:var|let|const)\s+(\w{1,36})\s*=\s*(?:baseUrl|book\.getBookUrl\(\))\.match\(/(?:[\w-]{1,40}\\/)?\(\\d\+\)/\)\[1]\s*;\s*"""
    )
private val titleLabel =
    Regex(
        """(\w{1,32})\.(\w{1,32})\s*=\s*\1\.\2\s*\+\s*\(\s*\1\.(?:is_vip|isVip)\s*={2,3}\s*["']0["']\s*\?\s*["'][^'"\r\n]{1,24}["']\s*:\s*["'][^'"\r\n]{1,24}["']\s*\)\s*;\s*"""
    )

private fun String.mapping(): MatchResult? {
    if (length > 8000) return null
    val declaration = numberDeclaration.matchAt(this, 0)
    val body = if (declaration != null) "@js: " + drop(declaration.value.length) else this
    val label = titleLabel.find(body)
    val match =
        mappedList.matchEntire(if (label != null) body.removeRange(label.range) else body)
            ?: return null
    if (label != null && label.groupValues[1] != match.groupValues[2]) return null
    if (declaration != null && declaration.groupValues[1] != match.groupValues[5]) return null
    return match
}

internal fun String.isMappedJsonList() = mapping() != null

internal fun convertCatalog(
    address: String,
    chapters: String,
    fields: MutableMap<String, String>,
    assisted: MutableSet<String>,
    notes: MutableSet<String>,
) {
    if (chapters.length > 8000) return
    if (address.length > 1200) return
    val declaration = numberDeclaration.matchAt(address, 0)
    val pathRule =
        if (declaration == null) address else "@js: " + address.drop(declaration.value.length)
    val (prefix, variable) = catalogUrl.matchEntire(pathRule)?.destructured ?: return
    if (declaration != null && declaration.groupValues[1] != variable) return
    val (list, _, target, start, key, separator, id, end) =
        chapters.mapping()?.destructured ?: return
    if (key != variable || fields["chapterLink"]?.removePrefix("$.") != target) return
    val title = fields["chapterTitle"].orEmpty().removePrefix("$.")
    if (!title.matches(Regex("""\w{1,40}"""))) return
    val source = SourceRule(fields)
    val number = "{{var:bookNumber}}"
    val toc = prefix + number
    val path = start + number + separator + "{{$.$id}}" + end
    if (
        runCatching {
            source.link(source.base, toc.publicTemplate())
            source.link(source.base, path.publicTemplate())
            SourceJsonPath("$.$list")
        }
            .isFailure
    )
        return
    fields["catalogFormat"] = "numbered"
    fields["toc"] = toc
    fields["chapters"] = "$.$list"
    fields["chapterTitle"] = "$.$title"
    fields["chapterLink"] = path
    assisted += "chapters"
    notes += "用详情地址中的书号获取公开章节"
}

// A shelf refresh has no search row. Recover a bound ID only when the saved
// detail URL exactly matches a single, declared path or query substitution.
private val publicId = Regex("""[A-Za-z0-9_-]{1,64}""")

internal fun SourceRule.catalogVars(url: HttpUrl): Map<String, String> {
    if (!legacy) return emptyMap()
    if (get("catalogFormat") == "numbered") {
        val id =
            url.pathSegments
                .map { it.substringBefore('.') }
                .lastOrNull { it.length in 1..24 && it.all(Char::isDigit) } ?: error("详情地址中找不到书号")
        return mapOf("bookNumber" to id)
    }
    val template = get("link")
    if (get("bindings").isEmpty() || "||" in template || "##" in template) return emptyMap()
    val fields = jsonValue.findAll(template).map { it.value }.toList()
    if (fields.size > 1 && '?' in template && "{{" !in template.substringBefore('?')) {
        val site =
            runCatching { link(base, template.substringBefore('?')) }.getOrNull()
                ?: return emptyMap()
        if (url.newBuilder().query(null).build() != site) return emptyMap()
        val bindings = parseSourceJson(get("bindings")) as JSONObject
        val params = template.substringAfter('?').split('&')
        val values = mutableMapOf<String, String>()
        for (key in bindings.keys().asSequence().filter { it.startsWith("search:") }) {
            val slot = "{{" + bindings.getString(key) + "}}"
            if (slot !in fields) continue
            val name =
                params.singleOrNull { it.substringAfter('=', "") == slot }?.substringBefore('=')
                    ?: continue
            val value = url.queryParameterValues(name).singleOrNull() ?: continue
            if (publicId.matches(value)) values[key.substringAfter(':')] = value
        }
        return values
    }
    val token = fields.singleOrNull() ?: return emptyMap()
    val marker = "TMBOUNDID"
    if (marker in template || "{{" in template.replace(token, "")) return emptyMap()
    val example =
        runCatching { link(base, template.replace(token, marker)) }.getOrNull() ?: return emptyMap()
    val pattern = example.toString()
    if (marker !in pattern || example.host != url.host) return emptyMap()
    val prefix = pattern.substringBefore(marker)
    val suffix = pattern.substringAfter(marker)
    val actual = url.toString()
    if (!actual.startsWith(prefix) || !actual.endsWith(suffix)) return emptyMap()
    val value = actual.removePrefix(prefix).removeSuffix(suffix)
    if (!publicId.matches(value) || prefix + value + suffix != actual) return emptyMap()
    val bindings = parseSourceJson(get("bindings")) as JSONObject
    return bindings
        .keys()
        .asSequence()
        .filter { it.startsWith("search:") && "{{" + bindings.getString(it) + "}}" == token }
        .associate { it.substringAfter(':') to value }
}
