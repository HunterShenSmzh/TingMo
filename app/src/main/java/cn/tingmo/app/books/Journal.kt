package cn.tingmo.app

import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

fun createJournalTables(db: SQLiteDatabase) {
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS journal_day(
        book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE,day TEXT NOT NULL,
        reading INTEGER NOT NULL DEFAULT 0,listening INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY(book,day))"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS journal_date ON journal_day(day)")
}

internal val journalRefresh = MutableStateFlow(0)

/** Durations use an elapsed clock. Split at the device's local midnight, including DST days. */
internal fun Library.recordTime(
    book: Long,
    listening: Boolean,
    elapsed: Long,
    end: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
) {
    if (book <= 0 || elapsed <= 0) return
    var cursor = end - elapsed
    val db = writableDatabase
    db.beginTransaction()
    try {
        while (cursor < end) {
            val day = Instant.ofEpochMilli(cursor).atZone(zone).toLocalDate()
            val until = minOf(end, day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
            val ms = until - cursor
            if (ms <= 0) break
            db.execSQL(
                "INSERT OR IGNORE INTO journal_day(book,day) SELECT id,? FROM books WHERE id=?",
                arrayOf<Any>(day.toString(), book),
            )
            db.execSQL(
                "UPDATE journal_day SET reading=reading+?,listening=listening+? WHERE book=? AND day=?",
                arrayOf<Any>(
                    if (listening) 0L else ms,
                    if (listening) ms else 0L,
                    book,
                    day.toString(),
                ),
            )
            cursor = until
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
    journalRefresh.update { it + 1 }
}

internal suspend fun Library.trackTime(
    book: Long,
    listening: Boolean,
    settings: ReadingSettings? = null,
) {
    var start = SystemClock.elapsedRealtime()
    var carry = 0L
    suspend fun flush() {
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - start
        if (elapsed <= 0) return
        val end = System.currentTimeMillis()
        start = now
        if (settings != null) {
            val key = "seconds.$book"
            carry += elapsed
            val seconds = (carry / 1000).toInt()
            if (seconds > 0) {
                settings.put(key, settings.int(key) + seconds)
                carry %= 1000
            }
        }
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                recordTime(book, listening, elapsed, end)
            } catch (e: android.database.SQLException) {
                android.util.Log.w("TingMo", "无法保存阅读统计", e)
            }
        }
    }
    try {
        while (currentCoroutineContext().isActive) {
            delay(10000L)
            flush()
        }
    } finally {
        flush()
    }
}

suspend fun trackListening(db: Library, states: Flow<Listening?>) {
    states
        .map { s -> s?.takeIf { it.playing && !it.waiting }?.book?.id ?: 0L }
        .distinctUntilChanged()
        .collectLatest { book -> if (book > 0L) db.trackTime(book, true) }
}

@Composable
fun TrackReading(vm: Reader) {
    val book = vm.data.book?.id ?: return
    val host = LocalLifecycleOwner.current
    val reading = !vm.session.menu && vm.session.panel.isEmpty() && vm.selectedPassage == null
    LaunchedEffect(book, host, reading, vm.preferences) {
        if (reading)
            host.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                vm.db.trackTime(book, false, vm.preferences)
            }
    }
}

internal data class JournalDay(val date: LocalDate, val reading: Long, val listening: Long) {
    val sum
        get() = reading + listening
}

internal fun Library.days(book: Long = 0L): List<JournalDay> {
    val filter = if (book > 0L) " WHERE book=?" else ""
    val args = if (book > 0L) arrayOf(book.toString()) else null
    return readableDatabase
        .rawQuery(
            "SELECT day,sum(reading),sum(listening) FROM journal_day$filter GROUP BY day ORDER BY day",
            args,
        )
        .use { cur ->
            buildList {
                while (cur.moveToNext()) {
                    val date =
                        runCatching { LocalDate.parse(cur.getString(0)) }.getOrNull() ?: continue
                    add(
                        JournalDay(
                            date,
                            cur.getLong(1).coerceAtLeast(0),
                            cur.getLong(2).coerceAtLeast(0),
                        )
                    )
                }
            }
        }
}

internal data class JournalBucket(
    val label: String,
    val short: String,
    val reading: Long,
    val listening: Long,
    val llm: Double,
    val speech: Double,
    val charges: List<Charge>,
) {
    val sum
        get() = reading + listening

    val cost
        get() = llm + speech
}

internal data class JournalSummary(
    val period: String,
    val buckets: List<JournalBucket>,
    val active: Int,
    val charges: List<Charge>,
) {
    val reading = buckets.sumOf { it.reading }
    val listening = buckets.sumOf { it.listening }
    val range = priceRange(charges.sumOf { it.low }, charges.sumOf { it.high })
}

internal fun journalSummary(
    rows: List<JournalDay>,
    mode: Int,
    delta: Int,
    today: LocalDate = LocalDate.now(),
    usage: List<DailyCharge> = emptyList(),
    accept: (Meter) -> Boolean = { true },
): JournalSummary {
    val start =
        when (mode) {
            0 ->
                today
                    .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    .plusWeeks(delta.toLong())
            1 -> today.withDayOfMonth(1).plusMonths(delta.toLong())
            3 -> today.withDayOfYear(1).plusYears(delta.toLong())
            else ->
                minOf(
                    today,
                    rows.minOfOrNull { it.date } ?: today,
                    usage.minOfOrNull { it.day } ?: today,
                )
        }
    val end =
        when (mode) {
            0 -> start.plusDays(6)
            1 -> start.plusMonths(1).minusDays(1)
            3 -> start.plusYears(1).minusDays(1)
            else ->
                maxOf(
                    today,
                    rows.maxOfOrNull { it.date } ?: today,
                    usage.maxOfOrNull { it.day } ?: today,
                )
        }
    // A service filter never shifts the time axis or removes reading activity.
    val days = rows.filter { it.date in start..end }
    val costs = usage.filter { it.day in start..end && accept(it.charge.meter) }
    val months = mode == 3 || (mode == 2 && ChronoUnit.DAYS.between(start, end) >= 31)
    val origin = if (months) start.withDayOfMonth(1) else start
    val step = if (months) ChronoUnit.MONTHS else ChronoUnit.DAYS
    fun offset(day: LocalDate) = step.between(origin, day).toInt()
    val count = offset(end) + 1
    val width = if (mode == 2 && months) (count + 11) / 12 else 1
    val groups = days.groupBy { offset(it.date) / width }
    val fees = costs.groupBy { offset(it.day) / width }
    val bars =
        (0 until count step width).mapIndexed { i, index ->
            val from = maxOf(start, origin.plus(index.toLong(), step))
            val until = minOf(end, origin.plus(index.toLong() + width, step).minusDays(1))
            val values = groups[i].orEmpty()
            val charges = fees[i].orEmpty()
            val label =
                when {
                    from == until -> from.toString()
                    months && width == 1 -> "${from.year} 年 ${from.monthValue} 月"
                    else -> "$from 至 $until"
                }
            val axis =
                when {
                    mode == 0 -> "一二三四五六日"[i].toString()
                    mode == 3 -> "${from.monthValue}"
                    mode == 2 && (months || start.month != end.month) ->
                        when {
                            index != 0 && index + width < count -> ""
                            months -> (if (index == 0) from else until).toString().take(7)
                            else -> from.toString().drop(5)
                        }
                    count < 11 ||
                        i == 0 ||
                        i == count - 1 ||
                        from.dayOfMonth % 5 == 0 && i >= 3 && count - i > 3 ->
                        from.dayOfMonth.toString()
                    else -> ""
                }
            JournalBucket(
                label,
                axis,
                values.sumOf { it.reading },
                values.sumOf { it.listening },
                charges.sumOf {
                    if (it.charge.meter.kind == ServiceKind.LLM) it.charge.high else 0.0
                },
                charges.sumOf {
                    if (it.charge.meter.kind == ServiceKind.TTS) it.charge.high else 0.0
                },
                charges.byMeter(),
            )
        }
    val period =
        when (mode) {
            1 -> "${start.year} 年 ${start.monthValue} 月"
            3 -> "${start.year} 年"
            else -> if (start == end) start.toString() else "$start 至 $end"
        }
    return JournalSummary(period, bars, days.count { it.sum > 0L }, costs.byMeter())
}
