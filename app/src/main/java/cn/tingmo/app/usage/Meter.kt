package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import java.time.LocalDate

enum class ServiceKind(val title: String) {
    LLM("语言模型"),
    TTS("语音服务"),
}

enum class UsageOrigin(val title: String) {
    API("接口用量"),
    LOCAL("本地计数"),
    SETTLED("实际扣款"),
    UNKNOWN("未返回用量"),
    UNPRICED("未设单价"),
    OLD("早期估算"),
}

enum class RateBand(val title: String) {
    FLAT(""),
    PEAK("高峰"),
    OFF_PEAK("空闲"),
    WEEKDAY("工作日推算"),
}

data class Breakdown(
    val origin: UsageOrigin,
    val band: RateBand,
    val quantity: Long,
    val low: Double,
    val high: Double,
)

/** Only public display identifiers and counts belong here, never URLs, prompts or credentials. */
data class Meter(val kind: ServiceKind, val provider: String, val model: String, val unit: String) {
    init {
        require(
            listOf(provider, model, unit).all {
                it.isNotBlank() && it.length <= 160 && "://" !in it && it.none(Char::isISOControl)
            }
        )
    }
}

/** Price interval in CNY at request time. The UI never reprices history using today's rates. */
data class Charge(
    val meter: Meter,
    val quantity: Long,
    val low: Double,
    val high: Double = low,
    val hit: Long = 0,
    val miss: Long = 0,
    val output: Long = 0,
    val origin: UsageOrigin = UsageOrigin.LOCAL,
    val band: RateBand = RateBand.FLAT,
    val sentAt: Long = 0,
    val breakdown: List<Breakdown> = emptyList(),
) {
    init {
        require(quantity >= 0 && hit >= 0 && miss >= 0 && output >= 0 && sentAt >= 0)
        require(low >= 0 && high >= low && high.isFinite())
    }

    val range
        get() = priceRange(low, high)

    val incomplete
        get() =
            origin in setOf(UsageOrigin.UNKNOWN, UsageOrigin.UNPRICED) ||
                breakdown.any {
                    it.origin == UsageOrigin.UNKNOWN || it.origin == UsageOrigin.UNPRICED
                }
}

internal fun priceRange(low: Double, high: Double) =
    listOf(low.yuan(), high.yuan()).distinct().joinToString(" – ")

internal fun createLedger(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE ledger(
        book INTEGER NOT NULL, day TEXT NOT NULL, kind TEXT NOT NULL, provider TEXT NOT NULL,
        model TEXT NOT NULL, unit TEXT NOT NULL, quantity INTEGER NOT NULL,
        minimum REAL NOT NULL, maximum REAL NOT NULL,
        hit INTEGER NOT NULL, miss INTEGER NOT NULL, output INTEGER NOT NULL)"""
    )
    db.execSQL("CREATE INDEX ledger_book_day ON ledger(book,day)")
    db.execSQL("CREATE INDEX ledger_day ON ledger(day)")
    addReceiptColumns(db)
}

internal fun addReceiptColumns(db: SQLiteDatabase) {
    db.execSQL("ALTER TABLE ledger ADD COLUMN sent_at INTEGER NOT NULL DEFAULT 0")
    db.execSQL("ALTER TABLE ledger ADD COLUMN origin TEXT NOT NULL DEFAULT 'OLD'")
    db.execSQL("ALTER TABLE ledger ADD COLUMN band TEXT NOT NULL DEFAULT 'FLAT'")
}

internal data class DailyCharge(val day: LocalDate, val charge: Charge)

internal fun Library.charges(book: Long = 0): List<DailyCharge> {
    val filter = if (book > 0) " WHERE book=?" else ""
    val args = if (book > 0) arrayOf(book.toString()) else null
    return readableDatabase
        .rawQuery(
            """SELECT day,kind,provider,model,unit,sum(quantity),
        sum(minimum),sum(maximum),sum(hit),sum(miss),sum(output),origin,band FROM ledger$filter
        GROUP BY day,kind,provider,model,unit,origin,band ORDER BY day,kind,provider,model,unit,origin,band""",
            args,
        )
        .use { c ->
            buildList {
                while (c.moveToNext()) {
                    val meter =
                        Meter(
                            ServiceKind.valueOf(c.getString(1)),
                            c.getString(2),
                            c.getString(3),
                            c.getString(4),
                        )
                    val charge =
                        Charge(
                            meter,
                            c.getLong(5),
                            c.getDouble(6),
                            c.getDouble(7),
                            c.getLong(8),
                            c.getLong(9),
                            c.getLong(10),
                            UsageOrigin.valueOf(c.getString(11)),
                            RateBand.valueOf(c.getString(12)),
                        )
                    add(DailyCharge(LocalDate.parse(c.getString(0)), charge))
                }
            }
        }
}

internal fun List<DailyCharge>.byMeter(): List<Charge> = groupBy {
    it.charge.meter
}
    .map { (meter, rows) ->
        val parts =
            rows
                .groupBy { it.charge.origin to it.charge.band }
                .map { (source, values) ->
                    Breakdown(
                        source.first,
                        source.second,
                        values.sumOf { it.charge.quantity },
                        values.sumOf { it.charge.low },
                        values.sumOf { it.charge.high },
                    )
                }
        Charge(
            meter,
            rows.sumOf { it.charge.quantity },
            rows.sumOf { it.charge.low },
            rows.sumOf { it.charge.high },
            rows.sumOf { it.charge.hit },
            rows.sumOf { it.charge.miss },
            rows.sumOf { it.charge.output },
            breakdown = parts,
        )
    }
    .sortedByDescending { it.high }
