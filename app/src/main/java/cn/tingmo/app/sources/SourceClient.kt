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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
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
)

internal data class SourceEntry(val url: String, val title: String)

internal data class SourceBook(val info: SourceHit, val chapters: List<SourceEntry>)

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

/** No cookies, login, proxy, dynamic headers, script evaluation or cross-site redirects. */
private object SourceNetwork {
    val client by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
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

    suspend fun get(url: HttpUrl): SourcePage = suspendCancellableCoroutine { cont ->
        val call =
            client.newCall(
                Request.Builder()
                    .url(url)
                    .header("Accept", "text/html, application/xhtml+xml, text/plain")
                    .header("User-Agent", "TingMo/1.0")
                    .build()
            )
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(
                        IllegalStateException(
                            if (e is UnknownHostException) "域名不可用或指向非公网地址" else "无法读取页面，请检查网络及站点证书"
                        )
                    )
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
                                        type.subtype == "xhtml+xml"
                                ) {
                                    "该书源没有返回静态网页"
                                }
                                val max = 2 * 1024 * 1024
                                check(body.contentLength() <= max) { "单页超过 2 MB" }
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
                                    else "页面读取失败"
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

private fun Element.line(css: String, limit: Int): String {
    val element = if (css.isEmpty()) this else selectFirst(css)
    return element?.text().orEmpty().trim().take(limit)
}

private fun Element.href(css: String): String {
    val candidate = if (css.isBlank()) this else selectFirst(css) ?: return ""
    return candidate.attr("href").ifBlank {
        candidate.selectFirst("a[href]")?.attr("href").orEmpty()
    }
}

private fun Element.paragraphs(): String {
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

    private suspend fun page(link: String): Pair<HttpUrl, Document> {
        var url = rule.link(rule.base, link)
        repeat(4) {
            currentCoroutineContext().ensureActive()
            check(++count <= 240) { "本次读取已达 240 页，请稍后继续导入" }
            if (count > 1 && local == null) delay(500L)
            val page =
                if (local == null) SourceNetwork.get(url)
                else SourcePage(local.invoke(url).toByteArray(), "UTF-8")
            bytes += page.data.size
            check(bytes <= 64L * 1024 * 1024) { "本次页面流量已达 64 MB，请分批导入" }
            if (page.redirect != null) url = rule.link(url, page.redirect)
            else {
                val charset = rule.charset.takeUnless { it == "自动" } ?: page.charset
                check(page.data.count { b -> b.toInt() == 60 } <= 80000) { "页面节点过多，请检查书源规则" }
                val doc = Jsoup.parse(page.data.inputStream(), charset, url.toString())
                doc.select("script,style,iframe,noscript,object,embed,input,button,template")
                    .remove()
                return url to doc
            }
        }
        error("站点连续跳转，请检查规则")
    }

    suspend fun search(query: String, number: Int = 1): List<SourceHit> {
        val (url, doc) = page(rule.search(query, number).toString())
        val results = linkedMapOf<String, SourceHit>()
        for (row in doc.select(rule["items"])) {
            val title = row.line(rule["title"], 160)
            val href = row.href(rule["link"])
            if (title.isEmpty() || href.isEmpty()) continue
            val target = runCatching { rule.link(url, href) }.getOrNull()?.toString() ?: continue
            val author = if (rule["author"].isEmpty()) "" else row.line(rule["author"], 160)
            results[target] = SourceHit(target, title, author)
            if (results.size >= 100) break
        }
        return results.values.toList()
    }

    suspend fun details(hit: SourceHit): SourceBook {
        val (url, doc) = page(hit.url)
        fun detail(key: String, fallback: String, len: Int = 160) =
            rule[key].takeIf { it.isNotEmpty() }?.let { doc.line(it, len) }?.ifBlank { fallback }
                ?: fallback
        val info =
            hit.copy(
                title = detail("bookTitle", hit.title),
                author = detail("bookAuthor", hit.author),
                intro = detail("intro", hit.intro, 4000),
            )
        val toc = rule["toc"]
        var next = if (toc.isBlank()) url else rule.link(url, doc.href(toc))
        val visited = mutableSetOf<String>()
        val entries = linkedMapOf<String, SourceEntry>()
        while (visited.add(next.toString())) {
            check(visited.size <= 20) { "目录超过 20 页，请检查翻页选择器" }
            val (current, list) = if (next == url) url to doc else page(next.toString())
            for (row in list.select(rule["chapters"])) {
                val title = row.line(rule["chapterTitle"], 120)
                val href = row.href(rule["chapterLink"])
                if (title.isBlank() || href.isBlank()) continue
                val target =
                    runCatching { rule.link(current, href) }.getOrNull()?.toString() ?: continue
                if (target !in entries) entries[target] = SourceEntry(target, title)
                check(entries.size <= 30000) { "目录超过 3 万章" }
            }
            val selector = rule["nextToc"]
            if (selector.isEmpty()) break
            val href = list.href(selector)
            if (href.isBlank() || href.startsWith("#")) break
            next = rule.link(current, href)
        }
        check(entries.isNotEmpty()) { "目录为空，请检查章节项、链接选择器和同站限制" }
        val chapters = entries.values.toList()
        return SourceBook(info, if (rule.reverse) chapters.asReversed() else chapters)
    }

    suspend fun content(entry: SourceEntry, catalog: Set<String>): String {
        val visited = mutableSetOf<String>()
        var next = rule.link(rule.base, entry.url)
        val body = StringBuilder()
        while (visited.add(next.toString())) {
            check(visited.size <= 10) { "章节分页超过 10 页，请检查规则" }
            val (url, doc) = page(next.toString())
            val nextSelector = rule["nextBody"]
            val href = if (nextSelector.isNotEmpty()) doc.href(nextSelector) else ""
            if (rule["remove"].isNotBlank()) doc.select(rule["remove"]).remove()
            if (nextSelector.isNotBlank()) doc.select(nextSelector).remove()
            val roots = doc.select(rule["body"])
            check(roots.isNotEmpty()) { "未命中正文区域，请检查选择器" }
            check(roots.size <= 10000) { "正文区域匹配过多，请缩小范围" }
            val selected = roots.toHashSet()
            for (node in roots) {
                if (node.parents().any { it in selected }) continue
                val text = node.paragraphs()
                if (body.isNotEmpty() && text.isNotBlank()) body.append('\n')
                body.append(text)
                check(body.length <= 256 * 1024) { "单章超过 256K 字符，请检查正文和翻页规则" }
            }
            if (href.isBlank() || href.startsWith("#")) break
            next = rule.link(url, href)
            if (next.toString() in catalog) break
        }
        return body.toString().trim().also { check(it.isNotBlank()) { "章节正文为空，未保存" } }
    }
}
