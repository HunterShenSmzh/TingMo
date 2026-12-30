package cn.tingmo.desktop

import cn.tingmo.app.BookInput
import com.google.re2j.Pattern
import com.ibm.icu.text.Transliterator
import java.io.File
import java.sql.Connection
import org.json.JSONArray
import org.json.JSONObject

private const val DISPLAY = 1
private const val ANALYSIS = 2
private const val VOICE = 4
private const val TITLE = 8
private const val REGEX = 16
private const val DISABLED = 32
private const val MAX_RULES = 100

internal fun safeExpression(value: String): Pattern {
    require(
        value.isNotBlank() &&
            value.length <= 160 &&
            '\u0000' !in value &&
            Charsets.UTF_8.newEncoder().canEncode(value)
    ) {
        "请填写 1 至 160 个字符的表达式"
    }
    val compiled =
        try {
            Pattern.compile(value, Pattern.MULTILINE)
        } catch (_: RuntimeException) {
            throw IllegalArgumentException("表达式无效，请检查括号和转义。暂不支持环视或模式中的反向引用。")
        }
    require(!compiled.matcher("").find()) { "规则不能匹配空文本" }
    return compiled
}

private class Filter(row: JSONObject) {
    private val pattern = row.getString("pattern")
    private val replacement = row.getString("replacement")
    private val flags = row.getInt("flags")
    private val regex = flags and REGEX != 0
    private val compiled: Pattern

    init {
        require(flags in 1..63 && flags and 15 != 0) { "请至少选择一种作用范围" }
        require(
            pattern.isNotBlank() &&
                pattern.length <= 160 &&
                replacement.length <= 160 &&
                listOf(pattern, replacement).all {
                    '\u0000' !in it && Charsets.UTF_8.newEncoder().canEncode(it)
                }
        ) {
            "请填写有效的匹配与替换内容，每项最多 160 个字符"
        }
        compiled = if (regex) safeExpression(pattern) else Pattern.compile(Pattern.quote(pattern))
    }

    fun json() =
        JSONObject().put("pattern", pattern).put("replacement", replacement).put("flags", flags)

    fun enabled(stage: Int) = flags and stage != 0 && flags and DISABLED == 0

    fun replace(input: MappedText, limit: Int): MappedText {
        val matches = compiled.matcher(input.text)
        if (!matches.find()) return input
        val output = StringBuilder()
        val indices = IntArray(limit + 1)
        var previous = 0
        fun copy(end: Int) {
            require(output.length + end - previous <= limit) { "替换内容增长过多，请调整净化规则" }
            input.source.copyInto(indices, output.length, previous, end)
            output.append(input.text, previous, end)
        }
        do {
            val first = matches.start()
            val last = matches.end()
            if (first == last) continue
            copy(first)
            val value =
                if (!regex) replacement
                else
                    buildString {
                        var i = 0
                        while (i < replacement.length) {
                            val ch = replacement[i++]
                            val n =
                                if (ch == '$' && i < replacement.length)
                                    replacement[i].digitToIntOrNull()
                                else null
                            if (n != null && n <= matches.groupCount()) {
                                append(matches.group(n).orEmpty())
                                i++
                            } else append(ch)
                            require(output.length + length <= limit) { "替换内容增长过多，请调整净化规则" }
                        }
                    }
            require(output.length + value.length <= limit) { "替换内容增长过多，请调整净化规则" }
            for (j in value.indices) indices[output.length + j] =
                input.source[first + (j.toLong() * (last - first) / value.length).toInt()]
            output.append(value)
            previous = last
        } while (matches.find())
        copy(input.text.length)
        indices[output.length] = input.source.last()
        return MappedText(output.toString(), indices.copyOf(output.length + 1))
    }
}

private data class MappedText(val text: String, val source: IntArray)

private val simplified by lazy { Transliterator.getInstance("Traditional-Simplified") }
private val traditional by lazy { Transliterator.getInstance("Simplified-Traditional") }

private fun List<Filter>.clean(raw: String, stage: Int, conversion: Int = 0): MappedText {
    var result = MappedText(raw, IntArray(raw.length + 1) { it })
    val limit = maxOf(4096, raw.length * 4 + 256)
    for (rule in this) if (rule.enabled(stage)) result = rule.replace(result, limit)
    if (conversion != 0) {
        val converter = if (conversion == 1) simplified else traditional
        val text = synchronized(converter) { converter.transliterate(result.text) }
        require(text.length <= limit) { "转换内容超出限制" }
        if (text.length == result.text.length) result = result.copy(text = text)
        else {
            // Preserve exact anchors across a rare non-1:1 variant; never split a UTF-16 pair.
            val out = StringBuilder()
            val map = IntArray(limit + 1)
            var i = 0
            while (i < result.text.length) {
                val next = i + Character.charCount(result.text.codePointAt(i))
                val converted =
                    synchronized(converter) {
                        converter.transliterate(result.text.substring(i, next))
                    }
                require(converted.length + out.length <= limit) { "转换内容超出限制" }
                for (j in converted.indices) map[out.length + j] = result.source[i]
                out.append(converted)
                i = next
            }
            map[out.length] = raw.length
            result = MappedText(out.toString(), map.copyOf(out.length + 1))
        }
    }
    for (i in result.source.indices) result.source[i] = validOffset(raw, result.source[i])
    return result
}

private fun JSONArray.filters(): List<Filter> {
    require(length() <= MAX_RULES) { "每个范围最多 100 条规则" }
    return List(length()) { Filter(getJSONObject(it)) }
}

private fun Connection.rulesState(book: Long): JSONObject {
    return prepareStatement("SELECT data FROM desktop_state WHERE name=?").use {
        it.setString(1, "text-filters-" + book)
        it.executeQuery().use { r -> if (r.next()) JSONObject(r.getString(1)) else JSONObject() }
    }
}

private fun Connection.saveFilterState(book: Long, enabled: Boolean, rules: List<Filter>) {
    val data = JSONObject().put("enabled", enabled).put("rules", JSONArray(rules.map { it.json() }))
    prepareStatement("INSERT OR REPLACE INTO desktop_state(name,data) VALUES(?,?)").use {
        it.setString(1, "text-filters-" + book)
        it.setString(2, data.toString())
        it.executeUpdate()
    }
}

private fun Connection.activeRules(book: Long): List<Filter> {
    val local = rulesState(book)
    if (!local.optBoolean("enabled", true)) return emptyList()
    return (rulesState(0).optJSONArray("rules") ?: JSONArray()).filters() +
        (local.optJSONArray("rules") ?: JSONArray()).filters()
}

// A translation is made from the model text followed by the speech pass.
// Neither the on-screen rules nor dictionary expansion are part of this input.
private fun List<Filter>.translationInput(raw: String): String {
    if (isEmpty()) return raw.trim()
    val analysis = if (any { it.enabled(ANALYSIS) }) clean(raw, ANALYSIS).text else raw
    val text = if (any { it.enabled(VOICE) }) clean(analysis, VOICE).text else analysis
    return text.trim().also { require(it.length <= 8500) { "净化后的译稿原文过长，请调整规则。" } }
}

// The renderer can have an in-flight request when a global rule changes.
// Verify the same cleaned input again inside the update transaction.
internal fun Connection.translationGuard(book: Long): (DesktopCue) -> Unit {
    val rules = activeRules(book)
    return guard@{ cue ->
        val row = cue.delivery?.let { JSONObject(it).optJSONObject("translation") } ?: return@guard
        if (row.optString("use") == "source" || !row.has("inputKey")) return@guard
        require(
            cue.role == row.getString("role") &&
                signatureOf(rules.translationInput(cue.text)) == row.getString("inputKey")
        ) {
            "说话人或净化后的原文已变更，请重新核对译稿。"
        }
    }
}

/**
 * Preserve raw cues for editing, identity and highlighting. Existing recordings are not touched.
 */
internal fun Connection.decorateTexts(payload: JSONObject): JSONObject {
    val rules = activeRules(payload.getJSONObject("book").getLong("id"))
    if (rules.any { it.enabled(DISPLAY) }) payload.put("filteredDisplay", true)
    val titles = payload.getJSONArray("chapters")
    if (rules.any { it.enabled(TITLE) })
        for (i in 0 until titles.length()) {
            val row = titles.getJSONObject(i)
            val raw = row.getString("title")
            val title = runCatching { rules.clean(raw, TITLE).text.trim() }.getOrDefault(raw)
            if (raw != title && title.isNotEmpty()) row.put("rawTitle", raw).put("title", title)
        }
    val cues = payload.getJSONArray("cues")
    val hasTextRules = rules.any { it.enabled(ANALYSIS) || it.enabled(VOICE) }
    for (i in 0 until cues.length()) {
        val cue = cues.getJSONObject(i)
        val raw = cue.getString("text")
        runCatching { rules.translationInput(raw) }
            .onSuccess { text ->
                cue.put("translationKey", signatureOf(text))
                if (text != raw || hasTextRules) cue.put("translationText", text)
            }
            .onFailure { cue.put("translationBlocked", true) }
    }
    for ((field, stage) in listOf("voiceText" to VOICE, "analysisText" to ANALYSIS)) {
        if (rules.none { it.enabled(stage) }) continue
        for (i in 0 until cues.length()) {
            val cue = cues.getJSONObject(i)
            val raw = cue.getString("text")
            val next = runCatching { rules.clean(raw, stage).text }.getOrDefault(raw)
            if (next != raw) cue.put(field, next)
        }
    }
    return payload
}

private fun Connection.originalText(book: Long, chapter: Int): Pair<String, String> {
    return prepareStatement("SELECT title,body FROM chapters WHERE book=? AND num=?").use {
        it.setLong(1, book)
        it.setInt(2, chapter)
        it.executeQuery().use { r ->
            require(r.next()) { "章节不存在，请刷新后再试" }
            r.getString(1) to r.getString(2)
        }
    }
}

internal fun Connection.textTools(
    params: JSONObject,
    dir: File,
    saveInput: (BookInput, ByteArray?) -> Long,
): JSONObject {
    val book = params.getLong("book")
    val action = params.getString("action")
    val globalOnly = book == 0L
    require(book > 0 || (globalOnly && action in setOf("list", "preview", "save"))) { "请选择一本书" }
    if (action == "refine") return refineText(params, dir, saveInput)
    val (title, body) =
        if (globalOnly) {
            val sample = params.optString("sample")
            require(sample.length <= 2000 && Charsets.UTF_8.newEncoder().canEncode(sample)) {
                "请使用 2000 字以内的有效文本。"
            }
            sample.lineSequence().firstOrNull().orEmpty() to sample
        } else originalText(book, params.optInt("chapter", 1))
    when (action) {
        "list" -> {
            val local = if (globalOnly) JSONObject() else rulesState(book)
            return JSONObject()
                .put("enabled", local.optBoolean("enabled", true))
                .put("global", rulesState(0).optJSONArray("rules") ?: JSONArray())
                .put("local", local.optJSONArray("rules") ?: JSONArray())
        }
        "display" -> {
            val transform = params.optInt("transform", 0)
            require(transform in 0..2) { "转换选项无效" }
            val filtered = activeRules(book).clean(body, DISPLAY, transform)
            require(filtered.text.isNotBlank()) { "净化后本节为空，已显示原文" }
            return JSONObject()
                .put("text", filtered.text)
                .put("source", JSONArray(filtered.source.toList()))
        }
        "voice" -> {
            val text = params.getString("text")
            require(text.length <= 34000) { "请选择较短的文字" }
            val filtered = activeRules(book).clean(text, VOICE)
            return JSONObject().put("text", filtered.text).apply {
                if (params.optBoolean("map")) put("source", JSONArray(filtered.source.toList()))
            }
        }
        "preview",
        "save" -> {
            val global = params.getJSONArray("global").filters()
            val local = params.getJSONArray("local").filters()
            require(!globalOnly || local.isEmpty()) { "全局规则不能修改本书规则。" }
            val enabled = globalOnly || params.optBoolean("enabled", true)
            val rules = if (enabled) global + local else emptyList()
            val result =
                JSONObject().put("title", rules.clean(title, TITLE).text).put("rawTitle", title)
            for ((name, stage) in
                listOf("display" to DISPLAY, "analysis" to ANALYSIS, "voice" to VOICE)) {
                val clean = rules.clean(body, stage).text
                result.put(name, clean.take(validOffset(clean, 800)))
            }
            result.put("raw", body.take(validOffset(body, 800)))
            if (action == "save")
                transaction {
                    saveFilterState(0, true, global)
                    if (!globalOnly) saveFilterState(book, enabled, local)
                }
            return result
        }
        else -> throw IllegalArgumentException("未知文本操作")
    }
}
