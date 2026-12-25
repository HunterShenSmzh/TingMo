package cn.tingmo.app

import android.app.Application
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MeterTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val a = LocalDate.of(2024, 2, 29)
    private val b = a.plusDays(1)
    private val llm = Meter(ServiceKind.LLM, "服务甲", "model-1", "Token")
    private val tts = Meter(ServiceKind.TTS, "服务乙", "model-1", "秒")

    @Test
    fun filtersUseTheSameDatesAndPreserveRangesAndUnits() {
        Library(app).use { db ->
            val first = db.add(Importer.text("春日", "微风。"))
            val other = db.add(Importer.text("夏日", "小雨。"))
            db.spend(first, Charge(llm, 4, .1, .2, 1, 1, 2), a)
            db.spend(first, Charge(llm, 6, .2, .4, 2, 3, 1), a)
            db.spend(first, Charge(tts, 6, .5), b)
            db.spend(first, Charge(tts.copy(unit = "次"), 2, .03), b)
            db.spend(first, Charge(llm.copy(model = "model-2"), 200, .04), b)
            db.spend(other, Charge(llm, 5, 2.0), a)
            val costs = db.charges(first)
            assertEquals(4, costs.size)
            assertEquals(15L, db.charges().single { it.day == a }.charge.quantity)
            val rows = listOf(JournalDay(b, 4000, 5000))
            val week = journalSummary(rows, 0, 0, b, costs)
            assertEquals("¥0.8700 – ¥1.1700", week.range)
            assertEquals(week.range, db.bill(first).range)
            assertEquals(.6, week.buckets[3].llm, 1e-9)
            assertEquals(.53, week.buckets[4].speech, 1e-9)
            assertEquals(4, week.charges.size)
            val feb = journalSummary(rows, 1, -1, b, costs)
            assertEquals(29, feb.buckets.size)
            assertEquals(0L, feb.reading)
            assertEquals(3L, feb.charges.single().hit)
            assertEquals(10L, feb.charges.single().quantity)
            val custom = journalSummary(rows, 0, 0, b, costs) { it.provider == tts.provider }
            assertEquals("¥0.5300", custom.range)
            assertEquals(week.reading, custom.reading)
            assertEquals(week.buckets.map { it.label }, custom.buckets.map { it.label })
            assertEquals(0.0, custom.buckets[3].llm, 0.0)
            assertEquals(2, custom.charges.size)
            val year = journalSummary(rows, 3, 0, b, costs)
            assertEquals(12, year.buckets.size)
            assertEquals(.6, year.buckets[1].cost, 1e-9)
            assertEquals(.57, year.buckets[2].cost, 1e-9)
            db.clear(first, true)
            assertEquals("¥2.8700 – ¥3.1700", db.bill().range)
            val long = journalSummary(emptyList(), 2, 0, b.plusYears(4), db.charges())
            assertTrue(long.buckets.size <= 12)
            assertEquals(3.17, long.buckets.sumOf { it.cost }, 1e-9)
        }
    }

    @Test
    fun unknownCostsAreFlaggedAndDoNotChangeKnownAmounts() {
        Library(app).use { db ->
            val id = db.add(Importer.text("春日", "微风。"))
            db.spend(id, Charge(llm, 0, 0.0, origin = UsageOrigin.UNKNOWN))
            assertEquals("待核对", db.bill(id).range)
            db.spend(id, Charge(llm, 300, .04, origin = UsageOrigin.API))
            assertEquals("¥0.0400（部分）", db.bill(id).range)
            val row = db.charges(id).byMeter().single()
            assertTrue(row.incomplete)
            assertEquals(300L, row.quantity)
            assertEquals(.04, row.high, 0.0)
        }
    }

    @Test
    fun datedEstimatesStaySeparateFromTimedUsage() {
        val first =
            Library(app).use { db ->
                val id = db.add(Importer.text("春日", "微风。"))
                db.writableDatabase.apply {
                    execSQL("DROP TABLE ledger")
                    execSQL(
                        """CREATE TABLE ledger(book INTEGER,day TEXT,kind TEXT,provider TEXT,model TEXT,unit TEXT,
                    quantity INTEGER,minimum REAL,maximum REAL,hit INTEGER,miss INTEGER,output INTEGER)"""
                    )
                    execSQL(
                        "INSERT INTO ledger VALUES($id,'$a','LLM','服务甲','model-1','Token',6,.01,.02,1,2,3)"
                    )
                    execSQL("ALTER TABLE roles DROP COLUMN breeze")
                    execSQL("ALTER TABLE chapters DROP COLUMN breeze")
                    execSQL("ALTER TABLE lines DROP COLUMN prior_voice")
                    version = 9
                }
                id
            }
        Library(app).use { db ->
            assertEquals(UsageOrigin.OLD, db.charges(first).single().charge.origin)
            db.spend(
                first,
                Charge(llm, 4, .03, origin = UsageOrigin.API, band = RateBand.OFF_PEAK),
                a,
            )
            val row = db.charges(first).byMeter().single()
            assertEquals(2, row.breakdown.size)
            assertEquals("¥0.0400 – ¥0.0500", row.range)
        }
    }

    @Test
    fun onlyUndatedBillingResetsOnUpgrade() {
        val first =
            Library(app).use { db ->
                val id = db.add(Importer.text("春日", "微风。"))
                db.recordTime(id, false, 3000L)
                db.writableDatabase.apply {
                    execSQL("DROP TABLE ledger")
                    execSQL(
                        "CREATE TABLE ledger(book INTEGER,hit INTEGER,miss INTEGER,output INTEGER,chars INTEGER,cost REAL)"
                    )
                    execSQL("INSERT INTO ledger VALUES(1,1,2,3,100,0.01)")
                    execSQL("ALTER TABLE roles DROP COLUMN breeze")
                    execSQL("ALTER TABLE chapters DROP COLUMN breeze")
                    execSQL("ALTER TABLE lines DROP COLUMN prior_voice")
                    version = 8
                }
                id
            }
        Library(app).use { db ->
            assertTrue(db.charges().isEmpty())
            assertEquals("微风。", db.body(db.chapters(first).single().id))
            assertEquals(3000L, db.days().sumOf { it.reading })
            db.spend(
                first,
                DeepSeekBilling.receipt(
                    FLASH,
                    PriceBook.defaults,
                    org.json.JSONObject(
                        """{"usage":{"prompt_cache_hit_tokens":10,"prompt_cache_miss_tokens":14,"completion_tokens":21}}"""
                    ),
                    System.currentTimeMillis(),
                ),
            )
            db.spend(first, MossSpeech.charge(100, design = true))
            db.spend(first, MossSpeech.charge(50, "$MODEL-2026-12-15"))
            val entries = db.charges(first)
            assertEquals(
                setOf(FLASH, "moss-voice-design-2.0", "$MODEL-2026-12-15"),
                entries.map { it.charge.meter.model }.toSet(),
            )
            assertEquals(
                45L,
                entries.single { it.charge.meter.kind == ServiceKind.LLM }.charge.quantity,
            )
            assertEquals(150L, db.bill().chars)
            assertEquals(1, db.books().size)
        }
    }
}
