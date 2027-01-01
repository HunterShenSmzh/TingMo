package cn.tingmo.app

/**
 * Split only at rule boundaries. Quoted attributes, JSON filters, nested selectors and bracketed
 * regex character classes can contain the same delimiters.
 */
internal fun String.ruleParts(operator: String, limit: Int = 128): List<String> {
    require(operator.isNotEmpty() && limit in 1..128)
    if (operator !in this || limit == 1) return listOf(this)
    val result = mutableListOf<String>()
    val stack = CharArray(48)
    var depth = 0
    var quote = '\u0000'
    var start = 0
    var p = 0
    while (p < length) {
        val c = this[p]
        if (c == '\\') {
            p += 2
            continue
        }
        when {
            quote != '\u0000' -> if (c == quote) quote = '\u0000'
            (c == '\'' || c == '"') && depth > 0 -> quote = c
            depth == 0 && startsWith(operator, p) -> {
                result += substring(start, p)
                p += operator.length
                start = p
                if (result.size == limit - 1) break
                continue
            }
            c in "[({" -> {
                require(depth < stack.size) { "规则嵌套过深" }
                stack[depth++] =
                    when (c) {
                        '[' -> ']'
                        '(' -> ')'
                        else -> '}'
                    }
            }
            depth > 0 && c == stack[depth - 1] -> depth--
        }
        p++
    }
    result += substring(start)
    return result
}

/**
 * A Legado bracket selection has an inclusive end. JSON slices use a separate half-open range. Old
 * dot-separated indexes remain supported on saved profiles.
 */
internal class RowIndexes(raw: String) {
    private val omit = raw.startsWith("!")
    private val specs =
        raw.removePrefix("!").replace('，', ',').split(',').map { value ->
            val fields = value.split(':')
            require(fields.size in 1..3 && (fields.size > 1 || value.isNotBlank()))
            fields.map { s ->
                if (s.isBlank()) null else s.trim().toInt().also { require(it in -99999..99999) }
            }
        }

    init {
        require(raw.length <= 190 && specs.size <= 30)
    }

    fun <T> apply(rows: List<T>): List<T> {
        if (rows.isEmpty()) return rows
        val chosen = linkedSetOf<Int>()
        val size = rows.size
        fun absolute(n: Int) = if (n < 0) n + size else n
        var cost = 0
        for (spec in specs) {
            val start = absolute(spec.first() ?: 0)
            if (spec.size == 1) {
                if (start in rows.indices) chosen += start
                continue
            }
            val end = absolute(spec[1] ?: rows.lastIndex)
            if (maxOf(start, end) < 0 || minOf(start, end) >= size) continue
            val lo = start.coerceIn(rows.indices)
            val hi = end.coerceIn(rows.indices)
            val n = spec.getOrNull(2) ?: 1
            val stride =
                when {
                    n > 0 -> n
                    n < 0 && n > -size -> size + n
                    else -> 1
                }
            val progression = if (lo <= hi) lo..hi else lo downTo hi
            for (index in progression step stride) {
                check(++cost <= 200000) { "索引展开过多" }
                chosen += index
            }
        }
        return if (omit) rows.filterIndexed { index, _ -> index !in chosen }
        else chosen.map { rows[it] }
    }
}
