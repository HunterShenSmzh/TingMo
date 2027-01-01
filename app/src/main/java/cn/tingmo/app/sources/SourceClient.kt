package cn.tingmo.app

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

internal data class SourceHit(
    val url: String,
    val title: String,
    val author: String = "",
    val intro: String = "",
    val vars: Map<String, String> = emptyMap(),
) {
    // A metadata-only result without a URL is never used as a network or storage key.
    fun resultKey(origin: String) = url.ifEmpty { "$origin\u0000$title\u0000$author" }
}

internal data class SourceEntry(
    val url: String,
    val title: String,
    val vars: Map<String, String> = emptyMap(),
    val notice: String = "",
)

internal data class SourceBook(
    val info: SourceHit,
    val chapters: List<SourceEntry>,
    val catalog: List<SourceEntry> = chapters,
)

internal fun publicSourceAddress(address: InetAddress): Boolean {
    if (
        address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
    )
        return false
    val bytes = address.address.map { it.toInt() and 255 }
    val (a, b, c) = bytes
    if (bytes.size == 16)
        return a in 32..63 && !(a == 32 && b == 2) && !(a == 32 && b == 1 && c == 0)
    return bytes.size == 4 &&
        a in 1..223 &&
        !(a == 100 && b in 64..127) &&
        !(a == 192 && b == 0) &&
        !(a == 198 && b in 18..19) &&
        !(a == 198 && b == 51 && c == 100) &&
        !(a == 203 && b == 0 && c == 113)
}

private data class SourcePage(
    val data: ByteArray,
    val charset: String? = null,
    val redirect: String? = null,
)

private class SourceTransportFailure(cause: IOException, trace: SourceHandshake) :
    IllegalStateException(sourceTransportMessage(cause), cause) {
    val retryable = trace.mayRetry(cause)
    val address = trace.address
}

/**
 * Anonymous book requests. Redirects are validated and followed manually without a request body.
 */
private object SourceNetwork {
    val client by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .eventListenerFactory { it.request().tag(SourceHandshake::class.java) ?: EventListener.NONE }
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val addresses = Dns.SYSTEM.lookup(hostname)
                        if (addresses.isEmpty() || !addresses.all(::publicSourceAddress))
                            throw UnknownHostException()
                        return addresses
                    }
                }
            )
            .build()
    }

    // The OS cleartext exception names only this non-resolvable route. Each request
    // is pinned to its validated target through the same public-only DNS filter.
    private const val HTTP_ROUTE = "source-http.tingmo.invalid"

    private fun httpClient(host: String) =
        client
            .newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        if (hostname != HTTP_ROUTE) throw UnknownHostException()
                        return client.dns.lookup(host)
                    }
                }
            )
            .build()

    // Full rule collections can span several megabytes. Search pages keep their short deadline.
    private val bundleClient by lazy {
        client
            .newBuilder()
            .readTimeout(40, TimeUnit.SECONDS)
            .callTimeout(150, TimeUnit.SECONDS)
            .build()
    }

    suspend fun get(
        url: HttpUrl,
        bundle: Boolean = false,
        request: SourceRequest? = null,
        httpGrant: SourceRule? = null,
        retry: SourceTransportFailure? = null,
    ): SourcePage = suspendCancellableCoroutine { cont ->
        val trace = SourceHandshake()
        val transport =
            when {
                url.isHttps && retry != null -> client.sourceCompatibilityClient(retry.address)
                bundle -> {
                    check(url.isHttps)
                    bundleClient
                }
                url.isHttps -> client
                else -> {
                    check(httpGrant != null && httpGrant.allowsReadingHttp(url.host) && url.port == 80)
                    check(request?.body == null || httpGrant.permitsHttp(url.host))
                    httpClient(url.host)
                }
            }
        val call =
            transport.newCall(
                Request.Builder()
                    .tag(SourceHandshake::class.java, trace)
                    .url(if (url.isHttps) url else url.newBuilder().host(HTTP_ROUTE).build())
                    .apply {
                        if (!url.isHttps) header("Host", url.host)
                        if (!bundle) httpGrant?.sourceReferrer(url)?.let { header("Referer", it) }
                    }
                    .apply {
                        request?.body?.let { body ->
                            val type =
                                if (request.json) "application/json"
                                else "application/x-www-form-urlencoded"
                            post(body.toByteArray().toRequestBody(type.toMediaType()))
                        }
                    }
                    .header(
                        "Accept",
                        if (bundle && url.host == "api.github.com")
                            "application/vnd.github.raw+json"
                        else if (bundle) "application/json, text/plain, */*"
                        else "text/html, application/xhtml+xml, application/json, text/plain",
                    )
                    .header("User-Agent", "TingMo/1.0")
                    .build()
            )
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(SourceTransportFailure(e, trace))
                }

                override fun onResponse(call: Call, response: Response) {
                    val page =
                        try {
                            response.use {
                                if (it.code in 300..399)
                                    return@use SourcePage(
                                        byteArrayOf(),
                                        redirect = it.header("Location") ?: error("站点跳转缺少目标地址"),
                                    )
                                check(it.isSuccessful) { "书源返回 HTTP ${it.code}，请检查站点或规则" }
                                val body = checkNotNull(it.body) { "页面为空" }
                                val type = body.contentType()
                                check(
                                    type == null ||
                                        type.type == "text" ||
                                        type.subtype == "xhtml+xml" ||
                                        (!bundle &&
                                            (type.subtype == "json" ||
                                                type.subtype.endsWith("+json"))) ||
                                        (bundle &&
                                            (type.subtype in setOf("json", "octet-stream") ||
                                                (url.host == "api.github.com" &&
                                                    type.subtype == "vnd.github.raw+json")))
                                ) {
                                    "该书源没有返回静态网页"
                                }
                                val max = if (bundle) SOURCE_BYTES else 2 * 1024 * 1024
                                check(body.contentLength() <= max) {
                                    if (bundle) "书源文件超过 4 MB" else "单页超过 2 MB"
                                }
                                SourcePage(
                                    body.byteStream().use { stream -> stream.readLimited(max) },
                                    type?.charset()?.name(),
                                )
                            }
                        } catch (e: Exception) {
                            cont.resumeWithException(
                                IllegalStateException(
                                    if (e is IllegalStateException || e is IllegalArgumentException)
                                        e.message
                                    else if (bundle) "书源文件下载中断，请重试或改用文件导入" else "页面读取失败"
                                )
                            )
                            return
                        }
                    cont.resume(page)
                }
            }
        )
    }
}

/** Map a public GitHub file to its official contents endpoint. Never forward query parameters. */
internal fun githubSourceFile(url: HttpUrl): HttpUrl? {
    if (
        url.host !in setOf("raw.githubusercontent.com", "github.com") ||
            url.query != null ||
            url.fragment != null ||
            !url.isHttps ||
            url.port != 443 ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty()
    )
        return null
    val parts = url.pathSegments
    if (parts.size < 4) return null
    val name = Regex("[a-zA-Z0-9_.-]{1,120}")
    if (!name.matches(parts[0]) || !name.matches(parts[1])) return null
    var index = 2
    if (url.host == "github.com") {
        if (parts[index] !in setOf("blob", "raw")) return null
        index++
    }
    if (parts.getOrNull(index) == "refs" && parts.getOrNull(index + 1) in setOf("heads", "tags"))
        index += 2
    val ref = parts.getOrNull(index) ?: return null
    val path = parts.drop(index + 1)
    if (
        !name.matches(ref) ||
            path.isEmpty() ||
            path.any {
                it.isBlank() || '/' in it || '\\' in it || it.any(Char::isISOControl)
            }
    )
        return null
    val builder =
        HttpUrl.Builder()
            .scheme("https")
            .host("api.github.com")
            .addPathSegment("repos")
            .addPathSegment(parts[0])
            .addPathSegment(parts[1])
            .addPathSegment("contents")
    path.forEach { builder.addPathSegment(it) }
    return builder.addQueryParameter("ref", ref).build().clean()
}

internal fun sourceProfileUrl(address: String, secrets: List<String>): HttpUrl {
    require(secrets.none { it.isNotBlank() && address.contains(it) }) { "链接中不能含有应用密钥" }
    return address.trim().toHttpUrlOrNull()?.clean() ?: error("请填写公开的 HTTPS 书源文件链接")
}

internal suspend fun fetchSourceProfiles(address: String, secrets: List<String>): SourceImport {
    val url = sourceProfileUrl(address, secrets)
    val api = githubSourceFile(url)
    if (api == null) return downloadProfiles(url)
    if (url.host == "github.com") return downloadProfiles(api)
    return try {
        downloadProfiles(url)
    } catch (_: SourceTransportFailure) {
        currentCoroutineContext().ensureActive()
        downloadProfiles(api)
    }
}

private suspend fun downloadProfiles(start: HttpUrl): SourceImport {
    var url = start
    repeat(4) {
        val page = SourceNetwork.get(url, bundle = true)
        val redirect =
            page.redirect
                ?: return parseSourceProfiles(page.data.toString(Charsets.UTF_8), anonymous = true)
        val next = url.resolve(redirect)?.clean()
        require(next != null && next.host == url.host) { "请直接填写最终站点的文件链接" }
        url = next
    }
    error("书源链接连续跳转")
}

internal fun Element.paragraphs(): String {
    val out = StringBuilder()
    fun newline() {
        if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
    }
    NodeTraversor.traverse(
        object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                if (node is Element && (node.isBlock || node.normalName() == "br")) newline()
                if (node is TextNode)
                    out.append(node.wholeText.replace('\u00a0', ' ').replace('\r', '\n'))
            }

            override fun tail(node: Node, depth: Int) {
                if (node is Element && node.isBlock) newline()
            }
        },
        this,
    )
    return out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
}

internal class SourceClient(
    private val rule: SourceRule,
    private val local: (suspend (HttpUrl) -> String)? = null,
) {
    private var count = 0
    private var bytes = 0L

    init {
        rule.validate()
    }

    private suspend fun page(
        req: SourceRequest,
        form: Boolean = false,
        chapter: Boolean = false,
    ): Pair<HttpUrl, Any> {
        var url = rule.readingAddress(req.url.toString())
        repeat(4) { attempt ->
            currentCoroutineContext().ensureActive()
            check(++count <= 240) { "本次读取已达 240 页，请稍后继续导入" }
            if (count > 1 && local == null) delay(500L)
            val page =
                if (local == null) {
                    suspend fun fetch(retry: SourceTransportFailure? = null) =
                        SourceNetwork.get(
                            url,
                            request = req.takeIf { attempt == 0 },
                            httpGrant = rule,
                            retry = retry,
                        )
                    try {
                        fetch()
                    } catch (e: SourceTransportFailure) {
                        if (!url.isHttps || !e.retryable) throw e
                        delay(300)
                        fetch(retry = e)
                    }
                } else SourcePage(local.invoke(url).toByteArray(), "UTF-8")
            bytes += page.data.size
            check(bytes <= 64L * 1024 * 1024) { "本次页面流量已达 64 MB，请分批导入" }
            if (page.redirect != null) {
                url = rule.redirect(url, page.redirect)
            } else {
                val charset = rule.charset.takeUnless { it == "自动" } ?: page.charset
                val raw = page.data
                val format = rule["pageFormat"]
                fun decoded() =
                    String(raw, charset?.let { charset(it) } ?: Charsets.UTF_8)
                        .removePrefix("\uFEFF")
                val embedded = format == "embeddedHtml"
                val data =
                    if (embedded) SourcePageData.embeddedPage(decoded()).toByteArray() else raw
                val start = data.firstOrNull { it.toInt() > 32 }?.toInt()
                if (start == 123 || start == 91) {
                    val text = decoded()
                    return url to sourceJson(text)
                }
                check(data.count { b -> b.toInt() == 60 } <= 80000) { "页面节点过多，请检查书源规则" }
                val doc =
                    Jsoup.parse(
                        data.inputStream(),
                        if (embedded) "UTF-8" else charset,
                        url.toString(),
                    )
                if (
                    !chapter &&
                        (rule["chapters"].startsWith("@groups:") ||
                            rule["items"].startsWith("@groups:"))
                )
                    doc.outputSettings().prettyPrint(false)
                doc.select("script,style,iframe,noscript,object,embed,button,template").remove()
                if (!form) doc.select("input").remove()
                val text = doc.text().take(8000)
                check(
                    listOf("安全验证", "请输入验证码", "访问受限", "Just a moment", "Verify you are human").none {
                        it in text
                    }
                ) {
                    "站点要求验证，无法读取静态页面"
                }
                return url to doc
            }
        }
        error("站点连续跳转，请检查规则")
    }

    private suspend fun page(url: HttpUrl) = page(SourceRequest(url))

    private fun bind(
        scope: String,
        row: Any,
        previous: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        if (rule.bindings.isEmpty()) return previous
        val values = previous.toMutableMap()
        for ((binding, path) in rule.bindings) {
            if (!binding.startsWith("$scope:")) continue
            val key = binding.substringAfter(':')
            val text = path.text(row, false, "", previous)
            if (text.length in 1..300) values[key] = text
        }
        return values
    }

    private fun field(
        key: String,
        row: Any,
        address: HttpUrl,
        vars: Map<String, String>,
        href: Boolean = false,
    ): String {
        val selector = rule.selector(key)
        if (selector != null) return selector.text(row, href, address.toString(), vars)
        val chapter = key.startsWith("chapter")
        if (rule[key] == "@auto" || (rule.legacy && row !is Element)) {
            return when (key) {
                "title",
                "chapterTitle",
                "browseTitle" -> SourceFallback.title(row, chapter)
                "link",
                "chapterLink",
                "browseLink" -> SourceFallback.url(row, chapter)
                "toc" -> SourceFallback.toc(row)
                else -> ""
            }
        }
        if (row !is Element) return ""
        return when (key) {
            "title",
            "chapterTitle",
            "browseTitle" -> row.text()
            "link",
            "chapterLink",
            "browseLink" ->
                row.attr("href").ifBlank { row.selectFirst("a[href]")?.attr("href").orEmpty() }
            else -> ""
        }
    }

    suspend fun search(query: String, number: Int = 1): List<SourceHit> {
        val request = rule.request(query, number)
        if (rule.indexPage) return results(request, keyword = query.trim())
        if (!rule.autoForm) return results(request, searchWord = query.trim())
        val (url, doc) = page(request, form = true)
        check(doc is Element) { "该接口没有公开搜索表单" }
        return results(rule.formRequest(doc, url, query, number), searchWord = query.trim())
    }

    suspend fun explore(section: SourceSection, number: Int): List<SourceHit> {
        require(section in rule.sections && number in 1..1000)
        val url = rule.link(rule.base, section.path.replace("{{page}}", number.toString()))
        return results(SourceRequest(url), rule["browseItems"].isNotBlank())
    }

    private suspend fun results(
        request: SourceRequest,
        browsing: Boolean = false,
        keyword: String = "",
        searchWord: String = "",
    ): List<SourceHit> {
        fun key(field: String) =
            if (browsing) "browse" + field.replaceFirstChar { it.uppercase() } else field
        val (url, doc) = page(request)
        val results = linkedMapOf<String, SourceHit>()
        val rows = rule.selector(key("items"))?.select(doc) ?: SourceFallback.rows(doc, false)
        if (
            rows.isEmpty() &&
                rule.legacy &&
                searchWord.isNotEmpty() &&
                (request.body == null || request.url != url)
        ) {
            rule
                .directResult(doc, url, searchWord) { bind("book", it) }
                ?.let {
                    return listOf(it)
                }
        }
        for (row in rows.take(if (keyword.isEmpty()) 1500 else 5000)) {
            val values = bind("search", row)
            val anchor =
                if (
                    !browsing &&
                        rule.legacy &&
                        row is Element &&
                        row.normalName() == "a" &&
                        rule["link"] in setOf("url", "bookUrl", "$.url", "$.bookUrl") &&
                        rule["title"] in setOf(":read(title)", "name", "$.title", "$.name")
                )
                    row
                else null
            val title =
                (anchor?.text()?.takeIf { it.isNotBlank() }
                        ?: field(key("title"), row, url, values))
                    .take(160)
            val href = anchor?.attr("href") ?: field(key("link"), row, url, values, true)
            if (title.isBlank()) continue
            val author = field(key("author"), row, url, values).take(160)
            val metadata =
                href.isEmpty() &&
                    rule.legacy &&
                    rule.searchOnly &&
                    row is JSONObject &&
                    !browsing &&
                    searchWord.isNotEmpty() &&
                    rule["link"] == "@auto" &&
                    rule.selector("title") != null &&
                    (author.isNotBlank() ||
                        row.fields("bookId", "book_id", "id").isNotBlank() &&
                            title.contains(searchWord, true))
            val target =
                if (metadata) ""
                else runCatching { rule.link(url, href) }.getOrNull()?.toString() ?: continue
            if (
                keyword.isNotEmpty() &&
                    !title.contains(keyword, true) &&
                    !author.contains(keyword, true)
            )
                continue
            val intro =
                if (metadata) row.fields("intro", "abstract", "description").take(500) else ""
            val hit = SourceHit(target, title, author, intro, values)
            results[hit.resultKey(rule.origin)] = hit
            if (results.size >= 100) break
        }
        if (results.isEmpty() && !(keyword.isNotEmpty() && rows.isNotEmpty())) {
            check(rows.isEmpty()) { "没有可用的书名或同站链接，请检查搜索规则" }
            if (doc is Element) {
                val text = doc.text().take(8000)
                check(
                    !rule.assisted &&
                        doc.select("article, .bookbox, .book-list, .search-result").isEmpty() ||
                        listOf("没有找到", "未找到", "暂无结果", "无搜索结果", "没有搜索到").any { it in text }
                ) {
                    "未识别到结果，请检查搜索规则或站点状态"
                }
            } else if (doc is JSONObject) {
                check(
                    doc.fields("error", "errorMessage", "errMsg").isBlank() &&
                        doc.optBoolean("success", true)
                ) {
                    "接口返回错误，请检查书源"
                }
            }
        }
        return results.values.toList()
    }

    suspend fun details(hit: SourceHit): SourceBook {
        if (rule.searchOnly) {
            if (hit.url.isNotEmpty()) rule.readingAddress(hit.url)
            return SourceBook(hit, emptyList())
        }
        val address = rule.readingAddress(hit.url)
        val (url, doc) =
            page(rule.readingEndpoints["link"]?.request(address) ?: SourceRequest(address))
        val root = rule.selector("init")?.select(doc)?.firstOrNull() ?: doc
        val vars =
            bind("book", root, rule.catalogVars(address) + hit.vars) +
                ("bookUrl" to address.toString())
        fun detail(key: String, fallback: String, len: Int = 160) =
            field(key, root, url, vars).take(len).ifBlank { fallback }
        val info =
            hit.copy(
                title = detail("bookTitle", hit.title),
                author = detail("bookAuthor", hit.author),
                intro = detail("intro", hit.intro, 4000),
                vars = vars,
            )
        if (rule["single"] == "true") {
            check(rule.selector("body")?.select(doc)?.isNotEmpty() == true) { "此站仅支持单篇文字作品" }
            return SourceBook(info, listOf(SourceEntry(hit.url, info.title, vars)))
        }
        // Templates refer to the requested book. Relative links resolve against the final page.
        val toc =
            field("toc", root, address, vars, true).ifBlank {
                if (
                    rule.legacy &&
                        root !== doc &&
                        !rule["toc"].startsWith("$") &&
                        "{{" in rule["toc"]
                )
                    field("toc", doc, address, vars, true)
                else ""
            }
        val fallback =
            if (
                toc.isBlank() &&
                    rule.legacy &&
                    rule["chapters"] == "@auto" &&
                    rule["toc"].isBlank() &&
                    doc is Element &&
                    SourceFallback.rows(doc, true).isEmpty()
            )
                SourceFallback.catalogIndex(doc, url)
            else ""
        var next =
            if (toc.isBlank() && rule["toc"] in setOf("", "@auto")) {
                if (fallback.isBlank()) url else rule.link(url, fallback)
            } else rule.link(url, toc)
        val visited = mutableSetOf<String>()
        val entries = linkedMapOf<String, SourceEntry>()
        while (visited.add(next.toString())) {
            check(visited.size <= 20) { "目录超过 20 页，请检查翻页选择器" }
            val post = if (visited.size == 1) rule.readingEndpoints["toc"] else null
            val (current, list) =
                when {
                    post != null -> page(post.request(next))
                    next == url || next == address -> url to doc
                    else -> page(next)
                }
            val rows = rule.catalogRows(list)
            if (rows.isEmpty() && list is Element && list.selectFirst("[data-loading]") != null)
                error("页面未返回章节链接，目录可能需要动态加载")
            check(rows.size <= 32000) { "章节项过多" }
            val pageVars =
                if ("{{var:query_" in rule["chapterLink"]) {
                    val ids =
                        current.queryParameterNames
                            .filter {
                                it.length in 1..30 &&
                                    current.queryParameterValues(it).size == 1 &&
                                    it.lowercase() !in privateFields &&
                                    it.lowercase() !in deviceFields
                            }
                            .mapNotNull { key ->
                                current
                                    .queryParameter(key)
                                    ?.takeIf { it.length in 1..24 && it.all(Char::isDigit) }
                                    ?.let { ("query_" + key) to it }
                            }
                    vars + ids
                } else vars
            for (row in rows) {
                val values = bind("chapter", row, pageVars)
                val autoAnchor =
                    rule.legacy &&
                        rule["chapters"] == "@auto" &&
                        row is Element &&
                        row.normalName() == "a" &&
                        row.hasAttr("href")
                val title =
                    (if (autoAnchor) SourceFallback.title(row, true)
                        else field("chapterTitle", row, current, values))
                        .take(120)
                fun marked(key: String): Boolean {
                    val flag = rule.selector(key) ?: return false
                    val value = flag.text(row, false, current.toString(), values).trim()
                    return value.isNotBlank() &&
                        value.lowercase() !in setOf("0", "false", "null", "no", "免费", "普通")
                }
                val label =
                    when {
                        marked("volumeFlag") -> "分卷"
                        marked("vipFlag") -> "VIP"
                        rule.legacy &&
                            ("🔒" in title ||
                                "已锁定" in title ||
                                "付费" in title ||
                                "VIP" in title.uppercase()) -> "已锁定"
                        else -> rule.catalogNotice(row)
                    }
                if (label != null) {
                    val name = title.ifBlank { SourceFallback.title(row, true).take(120) }
                    if (name.isBlank()) continue
                    check(entries.size < 30000) { "目录超过 3 万项" }
                    entries["notice:" + entries.size] = SourceEntry("", name, notice = label)
                    continue
                }
                if (title.isBlank()) continue
                val href =
                    if (autoAnchor) SourceFallback.url(row, true)
                    else field("chapterLink", row, current, values, true)
                if (href.isBlank()) continue
                val target =
                    runCatching { rule.link(current, href) }.getOrNull()?.toString() ?: continue
                if (target !in entries) entries[target] = SourceEntry(target, title, values)
                check(entries.size <= 30000) { "目录超过 3 万章" }
            }
            val href =
                rule.nextCatalogPage(list, current) ?: field("nextToc", list, current, vars, true)
            if (href.isBlank() || href.startsWith("#") || href.startsWith("javascript:", true))
                break
            next = rule.nextCatalogLink(current, href)
        }
        check(entries.isNotEmpty()) { "目录为空，请检查章节项、链接选择器和同站限制" }
        val catalog =
            if (rule.reverse) entries.values.toList().asReversed() else entries.values.toList()
        return SourceBook(info, catalog.filter { it.notice.isEmpty() }, catalog)
    }

    suspend fun content(entry: SourceEntry, catalog: Set<String>): String {
        check(!rule.searchOnly) { "该书源仅支持搜索" }
        check(entry.notice.isEmpty()) { "该目录项没有公开正文" }
        val visited = mutableSetOf<String>()
        var next = rule.readingAddress(entry.url)
        val body = StringBuilder()
        while (visited.add(next.toString())) {
            check(visited.size <= 10) { "章节分页超过 10 页，请检查规则" }
            val request =
                if (visited.size == 1) rule.readingEndpoints["chapterLink"]?.request(next) else null
            val (url, doc) = page(request ?: SourceRequest(next), chapter = true)
            val href = field("nextBody", doc, url, entry.vars, true)
            for (key in listOf("remove", "nextBody")) {
                rule.selector(key)?.select(doc)?.filterIsInstance<Element>()?.forEach {
                    it.remove()
                }
            }
            val text =
                rule.selector("body")?.content(doc, url.toString(), entry.vars)
                    ?: SourceFallback.body(doc)
            check(
                listOf("请先登录", "登录后阅读", "付费后阅读", "订阅本章", "请输入验证码", "访问受限").none {
                    it in text.take(180)
                }
            ) {
                "站点未提供公开正文"
            }
            check(text.isNotBlank()) { "未命中正文区域，请检查规则或站点是否需要动态加载" }
            if (body.isNotEmpty()) body.append('\n')
            body.append(text)
            check(body.length <= 256 * 1024) { "单章超过 256K 字符，请检查正文和翻页规则" }
            if (href.isBlank() || href.startsWith("#")) break
            next = rule.link(url, href)
            if (next.toString() in catalog) break
        }
        val text = body.toString().trim()
        return (rule.cleaner?.apply(text) ?: text).also {
            check(it.isNotBlank()) { "章节正文为空，未保存" }
            check(it.length <= 256 * 1024) { "单章超过 256K 字符" }
        }
    }
}
