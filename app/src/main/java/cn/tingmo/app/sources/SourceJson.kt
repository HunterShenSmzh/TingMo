package cn.tingmo.app

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal fun sourceJson(text: String): Any {
    var depth = 0
    var quoted = false
    var escape = false
    var pieces = 0
    for (c in text) {
        if (escape) {
            escape = false
            continue
        }
        if (c == '\\' && quoted) escape = true
        if (c == '"') quoted = !quoted
        if (quoted) continue
        require(c !in "'#/") { "不是标准 JSON 数据" }
        if (c in "[{") depth++
        if (c in "]}") depth--
        if (c in ",[{") pieces++
        require(depth in 0..45 && pieces <= 160000) { "接口返回的 JSON 过于复杂" }
    }
    val tokenizer = JSONTokener(text)
    val root = tokenizer.nextValue()
    require((root is JSONObject || root is JSONArray) && tokenizer.nextClean() == '\u0000') {
        "无法读取接口返回的数据"
    }
    return root
}

private val pathStep = Regex("""(\.{1,2})([\p{L}\p{N}_-]+|\*)|\[([^\[\]]{1,180})]""")
private val predicate =
    Regex(
        """\?\(\s*@\.([\p{L}\p{N}_-]{1,64})\s*(==|!=)\s*(true|false|null|-?\d{1,18}(?:\.\d{1,10})?|"[^"\\]{0,92}"|'[^'\\]{0,92}')\s*\)"""
    )
private val quotedKey = Regex("""(['"])([\p{L}\p{N} _.:/-]{1,100})\1""")
private val listIndices = Regex("""-?\d{1,6}(?:\s*,\s*-?\d{1,6}){0,25}""")
private val slice = Regex("""(-?\d{1,6})?:(-?\d{1,6})?(?::(-?\d{1,6}))?""")

// Equality with a literal on one direct field. No code, callbacks or regular expressions.
private class JsonCondition(match: MatchResult) {
    private val key = match.groupValues[1]
    private val positive = match.groupValues[2] == "=="
    private val literal = match.groupValues[3]

    fun accepts(value: Any): Boolean {
        if (value !is JSONObject || !value.has(key)) return false
        val actual = value.opt(key)
        val same =
            when (literal.first()) {
                '"',
                '\'' -> actual is String && actual == literal.drop(1).dropLast(1)
                'n' -> actual === JSONObject.NULL
                't',
                'f' -> actual is Boolean && actual.toString() == literal
                else ->
                    actual is Number &&
                        actual.toString().toBigDecimalOrNull()?.compareTo(literal.toBigDecimal()) ==
                            0
            }
        return positive == same
    }
}

private class JsonStep(match: MatchResult) {
    val recursive = match.groupValues[1] == ".."
    private val token = match.groupValues[3].trim()
    val field =
        match.groupValues[2].takeIf { it.isNotBlank() }
            ?: quotedKey.matchEntire(token)?.groupValues?.get(2)
    val wildcard = field == "*" || token == "*"
    val filter = predicate.matchEntire(token)?.let(::JsonCondition)
    val indices =
        if (listIndices.matches(token)) token.split(',').map { it.trim().toInt() } else null
    private val range = slice.matchEntire(token)?.groupValues?.drop(1)?.map { it.toIntOrNull() }

    init {
        require(
            (range?.get(2) ?: 1) != 0 &&
                (field != null || wildcard || filter != null || indices != null || range != null)
        ) {
            "不支持该 JSON 路径"
        }
    }

    fun positions(size: Int): IntProgression {
        val parts = range ?: return IntRange.EMPTY
        val step = parts[2] ?: 1
        fun offset(i: Int) = if (i < 0) size + i else i
        val from = parts[0]?.let(::offset)
        val to = parts[1]?.let(::offset)
        return if (step > 0)
            ((from ?: 0).coerceIn(0, size) until (to ?: size).coerceIn(0, size)) step step
        else
            ((from ?: size - 1).coerceIn(-1, size - 1) downTo
                ((to ?: -1).coerceIn(-1, size - 1) + 1)) step -step
    }
}

internal class SourceJsonPath(value: String) {
    private val steps: List<JsonStep>

    init {
        require(value.length <= 640)
        val path = value.removePrefix("$").replace(".[", "[")
        val tokens = pathStep.findAll(path).toList()
        require(tokens.size <= 14 && tokens.joinToString("") { it.value } == path) {
            "不支持该 JSON 路径"
        }
        steps = tokens.map(::JsonStep)
    }

    fun select(root: Any): List<Any> {
        var current = listOf(root)
        var cost = 0
        for (step in steps) {
            val found = mutableListOf<Any>()
            fun emit(value: Any?) {
                if (value == null || value === JSONObject.NULL) return
                check(found.size < 60000) { "JSON 匹配过多" }
                found += value
            }
            fun visit(node: Any) {
                check(++cost <= 350000) { "JSON 匹配过多" }
                when (node) {
                    is JSONArray -> {
                        val size = node.length()
                        when {
                            step.wildcard -> for (i in 0 until size) emit(node.opt(i))
                            step.indices != null ->
                                for (i in step.indices) emit(node.opt(if (i < 0) size + i else i))
                            step.filter != null ->
                                for (i in 0 until size) {
                                    check(++cost <= 350000) { "JSON 匹配过多" }
                                    val item = node.get(i)
                                    if (step.filter.accepts(item)) emit(item)
                                }
                            step.field == null -> for (i in step.positions(size)) emit(node.opt(i))
                        }
                        if (step.recursive || (step.field != null && !step.wildcard))
                            for (i in 0 until size) visit(node.get(i))
                    }
                    is JSONObject -> {
                        when {
                            step.wildcard -> node.keys().forEach { emit(node.opt(it)) }
                            step.filter != null -> if (step.filter.accepts(node)) emit(node)
                            step.field != null -> emit(node.opt(step.field))
                        }
                        if (step.recursive) node.keys().forEach { visit(node.get(it)) }
                    }
                }
            }
            current.forEach(::visit)
            current = found
        }
        return buildList {
            for (node in current) {
                if (node is JSONArray) {
                    check(size + node.length() <= 60000) { "JSON 匹配过多" }
                    for (i in 0 until node.length()) if (!node.isNull(i)) add(node.get(i))
                } else add(node)
            }
        }
    }
}

internal fun jsonText(obj: Any?): String =
    when (obj) {
        null,
        JSONObject.NULL,
        is JSONObject,
        is JSONArray -> ""
        else -> obj.toString().trim()
    }

internal fun Any.fields(vararg names: String): String {
    if (this !is JSONObject) return ""
    for (name in names) {
        val text = jsonText(opt(name))
        if (text.isNotBlank()) return text
    }
    return ""
}
