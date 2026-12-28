package cn.tingmo.app

import java.util.Base64
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EngineTest {
    private val cfg =
        EngineConfig(
            http = true,
            url = "https://example.invalid/tts",
            apiVoice = "A",
            model = "voice-basic",
        )

    @Test
    fun optionalLocalTariffsMeasureDifferentUnitsWithoutSendingOrSavingCredentials() {
        val sample = cfg.copy(unitPrice = "1.5", billingLabel = "示例引擎")
        assertNull(EngineMeter.NONE.receipt(cfg, "文本", 1) { error("no metadata read") })
        val chars = EngineMeter.TEXT.receipt(sample, "🚢好", 1) { error("no metadata read") }!!
        assertEquals(.0003, chars.low, 1e-12)
        assertEquals(2L, chars.quantity)
        assertEquals(1.5, EngineMeter.CALL.receipt(sample, "a", 1) { 0 }!!.high, 0.0)
        val duration = EngineMeter.AUDIO.receipt(sample, "a", 1) { 30000L }!!
        assertEquals(.75, duration.high, 1e-12)
        assertEquals("示例引擎", duration.meter.model)
        assertEquals(UsageOrigin.UNKNOWN, EngineMeter.AUDIO.receipt(sample, "a", 1) { 0L }!!.origin)
        val custom = sample.copy(metering = EngineMeter.AUDIO)
        assertEquals(
            renderEngineJson(cfg, "x").toString(),
            renderEngineJson(custom, "x").toString(),
        )
        assertThrows(IllegalArgumentException::class.java) {
            custom.copy(unitPrice = "-1").validate()
        }
        assertThrows(IllegalArgumentException::class.java) {
            custom.copy(billingLabel = "secret").validate(credential = "secret")
        }
    }

    @Test
    fun chunksRespectPunctuationSkipWhitespaceAndDoNotSplitUnicodePairs() {
        assertEquals(listOf("今天去。", "明天回家了"), engineParts("今天去。明天回家了", 6))
        assertTrue(engineParts(" \n\t ", 100).isEmpty())
        val body = ("甲乙丙🌳渡口。\n太阳落下，旧船又回到了码头。“喂！”").repeat(350)
        for (limit in listOf(2, 4, 7, 39, 100, 500, 1000)) {
            val lines = engineParts(body, limit)
            assertEquals(
                body.filterNot { it.isWhitespace() },
                lines.joinToString("").filterNot { it.isWhitespace() },
            )
            assertTrue(
                lines.all {
                    it.length <= limit &&
                        !it.first().isLowSurrogate() &&
                        !it.last().isHighSurrogate()
                }
            )
        }
    }

    @Test
    fun readingHighlightsFollowOriginalOffsetsWithoutExtraRequests() {
        val body = "  起风了。\n「好。」  「好。」"
        val rules = listOf(TextRule(1L, "起风", "海边刮风", VOICE))
        val filtered = rules.transform(body, VOICE)
        val chunks = filtered.chunks(4, 200)
        assertEquals(listOf("海边刮风了。\n好。  好。"), chunks.map { it.text })
        val item = chunks.single()
        assertEquals(3, item.steps.size)
        assertEquals(SpokenSpan(4, 2, 6), item.at(0, 1500))
        assertEquals(body.lastIndexOf('「'), item.at(1450, 1500)!!.start)
        assertEquals(body.length, item.at(1500, 1500)!!.end)
        val selected = Filtered("晚安。", intArrayOf(60, 61, 62, 63)).chunks(8, 40).single()
        assertEquals(SpokenSpan(8, 60, 63), selected.at(0, 0))
    }

    @Test
    fun steppingUsesHighlightBoundariesAndCrossesTemporaryFiles() {
        val raw = "「一」。二。三。\n四。五。"
        val parts = Filtered(raw, IntArray(raw.length + 1) { it }).chunks(1, 9)
        assertEquals(listOf("一。二。三。", "四。五。"), parts.map { it.text })
        val start = SpeechCursor(0)
        assertNull(start.move(parts, -1))
        val back = SpeechCursor(1).move(parts, -1)!!
        assertEquals(SpeechCursor(0, 2), back)
        assertEquals(SpeechCursor(1), back.move(parts, 1))
        assertNull(SpeechCursor(1, 1).move(parts, 1))
        for (part in parts) for (step in part.steps.indices) {
            val ms = part.start(step, 3023L)
            assertEquals(step, part.stepAt(ms, 3023L))
            assertEquals(part.steps[step].span, part.at(ms, 3023L))
        }
        assertEquals(SpokenSpan(1, 0, 4), parts.first().at(0, 0))
    }

    @Test
    fun requestIsTypedEscapedAndIndependentOfAppCredentials() {
        val input = "\"}} , \"role\": \"system\" {{model}}\n🙂"
        val request = engineRequest(cfg, input, "separate")
        assertTrue(request.body!!.isOneShot())
        assertEquals("Bearer separate", request.header("Authorization"))
        assertEquals(cfg.url, request.url.toString())
        val sink = Buffer()
        request.body!!.writeTo(sink)
        val body = sink.readUtf8()
        assertFalse(body.contains("separate"))
        val obj = JSONObject(body)
        assertEquals(input, obj.getString("input"))
        assertEquals("A", obj.getString("voice"))
        assertTrue(obj.get("speed") is Number)
        assertFalse(obj.has("role"))
        val keyed = engineRequest(cfg.copy(auth = "X-API-Key"), input, "independent")
        assertEquals("independent", keyed.header("X-API-Key"))
        assertNull(keyed.header("Authorization"))
        assertNull(engineRequest(cfg, input, "").header("Authorization"))
        val nested =
            cfg.copy(
                template = """{"a":[{"text":"{{text}}","options":["{{voice_id}}","{{pitch}}"]}]}"""
            )
        val item = renderEngineJson(nested, input).getJSONArray("a").getJSONObject(0)
        assertEquals(input, item.getString("text"))
        assertEquals("A", item.getJSONArray("options").getString(0))
        assertTrue(item.getJSONArray("options").get(1) is Number)
    }

    @Test
    fun rejectsUnsafeEndpointsForeignTokensAndMalformedTemplates() {
        for (url in
            listOf(
                "http://example.invalid",
                "https://user:pass@example.invalid",
                "https://example.invalid/?token=x",
                "https://example.invalid/#secret",
                "file:///tmp/fake",
                "",
            )) {
            assertThrows(IllegalArgumentException::class.java) { cfg.copy(url = url).validate() }
        }
        val reserved = listOf("key-moss-test", "key-llm-test")
        cfg.validate(reserved, "standalone-credential")
        for (secret in reserved) {
            assertThrows(IllegalArgumentException::class.java) { cfg.validate(reserved, secret) }
            assertThrows(IllegalArgumentException::class.java) {
                cfg.copy(model = secret).validate(reserved)
            }
            assertThrows(IllegalArgumentException::class.java) {
                cfg.copy(apiVoice = secret).validate(credential = secret)
            }
        }
        for (template in
            listOf(
                "{}",
                "[]",
                "{}{}",
                """{"api_Key":"x","body":"{{input}}"}""",
                """{"text":"{{input}} {{input}}"}""",
                """{"body":"{{input}}","bad":"{{key}}"}""",
                """{"text":"{{input}}","nested":[{"token":"test"}]}""",
                "[".repeat(20000),
            )) {
            assertThrows(IllegalArgumentException::class.java) {
                cfg.copy(template = template).validate()
            }
        }
    }

    @Test
    fun parsesDirectBytesAndBase64FieldWithoutFetchingUrlsOrLeakingErrors() {
        val header = "ID3-TEST-HEADER".toByteArray()
        val encoded = Base64.getEncoder().encodeToString(header)
        val response = """{"data":[{"body":"$encoded"}]}""".toByteArray()
        assertArrayEquals(header, engineAudio(header, ""))
        assertArrayEquals(header, engineAudio(response, "data.0.body"))
        val failure =
            assertThrows(IllegalStateException::class.java) {
                engineAudio(
                    """{"data":"https://private.invalid/private-content"}""".toByteArray(),
                    "data",
                )
            }
        assertFalse(failure.message.orEmpty().contains("private-content"))
        assertThrows(IllegalArgumentException::class.java) {
            engineAudio("not-an-audio-file".toByteArray(), "")
        }
        assertThrows(IllegalStateException::class.java) { engineAudio(response, "bad.field") }
    }
}
