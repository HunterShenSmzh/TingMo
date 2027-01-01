package cn.tingmo.app

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

// Persist the public identifiers as a stable URL key. Only the original fixed
// endpoint may turn that key into a POST. Neither a page nor a redirect supplies a body.
internal val readingStages = mapOf("link" to "详情", "toc" to "目录", "chapterLink" to "正文")

private val endpointPath = Regex("""/(?:[a-zA-Z0-9_-]{1,48}/){0,10}[a-zA-Z0-9_.-]{1,72}/?""")
private val readOperation =
    Regex(
        """(?i)(?:get|query|fetch|list|read|load|show)?(?:read|books?|novels?|fiction|catalog|toc|clist|chapters?|detail|content|directory|info|text|article|volume|section|pages?|intro|brief|list|[-_])+(?:\.(?:php|json|aspx?|do|m))?"""
    )
private val writeOperation =
    Regex(
        """(?i)(?:delete|remove|publish|upload|send|buy|pay|login|logout|register|update|add|submit|save|edit|purchase|subscribe|order|unlock|sign|token|account|user)"""
    )
private val publicNumberKey =
    Regex(
        """(?i)(?:(?:book|novel|chapter|fiction|serial|volume|story|section|article|work|resource|group|item|page|part|content|entry|[bcnagv])_?)?(?:id|no|num|number|code|key|seqno)|page|index|sort"""
    )
private val publicNumber = Regex("""[A-Za-z0-9_-]{1,64}""")
private val valueSlot = Regex("""\{\{(?:\$\.[.\w-]{1,64}|var:\w{1,36})\}\}""")
private val requestOption =
    Regex(
        """(?s)(https://[a-z0-9.-]{3,253}/[a-zA-Z0-9_./-]{1,200}),\s*(\{.{1,1400}\})(?:\s*##[^\r\n{}]{1,80})?"""
    )
private val singleSlot = Regex("""(?<!\{)\{(\$[.\w-]{1,70})\}(?!\})""")

private fun validEndpoint(url: HttpUrl): Boolean {
    val path = url.encodedPath
    return endpointPath.matches(path) &&
        !writeOperation.containsMatchIn(path) &&
        (readOperation.matches(path.trimEnd('/').substringAfterLast('/')) ||
            path.substringAfterLast('/').matches(Regex("""[a-zA-Z]{1,20}[-_]read""")))
}

private fun validParameter(key: String, value: String, template: Boolean): Boolean {
    if (key.equals("scene", true))
        return value in setOf("book", "chapter", "catalog", "content", "detail")
    if (key.equals("app", true)) return value.matches(Regex("""[a-zA-Z0-9_-]{1,24}"""))
    return publicNumberKey.matches(key) &&
        (if (template) valueSlot.matches(value) else publicNumber.matches(value))
}

// Allow bounded JSON objects and single-item arrays (one public chapter per
// request). Persist keys and primitive types, not executable expressions.
private val keyName = Regex("""[A-Za-z][A-Za-z0-9_]{0,40}""")
private val slotNumber = Regex("""([:\[]\s*)(\{\{[^{}]{1,80}\}\})(?=\s*[,\}\]])""")

private fun quoteNumbers(text: String) =
    slotNumber.replace(text) {
        it.groupValues[1] + "\"!" + it.groupValues[2] + "\""
    }

private fun publicPayload(
    root: JSONObject,
    parameters: MutableMap<String, String>,
    actual: HttpUrl? = null,
): JSONObject {
    var budget = 30
    fun visit(item: Any, key: String, depth: Int): Any {
        require(depth <= 6 && --budget >= 0)
        return when (item) {
            is JSONObject ->
                JSONObject().also { dest ->
                    require(item.length() in 1..8)
                    for (k in item.keys().asSequence().sorted()) {
                        require(
                            keyName.matches(k) &&
                                k.lowercase() !in privateFields &&
                                k.lowercase() !in deviceFields &&
                                !writeOperation.containsMatchIn(k)
                        )
                        dest.put(k, visit(item.get(k), k, depth + 1))
                    }
                }
            is org.json.JSONArray -> {
                require(item.length() == 1)
                org.json.JSONArray().put(visit(item.get(0), key, depth + 1))
            }
            is String -> {
                val slot = item.removePrefix("!")
                require(key !in parameters && validParameter(key, slot, true))
                parameters[key] = slot
                if (actual == null) item
                else {
                    val value = requireNotNull(actual.queryParameter(key))
                    require(
                        validParameter(key, value, false) &&
                            (valueSlot.matches(slot) || slot == value)
                    )
                    if (item.startsWith('!'))
                        requireNotNull(value.toLongOrNull()?.takeIf { it >= 0 })
                    else value
                }
            }
            else -> error("仅支持公开编号")
        }
    }
    return visit(root, "", 0) as JSONObject
}

internal data class ReadingPost(val template: String, val format: String)

internal fun compileReadingPost(value: String, stripHeaders: Boolean = false): ReadingPost? {
    val (base, raw) = requestOption.matchEntire(value)?.destructured ?: return null
    return runCatching {
        val url = base.toHttpUrlOrNull()?.clean() ?: return null
        require(url.toString() == base && validEndpoint(url))
        val config = JSONObject(quoteNumbers(raw))
        if (stripHeaders) config.remove("headers")
        require(
            config.keys().asSequence().toSet() == setOf("method", "body") &&
                config.getString("method").equals("POST", true)
        )
        val body =
            singleSlot.replace(config.get("body").toString().trim()) {
                "{{" + it.groupValues[1] + "}}"
            }
        val json = body.startsWith("{")
        val args = linkedMapOf<String, String>()
        var format = "form"
        if (json) {
            val root = parseSourceJson(quoteNumbers(body)) as JSONObject
            val skeleton = publicPayload(root, args)
            format = "json:" + skeleton.toString()
        } else
            for (pair in body.split('&')) {
                val k = pair.substringBefore('=').trim()
                require(k !in args)
                args[k] = pair.substringAfter('=', "").trim()
            }
        require(args.size in 1..6 && args.any { valueSlot.matches(it.value) })
        require(args.all { (k, v) -> validParameter(k, v, true) })
        val template = base + "?" + args.entries.joinToString("&") { it.key + "=" + it.value }
        ReadingPost(template, format)
    }
        .getOrNull()
}

internal class ReadingEndpoint(template: String, private val format: String) {
    private val url = template.substringBefore('?').toHttpUrlOrNull()?.clean() ?: error("无效的书目接口")
    private val fields =
        template.substringAfter('?', "").split('&').associate {
            it.substringBefore('=') to it.substringAfter('=', "")
        }
    private val shape =
        if (format == "form") null
        else {
            require(format.startsWith("json:") && format.length <= 1600)
            val args = linkedMapOf<String, String>()
            val prototype = publicPayload(parseSourceJson(format.drop(5)) as JSONObject, args)
            require(args == fields)
            prototype
        }

    init {
        require(
            validEndpoint(url) &&
                template.substringBefore('?') == url.toString() &&
                fields.size in 1..6 &&
                template.count { it == '&' } + 1 == fields.size &&
                fields.any { valueSlot.matches(it.value) } &&
                fields.all { (key, value) -> validParameter(key, value, true) }
        ) {
            "仅可提交公开书目编号"
        }
    }

    fun request(address: HttpUrl): SourceRequest {
        require(
            address.newBuilder().query(null).build() == url &&
                address.querySize == fields.size &&
                address.queryParameterNames == fields.keys
        ) {
            "书目接口地址或字段不符"
        }
        if (shape != null)
            return SourceRequest(url, publicPayload(shape, linkedMapOf(), address).toString(), true)
        val body =
            fields.entries.joinToString("&") { (name, slot) ->
                val value = requireNotNull(address.queryParameter(name))
                require(
                    validParameter(name, value, false) && (valueSlot.matches(slot) || value == slot)
                )
                name + "=" + value
            }
        return SourceRequest(url, body)
    }
}
