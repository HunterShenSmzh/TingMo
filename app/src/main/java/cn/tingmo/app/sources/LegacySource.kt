package cn.tingmo.app

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

private fun JSONObject.field(key: String) = if (isNull(key)) "" else optString(key).trim()

private fun JSONObject.block(key: String): JSONObject =
    when (val data = opt(key)) {
        is JSONObject -> data
        is String ->
            if (data.isBlank()) JSONObject()
            else parseSourceJson(data) as? JSONObject ?: error("$key 格式无效")
        else -> JSONObject()
    }

private val marker = Regex("(?i)@js:|<js>")
private val jsonField =
    Regex(
        """(?:data|list|rows|result|bookList|books|chapterList|chapters|content|chapterrows|search)(?:[.\[].*)?"""
    )
private val put = Regex("""(?i)@put:\{([^{}]{1,320})\}""")
private val get = Regex("""(?i)@get:\{(\w{1,36})\}""")
private val embeddedSelector =
    Regex("""\{\{((?:@@|@css:|@xpath:)[^{}]{1,150})\}\}""", RegexOption.IGNORE_CASE)
private val jsonBraces = Regex("""(?<!\{)\{(\$[.\w\[\]*-]+)\}(?!\})""")
private val jsonLink = Regex("""\{\{(\$[.\w\[\]*-]+)\}\}""")
private val protectedScript =
    Regex("""(?i)(javaImport|javax\.crypto|decrypt|aesdecode|cipher\.|md5encode|sha256|eval\()""")

/** Keep only a declarative equivalent, never serialize login data or JavaScript. */
private class LegacyFields(val notes: MutableSet<String>, val anonymous: Boolean = false) {
    val assisted = linkedSetOf<String>()
    private val bindings = JSONObject()

    fun bindKind(scope: String, raw: String) {
        if (raw.length !in 1..180 || !raw.startsWith("$.") || marker.containsMatchIn(raw)) return
        val path = parse("kind", raw, true)
        if (path.isNotBlank() && "{{" !in path) bindings.put(scope + ":bookKind", path)
    }

    fun bindings() = if (bindings.length() == 0) "" else bindings.toString()

    private fun convert(
        raw: String,
        json: Boolean,
        link: Boolean,
        list: Boolean,
        field: String,
    ): String {
        require(raw.length <= 8000)
        var expr = raw.trim().replaceFirst(Regex("(?i)^@json:"), "")
        if (expr.startsWith("@xpath:", true)) {
            expr = expr.drop(7)
            if (!expr.startsWith("/") && !expr.startsWith(".")) expr = "./" + expr
        }
        if (expr.isEmpty()) return ""
        if (expr == "@js:result" && !link && !list) return "$"
        if (link && anonymous) expr = expr.omitAccountParameters(notes)
        if (link && expr in setOf("bookUrl", "baseUrl", "{baseUrl}"))
            return "{{" + expr.trim('{', '}') + "}}"
        if (expr.startsWith("<js>") && "</js>" in expr) {
            val tail = expr.substringAfter("</js>").trim()
            if (
                tail.isNotEmpty() &&
                    !tail.startsWith("##") &&
                    (!protectedScript.containsMatchIn(expr.substringBefore("</js>")) ||
                        tail.matches(Regex("""[.#][\w-]+(?:@(?:text|html))?""")))
            ) {
                assisted += field
                expr = tail
                notes += "使用脚本后的静态字段"
            }
        }
        if (expr.startsWith("//")) expr = expr.removeSuffix("/html()")
        if (
            !list &&
                expr.matches(
                    Regex("""/[a-zA-Z][\w-]*(?:\[\d{1,3}])?(?:/[\w@-]+){0,6}(?:/text\(\))?""")
                ) &&
                ('@' in expr || expr.endsWith("/text()"))
        )
            expr = "." + expr
        if (expr.startsWith("@css:", true))
            expr = expr.replace(Regex("""\[([\w-]+)~=([\w-]{1,50})]"""), "[$1*=$2]")
        val fragment = expr.ruleParts("@@", 2)
        if (fragment.size == 2 && fragment.first().startsWith("$") && "{{" !in expr) {
            SourceJsonPath(fragment.first())
            val selector = convert(fragment.last(), false, link, list, field)
            require(selector.isNotBlank())
            return fragment.first() + "@@" + selector
        }
        val script = marker.find(expr)
        if (script != null) {
            val code = expr.drop(script.range.last + 1).trim()
            expr = expr.take(script.range.first).trim()
            require(expr.isNotEmpty() && !protectedScript.containsMatchIn(code)) {
                "需要专用脚本"
            }
            if (link && code.startsWith("if(!result)") && expr.startsWith("$.")) {
                assisted += field
                notes += "只读取明确给出的链接"
                return expr
            }
            if (
                link &&
                    code !in listOf("result", "result;", "result</js>") &&
                    !(code.startsWith("result+") &&
                        code.contains("webView") &&
                        !code.contains("http"))
            ) {
                val prefix =
                    Regex("""^["'](https?://[^"']{1,300})["']\s*\+\s*result;?(?:</js>)?$""")
                        .matchEntire(code)
                require(prefix != null && expr.startsWith("$")) { "需要动态链接" }
                expr = prefix.groupValues[1].secureSourcePath() + "{{" + expr + "}}"
            } else if (code != "result" && code != "result</js>") notes += "仅取脚本前的静态字段"
        }
        expr =
            put.replace(expr) { m ->
                for (pair in m.groupValues[1].ruleParts(",")) {
                    val key = pair.substringBefore(':').trim().trim('\'', '"')
                    val path = pair.substringAfter(':').trim().trim('\'', '"')
                    if (
                        key.matches(Regex("""\w{1,36}""")) &&
                            path.length in 1..160 &&
                            !marker.containsMatchIn(path) &&
                            !path.contains("{{")
                    ) {
                        val v =
                            runCatching {
                                val selector =
                                    when {
                                        path.startsWith("$") -> path
                                        path.startsWith("//") || path.startsWith("./") -> path
                                        path.matches(Regex("""[\w.$\[\]*-]{1,100}""")) &&
                                            !path.startsWith("class.") &&
                                            !path.startsWith("id.") &&
                                            !path.startsWith("tag.") -> "$." + path
                                        else -> legacySelector(path)
                                    }
                                SourcePattern(selector, "变量")
                                selector
                            }
                                .getOrNull() ?: continue
                        val scope =
                            when (field) {
                                "items",
                                "title",
                                "link",
                                "author" -> "search"
                                "chapters",
                                "chapterTitle",
                                "chapterLink" -> "chapter"
                                else -> "book"
                            }
                        bindings.put("$scope:$key", v)
                    }
                }
                ""
            }
        expr = get.replace(expr) { "{{var:" + it.groupValues[1] + "}}" }
        val parts = expr.ruleParts("##", 2)
        val original = parts.first().trim()
        val literal = if (link) original.jsonQueryTemplate(false) else original
        var v = literal.replace(jsonBraces) { "{{" + it.groupValues[1] + "}}" }
        v = jsonLink.matchEntire(v)?.groupValues?.get(1) ?: v
        v =
            embeddedSelector.replace(v) { m ->
                val fragment = m.groupValues[1]
                require(!marker.containsMatchIn(fragment))
                val selected =
                    fragment.ruleParts("||").joinToString("||") { child ->
                        convert(child.trim().removePrefix("@@"), false, false, false, field)
                    }
                require(selected.isNotBlank() && selected.length <= 155)
                "{{pick:" + selected + "}}"
            }
        val path =
            when {
                "{{" in v -> if (link) v.secureSourcePath() else v
                v.startsWith("$") -> v
                v.startsWith("//") || v.startsWith("./") ->
                    v.removeSuffix("@html").removeSuffix("@text")
                json &&
                    v.length <= 320 &&
                    '[' in v &&
                    runCatching { SourceJsonPath("$." + v) }.isSuccess -> "$." + v
                json && v.matches(Regex("""[\w.*-]+(?:\[[^\[\]]{1,120}])?(?:\.[\w*-]+)*""")) ->
                    "$." + v
                else -> legacySelector(v, link, list)
            }
        if (parts.size == 1 || parts[1].isBlank()) return path
        val pattern = parts[1].trim()
        return try {
            require("{{" !in pattern && "@" !in pattern && !pattern.contains("javascript:", true))
            val subject = if (link && original.isBlank()) ":rowHtml" else path
            val full = subject + "##" + pattern
            if (link) full.publicTemplate()
            SourceReplacement(pattern)
            full
        } catch (e: Exception) {
            if (link) throw e
            notes += "跳过部分文本替换"
            path
        }
    }

    fun flag(raw: String, json: Boolean): String {
        if (raw.isBlank() || marker.containsMatchIn(raw) || "{{" in raw || "@put:" in raw) return ""
        return parse("flag", raw, json)
    }

    fun parse(
        key: String,
        raw: String,
        json: Boolean = false,
        required: Boolean = false,
        link: Boolean = false,
        list: Boolean = false,
    ): String {
        if (raw.isEmpty() && !required) return ""
        if (key == "toc" && Regex("""^@js:\s*baseUrl;?$""").matches(raw)) return ""
        if (key == "body" && raw.startsWith("<p>{{$.") && raw.endsWith("}}</p>"))
            return parse(key, raw.drop(5).dropLast(6), true, true)
        if (raw.startsWith("//") || raw.startsWith("@xpath:", true))
            require(!raw.contains("document(")) { "不支持外部 XPath 函数" }
        if (list && raw.startsWith(":") && !marker.containsMatchIn(raw)) {
            val normalized = "@groups:" + raw.drop(1)
            if (runCatching { SourcePattern(normalized, key) }.isSuccess) return normalized
        }
        val template = (if (link) raw.declarativeLink() else raw).declarativeField()
        val plainLink = if (link) template.withoutWebViewOption() else template
        if (plainLink != raw) {
            if (template != plainLink) notes += "不启用网页脚本"
            if (template != raw) notes += "已转换静态字段表达式"
            return parse(key, plainLink, json, required, link, list)
        }
        if (raw.startsWith("<js>") && "</js>" in raw) {
            val tail = raw.substringAfter("</js>").trim()
            if (tail.matches(Regex("""[.#][\w-]+(?:@(?:text|html))?(?:\|\|.*)?"""))) {
                assisted += key
                notes += "使用脚本后的静态字段"
                return parse(key, tail, json, required, link, list)
            }
        }
        val branches = mutableListOf<String>()
        val parts = raw.ruleParts("||")
        for (alt in parts.take(8)) {
            if (alt.isBlank()) continue
            try {
                val converted =
                    alt.ruleParts("&&").joinToString("&&") { group ->
                        group.ruleParts("%%").joinToString("%%") {
                            convert(it, json, link, list, key)
                        }
                    }
                if (converted.isEmpty()) {
                    if (!required) return ""
                    continue
                }
                SourcePattern(converted, key)
                branches += converted
            } catch (_: Exception) {
                if (parts.size > 1) notes += "跳过部分备选规则"
            }
        }
        if (branches.isNotEmpty()) return branches.distinct().joinToString("||")
        if (required || key in setOf("link", "title", "chapterLink", "chapterTitle", "toc")) {
            assisted += key
            return "@auto"
        }
        if (raw.isNotBlank()) notes += "忽略不支持的附加字段"
        return ""
    }
}

private fun String.jsonSelector(): Boolean =
    startsWith("$") ||
        startsWith("@json:", true) ||
        (jsonField.matches(this) &&
            (contains('[') || startsWith("data.") || startsWith("result."))) ||
        contains("[?(@.")

internal fun legacyRule(
    source: JSONObject,
    notes: MutableSet<String>,
    anonymous: Boolean,
): SourceRule {
    val type = source.field("bookSourceType")
    require(type in setOf("", "0", "1", "3")) { "暂不支持图像或其他类型书源" }
    val metadata = type in setOf("1", "3")
    if (metadata) notes += if (type == "1") "有声书仅提供书目信息" else "文件类书源不下载附件"
    var search = source.block("ruleSearch").staticSearchColumns(notes)
    val info = source.block("ruleBookInfo")
    val toc = source.block("ruleToc")
    val body = source.block("ruleContent")
    val url = source.field("bookSourceUrl")
    val parsedBase =
        url.substringBefore('#').trim().secureSourcePath().toHttpUrlOrNull()?.clean()
            ?: error("请使用公网 HTTPS 域名")
    val base = parsedBase.newBuilder().query(null).build().toString().trimEnd('/')
    if (parsedBase.query != null) notes += "忽略主页的查询参数"
    require(base.toHttpUrlOrNull()?.clean() != null) { "请使用公网 HTTPS 域名" }
    if (url.startsWith("http:")) notes += "默认使用 HTTPS"
    if (source.field("jsLib").isNotBlank() && source.field("jsLib") !in setOf("0", "false", "{}")) {
        require(
            search.field("bookList").isNotEmpty() &&
                source.field("jsLib").length > 100 &&
                !source.field("searchUrl").contains("eval(")
        ) {
            "需要外部脚本库"
        }
        notes += "不加载外部脚本"
    }
    val header = source.field("header")
    val hasAuth =
        Regex("""(?i)["']?(?:cookie|authorization|proxy-authorization)["']?\s*:""")
            .containsMatchIn(header)
    if (hasAuth) {
        require(anonymous) { "规则包含账户或 Cookie 信息" }
        notes += "已丢弃身份请求头，仅尝试匿名查询"
    } else if (header !in setOf("", "{}", "false", "0")) notes += "不发送自定义请求头"
    if (listOf("loginUrl", "loginUi", "loginCheckJs").any { source.field(it).isNotEmpty() })
        notes += "仅看公开内容，不提供登录"
    if (info.field("downloadUrls").isNotBlank()) notes += "仅按章节读取"
    val rawQuery = source.field("searchUrl")
    require(!metadata || rawQuery.isNotEmpty()) { "未提供公开的书目搜索" }
    val index =
        rawQuery in setOf("", "#") ||
            rawQuery.substringBefore("#") == base && rawQuery.contains("java.put")
    val spec =
        if (index) {
            val menus = SourceRule(mapOf("base" to base)).staticSections(source.field("exploreUrl"))
            require(menus.isNotEmpty() || rawQuery.startsWith(base)) { "缺少可用的搜索地址" }
            val browse = source.block("ruleExplore")
            if (browse.field("bookList").isNotBlank()) search = browse
            notes += "只在首个公开分类或首页中匹配关键词"
            SearchSpec(menus.firstOrNull()?.path ?: "/")
        } else if (
            anonymous &&
                !rawQuery.startsWith("@js") &&
                rawQuery.startsWith("/") &&
                !rawQuery.startsWith("//") &&
                Regex("""(?i)(?:_token|verify)=""").containsMatchIn(rawQuery) &&
                !search.field("bookList").jsonSelector()
        ) {
            notes += "忽略带身份验证的请求，仅尝试主页的公开搜索框"
            SearchSpec("/", detect = true)
        } else
            compileSearch(
                if (anonymous) rawQuery.omitAccountParameters(notes) else rawQuery,
                base,
                notes,
            )
    val host = spec.address.toHttpUrlOrNull()?.clean()?.host
    val extra = host?.takeIf { it != base.toHttpUrlOrNull()?.host }.orEmpty()
    val adapter = LegacyFields(notes, anonymous)
    if (spec.detect) adapter.assisted += "search"
    val content = body.field("content")
    val format =
        if ("base64Decode" in content && Regex("""\bnew\s+Array\b""").containsMatchIn(content))
            "embeddedHtml"
        else ""
    fun declarative(value: String) =
        if (format == "embeddedHtml" && value.startsWith("<js>"))
            value.substringAfter("</js>").trim()
        else value
    val items = declarative(search.field("bookList")).primaryList(notes)
    val rows = declarative(toc.field("chapterList").removePrefix("-").removePrefix("+"))
    val single = rows in setOf("{{baseUrl}}", "{{bookUrl}}", "@js:baseUrl", "@js:book.bookUrl")
    if (single) {
        notes += "仅识别单篇文字作品"
        adapter.assisted += "chapters"
    }
    val plainField =
        Regex("""^<js>\s*content\s*=\s*java\.getString\(["'](\$[.\w*]+)["']\)""")
            .find(content)
            ?.groupValues
            ?.get(1)
    if (plainField != null) {
        notes += "仅读取公开文字字段，不处理图像或视频"
        adapter.assisted += "body"
    }
    val bodyPath = plainField ?: declarative(content)
    if (format.isNotEmpty()) {
        adapter.assisted += "body"
        notes += "仅解析公开页面中的文本数据"
    }
    val read = ReadingLinks(base, anonymous)
    val linkRule = read.normalize("link", search.field("bookUrl"))
    val catalogRule = read.normalize("toc", info.field("tocUrl"))
    val chapterRule = read.normalize("chapterLink", toc.field("chapterUrl"))
    if ("{{var:bookKind}}" in linkRule + catalogRule + chapterRule) {
        adapter.bindKind("search", search.field("kind"))
        adapter.bindKind("book", info.field("kind"))
    }
    val listJson = items.jsonSelector() || items.isJsonList(linkRule)
    val tocJson =
        rows.jsonSelector() ||
            rows.isMappedJsonList() ||
            (rows.matches(Regex("""\w{1,40}""")) && catalogRule.contains("{{var:bookNumber}}"))
    val clean =
        body
            .field("replaceRegex")
            .removePrefix("##")
            .takeIf { it.isNotBlank() }
            ?.let {
                try {
                    require("{{" !in it && !marker.containsMatchIn(it) && it.length <= 1800)
                    SourceReplacement(it)
                    it
                } catch (_: Exception) {
                    notes += "跳过部分正文清理"
                    ""
                }
            }
            .orEmpty()
    val fields =
        mutableMapOf(
            "legacy" to "3",
            "pageFormat" to format,
            "single" to if (single) "true" else "",
            "anonymous" to if (hasAuth) "true" else "",
            "indexPage" to if (index) "true" else "",
            "name" to source.field("bookSourceName"),
            "base" to base,
            "search" to spec.address,
            "form" to spec.body,
            "searchHost" to extra,
            "encoding" to spec.encoding,
            "autoForm" to if (spec.detect) "true" else "",
            "items" to adapter.parse("items", items, listJson, required = true, list = true),
            "title" to adapter.parse("title", search.field("name"), listJson),
            "link" to adapter.parse("link", linkRule, listJson, link = true),
            "author" to adapter.parse("author", search.field("author"), listJson),
            "init" to adapter.parse("init", info.field("init")),
            "bookTitle" to adapter.parse("bookTitle", info.field("name")),
            "bookAuthor" to adapter.parse("bookAuthor", info.field("author")),
            "intro" to adapter.parse("intro", info.field("intro")),
            "toc" to adapter.parse("toc", catalogRule, link = true),
            "chapters" to adapter.parse("chapters", rows, tocJson, required = true, list = true),
            "reverse" to toc.field("chapterList").startsWith("-").toString(),
            "chapterTitle" to adapter.parse("chapterTitle", toc.field("chapterName"), tocJson),
            "chapterLink" to adapter.parse("chapterLink", chapterRule, tocJson, link = true),
            "volumeFlag" to adapter.flag(toc.field("isVolume"), tocJson),
            "vipFlag" to adapter.flag(toc.field("isVip"), tocJson),
            "nextToc" to adapter.parse("nextToc", toc.field("nextTocUrl"), link = true),
            "body" to adapter.parse("body", bodyPath, bodyPath.jsonSelector(), required = true),
            "cleanBody" to clean,
            "nextBody" to adapter.parse("nextBody", body.field("nextContentUrl"), link = true),
        )
    fields.putAll(read.posts)
    if (read.posts.isNotEmpty()) notes += "使用公开编号提交 POST 读取请求"
    if (fields["toc"].orEmpty().contains("{{var:bookNumber}}")) fields["catalogFormat"] = "numbered"
    convertCatalog(catalogRule, rows, fields, adapter.assisted, notes)
    // Only the explicit import review can add a fixed HTTPS detail host. Saved
    // profiles and page-supplied links never infer permission at request time.
    for ((key, hostField) in declaredHosts) {
        val hostName = fixedBookHost(fields.getValue(key))
        if (hostName != null && hostName != parsedBase.host && hostName != extra) {
            fields[hostField] = hostName
            notes += readingStages.getValue(key) + "链接指向 " + hostName + "，请确认后选择"
        }
    }
    SourceRule(fields).declaredReferrer(header)?.let {
        fields["referrerOrigin"] = it
        notes += "仅在同站 HTTPS 请求附带来源域名"
    }
    require(items.isNotBlank()) { "缺少搜索结果规则" }
    require(!(spec.detect && (listJson || fields["items"] == "@auto"))) {
        "没有可转换的查询接口"
    }
    if (
        metadata ||
            body.field("content").isBlank() ||
            rows.isBlank() ||
            fields["body"] == "@auto" &&
                (protectedScript.containsMatchIn(content) ||
                    marker.containsMatchIn(content) &&
                        ("下载" in content || "download" in content.lowercase())) ||
            adapter.assisted.size >= 7
    ) {
        require(!spec.detect && (fields["items"] != "@auto" || fields["link"] != "@auto")) {
            "依赖专用正文或动态接口"
        }
        fields["searchOnly"] = "true"
        if (!metadata) notes += "仅支持查找，正文或目录需要专用规则"
    }
    if (adapter.assisted.isNotEmpty()) notes += "部分位置需识别网页或接口结构"
    if (extra.isNotEmpty()) notes += "搜索词会发往 $extra"
    if (notes.any { it in setOf("移除账户参数", "移除身份参数或动态筛选条件", "仅提取公开的搜索参数") }) {
        fields["anonymous"] = "true"
        adapter.assisted += "search"
    }
    fields["assist"] = adapter.assisted.joinToString(",")
    fields["bindings"] = adapter.bindings()
    if (source.field("exploreUrl").isNotBlank() && source.field("enabledExplore") != "false") {
        try {
            val menus = SourceRule(fields).staticSections(source.field("exploreUrl"))
            require(menus.isNotEmpty())
            val extraFields =
                mutableMapOf("discover" to menus.joinToString("\n") { it.name + "::" + it.path })
            val browse = source.block("ruleExplore")
            val list = browse.field("bookList")
            if (list.isNotEmpty()) {
                val helper = LegacyFields(notes)
                val json = list.jsonSelector()
                extraFields["browseItems"] =
                    helper.parse("items", list, json, required = true, list = true)
                extraFields["browseTitle"] = helper.parse("title", browse.field("name"), json)
                extraFields["browseAuthor"] = helper.parse("author", browse.field("author"), json)
                extraFields["browseLink"] =
                    helper.parse("link", browse.field("bookUrl"), json, link = true)
                require(helper.assisted.isEmpty())
            }
            if (extraFields.getValue("discover").length <= 16384) fields.putAll(extraFields)
        } catch (_: Exception) {
            notes += "未启用分类"
        }
    }
    val original = url.toHttpUrlOrNull()
    val httpSite =
        if (
            original?.scheme == "http" &&
                original.port == 80 &&
                original.host == parsedBase.host &&
                extra.isEmpty() &&
                !metadata &&
                !index &&
                !spec.detect &&
                !rawQuery.contains("https://", true)
        )
            original.host
        else ""
    return SourceRule(
        fields.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() },
        declaredHttpHost = httpSite,
    )
}
