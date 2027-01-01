package cn.tingmo.app

import org.json.JSONObject

/** Discard whole static account parameters. Signed or executable values remain unsupported. */
internal fun String.omitAccountParameters(notes: MutableSet<String>): String {
    if ('?' !in this || contains("@js:", true) || contains("<js>", true)) return this
    val query = substringAfter('?')
    val args =
        query.split('&').filterNot {
            val skip =
                it.substringBefore('=').lowercase() in
                    setOf("_token", "tokenid", "token", "userid", "user_id", "uid", "sid") &&
                    it.substringAfter('=', "").matches(Regex("""[a-zA-Z0-9._%-]{0,256}"""))
            if (skip) notes += "移除账户参数"
            skip
        }
    return substringBefore('?') + if (args.isEmpty()) "" else "?" + args.joinToString("&")
}

private val scriptMark = Regex("""(?i)<js>|@js:""")
// With a prefix-based command shortcut, ordinary searches follow the default branch.
// Do not infer a URL from a commented-out or computed expression.
private val prefixSwitch =
    Regex(
        """@js:\s*if\s*\(\s*/\^[#@!]{1,4}/\.test\(key\)\s*\)\s*\{\s*result\s*=\s*(['"])[^\r\n]{1,450}?\1\s*;?\s*\}\s*else\s*\{\s*result\s*=\s*(['"])((?:https?://|/)[^\r\n]{1,450}?)\2\s*;?\s*\}"""
    )
private val postBody = Regex("""(?is)["']?body["']?\s*:\s*(["'`])(.{1,2200}?)\1""")
private val defaults = Regex("""\{\{Map\("search"\)\.split\(","\)\[\d]\|\|(\d{1,3})\}\}""")
private val optionDelimiter =
    Regex(
        """,\s*[\{<]\s*["']?(?i:charset|body|method|headers?|webview|type|retry|js|serverid|webjs|delay|webViewDelay)\b"""
    )

internal data class SearchSpec(
    val address: String,
    val body: String = "",
    val encoding: String = "",
    val detect: Boolean = false,
)

private fun normalizeTokens(raw: String, base: String): String {
    return raw.replace(defaults, "$1")
        .replace(Regex("""\{\{source\.getKey\(\)\.match\([^{}]{1,70}\)\[1]\}\}"""), base)
        .replace(Regex("""(["'`])\s*\+\s*(?:encodeURI(?:Component)?\(key\)|key\b)"""), "{{key}}")
        .replace(
            Regex(
                """\{\{\s*(?:url\s*=\s*source\.getKey\(\);\s*)?cookie\.removeCookie\([^\n{}]{1,100}\)(;[ ]*url)?\s*\}\}"""
            )
        ) {
            if (it.groupValues[1].isBlank()) "" else "$base/"
        }
        .replace(
            Regex(
                """\{\{(?:source\.(?:key|getKey\(\)|bookSourceUrl)|baseUrl|java\.connect\(source\.getKey\(\)\)\.raw\(\)\.request\(\)\.url\(\))\}\}"""
            )
        ) {
            if ("connect" in it.value) "$base/" else base
        }
        .replace(Regex("""\{\{\s*(key|page)\s*(?:;\s*java\.put\([^{}]+\))?\s*\}\}""")) {
            "{{" + it.groupValues[1] + "}}"
        }
        .replace(
            Regex("""\{\{java\.encodeURI\((?:java\.encodeURI\()?key(?:,['"][\w-]+['"])?\)+\}\}"""),
            "{{key}}",
        )
        .replace("{{key[0]}}", "{{first}}")
        .replace(Regex("""\{\{\s*\(?\s*page\s*-\s*1\s*\)?\s*(?:\*\s*(\d{1,4}))?\s*\}\}""")) {
            if (it.groupValues[1].isEmpty()) "{{page-1}}" else "{{offset" + it.groupValues[1] + "}}"
        }
        .replace(
            Regex("""\{\{page\s*-\s*1\s*==\s*0\s*\?\s*""\s*:\s*"\?page="\+page\}\}"""),
            "?page={{page}}",
        )
        .replace(Regex("""\$\{(key|page)\}""")) { "{{" + it.groupValues[1] + "}}" }
        .replace(Regex("""(?i)([?&])action=login(?:&|(?=,)|$)""")) {
            if (it.value.endsWith("&")) it.groupValues[1] else ""
        }
}

/** Read literal request fragments. No JavaScript engine or arbitrary Java bridge. */
private fun optionObject(text: String): JSONObject {
    val quoted =
        Regex("""(:\s*)(\{\{(?:page|key)\}\})(?=\s*[,\}])""").replace(text) {
            it.groupValues[1] + "\"" + it.groupValues[2] + "\""
        }
    return JSONObject(quoted)
}

private fun formBody(raw: String): String {
    val value = raw.trim().replace("\r", "").replace("\n", "")
    if (value.startsWith("{{JSON.stringify(") && value.endsWith(")}}")) {
        val data = value.removePrefix("{{JSON.stringify(").removeSuffix(")}}")
        return Regex("""(:\s*)(String\(key\)|key|page)(?=\s*[,}])""").replace(data) {
            it.groupValues[1] + if (it.groupValues[2] == "page") "{{page}}" else "\"{{key}}\""
        }
    }
    return value
}

internal fun compileSearch(raw: String, base: String, notes: MutableSet<String>): SearchSpec {
    require(raw.length in 1..16000) { "缺少可用的搜索地址" }
    var value = normalizeTokens(raw.trim(), base).trim()
    prefixSwitch.matchEntire(value)?.let {
        val normal = it.groupValues[3]
        if (
            "{{key}}" in normal &&
                !scriptMark.containsMatchIn(normal) &&
                it.groupValues[2] !in normal &&
                '\\' !in normal
        ) {
            value = normal
            notes += "仅支持普通关键词搜索"
        }
    }
    val script = scriptMark.containsMatchIn(value) || value.startsWith("{{")
    if (script) {
        require(
            !Regex(
                    """(?i)(?:\b(?:md5|sha256|hmac)\w*\s*\(|\bsign(?:ature|_key)?\s*=|javaimport|\.encrypt|\.decrypt|authorization|access_token)"""
                )
                .containsMatchIn(raw)
        ) {
            "查询依赖签名、身份或专用脚本"
        }
        val prefix = value.substringBefore("@js:").substringBefore("<js>").trim()
        val literal =
            Regex("""["'`]((?:https?://|/)[^ \n"'`]{1,500}\{\{key\}\}[^"'`\s,]*)""")
                .find(value)
                ?.groupValues
                ?.get(1)
        val jsonPost =
            Regex("""(?i)["']body["']\s*:\s*\{\s*["'](keyword|q|name|key)["']\s*:\s*key\s*\}""")
                .find(value)
        val relativePost =
            Regex("""["'](/?[\w/-]{1,150}),["']\s*\+\s*JSON\.stringify""").find(value)
        val piece =
            Regex("""(?i)["'`]((?:https?://|/)[^"'`\\\s,]{1,320})(?:["'`]|,)""")
                .findAll(value)
                .firstOrNull { searchPath.containsMatchIn(it.groupValues[1].substringBefore('?')) }
        val body =
            Regex(
                    """(?i)(searchkey|keyword|kw|name|s|wd|q)=(?:\{\{key\}\}|["']\s*\+\s*(?:encodeURI\()?key)"""
                )
                .find(value)
        value =
            when {
                "{{key}}" in prefix && !prefix.startsWith("{{") -> prefix
                jsonPost != null && relativePost != null && value.contains("post", true) -> {
                    return SearchSpec(
                        "/" + relativePost.groupValues[1].trimStart('/'),
                        JSONObject().put(jsonPost.groupValues[1], "{{key}}").toString(),
                    )
                }
                piece != null && body != null && value.contains("post", true) -> {
                    val options =
                        postBody.find(value)?.groupValues?.get(2)?.takeIf {
                            "{{key}}" in it &&
                                "{{" !in it.replace("{{key}}", "").replace("{{page}}", "") &&
                                "\${" !in it &&
                                "+" !in it
                        }
                    val uri = piece.groupValues[1]
                    val form = options ?: body.groupValues[1] + "={{key}}"
                    val encoded = if (value.contains("gbk", true)) "gbk" else "UTF-8"
                    uri +
                        "," +
                        JSONObject().put("body", form).put("method", "POST").put("charset", encoded)
                }
                literal != null && !literal.contains("{{java") -> literal
                else -> {
                    notes += "需识别站内搜索表单"
                    return SearchSpec("/", detect = true)
                }
            }
        notes += "按静态查询片段转换"
    }
    val delim = optionDelimiter.find(value)
    var path =
        (if (delim != null) value.take(delim.range.first) else value)
            .trim()
            .secureSourcePath()
            .replaceFirst(Regex("""^(https://[a-zA-Z0-9.-]+):443/"""), "$1/")
    var form = ""
    var encoding = ""
    if (delim != null) {
        val rawOptions =
            value.drop(delim.range.first + 1).trim().let {
                if (it.startsWith("<") && it.endsWith(">")) "{" + it.drop(1).dropLast(1) + "}"
                else it
            }
        require(rawOptions.length in 2..6000 && rawOptions.count { it == '{' || it == '[' } < 90)
        val options =
            try {
                optionObject(rawOptions)
            } catch (_: Exception) {
                val basic = postBody.find(rawOptions)?.groupValues?.get(2)
                if (
                    basic != null &&
                        basic.startsWith("{{JSON.stringify(") &&
                        rawOptions.contains("POST", true)
                ) {
                    notes += "仅提取公开的搜索参数"
                    JSONObject().put("body", basic).put("method", "POST")
                } else if ("{{key}}" in path && !rawOptions.contains("method", true)) {
                    notes += "忽略无效的附加参数"
                    JSONObject()
                } else error("无法识别搜索请求参数")
            }
        val verb = options.optString("method").ifBlank { "GET" }.uppercase()
        require(verb == "GET" || verb == "POST") { "不支持此查询方法" }
        if (verb == "POST") {
            form = formBody(options.optString("body"))
            if (options.opt("body") is JSONObject) {
                form =
                    Regex("""("(\w+)":)"(\{\{page\}\})""" + "\"").replace(form) { match ->
                        val key = match.groupValues[2]
                        if (
                            Regex("[\"']" + Regex.escape(key) + "[\"']\\s*:\\s*\\{\\{page\\}\\}")
                                .containsMatchIn(rawOptions)
                        )
                            match.groupValues[1] + match.groupValues[3]
                        else match.value
                    }
            }
            require(form.isNotBlank()) { "未提供搜索表单" }
            if (!form.startsWith("{")) {
                form =
                    form
                        .split('&')
                        .map { it.trim().replaceFirst(Regex("""\s*=\s*"""), "=") }
                        .filterNot { it.lowercase() in setOf("", "action=login") }
                        .joinToString("&")
            }
        }
        if (options.has("headers") || options.has("webView")) notes += "仅请求公开数据"
        encoding =
            when (options.optString("charset").trim().trim('"').lowercase()) {
                "gbk",
                "gb2312",
                "gb18030" -> "GB18030"
                "big5" -> "Big5"
                "utf-8",
                "utf8" -> "UTF-8"
                "" -> ""
                else -> error("搜索编码不支持")
            }
    }
    if (raw.contains("gb2312", true)) encoding = "GB18030"
    // A public request may omit optional site settings, never compute a token or a signature.
    if ('?' in path) {
        val args =
            path.substringAfter('?').split('&').filterNot { part ->
                val key = part.substringBefore('=').lowercase()
                val value = part.substringAfter('=', "")
                val skip = key in setOf("type", "sort", "category") && value.startsWith("{{eval(")
                if (skip) notes += "移除身份参数或动态筛选条件"
                skip
            }
        path = path.substringBefore('?') + "?" + args.joinToString("&")
    }
    return SearchSpec(path.jsonQueryTemplate(true), form, encoding)
}
