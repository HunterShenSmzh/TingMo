package cn.tingmo.app

import java.net.URLEncoder
import org.json.JSONObject

internal val jsonValue = Regex("""\{\{\$\.[\w.-]{1,80}\}\}""")

private val objectField =
    Regex(
        """\s*"([a-zA-Z_]\w{0,40})"\s*:\s*("[\w .-]{0,90}"|"\{\{(?:key|page|\$\.[\w.-]{1,60})\}\}"|\{\{page\}\}|true|false|null|-?\d{1,16})\s*"""
    )

// A JSON object may be the value of one GET parameter. Validate keys before
// percent-encoding, and escape the variable itself first as JSON, then as a URL part.
internal fun String.jsonQueryTemplate(search: Boolean): String {
    if ("={" !in this || '?' !in this) return this
    val query = substringAfter('?')
    return substringBefore('?') +
        "?" +
        query.split('&').joinToString("&") { arg ->
            val value = arg.substringAfter('=', "")
            if (
                !value.startsWith("{") ||
                    !value.drop(1).trimStart().startsWith('"') ||
                    !value.endsWith("}")
            )
                return@joinToString arg
            require(value.length <= 640 && value.count { it == ',' } < 14)
            value.publicTemplate()
            val names = mutableSetOf<String>()
            val fields =
                value.drop(1).dropLast(1).split(',').map {
                    val (name, token) =
                        requireNotNull(objectField.matchEntire(it)) {
                                "不支持此 JSON 查询字段"
                            }
                            .destructured
                    require(
                        names.add(name.lowercase()) &&
                            name.lowercase() !in privateFields &&
                            name.lowercase() !in deviceFields &&
                            name.lowercase() !in
                                setOf("uid", "user_id", "userid", "act", "action", "op", "do")
                    )
                    val rendered =
                        when {
                            token == "\"{{key}}\"" && search -> "%22{{jsonKey}}%22"
                            token == "{{page}}" && search -> token
                            token == "\"{{page}}\"" && search -> "%22{{page}}%22"
                            !search && token.startsWith("\"{{$.") ->
                                "%22{{quoted:" + token.drop(3).dropLast(3) + "}}%22"
                            else -> {
                                require("{{" !in token)
                                URLEncoder.encode(token, "UTF-8").replace("+", "%20")
                            }
                        }
                    "%22$name%22%3A" + rendered
                }
            arg.substringBefore('=') + "=%7B" + fields.joinToString("%2C") + "%7D"
        }
}

private val dottedList = Regex("""[A-Za-z_]\w{0,49}(?:\.[A-Za-z_]\w{0,49}){1,8}""")

internal fun String.isJsonList(link: String) =
    dottedList.matches(this) &&
        substringBefore('.') !in setOf("class", "id", "tag", "text") &&
        jsonValue.containsMatchIn(link)

// Some rules construct an array of objects by reading attributes on each HTML row.
// Accept only declared row-local field aliases. Leave unrelated scripts untouched.
private val rowLoop = Regex("""\b(\w{1,32})\s*=\s*java\.getElements\(['"]([.#\w -]{1,75})['"]\)""")
private val rowColumn =
    Regex(
        """\b(\w{1,32})\s*=\s*(\w{1,32})\[(\w{1,20})]\.select\(['"]([.#\w -]{1,75})['"]\)\.(text\(\)|attr\(['"](?:href|title)['"]\))"""
    )
private val jsonAlias = Regex("""\$\.(\w{1,32})(##[^\r\n]{0,180})?""")
private val parsedArray = Regex("""JSON\.parse\(\s*result\s*\)((?:\.[A-Za-z_]\w{0,36}){1,6})""")

// Some metadata sources concatenate the array in the response with data
// loaded by a script. A single unambiguous path needs no follow-up requests.
internal fun String.primaryList(notes: MutableSet<String>): String {
    if (
        length !in 1..4800 ||
            !startsWith("<js>") ||
            substringAfter("</js>").trim() !in setOf("$.[*]", "$[*]", "@json:$[*]")
    )
        return this
    val path =
        parsedArray
            .findAll(substringBefore("</js>"))
            .map { it.groupValues[1] }
            .distinct()
            .singleOrNull() ?: return this
    notes += "仅提取搜索响应内的列表，不执行附加请求"
    return "$" + path + "[*]"
}

internal fun JSONObject.staticSearchColumns(notes: MutableSet<String>): JSONObject {
    val list = optString("bookList").trim()
    if (
        list.length !in 1..4800 ||
            !list.startsWith("<js>") ||
            !list.endsWith("</js>") ||
            "java.ajax" in list ||
            "JSON.stringify" !in list ||
            ".push(" !in list
    )
        return this
    val loop = rowLoop.find(list) ?: return this
    val cols = rowColumn.findAll(list).filter { it.groupValues[2] == loop.groupValues[1] }.toList()
    if (cols.isEmpty() || cols.size > 12 || cols.map { it.groupValues[3] }.distinct().size != 1)
        return this
    val mappings = cols.associate { m ->
        val (alias, _, _, css, read) = m.destructured
        val attr =
            when {
                read == "text()" -> "text"
                "href" in read -> "href"
                else -> "title"
            }
        alias to "$css@$attr"
    }
    if (mappings.size != cols.size) return this
    fun getField(key: String): String? {
        val parts = jsonAlias.matchEntire(optString(key).trim()) ?: return null
        return (mappings[parts.groupValues[1]] ?: return null) + parts.groupValues[2]
    }
    val name = getField("name") ?: return this
    val href = getField("bookUrl")?.takeIf { it.endsWith("@href") } ?: return this
    notes += "按每行的静态字段提取书目"
    return JSONObject()
        .put("bookList", loop.groupValues[2])
        .put("name", name)
        .put("bookUrl", href)
        .put("author", getField("author").orEmpty())
}
