package cn.tingmo.app

import java.net.URLEncoder
import okhttp3.HttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Element

internal data class SourceRequest(
    val url: HttpUrl,
    val body: String? = null,
    val json: Boolean = false,
)

// A third-party rule can contain the device identifiers of its author. They are not
// search terms and must not travel with a legacy query, including already saved profiles.
internal val deviceFields =
    setOf(
        "esid",
        "imei",
        "androidid",
        "android_id",
        "deviceid",
        "device_id",
        "openudid",
        "udid",
        "oaid",
        "instanceid",
        "iid",
        "umidtoken",
        "yktoken",
        "ykuid",
        "bookshelfbookids",
        "bookshelflistenbookids",
    )

internal fun HttpUrl.withoutSourceDeviceIds(): HttpUrl {
    if (querySize == 0) return this
    val keys = queryParameterNames.filter { it.lowercase() in deviceFields }
    if (keys.isEmpty()) return this
    return newBuilder().apply { keys.forEach { removeAllQueryParameters(it) } }.build()
}

private val parameter = Regex("""\{\{(key|jsonKey|first|page|page-1|offset\d{1,4})\}\}""")
private val queryFields =
    setOf(
        "q",
        "s",
        "wd",
        "w",
        "key",
        "kw",
        "keywords",
        "keyword",
        "searchkey",
        "search_key",
        "search",
        "word",
        "query",
        "bookname",
        "searchword",
        "keyboard",
        "searchterms",
        "name",
        "title",
        "k",
        "text",
        "searchtext",
        "sw",
        "srchtxt",
        "sword",
        "value",
        "book_name",
        "name_cont",
        "searchcontent",
        "booktitle",
        "querytext",
        "searchname",
    )
private val actionField =
    Regex(
        """(?i)(?:^|[?&"\s])(?:act(?:ion)?|op|do)"?\s*[:=]\s*["']?(?:delete|remove|edit|publish|upload|send|buy|pay|logout|login|register|update|add|submit|save)\b"""
    )
private val hiddenField =
    Regex(
        """(?i)(?:^|[?&"'\s])(?:_?token(?:id)?|secret|sign(?:ature)?|password|passwd|session(?:id)?|cookie|authorization|auth|access_?key|api_?key|verify|credentials?)["']?\s*[:=]"""
    )
internal val searchPath =
    Regex(
        "(?i)(search|sousuo|soushu|soso|chaxun|find|query|/so\\b|/s\\b|/ss\\b|/sou\\b|/shuku\\b|/tag\\b|/lookup|/sa\\b|/books?\\b|/seek)"
    )

internal fun String.secureSourcePath(): String =
    if (startsWith("http://", ignoreCase = true)) "https://" + drop(7) else this

internal fun String.publicTemplate(): String {
    require(
        !hiddenField.containsMatchIn(this) &&
            !actionField.containsMatchIn(this) &&
            !contains("api_secret", true) &&
            none { it.isISOControl() } &&
            !contains("javascript:", true)
    ) {
        "请求包含身份信息或非查询操作"
    }
    return this
}

private fun String.substitute(
    word: String,
    page: Int,
    encoding: String,
    json: Boolean = false,
): String {
    fun encode(text: String): String =
        if (json) JSONObject.quote(text).drop(1).dropLast(1)
        else URLEncoder.encode(text, encoding).replace("+", "%20")
    return parameter.replace(this) {
        when (val name = it.groupValues[1]) {
            "key" -> encode(word)
            "jsonKey" ->
                URLEncoder.encode(JSONObject.quote(word).drop(1).dropLast(1), "UTF-8")
                    .replace("+", "%20")
            "first" -> encode(word.substring(0, word.offsetByCodePoints(0, 1)))
            "page" -> page.toString()
            "page-1" -> (page - 1).toString()
            else -> ((page - 1) * name.drop(6).toInt()).toString()
        }
    }
}

internal fun SourceRule.request(keyword: String, page: Int): SourceRequest {
    val word = keyword.trim()
    require(word.length in 1..100 && page in 1..1000) { "请输入 1 至 100 字的搜索词" }
    if (autoForm) return SourceRequest(base)
    if (indexPage)
        return SourceRequest(
            link(base, get("search").replace("{{page}}", page.toString()).publicTemplate())
        )
    val encoding = charset.takeUnless { it == "自动" } ?: "UTF-8"
    val template = get("search")
    val form = get("form")
    val json = form.startsWith("{") && !form.startsWith("{{")
    require(
        template.length in 1..2048 &&
            form.length <= 4096 &&
            ("{{key}}" in template + form || form.isEmpty() && "{{jsonKey}}" in template)
    ) {
        "请提供含 {{key}} 的搜索地址或查询表单"
    }
    val clean = parameter.replace(template, "x")
    val cleanBody =
        parameter.replace(form) { if (it.groupValues[1] in setOf("key", "first")) "x" else "1" }
    require(
        clean.none { it in "{}<>" } &&
            !cleanBody.contains("{{") &&
            cleanBody.none { it in "<>" } &&
            (json || cleanBody.none { it in "{}" })
    ) {
        "不支持动态查询参数"
    }
    clean.publicTemplate()
    cleanBody.publicTemplate()
    val compiled = link(base, template.substitute(word, page, encoding))
    val target =
        if (permitsHttp(compiled.host)) compiled.newBuilder().scheme("http").port(80).build()
        else compiled
    if (form.isBlank()) return SourceRequest(target)
    val fixed = link(base, clean)
    require(
        (searchPath.containsMatchIn(fixed.encodedPath) ||
            fixed.queryParameterValues("action").contains("search")) &&
            !Regex(
                    """(?i)/(delete|update|login|upload|buy|add|pay|save|register|remove|logout|send|edit)\b"""
                )
                .containsMatchIn(fixed.encodedPath)
    ) {
        "仅允许向明确的搜索接口提交查询"
    }
    val encoded = form.substitute(word, page, encoding, json)
    if (json) {
        val obj =
            parseSourceJson(
                parameter.replace(form) { if (it.groupValues[1] == "key") "__query__" else "1" }
            )
                as? JSONObject ?: error("搜索参数不是 JSON 对象")
        require(
            obj.keys().asSequence().any {
                it.lowercase() in queryFields && obj.optString(it) == "__query__"
            }
        ) {
            "缺少 JSON 查询字段"
        }
        val data = parseSourceJson(encoded)
        require(data is JSONObject)
        if (legacy) {
            val remove = data.keys().asSequence().filter { it.lowercase() in deviceFields }.toList()
            if (remove.isNotEmpty()) {
                remove.forEach { data.remove(it) }
                return SourceRequest(target, data.toString(), true)
            }
        }
    } else {
        require(
            form.split('&').all { part ->
                val k = part.substringBefore('=')
                k.isNotEmpty() && k.length <= 60 && k.all { it.isLetterOrDigit() || it in "_-[]" }
            } &&
                form.split('&').any {
                    "{{key}}" in it.substringAfter('=', "") &&
                        it.substringBefore('=').lowercase() in queryFields
                }
        ) {
            "仅支持标准搜索表单"
        }
    }
    val body =
        if (json) encoded
        else Regex("""[^\x00-\x7F]+""").replace(encoded) { URLEncoder.encode(it.value, encoding) }
    val publicBody =
        if (legacy && !json)
            body
                .split('&')
                .filterNot { it.substringBefore('=').lowercase() in deviceFields }
                .joinToString("&")
        else body
    return SourceRequest(target, publicBody, json)
}

/** Only use the visible keyword field of a same-site search form. */
internal fun SourceRule.formRequest(
    doc: Element,
    url: HttpUrl,
    word: String,
    number: Int,
): SourceRequest {
    for (node in doc.select("form").take(40)) {
        if (node.select("input[type=password],input[type=file],input[type=email]").isNotEmpty())
            continue
        val input =
            node.select("input[name]").firstOrNull {
                it.attr("type").lowercase() in setOf("", "text", "search") &&
                    it.attr("name").lowercase() in queryFields
            } ?: continue
        val target =
            runCatching { link(url, node.attr("action").ifBlank { url.toString() }) }.getOrNull()
                ?: continue
        if (
            target.host != url.host ||
                target.encodedPath != "/" && !searchPath.containsMatchIn(target.encodedPath)
        )
            continue
        val param = input.attr("name") + "={{key}}"
        val post = node.attr("method").equals("post", true)
        val suffix = if (post) "" else if (target.query == null) "?$param" else "&$param"
        val fields =
            fields +
                mapOf(
                    "search" to "$target$suffix",
                    "form" to if (post) param else "",
                    "autoForm" to "",
                )
        return SourceRule(fields).request(word, number)
    }
    error("未识别到公开搜索表单，站点可能需要脚本或验证")
}
