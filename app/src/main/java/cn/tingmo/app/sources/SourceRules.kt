package cn.tingmo.app

import java.net.URLEncoder
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup

internal data class SourceField(
    val key: String,
    val label: String,
    val required: Boolean = false,
    val group: String = "",
)

internal val sourceFields =
    listOf(
        SourceField("name", "书源名称", true, "站点"),
        SourceField("base", "HTTPS 站点地址", true),
        SourceField("search", "搜索路径，含 {{key}}，可选 {{page}}", true),
        SourceField("items", "搜索结果项", true, "搜索结果 · CSS"),
        SourceField("title", "书名，留空取结果项本身"),
        SourceField("link", "详情链接，默认当前项或首个链接"),
        SourceField("author", "作者"),
        SourceField("bookTitle", "详情页书名", group = "详情页 · CSS"),
        SourceField("bookAuthor", "详情页作者"),
        SourceField("intro", "简介"),
        SourceField("toc", "目录链接，留空即详情页"),
        SourceField("chapters", "章节项", true, "目录 · CSS"),
        SourceField("chapterTitle", "章节名称，留空取章节项本身"),
        SourceField("chapterLink", "章节链接，默认当前项或首个链接"),
        SourceField("nextToc", "下一页目录链接"),
        SourceField("body", "正文区域", true, "章节 · CSS"),
        SourceField("remove", "排除广告等元素"),
        SourceField("nextBody", "本章下一页链接"),
    )
internal val sourceCharsets = listOf("自动", "UTF-8", "GB18030", "Big5")
private val sourceKeys = sourceFields.map { it.key }.toSet() + setOf("encoding", "reverse")
private val privateFields =
    setOf(
        "token",
        "accesskey",
        "access_token",
        "apikey",
        "api_key",
        "authorization",
        "auth",
        "password",
        "cookie",
        "sessionid",
        "session",
        "secret",
        "signature",
        "sign",
        "sid",
    )

private fun HttpUrl.clean(): HttpUrl {
    require(
        isHttps &&
            port == 443 &&
            username.isEmpty() &&
            password.isEmpty() &&
            queryParameterNames.none { it.lowercase() in privateFields } &&
            toString().length <= 3072
    ) {
        "只允许不含账号、凭据的标准 HTTPS 站内地址"
    }
    require(
        '.' in host &&
            host.substringAfterLast('.').any { it in 'a'..'z' } &&
            host.substringAfterLast('.') !in
                setOf("local", "localhost", "internal", "lan", "home", "onion")
    ) {
        "请填写公网域名，不能使用 IP 或本地地址"
    }
    return newBuilder().fragment(null).build()
}

internal data class SourceRule(val fields: Map<String, String>) {
    operator fun get(key: String) = fields[key].orEmpty().trim()

    val name
        get() = get("name")

    val base: HttpUrl by lazy {
        val parsed = get("base").toHttpUrlOrNull()
        require(parsed != null && parsed.query == null && parsed.fragment == null) {
            "请填写有效 HTTPS 站点地址，不含查询和片段"
        }
        parsed.clean()
    }
    val origin
        get() = base.host

    val charset
        get() = get("encoding").ifBlank { "自动" }

    val reverse
        get() = get("reverse") == "true"

    fun link(from: HttpUrl, href: String): HttpUrl {
        val ref = href.trim()
        require(
            ref.isNotBlank() &&
                !ref.startsWith("#") &&
                '\\' !in ref &&
                ref.none { it.isISOControl() }
        ) {
            "链接为空或格式不支持"
        }
        val resolved = from.resolve(ref)?.clean()
        require(resolved != null && resolved.host == origin) { "已阻止跨站或无效链接" }
        return resolved
    }

    fun search(keyword: String, page: Int): HttpUrl {
        require(keyword.trim().length in 1..100 && page in 1..1000) { "请输入 1 至 100 字的搜索词" }
        val encoded =
            URLEncoder.encode(keyword.trim(), if (charset == "自动") "UTF-8" else charset)
                .replace("+", "%20")
        return link(
            base,
            get("search").replace("{{key}}", encoded).replace("{{page}}", page.toString()),
        )
    }

    fun validate(): SourceRule {
        require(fields.keys.all { it in sourceKeys }) { "含有不支持的书源字段" }
        require(
            name.length in 1..80 &&
                charset in sourceCharsets &&
                get("reverse") in setOf("", "true", "false")
        ) {
            "书源名称、编码或目录顺序无效"
        }
        sourceFields.forEach { field ->
            val value = get(field.key)
            require(!field.required || value.isNotBlank()) { "缺少${field.label}" }
            if (field.key !in setOf("name", "base", "search") && value.isNotBlank())
                validateCss(value, field.label)
        }
        val path = get("search")
        require(
            path.length <= 1024 &&
                "{{key}}" in path &&
                path.replace("{{key}}", "").replace("{{page}}", "").none { it in "{}<>" } &&
                !path.contains("javascript:", true)
        ) {
            "仅支持 GET 静态搜索地址，须含 {{key}}，可选 {{page}}"
        }
        search("测试", 1)
        return this
    }

    fun json() =
        JSONObject().also { obj ->
            fields.forEach { (k, v) -> if (v.isNotBlank()) obj.put(k, v.trim()) }
        }
}

/** Deliberately small CSS subset. No JS, XPath, dynamic filters or regular expression selectors. */
private fun validateCss(value: String, label: String) {
    fun invalid(): Nothing = throw IllegalArgumentException("$label 不支持该规则，请使用基础 CSS 选择器")
    if (
        value.length > 220 ||
            value.count { it == ',' } > 5 ||
            value.count { it == '[' } > 6 ||
            value.any { !it.isLetterOrDigit() && it !in " #.-_>+[]*=^$'\",~" } ||
            "~=" in value ||
            "##" in value ||
            value.count { it == ' ' || it == '>' } > 18
    )
        invalid()
    try {
        Jsoup.parse("").select(value)
    } catch (_: Exception) {
        invalid()
    }
}

private fun legacySelector(raw: String, href: Boolean = false, list: Boolean = false): String {
    if (raw.isBlank()) return ""
    var value = raw.trim().replaceFirst(Regex("^@?css:", RegexOption.IGNORE_CASE), "")
    val accepted = if (href) setOf("href") else setOf("text", "textnodes", "html", "all")
    if (value.substringAfterLast('@').lowercase() in accepted)
        value = value.substringBeforeLast('@', "")
    if (value.isEmpty()) return ""
    val tokens = value.split('@')
    return tokens
        .mapIndexed { i, t ->
            val item = if (i == tokens.lastIndex && !list) t.removeSuffix(".0") else t
            require(
                item.isNotBlank() &&
                    !Regex("""\.-?\d+$""").containsMatchIn(item) &&
                    !(i == tokens.lastIndex &&
                        item.lowercase() in
                            setOf("src", "href", "content", "owntext", "value", "title"))
            ) {
                "不支持此索引或提取属性，请改用 CSS"
            }
            when {
                item.startsWith("class.") -> "." + item.removePrefix("class.")
                item.startsWith("id.") -> "#" + item.removePrefix("id.")
                item.startsWith("tag.") -> item.removePrefix("tag.")
                else -> item
            }
        }
        .joinToString(" ")
}

private fun parseSourceJson(raw: String): Any {
    require(raw.length <= 1024 * 1024) { "书源 JSON 上限为 1 MB" }
    var depth = 0
    var parts = 0
    var quoted = false
    var escaped = false
    for (c in raw) {
        if (escaped) {
            escaped = false
            continue
        }
        if (quoted && c == '\\') escaped = true
        if (c == '"') quoted = !quoted
        if (quoted) continue
        require(c !in "'#/") { "只接受标准双引号 JSON" }
        if (c in "[{") depth++
        if (c in "]}") depth--
        if (c in "[{,") parts++
        require(depth in 0..12 && parts <= 10000) { "书源 JSON 过于复杂" }
    }
    return try {
        val parser = JSONTokener(raw.removePrefix("\uFEFF"))
        val obj = parser.nextValue()
        require(parser.nextClean() == '\u0000')
        obj
    } catch (_: Exception) {
        throw IllegalArgumentException("JSON 格式有误")
    }
}

private fun legacyRule(source: JSONObject): SourceRule {
    fun JSONObject.field(key: String) = if (isNull(key)) "" else optString(key).trim()
    fun nested(key: String): JSONObject =
        when (val data = source.opt(key)) {
            is JSONObject -> data
            is String ->
                if (data.isBlank()) JSONObject()
                else parseSourceJson(data) as? JSONObject ?: error("$key 格式无效")
            else -> JSONObject()
        }
    fun reject(block: JSONObject, vararg keys: String) {
        keys.forEach { k ->
            require(block.field(k) in setOf("", "false", "{}", "0")) { "不支持 $k，请改用无登录、无脚本的静态文字书源" }
        }
    }
    reject(
        source,
        "bookSourceType",
        "header",
        "loginUrl",
        "loginUi",
        "loginCheckJs",
        "jsLib",
        "bookSourceJs",
        "webJs",
    )
    val search = nested("ruleSearch")
    val info = nested("ruleBookInfo")
    val toc = nested("ruleToc")
    val body = nested("ruleContent")
    reject(info, "init", "downloadUrls")
    reject(toc, "preUpdateJs", "formatJs")
    reject(body, "webJs", "replaceRegex", "sourceRegex", "imageDecode", "payAction", "style")
    val rows = toc.field("chapterList")
    return SourceRule(
        mapOf(
            "name" to source.field("bookSourceName"),
            "base" to source.field("bookSourceUrl"),
            "search" to source.field("searchUrl"),
            "items" to legacySelector(search.field("bookList"), list = true),
            "title" to legacySelector(search.field("name")),
            "link" to legacySelector(search.field("bookUrl"), true),
            "author" to legacySelector(search.field("author")),
            "bookTitle" to legacySelector(info.field("name")),
            "bookAuthor" to legacySelector(info.field("author")),
            "intro" to legacySelector(info.field("intro")),
            "toc" to legacySelector(info.field("tocUrl"), true),
            "chapters" to legacySelector(rows.removePrefix("-").removePrefix("+"), list = true),
            "reverse" to rows.startsWith("-").toString(),
            "chapterTitle" to legacySelector(toc.field("chapterName")),
            "chapterLink" to legacySelector(toc.field("chapterUrl"), true),
            "nextToc" to legacySelector(toc.field("nextTocUrl"), true),
            "body" to legacySelector(body.field("content")),
            "nextBody" to legacySelector(body.field("nextContentUrl"), true),
        )
    )
}

internal data class SourceImport(val accepted: List<SourceRule>, val errors: List<String>)

internal fun parseSourceProfiles(raw: String): SourceImport {
    val data = parseSourceJson(raw)
    val rows =
        when (data) {
            is JSONObject -> JSONArray().put(data)
            is JSONArray -> data
            else -> error("请选择书源对象或数组")
        }
    require(rows.length() in 1..100) { "单次最多导入 100 个书源" }
    val accepted = linkedMapOf<String, SourceRule>()
    val errors = mutableListOf<String>()
    for (i in 0 until rows.length()) {
        try {
            val obj = rows.optJSONObject(i) ?: error("不是书源对象")
            val rule =
                if (obj.has("bookSourceUrl")) legacyRule(obj)
                else SourceRule(obj.keys().asSequence().associateWith { obj.optString(it) })
            rule.validate()
            require(rule.origin !in accepted) { "同一站点已在此文件中出现" }
            accepted[rule.origin] = rule
        } catch (e: Exception) {
            errors +=
                "第 ${i+1} 项 · " +
                    if (e is IllegalArgumentException || e is IllegalStateException)
                        e.message.orEmpty().take(150)
                    else "配置格式不支持"
        }
    }
    return SourceImport(accepted.values.toList(), errors)
}
