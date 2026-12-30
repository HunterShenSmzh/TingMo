package cn.tingmo.desktop

import java.sql.Connection
import java.sql.PreparedStatement

// Schema 2 already stores UTF-16 lengths alongside each original cursor. A
// zero offset has the same semantics as an unvisited chapter. Never overwrite
// the anchor of a previously visited chapter when filling old catalogue rows.
internal const val ADD_UNITS =
    """INSERT INTO positions(book,chapter,offset,units) VALUES(?,?,0,?)
       ON CONFLICT(book,chapter) DO NOTHING"""

internal fun PreparedStatement.rememberUnits(book: Long, number: Int, units: Int) {
    setLong(1, book)
    setInt(2, number)
    setInt(3, units)
    executeUpdate()
}

internal fun Connection.rememberUnits(book: Long, number: Int, units: Int) {
    prepareStatement(ADD_UNITS).use { it.rememberUnits(book, number, units) }
}

/** Look only at cursor metadata. Never fetch chapter bodies when listing the shelf. */
internal class ReadingLengths {
    private data class Weight(val count: Int, val chapter: Int, val start: Long, val total: Long)

    private val saved = mutableMapOf<Long, Weight>()

    fun invalidate(book: Long? = null) {
        if (book == null) saved.clear() else saved.remove(book)
    }

    fun progress(
        db: Connection,
        book: Long,
        count: Int,
        chapter: Int,
        offset: Int,
        units: Int,
    ): Double {
        if (count < 1 || chapter !in 1..count || (chapter == 1 && offset == 0)) return 0.0
        val weight =
            saved[book]?.takeIf { it.count == count && it.chapter == chapter }
                ?: db.prepareStatement(
                        """SELECT count(*),sum(CASE WHEN chapter<? THEN units ELSE 0 END),sum(units)
                   FROM positions WHERE book=?"""
                    )
                    .use {
                        it.setInt(1, chapter)
                        it.setLong(2, book)
                        it.executeQuery().use { row ->
                            check(row.next())
                            val total = if (row.getInt(1) == count) row.getLong(3) else 0L
                            Weight(count, chapter, row.getLong(2), total).also { saved[book] = it }
                        }
                    }
        if (weight.total > 0) {
            return ((weight.start + offset.coerceIn(0, units.coerceAtLeast(0))).toDouble() /
                    weight.total)
                .coerceIn(0.0, 1.0)
        }
        // An old, partially indexed book keeps its former progress until the
        // user next opens its catalogue for reading.
        val fraction = (offset.toDouble() / units.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        return (chapter - 1 + fraction) / count
    }
}
