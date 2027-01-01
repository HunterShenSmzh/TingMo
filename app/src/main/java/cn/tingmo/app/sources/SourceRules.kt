package cn.tingmo.app

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal const val SOURCE_BYTES = 4 * 1024 * 1024
internal const val SOURCE_PROFILES = 500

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
        SourceField("form", "POST 搜索表单或 JSON，留空使用 GET"),
        SourceField("searchHost", "单独的搜索域名，默认同站"),
        SourceField("items", "搜索结果项", true, "搜索结果 · CSS / XPath / JSON"),
        SourceField("title", "书名，留空取结果项本身"),
        SourceField("link", "详情链接，默认当前项或首个链接"),
        SourceField("author", "作者"),
        SourceField("init", "详情数据路径", group = "详情页"),
        SourceField("bookTitle", "详情页书名"),
        SourceField("bookAuthor", "详情页作者"),
        SourceField("intro", "简介"),
        SourceField("toc", "目录链接，留空即详情页"),
        SourceField("chapters", "章节项", true, "目录 · CSS / XPath / JSON"),
        SourceField("chapterTitle", "章节名称，留空取章节项本身"),
        SourceField("chapterLink", "章节链接，默认当前项或首个链接"),
        SourceField("volumeFlag", "分卷标记，选填"),
        SourceField("vipFlag", "付费标记，选填"),
        SourceField("nextToc", "下一页目录链接"),
        SourceField("body", "正文区域", true, "章节 · CSS / JSON"),
        SourceField("remove", "排除广告等元素"),
        SourceField("nextBody", "本章下一页链接"),
        SourceField("discover", "每行一项，名称::站内路径", group = "分类和榜单 · 可选"),
        SourceField("browseItems", "分类结果项"),
        SourceField("browseTitle", "分类书名"),
        SourceField("browseLink", "分类详情链接"),
        SourceField("browseAuthor", "分类作者"),
    )
internal val sourceCharsets = listOf("自动", "UTF-8", "GB18030", "Big5")
private val sourceKeys =
    sourceFields.map { it.key }.toSet() +
        setOf(
            "encoding",
            "reverse",
            "assist",
            "autoForm",
            "legacy",
            "cleanBody",
            "bindings",
            "searchOnly",
            "detailHost",
            "referrerOrigin",
            "tocHost",
            "chapterHost",
            "linkPost",
            "tocPost",
            "chapterLinkPost",
            "anonymous",
            "indexPage",
            "pageFormat",
            "catalogFormat",
            "single",
        )
internal val privateFields =
    setOf(
        "_token",
        "tokenid",
        "token",
        "accesskey",
        "access_token",
        "apikey",
        "api_key",
        "api_secret",
        "passwd",
        "access_key",
        "proxy-authorization",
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

internal fun HttpUrl.clean(allowHttp: Boolean = false): HttpUrl {
    require(
        (isHttps && port == 443 || allowHttp && scheme == "http" && port == 80) &&
            username.isEmpty() &&
            password.isEmpty() &&
            queryParameterNames.none { it.lowercase() in privateFields } &&
            toString().length <= 3072
    ) {
        "地址不符合协议、端口或凭据限制"
    }
    require(
        '.' in host &&
            host.substringAfterLast('.').any { it in 'a'..'z' } &&
            host.substringAfterLast('.') !in
                setOf("local", "localhost", "internal", "lan", "home", "onion", "invalid")
    ) {
        "请填写公网域名，不能使用 IP 或本地地址"
    }
    return newBuilder().fragment(null).build()
}

internal data class SourceRule(
    val fields: Map<String, String>,
    // Kept outside the portable format. Only the legacy importer can establish provenance.
    val declaredHttpHost: String = "",
    val httpEnabled: Boolean = false,
) {
    val canChooseHttp
        get() =
            declaredHttpHost.isNotEmpty() &&
                legacy &&
                origin == declaredHttpHost &&
                searchHost == origin

    fun permitsHttp(host: String) = httpEnabled && canChooseHttp && host == origin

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

    val legacy
        get() = get("legacy") == "3"

    val autoForm
        get() = get("autoForm") == "true"

    val searchOnly
        get() = get("searchOnly") == "true"

    val indexPage
        get() = get("indexPage") == "true"

    val assisted
        get() = get("assist").isNotEmpty() || autoForm || indexPage

    val otherHosts by lazy {
        if (!legacy) emptySet()
        else
            buildSet {
                for ((key, hostField) in declaredHosts) {
                    val host = get(hostField)
                    if (host.isNotEmpty() && host == fixedBookHost(get(key))) add(host)
                }
            }
    }

    val readingEndpoints by lazy {
        readingStages.keys
            .filter { get(it + "Post").isNotEmpty() }
            .associateWith { key ->
                require(legacy)
                ReadingEndpoint(get(key), get(key + "Post"))
            }
    }

    val review
        get() =
            canChooseHttp ||
                searchHost != origin ||
                otherHosts.isNotEmpty() ||
                readingEndpoints.isNotEmpty() ||
                get("anonymous") == "true" ||
                autoForm ||
                get("form").isNotEmpty()

    val summary
        get() =
            listOfNotNull(
                    if (searchHost != origin) "$origin → $searchHost" else origin,
                    if (httpEnabled) "HTTP 明文" else null,
                    otherHosts.takeIf { it.isNotEmpty() }?.joinToString("、", prefix = "关联站点 "),
                    readingEndpoints.keys
                        .takeIf { it.isNotEmpty() }
                        ?.joinToString("、", prefix = "POST ") { readingStages.getValue(it) },
                    when {
                        indexPage -> "站内索引"
                        autoForm -> "识别搜索框"
                        get("form").isNotEmpty() -> "POST"
                        else -> null
                    },
                    if (searchOnly) "仅搜索"
                    else if (assisted && !indexPage && !autoForm) "辅助识别" else null,
                )
                .joinToString(" · ")

    val searchHost
        get() = get("searchHost").ifBlank { origin }

    val paged
        get() = "{{page" in get("search") + get("form") || "{{offset" in get("search") + get("form")

    val bindings by lazy {
        if (get("bindings").isEmpty()) emptyMap()
        else {
            val obj = parseSourceJson(get("bindings")) as JSONObject
            require(obj.length() <= 12)
            obj.keys().asSequence().associateWith { key ->
                require(
                    key.matches(Regex("""(?:search|book|chapter):\w{1,36}""")) &&
                        !key.endsWith(":bookUrl")
                )
                val selector = obj.getString(key)
                require(selector.length in 1..220 && "{{" !in selector)
                SourcePattern(selector, "变量")
            }
        }
    }
    val cleaner by lazy { get("cleanBody").takeIf { it.isNotBlank() }?.let(::SourceReplacement) }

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
        val address =
            if (legacy && from.isHttps && !permitsHttp(from.host)) ref.secureSourcePath() else ref
        val candidate = from.resolve(address)
        val resolved = candidate?.clean(
            permitsHttp(candidate.host) ||
                (!from.isHttps && from.host == candidate.host && allowsReadingHttp(from.host))
        )
        require(
            resolved != null &&
                (resolved.host == origin ||
                    resolved.host == searchHost ||
                    resolved.host in otherHosts ||
                    resolved.host == from.host)
        ) {
            "已阻止跨站或无效链接"
        }
        return if (legacy) resolved.withoutSourceDeviceIds() else resolved
    }

    fun search(keyword: String, page: Int): HttpUrl = request(keyword, page).url

    val sections by lazy { staticSections(get("discover")) }

    private val selectors by lazy {
        sourceFields
            .filter {
                it.key !in setOf("name", "base", "search", "form", "searchHost", "discover") &&
                    get(it.key).isNotEmpty() &&
                    !(legacy && get(it.key) == "@auto")
            }
            .associate {
                // Profiles saved with earlier converters may still have the URL option.
                val value =
                    if (legacy && it.key in setOf("link", "chapterLink", "browseLink", "toc"))
                        get(it.key).withoutWebViewOption()
                    else get(it.key)
                it.key to SourcePattern(value, it.label)
            }
    }

    fun selector(key: String) = selectors[key]

    fun validate(): SourceRule {
        require(!httpEnabled || canChooseHttp) { "该书源没有声明 HTTP 站点" }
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
        }
        selectors
        for ((key, hostField) in declaredHosts) {
            if (get(hostField).isNotEmpty())
                require(legacy && get(hostField) == fixedBookHost(get(key))) {
                    "关联域名须与固定的 HTTPS 地址一致"
                }
        }
        readingEndpoints
        val referrer = get("referrerOrigin")
        require(
            referrer.isBlank() ||
                legacy && (referrer == origin || referrer == searchHost || referrer in otherHosts)
        )
        if (get("discover").isNotBlank())
            require(get("discover").length <= 16384 && sections.isNotEmpty()) { "未找到可用的同站分类" }
        // Retired format values remain readable in previously saved profiles. They
        // confer no additional permissions or request behavior.
        require(get("catalogFormat") in setOf("", "numbered", "betweenDividers"))
        require(get("pageFormat") in setOf("", "embeddedHtml", "chapterJson"))
        require(
            !indexPage ||
                legacy && !autoForm && get("form").isBlank() && get("searchHost").isBlank()
        )
        require(!autoForm || legacy && get("search") == "/" && get("form").isEmpty()) {
            "自动表单不允许指定其他地址"
        }
        require(get("assist").length <= 256 && get("bindings").length <= 2048)
        require(get("cleanBody").length <= 1800)
        cleaner
        bindings
        if (get("searchHost").isNotBlank()) {
            require(
                searchHost.matches(Regex("[a-z0-9.-]{3,253}")) &&
                    get("search").startsWith("https://$searchHost/")
            ) {
                "搜索域名须与固定的搜索地址一致"
            }
        }
        require(search("测试", 1).host == searchHost) { "搜索站点不匹配" }
        return this
    }

    fun json() =
        JSONObject().also { obj ->
            fields.forEach { (k, v) -> if (v.isNotBlank()) obj.put(k, v.trim()) }
        }
}

internal fun parseSourceJson(raw: String): Any {
    require(raw.length <= SOURCE_BYTES && raw.toByteArray().size <= SOURCE_BYTES) {
        "书源 JSON 上限为 4 MB"
    }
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
        require(depth in 0..12 && parts <= 60000) { "书源 JSON 过于复杂" }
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

internal data class SourceImport(
    val accepted: List<SourceRule>,
    val errors: List<String>,
    val warnings: Map<String, String> = emptyMap(),
    val alternatives: Map<String, List<SourceRule>> = emptyMap(),
    val variantNotes: Map<SourceRule, String> = emptyMap(),
)

internal fun parseSourceProfiles(raw: String, anonymous: Boolean = false): SourceImport {
    val data = parseSourceJson(raw)
    val rows =
        when (data) {
            is JSONObject -> JSONArray().put(data)
            is JSONArray -> data
            else -> error("请选择书源对象或数组")
        }
    require(rows.length() in 1..SOURCE_PROFILES) { "单次最多导入 $SOURCE_PROFILES 个书源" }
    val accepted = linkedMapOf<String, SourceRule>()
    val errors = mutableListOf<String>()
    val warnings = mutableMapOf<String, String>()
    val alternatives = mutableMapOf<String, MutableList<SourceRule>>()
    val variantNotes = mutableMapOf<SourceRule, String>()
    for (i in 0 until rows.length()) {
        try {
            val obj = rows.optJSONObject(i) ?: error("不是书源对象")
            val notes = linkedSetOf<String>()
            val rule =
                if (obj.has("bookSourceUrl")) legacyRule(obj, notes, anonymous)
                else SourceRule(obj.keys().asSequence().associateWith { obj.optString(it) })
            rule.validate()
            val primary = accepted[rule.origin]
            if (primary != null) {
                val others = alternatives.getOrPut(rule.origin) { mutableListOf() }
                require(rule != primary && rule !in others) { "重复的同站规则" }
                others += rule
                variantNotes[rule] = notes.joinToString(" · ")
                continue
            }
            accepted[rule.origin] = rule
            if (notes.isNotEmpty()) warnings[rule.origin] = notes.joinToString(" · ")
        } catch (e: Exception) {
            errors +=
                "第 ${i+1} 项 · " +
                    if (e is IllegalArgumentException || e is IllegalStateException)
                        e.message.orEmpty().take(150)
                    else "配置格式不支持"
        }
    }
    return SourceImport(
        accepted.values.toList(),
        errors,
        warnings,
        alternatives.filterValues { it.isNotEmpty() },
        variantNotes,
    )
}
