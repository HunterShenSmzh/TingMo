package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.time.*
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BillingTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private val prices = PriceBook.defaults

    private fun local(t: String) =
        LocalDateTime.parse(t).atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()

    private val morning = local("2026-12-25T09:00")
    private val usage =
        JSONObject(
            """{"usage":{"prompt_tokens":3799,"prompt_cache_hit_tokens":1920,
        "prompt_cache_miss_tokens":1879,"completion_tokens":569,"total_tokens":4368,
        "completion_tokens_details":{"reasoning_tokens":10}}}"""
        )

    @Test
    fun beijingTimeAppliesAtBothBoundariesAndOnHolidays() {
        val peak = RateBand.PEAK
        val off = RateBand.OFF_PEAK
        for ((clock, want) in
            listOf(
                "08:59:59.999" to off,
                "09:00" to peak,
                "11:59:59" to peak,
                "12:00" to off,
                "13:59:59" to off,
                "14:00" to peak,
                "17:59:59" to peak,
                "18:00" to off,
            )) {
            assertEquals(clock, want, DeepSeekHours.band(local("2026-12-25T$clock")))
        }
        assertEquals(peak, DeepSeekHours.band(Instant.parse("2026-12-25T01:00:00Z").toEpochMilli()))
        for (day in
            listOf(
                "2026-12-26",
                "2026-02-20",
                "2026-05-04",
                "2026-10-07",
                "2026-10-10",
                "2027-02-12",
                "2027-06-09",
                "2027-09-15",
                "2027-10-04",
            )) {
            assertEquals(day, off, DeepSeekHours.band(local("${day}T10:00")))
        }
        assertEquals(peak, DeepSeekHours.band(local("2027-10-08T10:00")))
        assertEquals(RateBand.WEEKDAY, DeepSeekHours.band(local("2028-03-06T10:00")))
    }

    @Test
    fun pricesUseActualCountsNotTokenTotalsOrTwiceTheUpperBound() {
        val high = DeepSeekBilling.receipt(FLASH, prices, usage, morning)
        val low = DeepSeekBilling.receipt(FLASH, prices, usage, morning - 1)
        assertEquals(4368L, high.quantity)
        assertEquals(.0041934, low.low, 1e-12)
        assertEquals(.0083868, high.low, 1e-12)
        assertEquals(high.low, high.high, 0.0)
        assertEquals("¥0.0042", low.range)
        assertEquals(
            (1920 * .15 + 1879 * 4.5 + 569 * 13.5) / 1e6,
            DeepSeekBilling.receipt(PRO_MODEL, prices, usage, morning - 1).high,
            1e-12,
        )
        val fallback =
            JSONObject(
                """{"usage":{"prompt_tokens":30,"prompt_tokens_details":{"cached_tokens":10},"completion_tokens":8}}"""
            )
        assertEquals(20L, DeepSeekBilling.receipt(FLASH, prices, fallback, morning).miss)
        val missOnly =
            JSONObject(
                """{"usage":{"prompt_tokens":30,"prompt_cache_miss_tokens":20,"completion_tokens":8}}"""
            )
        assertEquals(10L, DeepSeekBilling.receipt(FLASH, prices, missOnly, morning).hit)
        for (bad in
            listOf(
                """{"completion_tokens":11}""",
                """{"prompt_tokens":30,"completion_tokens":8}""",
                """{"prompt_tokens":30,"prompt_cache_hit_tokens":40,"completion_tokens":8}""",
                """{"prompt_tokens":30,"prompt_cache_hit_tokens":20,"completion_tokens":-1}""",
            )) {
            val unknown =
                DeepSeekBilling.receipt(
                    FLASH,
                    prices,
                    JSONObject().put("usage", JSONObject(bad)),
                    morning,
                )
            assertTrue(unknown.incomplete)
            assertEquals(0.0, unknown.high, 0.0)
        }
        assertTrue(DeepSeekBilling.receipt(FLASH, prices, JSONObject(), morning).incomplete)
        assertTrue(
            runCatching { DeepSeekBilling.receipt("other", prices, usage, morning) }.isFailure
        )
        assertEquals("¥0.000061", .000061.yuan())
    }

    @Test
    fun transportUsesActualAttemptTimestampAndSettlesEachPaidAttempt() = runBlocking {
        val stamps = ArrayDeque(listOf(morning - 2, morning - 1, morning))
        val client =
            OkHttpClient.Builder()
                .addNetworkInterceptor { chain ->
                    chain
                        .proceed(chain.request())
                        .newBuilder()
                        .sentRequestAtMillis(stamps.removeFirst())
                        .build()
                }
                .build()
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val api = Cloud(client, ds = server.url("/").toString().trimEnd('/'))
            val allowance = Allowance(2.0)
            val cfg = Options(llm = "test", allowance = allowance)
            val charges = mutableListOf<Charge>()
            Library(app).use { db ->
                val id = db.add(Importer.text("测试", "再见。"))
                repeat(2) {
                    if (it == 1) server.enqueue(MockResponse().setResponseCode(429))
                    server.enqueue(
                        MockResponse()
                            .setBody(
                                """{"usage":${usage.getJSONObject("usage")},"choices":[{"finish_reason":"length"}]}"""
                            )
                    )
                    val failed = runCatching {
                        api.mark(Script.segments("再见。"), emptyList(), emptyList(), cfg) { c ->
                            charges += c
                            db.spend(id, c)
                        }
                    }
                        .exceptionOrNull()
                    assertTrue(failed is MarkError)
                }
                assertEquals(3, server.requestCount)
                assertEquals(listOf(morning - 2, morning), charges.map { it.sentAt })
                assertEquals(listOf(RateBand.OFF_PEAK, RateBand.PEAK), charges.map { it.band })
                val total = db.charges(id).byMeter().single()
                assertEquals(2, total.breakdown.size)
                assertEquals(8736L, total.quantity)
                assertEquals(.0125802, total.low, 1e-12)
                assertEquals(total.low, allowance.total, 1e-10)
                assertEquals(total.low, db.bill(id).high, 1e-12)
            }
        }
    }

    @Test
    fun userRatesRoundTripAndNeverRepriceHistoryOrInvalidateAudio() {
        val custom =
            prices.copy(
                flash = TokenPlan(TokenRate(.1, 2.0, 6.0), TokenRate(.05, 3.0, 7.5)),
                speech = UnitPrice(.9, 10000),
                design = UnitPrice(1.0, 10000),
            )
        assertEquals(custom, PriceBook.decode(custom.encode()))
        assertTrue(runCatching { PriceBook.decode(custom.encode().replace("0.9", "-1")) }.isFailure)
        assertEquals(.9, MossSpeech.charge(10000, prices = custom).high, 1e-12)
        assertEquals(1.0, MossSpeech.charge(10000, design = true, prices = custom).high, 1e-12)
        val quote = DeepSeekBilling.receipt(FLASH, custom, usage, morning)
        assertEquals((1920 * .05 + 1879 * 3 + 569 * 7.5) / 1e6, quote.high, 1e-12)
        val cue = Cue(1, "测试🚢", pause = 3)
        val req = MossSpeech.render(cue, "voice", Options())
        assertEquals(15, req.characters)
        assertEquals(
            req.cacheKey,
            MossSpeech.render(cue, "voice", Options(prices = custom)).cacheKey,
        )
        val vault = Vault(app)
        Library(app).use { db ->
            val id = db.add(Importer.text("船", "起航。"))
            db.spend(id, quote)
            vault.save(Options(prices = custom))
            assertEquals(custom, vault.read().prices)
            vault.save(Options())
            assertEquals(prices, vault.read().prices)
            assertEquals(quote.high, db.bill(id).high, 0.0)
        }
    }
}
