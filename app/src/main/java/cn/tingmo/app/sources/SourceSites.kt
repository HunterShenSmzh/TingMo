package cn.tingmo.app

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// The initial HTTP origin still needs a local opt-in. An HTTP redirect to
// another public site only authorizes anonymous navigation, never a POST.
internal fun SourceRule.allowsReadingHttp(host: String) = host != origin || permitsHttp(host)

// A result can outlive its search client. Revalidate the resolved address of a
// book or chapter, including those obtained on the final page of a redirect.
internal fun SourceRule.readingAddress(address: String): HttpUrl {
    val url = address.toHttpUrlOrNull() ?: return link(base, address)
    if (url.host == origin) return link(base, address)
    return link(url, address)
}

internal fun SourceRule.nextCatalogLink(from: HttpUrl, href: String): HttpUrl {
    val target = from.resolve(href)
    return if (legacy && target != null && target.host != from.host) redirect(from, href)
    else link(from, href)
}

internal fun SourceRule.redirect(from: HttpUrl, location: String): HttpUrl {
    val raw = location.trim()
    require(raw.isNotBlank() && '\\' !in raw && raw.none { it.isISOControl() }) { "无效跳转" }
    val target = from.resolve(raw) ?: error("无效跳转")
    val next = target.clean(allowsReadingHttp(target.host))
    check(!from.isHttps || next.isHttps || from.host != next.host) { "已阻止同站降级为 HTTP" }
    return if (legacy) next.withoutSourceDeviceIds() else next
}

// A literal authority before any substitutions is visible in the review dialog.
// Require a single destination, a real path, and only encoded data substitutions.
private val sameSiteReferrer =
    Regex(
        """(?i)["']?referer["']?\s*:\s*(?:["'](https://[a-z0-9.-]{3,253}(?:/[\w/-]{0,96})?)["']|(source\.bookSourceUrl))\s*[,}]"""
    )

internal fun SourceRule.declaredReferrer(raw: String): String? {
    val match = sameSiteReferrer.findAll(raw).singleOrNull() ?: return null
    val host =
        if (match.groupValues[2].isNotEmpty()) origin
        else match.groupValues[1].toHttpUrlOrNull()?.host ?: return null
    return host.takeIf { it == origin || it == searchHost || it in otherHosts }
}

internal fun SourceRule.sourceReferrer(url: HttpUrl): String? =
    if (
        legacy &&
            url.isHttps &&
            url.host == get("referrerOrigin") &&
            (url.host == origin || url.host == searchHost || url.host in otherHosts)
    )
        "https://" + url.host + "/"
    else null

internal val declaredHosts =
    mapOf("link" to "detailHost", "toc" to "tocHost", "chapterLink" to "chapterHost")
private val urlPart =
    Regex("""\{\{(?:\$\.[\w.-]{1,80}|add:\d{1,12}:\$\.[\w.-]{1,80}|var:\w{1,36})\}\}""")
private val absoluteBook = Regex("""https://([a-z0-9.-]{3,253})/[^{}\s\\#]{1,240}.*""")

internal fun fixedBookHost(link: String): String? {
    val hosts = linkedSetOf<String>()
    for (branch in link.ruleParts("||")) {
        if (!branch.startsWith("https://")) continue
        val host = absoluteBook.matchEntire(branch)?.groupValues?.get(1) ?: return null
        if (!urlPart.containsMatchIn(branch)) return null
        val sample = urlPart.replace(branch, "1")
        if (sample.any { it in "{}<>#\\" }) return null
        val url = runCatching { sample.publicTemplate().toHttpUrlOrNull()?.clean() }.getOrNull()
        if (url?.host != host) return null
        hosts += host
    }
    return hosts.singleOrNull()
}
