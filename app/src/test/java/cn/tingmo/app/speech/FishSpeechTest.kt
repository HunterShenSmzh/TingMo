package cn.tingmo.app

import android.app.Application
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import javax.crypto.KeyGenerator
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FishSpeechTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val narrator = "1".repeat(32)
    private val guest = "2".repeat(32)
    private val cfg = Options(
        moss = "original-token",
        provider = FishSpeech,
        fish = FishSettings("test-fish-token", voice = narrator, title = "海岸"),
    )
    private val sent = ConcurrentLinkedQueue<Request>()

    private fun service(answer: (Request) -> Response): Cloud =
        Cloud(OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            sent.add(request)
            answer(request)
        }.build())

    private fun Request.reply(content: ByteArray, mime: String, status: Int = 200) =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(status)
            .message("fixture").body(content.toResponseBody(mime.toMediaType())).build()

    private fun Request.json() = JSONObject(Buffer().also { body!!.writeTo(it) }.readUtf8())
    private fun Request.multipart() = (body as SubmitOnce).body as MultipartBody

    private val audio = Pcm(24000, ByteArray(24000), 0).wav()
    private val encoded = java.util.Base64.getEncoder().encodeToString(audio)
    private val privateVoice = """{"_id":"$guest","state":"trained","type":"tts","visibility":"private","title":"小雨"}"""
    private val designing = cfg.copy(fish = cfg.fish.copy(design = true, designLimit = 1, exchange = "7.2"))

    private fun Request.samples(n: Int = 1): Response {
        val candidates = List(n) { """{"audio_base64":"$encoded","duration_ms":500}""" }.joinToString()
        return reply("""{"candidates":[$candidates]}""".toByteArray(), "application/json")
    }

    @Test
    fun cloneUsesOnlySelectedRecordingsAndReusesReadyVoiceWithoutPurchasingDesign() = runBlocking {
        val api = service { r ->
            when {
                r.url.encodedPath == "/model" && r.method == "POST" ->
                    r.reply(privateVoice.toByteArray(), "application/json", 201)
                r.url.encodedPath == "/model/$guest" ->
                    r.reply(privateVoice.toByteArray(), "application/json")
                else -> throw IOException("Unexpected request")
            }
        }
        val mp3 = ("ID3" + "a".repeat(450)).toByteArray()
        val draft = FishDraft(listOf(VoiceSample(audio,"wav",500), VoiceSample(mp3,"mp3",1000)))
        assertTrue(runCatching { draft.save(api.fish, cfg, cfg.fish.key) }.isFailure)
        assertTrue(sent.isEmpty())
        val voice = draft.save(api.fish, cfg, "小雨")
        assertEquals(guest, voice.id)
        val parts = sent.remove().multipart().parts.groupBy { part ->
            part.headers!!["Content-Disposition"]!!.substringAfter("name=\"").substringBefore('"')
        }
        fun field(key: String) = Buffer().also { parts.getValue(key).single().body.writeTo(it) }.readUtf8()
        assertEquals("private", field("visibility"))
        assertEquals("tts", field("type"))
        assertEquals("fast", field("train_mode"))
        assertEquals("小雨", field("title"))
        assertFalse("voice_design_signatures" in parts || "texts" in parts)
        val samples = parts.getValue("voices").map { it.body }
        assertEquals(listOf("audio/wav","audio/mpeg"),samples.map { it.contentType().toString() })
        assertArrayEquals(audio, Buffer().also { samples.first().writeTo(it) }.readByteArray())
        assertArrayEquals(mp3, Buffer().also { samples.last().writeTo(it) }.readByteArray())
        assertEquals("/model/$guest", sent.remove().url.encodedPath)
        for (model in FishModel.entries) {
            val req = FishSpeech.render(Cue(1,"你好。"), voice.encode(), cfg.copy(fish=cfg.fish.copy(model=model)))
            assertEquals(guest,req.body.getString("reference_id"))
        }
        Library(app).use { db ->
            val first = db.add(Importer.text("晴天", "今天阳光很好。"))
            val next = db.add(Importer.text("傍晚", "晚安。"))
            db.saveSeries(Series(0, "四季", listOf(first, next)))
            val actor = Actor("小雨", priority = 1)
            db.actors(first, listOf(actor.withHubBinding(fishScope, voice.encode())))
            db.actors(next, listOf(actor))
            val reused = fishCast(db, api, db.chapters(next).single(),
                listOf(Cue(1, "晚安。", actor.name)), cfg) {}
            assertEquals(voice, reused.getValue(actor.name).fishVoice())
        }
        assertTrue(sent.isEmpty())
        assertTrue(runCatching { api.fish.createPrivate(cfg.fish.key,"小雨",
            List(21) { VoiceSample(audio,"wav",500) }, "test") }.isFailure)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun signedSampleSurvivesAColdRestartAndMissingNarratorSearchFallsBackAutomatically() = runBlocking {
        val api = service { req ->
            val result = when {
                req.url.encodedPath == "/apikey/self" -> """{"effective_scopes":["*"]}"""
                req.url.queryParameter("title") != null -> """{"items":[]}"""
                req.url.encodedPath == "/model" && req.method == "GET" ->
                    """{"items":[{"_id":"$narrator","title":"青","type":"tts","state":"trained","visibility":"public"}]}"""
                req.url.encodedPath == "/v1/voice-design" ->
                    """{"candidates":[{"audio_base64":"$encoded","signature":"v1:abc"}]}"""
                else -> privateVoice
            }
            req.reply(result.toByteArray(),"application/json")
        }
        assertEquals(narrator, api.fish.connect(FishSettings(key="test")).voice)
        val file = android.util.AtomicFile(java.io.File(app.cacheDir, "new-design"))
        FishDraft(api.fish.design("test","描述","天气晴朗。","zh",1)).write(file)
        val draft = checkNotNull(FishDraft.read(file))
        assertEquals(guest, draft.save(api.fish,cfg,"小雨").id)
        val upload = sent.single { it.url.encodedPath == "/model" && it.method == "POST" }
        val part = upload.multipart().parts.single {
            it.headers!!["Content-Disposition"]!!.contains("name=\"voice_design_signatures\"")
        }
        assertEquals("v1:abc", Buffer().also { part.body.writeTo(it) }.readUtf8())
    }

    @Test
    fun generateTwoCompareThenSaveExactlyOnePrivateSampleForOneCharge() = runBlocking {
        val api = service { req ->
            when (req.url.encodedPath) {
                "/v1/voice-design" -> req.samples(2)
                "/model" -> req.reply(privateVoice.toByteArray(), "application/json", 201)
                else -> req.reply(privateVoice.toByteArray(), "application/json")
            }
        }
        Library(app).use { db ->
            val samples = api.fishSamples(db, 0L, designing, "自然温柔的女声", "早上好。", "zh", 2)
            assertEquals(2, samples.size)
            val request = sent.remove()
            assertEquals("voice-design-1", request.header("model"))
            assertEquals("早上好。", request.json().getString("reference_text"))
            assertEquals(2, request.json().getInt("n"))
            assertArrayEquals(audio, samples[1].bytes)
            val draft = FishDraft(samples[1].bytes)
            val v = draft.save(api.fish, designing, "小雨")
            assertEquals(guest, v.id)
            assertEquals("小雨", v.prompt)
            val upload = sent.remove()
            assertEquals("POST", upload.method)
            assertEquals("/model", upload.url.encodedPath)
            val parts = upload.multipart().parts.associate { part ->
                part.headers!!["Content-Disposition"]!!.substringAfter("name=\"").substringBefore('"') to
                    Buffer().also { part.body.writeTo(it) }.readByteArray()
            }
            assertEquals("private", parts.getValue("visibility").decodeToString())
            assertEquals("小雨", parts.getValue("title").decodeToString())
            assertArrayEquals(samples[1].bytes, parts.getValue("voices"))
            assertEquals("/model/$guest", sent.remove().url.encodedPath)
            assertTrue(sent.isEmpty())
            val charge = db.charges().single().charge
            assertEquals("voice-design-1", charge.meter.model)
            assertEquals(1L, charge.quantity)
            assertEquals(.072, charge.high, 1e-9)
        }
    }

    @Test
    fun automaticDesignChecksWriteAccessEvenWithAnExistingNarrator() = runBlocking {
        val api = service { r ->
            r.reply("""{"effective_scopes":["tts:write","voice_design:write","models:read"]}""".toByteArray(), "application/json")
        }
        Library(app).use { db ->
            val book = db.add(Importer.text("晴", "早安。"))
            val ch = db.chapters(book).single()
            val lines = listOf(Cue(1, "早安。", "晨晨"))
            db.append(ch, Page(listOf(Actor("晨晨", priority = 1)), lines), 1)
            val failure = runCatching { fishCast(db, api, ch, lines, designing) {} }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("音色库读写权限"))
            assertEquals("/apikey/self", sent.single().url.encodedPath)
            assertTrue(db.charges().isEmpty())
            assertNull(db.cast(book).single { it.name == "晨晨" }.fishVoice())
        }
    }

    @Test
    fun designLimitAndBudgetAreSharedAndExistingVoicesSurviveAcrossVolumes() = runBlocking {
        val public = "3".repeat(32)
        val api = service { r ->
            when {
                r.url.encodedPath == "/apikey/self" -> r.reply("""{"effective_scopes":["*"]}""".toByteArray(), "application/json")
                r.url.encodedPath == "/v1/voice-design" -> r.samples()
                r.method == "GET" && r.url.encodedPath == "/model" ->
                    r.reply("""{"items":[{"_id":"$public","type":"tts","state":"trained","visibility":"public"}]}""".toByteArray(), "application/json")
                else -> r.reply(privateVoice.toByteArray(), "application/json")
            }
        }
        Library(app).use { db ->
            val b = db.add(Importer.text("海风", "今天晴朗。\n出门吧。"))
            val next = db.add(Importer.text("山林", "海风吹来。"))
            val sid = db.saveSeries(Series(0,"四季",listOf(b,next)))
            val actors = listOf(Actor("小雨", priority=1, voice="moss-fixed"),Actor("阿海", priority=1))
            val lines = listOf(Cue(1,"今天晴朗。","小雨"), Cue(2,"出门吧。","阿海"))
            val ch = db.chapters(b).single()
            db.append(ch, Page(actors,lines), 2)
            val recorded = db.chapter(ch.id)!!
            val reviewed = db.reviewedVoices(listOf(recorded), designing)
            val estimate = db.estimateSpeech(listOf(recorded), designing)
            assertEquals(1, estimate.fishDesigns)
            assertEquals(1, reviewed.designs.size)
            assertEquals(1, reviewed.overLimit)
            assertTrue(estimate.fishNotice(designing).contains("0.01 美元"))
            assertTrue(sent.isEmpty())
            val settings = designing.copy(allowance = Allowance(.1))
            val batch = FishCasting()
            fishCast(db,api,recorded,lines.take(1),settings,batch) {}
            fishCast(db,api,recorded,lines.drop(1),settings,batch) {}
            assertEquals(.072, settings.allowance!!.total, 1e-9)
            assertEquals("moss-fixed", db.boundVoice(b,"小雨",false))
            assertEquals(guest, db.seriesPeople(sid).first { it.actor.name=="小雨" }.actor.fishVoice()!!.id)
            assertEquals(public, db.cast(b).first { it.name=="阿海" }.fishVoice()!!.id)
            val before = sent.size
            db.actors(next, actors)
            val again = fishCast(db,api,db.chapters(next).single(),lines,settings) {}
            assertEquals(guest, again.getValue("小雨").fishVoice()!!.id)
            assertEquals(before,sent.size)
            assertEquals(1,sent.count { it.url.encodedPath=="/v1/voice-design" })
            assertEquals(1,sent.count { it.url.encodedPath=="/model" && it.method=="POST" })
        }
    }

    @Test
    fun reviewedProductionUsesTheSavedPrivateIdAcrossVolumesWithoutBuyingAgain() = runBlocking {
        val api = service { r ->
            when (r.url.encodedPath) {
                "/apikey/self" -> r.reply("""{"effective_scopes":["*"]}""".toByteArray(), "application/json")
                "/v1/voice-design" -> r.samples()
                "/model", "/model/$guest" -> r.reply(privateVoice.toByteArray(), "application/json")
                "/v1/tts" -> r.reply(("ID3" + "a".repeat(4096)).toByteArray(), "audio/mpeg")
                else -> r.reply(byteArrayOf(), "application/json", 400)
            }
        }
        Library(app).use { db ->
            val words = listOf("海风吹过。", "沿着小路走吧。")
            val books = words.mapIndexed { i, line -> db.add(Importer.text("季节 $i", line)) }
            db.saveSeries(Series(0, "四季", books))
            val options = designing.copy(streaming = false)
            for ((index, book) in books.withIndex()) {
                val ch = db.chapters(book).single()
                val actor = Actor("小雨", priority = 1, brief = "年轻温柔的女声")
                db.append(ch, Page(listOf(actor), listOf(Cue(1, words[index], actor.name))), 1)
                db.enqueue(listOf(ch.id), REVIEWED_AUDIO)
                val plan = db.reviewedVoices(listOf(db.pending()!!), options)
                assertEquals(1 - index, plan.designs.size)
                Studio(db, api, { 1200L }, interval = 0L).produce(db.pending()!!, options) {}
                db.finish(ch.id)
                assertTrue(db.lines(ch.id).all(db::hasClip))
                assertEquals(guest, db.cast(book).single { it.name == actor.name }.fishVoice()!!.id)
            }
            assertEquals(1, sent.count { it.url.encodedPath == "/v1/voice-design" })
            assertEquals(1, sent.count { it.url.encodedPath == "/model" && it.method == "POST" })
            val spoken = sent.filter { it.url.encodedPath == "/v1/tts" }
            assertEquals(listOf(guest, guest), spoken.map { it.json().getString("reference_id") })
        }
    }

    @Test
    fun noPurchaseOnMissingBudgetRateInsufficientFundsOrSecretInPrompt() = runBlocking {
        val api = service { it.samples() }
        Library(app).use { db ->
            for (bad in listOf(cfg.copy(allowance = Allowance(1.0)), designing.copy(allowance = Allowance(.01)))) {
                assertTrue(runCatching { api.fishSamples(db,0,bad,"明亮","早安。","zh",1) }.isFailure)
            }
            assertTrue(runCatching { api.fishSamples(db,0,designing,cfg.fish.key,"早安。","zh",1) }.isFailure)
            assertTrue(sent.isEmpty())
            val limited = service { it.reply(byteArrayOf(), "application/json", 429) }
            val budget = Allowance(1.0)
            assertTrue(runCatching {
                limited.fishSamples(db,0,designing.copy(allowance=budget),"明亮","早安。","zh",1)
            }.isFailure)
            assertEquals(0.0,budget.total,0.0)
            assertTrue(db.charges().isEmpty())
        }
    }

    @Test
    fun ambiguousPrivateUploadResumesByReceiptWithoutRegenerationOrTitleGuess() = runBlocking {
        var receipt = ""
        val api = service { r ->
            when {
                r.url.encodedPath == "/apikey/self" -> r.reply("""{"effective_scopes":["*"]}""".toByteArray(), "application/json")
                r.url.encodedPath == "/v1/voice-design" -> r.samples()
                r.method == "POST" -> {
                    val part = r.multipart().parts.single {
                        it.headers!!["Content-Disposition"]!!.contains("name=\"description\"")
                    }
                    receipt = Buffer().also { part.body.writeTo(it) }.readUtf8()
                    throw java.net.SocketTimeoutException("no acknowledgement")
                }
                r.url.encodedPath == "/model" -> {
                    val correct = JSONObject(privateVoice).put("description",receipt)
                    val other = JSONObject(privateVoice).put("_id",narrator)
                    val result = if (r.url.queryParameter("page_number") == "1")
                        """{"items":[$other],"has_more":true}""" else """{"items":[$correct],"has_more":false}"""
                    r.reply(result.toByteArray(),"application/json")
                }
                else -> r.reply(privateVoice.toByteArray(),"application/json")
            }
        }
        Library(app).use { db ->
            val b = db.add(Importer.text("雨天", "今天下雨了。"))
            val ch = db.chapters(b).single()
            val lines = listOf(Cue(1,"今天下雨了。","小雨"))
            db.append(ch,Page(listOf(Actor("小雨",priority=1)),lines),1)
            assertTrue(runCatching { fishCast(db,api,ch,lines,designing) {} }.isFailure)
            assertTrue(receipt.isNotBlank())
            assertNull(db.cast(b).first{ it.name=="小雨" }.fishVoice())
            val result = fishCast(db,api,ch,lines,designing) {}
            assertEquals(guest,result.getValue("小雨").fishVoice()!!.id)
            assertEquals(2,sent.count { it.method=="POST" })
            assertEquals(listOf("1","2"), sent.filter { it.url.queryParameter("self") == "true" }
                .map { it.url.queryParameter("page_number") })
            assertEquals(1,db.charges().size)
        }
    }

    @Test
    fun ambiguousDesignBlocksFurtherChargesEvenFromTheNextVolume() = runBlocking {
        val api = service { request ->
            if (request.url.encodedPath == "/apikey/self")
                request.reply("""{"effective_scopes":["*"]}""".toByteArray(), "application/json")
            else throw java.net.SocketTimeoutException("design reply lost")
        }
        val options = designing.copy(allowance = Allowance(.30))
        val lines = listOf(Cue(1,"今天下雨了。","小雨"))
        val actor = Actor("小雨", priority=1, brief="年轻女性，温和细腻。")
        val next = Library(app).use { db ->
            val b = db.add(Importer.text("第一卷", "今天下雨了。"))
            val other = db.add(Importer.text("第二卷", "明天会放晴。"))
            db.saveSeries(Series(0, "四季", listOf(b, other)))
            val ch = db.chapters(b).single()
            db.append(ch, Page(listOf(actor), lines), 1)
            db.actors(other, listOf(actor))
            val failure = runCatching { fishCast(db, api, ch, lines, options) {} }.exceptionOrNull()
            assertTrue(failure is NetworkDrop && failure.uncertain)
            assertEquals(.072, options.allowance!!.total, 1e-9)
            other
        }
        Library(app).use { db ->
            val ch = db.chapters(next).single()
            val err = runCatching { fishCast(db, api, ch, lines, options) {} }.exceptionOrNull()
            assertTrue(err.toString(), "设计结果待核对" in err?.message.orEmpty())
            assertEquals(.072, options.allowance!!.total, 1e-9)
            assertEquals(1, sent.count { it.method == "POST" })
            assertTrue(db.charges().isEmpty())
        }
    }

    @Test
    fun cancellationDuringConfirmedLimitReleasesDesignReservationAndAllowsResume() = runBlocking {
        var blocked = true
        val api = service { r ->
            when (r.url.encodedPath) {
                "/apikey/self" -> r.reply("""{"effective_scopes":["*"]}""".toByteArray(), "application/json")
                "/v1/voice-design" -> if (blocked) r.reply(byteArrayOf(), "application/json", 429).newBuilder()
                    .header("Retry-After", "30").build() else r.samples()
                else -> r.reply(privateVoice.toByteArray(), "application/json")
            }
        }
        val waiting = CompletableDeferred<Unit>()
        val network = ProductionNetwork(MutableStateFlow(true), {}, { if ("429" in it) waiting.complete(Unit) })
        Library(app).use { db ->
            val book = db.add(Importer.text("天色", "明天会放晴。"))
            val ch = db.chapters(book).single()
            val lines = listOf(Cue(1, "明天会放晴。", "小雨"))
            db.append(ch, Page(listOf(Actor("小雨", priority=1)), lines), 1)
            val options = designing.copy(allowance = Allowance(.072))
            val worker = launch(network) { fishCast(db, api, ch, lines, options) {} }
            withTimeout(5000) { waiting.await() }
            worker.cancelAndJoin()
            assertEquals(0.0, options.allowance!!.total, 1e-9)
            assertTrue(db.charges().isEmpty())
            assertEquals(1, sent.count { it.method == "POST" })
            blocked = false
            val cast = fishCast(db, api, ch, lines, options) {}
            assertEquals(guest, cast.getValue("小雨").fishVoice()!!.id)
            assertEquals(.072, options.allowance!!.total, 1e-9)
            assertEquals(1, db.charges().size)
        }
    }

    @Test
    fun safeDesignFailuresRefundAndAllowResume() = runBlocking {
        var attempts = 0
        val api = service { request ->
            when (request.url.encodedPath) {
                "/apikey/self" -> request.reply("""{"effective_scopes":["*"]}""".toByteArray(), "application/json")
                "/v1/voice-design" -> when (++attempts) {
                    1 -> throw java.net.UnknownHostException()
                    2 -> request.reply(byteArrayOf(), "application/json", 402)
                    else -> request.samples()
                }
                else -> request.reply(privateVoice.toByteArray(), "application/json")
            }
        }
        Library(app).use { db ->
            val b = db.add(Importer.text("新雨", "今天下雨了。"))
            val ch = db.chapters(b).single()
            val lines = listOf(Cue(1, "今天下雨了。", "小雨"))
            db.append(ch, Page(listOf(Actor("小雨", priority=1)), lines), 1)
            val options = designing.copy(allowance = Allowance(.072))
            repeat(2) {
                val err = runCatching { fishCast(db, api, ch, lines, options) {} }.exceptionOrNull()
                assertTrue(err.toString(), err is Exception && err.notSubmitted())
                assertEquals(0.0, options.allowance!!.total, 1e-9)
                assertTrue(db.charges().isEmpty())
            }
            val done = fishCast(db, api, ch, lines, options) {}
            assertEquals(guest, done.getValue("小雨").fishVoice()!!.id)
            assertEquals(.072, options.allowance!!.total, 1e-9)
            assertEquals(1, db.charges().size)
        }
    }

    @Test
    fun emptyPoolLeavesRolesUnboundAndRetrySelectsDistinctVoicesByLanguageAcrossPages() = runBlocking {
        var online = false
        val third = "3".repeat(32)
        val api = service { request ->
            val locale = request.url.queryParameter("language")
            val nextPage = request.url.queryParameter("page_number") == "2"
            val pick = if (!nextPage) narrator else if (locale == "en") third else guest
            val data = if (!online) """{"items":[]}""" else
                """{"has_more":${!nextPage},"items":[{"_id":"$pick","type":"tts","state":"trained","visibility":"public"}]}"""
            request.reply(data.toByteArray(), "application/json")
        }
        Library(app).use { db ->
            val b = db.add(Importer.text("相遇", "你好。\nHello!"))
            val ch = db.chapters(b).single()
            val lines = listOf(Cue(1, "你好。", "小雨"), Cue(2, "Hello!", "安娜", lang = "English"))
            db.append(ch, Page(listOf(Actor("小雨"), Actor("安娜")), lines), 2)
            val failure = runCatching { fishCast(db, api, ch, lines, cfg) {} }.exceptionOrNull()
            assertTrue(failure.toString(), "独立音色" in failure?.message.orEmpty())
            assertTrue(db.cast(b).all { it.fishVoice() == null })
            online = true
            val roles = fishCast(db, api, ch, lines, cfg) {}
            assertEquals(guest, roles.getValue("小雨").fishVoice()!!.id)
            assertEquals(third, roles.getValue("安娜").fishVoice()!!.id)
            assertEquals(2, sent.count { it.url.queryParameter("page_number") == "2" })
            assertTrue(sent.all { it.method == "GET" })
            assertTrue(db.charges().isEmpty())
        }
    }

    @Test
    fun fishRetriesOnlyConfirmedTemporaryLimitsAndNeverChangesModel() = runBlocking {
        val take = FishSpeech.render(Cue(1,"听见了。"),cfg.soloBinding(),cfg)
        val api = service { r ->
            if (sent.size == 1) r.reply(byteArrayOf(), "application/json", 429).newBuilder()
                .header("x-fish-error-code", "concurrency_exceeded").build()
            else r.reply(("ID3" + "x".repeat(160)).toByteArray(),"audio/mpeg")
        }
        assertEquals(163, FishSpeech.synthesize(api,take,cfg).size)
        assertEquals(2,sent.size)
        assertTrue(sent.all { it.header("model") == cfg.fish.model.id && it.body!!.isOneShot() })
        sent.clear()
        val quota = service { r ->
            r.reply(byteArrayOf(), "application/json", 429).newBuilder()
                .header("x-fish-error-code", "insufficient_quota").header("Retry-After", "0").build()
        }
        val error = runCatching { FishSpeech.synthesize(quota,take,cfg) }.exceptionOrNull()
        assertTrue(error is ServiceError && !error.temporaryLimit)
        assertEquals(1,sent.size)
    }

    @Test
    fun connectionChecksSpeechScopeAndDoesNotChargeOrReplaceTheSelectedNarrator() = runBlocking {
        val restricted = service {
            it.reply("""{"effective_scopes":["models:read"]}""".toByteArray(), "application/json")
        }
        assertTrue(runCatching { restricted.fish.connect(cfg.fish) }.isFailure)
        assertEquals("/apikey/self", sent.remove().url.encodedPath)
        val api = service {
            val body = when (it.url.encodedPath) {
                "/apikey/self" -> """{"effective_scopes":["tts:write","models:read","models:write","voice_design:write"]}"""
                "/model" -> """{"items":[{"_id":"$guest","title":"云","type":"tts","state":"trained","visibility":"public"}]}"""
                else -> throw IOException("unexpected")
            }
            it.reply(body.toByteArray(), "application/json")
        }
        assertEquals(cfg.fish, api.fish.connect(cfg.fish))
        assertEquals(1, sent.size)
        assertEquals(guest, api.fish.connect(FishSettings(key = cfg.fish.key)).voice)
        assertEquals(3, sent.size)
        assertTrue(sent.all { it.method == "GET" })
        assertFalse(cfg.fish.toString().contains(cfg.fish.key))
        val speechOnly = service {
            it.reply("""{"effective_scopes":["tts:write"]}""".toByteArray(), "application/json")
        }
        assertTrue(runCatching { speechOnly.fish.connect(cfg.fish) }.isFailure)
        val off = cfg.fish.copy(design = false, auto = false)
        assertTrue(runCatching { speechOnly.fish.connect(off.copy(voice = "")) }.isFailure)
        assertEquals(off, speechOnly.fish.connect(off))
        assertTrue(sent.all { it.method == "GET" })
    }

    @Test
    fun listeningDoesNotPurchaseAudioAgainAfterAnAmbiguousFailure() = runBlocking {
        val api = service { throw java.net.SocketTimeoutException("timeout after sending") }
        Library(app).use { db ->
            val id = db.add(Importer.text("小路", "雨停了。"))
            val ch = db.chapters(id).single()
            db.append(ch, Page(db.cast(id), listOf(Cue(1, db.body(ch.id)))), 1)
            val studio = Studio(db, api, { 1200L }, 0)
            val error = runCatching {
                studio.bufferChapter(db, AutoTarget(ch, 1), cfg, listOf(0L, 0L)) {}
            }.exceptionOrNull()
            assertTrue(error is NetworkDrop && error.uncertain)
            assertEquals(1, sent.size)
            assertFalse(db.chapter(ch.id)!!.done)
        }
    }

    @Test
    fun listOnlyUsableVoicesAndKeepAccountScopesSeparate() = runBlocking {
        val response = """{"has_more":true,"items":[
          {"_id":"$narrator","title":"海岸","type":"tts","state":"trained","visibility":"public","tags":["female","young"]},
          {"_id":"$guest","title":"云","type":"tts","state":"trained","visibility":"private"},
          {"_id":"$guest","type":"asr","state":"trained","visibility":"public"},
          {"_id":"$guest","type":"tts","state":"training","visibility":"public"},
          {"_id":"invalid","type":"tts","state":"trained","visibility":"public"}]}"""
        val api = service { it.reply(response.toByteArray(), "application/json") }
        val page = api.fish.voices(cfg.fish.key, "月光 & 夜", page = 3, language = "zh")
        assertTrue(page.more)
        assertEquals("female", page.voices.single().gender)
        val url = sent.remove().url
        assertEquals("/model", url.encodedPath)
        assertEquals("月光 & 夜", url.queryParameter("title"))
        assertEquals("3", url.queryParameter("page_number"))
        assertNull(url.queryParameter("self"))
        val mine = api.fish.voices(cfg.fish.key, mine = true)
        assertTrue(mine.voices.size == 2 && mine.voices.all { it.personal })
        assertEquals("true", sent.remove().url.queryParameter("self"))
    }

    @Test
    fun modelIsExplicitAndPaidFallbackIsForbidden() = runBlocking {
        val api = service { it.reply(("ID3" + "a".repeat(140)).toByteArray(), "audio/mpeg") }
        val voice = cfg.soloBinding()
        val hashes = mutableSetOf<String>()
        assertEquals("s3-pro-free", cfg.fish.model.id)
        for (model in FishModel.entries) {
            val options = cfg.copy(fish = cfg.fish.copy(model = model))
            val take = FishSpeech.render(Cue(1, "你好。", mood = 1), voice, options)
            assertTrue(hashes.add(take.cacheKey))
            FishSpeech.synthesize(api, take, options)
            val request = sent.remove()
            assertEquals("https://api.fish.audio/v1/tts", request.url.toString())
            assertEquals(model.id, request.header("model"))
            assertEquals("Bearer " + cfg.fish.key, request.header("Authorization"))
            val payload = request.json()
            assertEquals(setOf("format", "text", "reference_id"), payload.keys().asSequence().toSet())
            assertEquals(narrator, payload.getString("reference_id"))
            assertEquals("[happy]你好。", payload.getString("text"))
            assertEquals(16, take.characters)
            assertFalse(payload.toString().contains("token"))
        }
        val bad = cfg.fish.encode().put("model", "s3-pro-fre")
        assertTrue(runCatching { FishSettings.decode(bad, cfg.fish.key) }.isFailure)
        val free = FishSpeech.render(Cue(1, "试音。"), voice, cfg)
        val changed = cfg.copy(fish = cfg.fish.copy(model = FishModel.S3))
        assertTrue(runCatching { FishSpeech.synthesize(api, free, changed) }.isFailure)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun errorResponsesDoNotTriggerAnotherPurchaseOrLeakCredentials() = runBlocking {
        val take = FishSpeech.render(Cue(1, "晚安。"), cfg.soloBinding(), cfg)
        for (code in listOf(401, 402, 403, 429, 503, 307, 200)) {
            val api = service {
                it.reply(cfg.fish.key.toByteArray(), "application/json", code)
                    .newBuilder().header("Location", "https://example.org/audio").build()
            }
            val error = runCatching { FishSpeech.synthesize(api, take, cfg) }.exceptionOrNull()
            assertNotNull(error)
            if (code != 200) assertEquals(code, (error as ServiceError).code)
            assertFalse(error.toString().contains(cfg.fish.key))
            assertEquals(1, sent.size)
            sent.clear()
        }
        val dropped = service { throw IOException("lost") }
        assertTrue(runCatching { FishSpeech.synthesize(dropped, take, cfg) }.exceptionOrNull() is NetworkDrop)
        assertEquals(1, sent.size)
    }

    @Test
    fun dictionaryAndPausesCountTowardTheBillButNotTimingWeights() {
        val options = cfg.copy(dict = "银行=yin2 hang2")
        val cue = Cue(1, "「银行」关门了。", mood = 1, pause = 8,
            hints = LineHints(pauses = listOf(3 to 3), readings = listOf("银行" to "yin2 xing2")))
        val take = FishSpeech.render(cue, options.soloBinding(), options)
        val input = FishSpeech.text(take)
        assertEquals("[happy]<|phoneme_start|>yin2<|phoneme_end|><|phoneme_start|>hang2<|phoneme_end|>" +
            "[break]关门了。[long-break]", input)
        assertEquals(5, FishSpeech.weight(take))
        assertEquals(input.toByteArray().size, take.characters)
        assertEquals("[happy]回家吧。[long-break]", FishSpeech.input(cue.copy(speech = "回家吧。"), options))
        val literal = FishSpeech.input(Cue(2, "书上写了[angry]和<|speaker:1|>。"), options)
        assertFalse(literal.contains("[angry]") || literal.contains("<|speaker:1|>"))
    }

    @Test
    fun punctuationOnlyLinesPreserveTheirTimelineWithoutACloudCall() = runBlocking {
        val api = service { throw IOException("no synthesis expected") }
        Library(app).use { db ->
            val id = db.add(Importer.text("短暂停顿", "「……」"))
            val ch = db.chapters(id).single()
            db.append(ch, Page(db.cast(id), listOf(Cue(1, db.body(ch.id)))), 1)
            val scripted = checkNotNull(db.chapter(ch.id))
            val estimate = db.estimateSpeech(listOf(scripted), cfg)
            assertEquals(1, estimate.silent)
            assertEquals(0, estimate.missing)
            Studio(db, api, { 80L }, 0).produce(scripted, cfg) {}
            assertEquals(SILENT_CLIP, db.lines(ch.id).single().clip)
            assertTrue(sent.isEmpty())
            assertFalse(emptyList<TextRule>().silences(Cue(1,"……",speech = "啊。"), cfg))
        }
    }

    @Test
    fun forecastAndChargeCountBytesOfTheRenderedInput() {
        val paid = cfg.copy(fish = cfg.fish.copy(model = FishModel.S3, exchange = "7.25"))
        val cues = listOf(Cue(1, "春风吹过。"), Cue(2, "雨停了。"))
        val single = Takes.plan(cues.take(1), mapOf(NARRATOR to paid.soloBinding()), paid.copy(streaming = true)).single()
        assertFalse(single.stream)
        assertEquals("mp3", single.request.body.getString("format"))
        val take = Takes.plan(cues, mapOf(NARRATOR to paid.soloBinding()), paid).single()
        assertTrue(take.stream)
        assertEquals("pcm", take.request.body.getString("format"))
        assertEquals(24000, take.request.body.getInt("sample_rate"))
        assertEquals("春风吹过。\n雨停了。", take.request.body.getString("text"))
        assertEquals(28, take.request.characters)
        val charge = paid.speechCharge(take.request.characters)
        assertEquals("字节", charge.meter.unit)
        assertEquals(28 * 15.0 * 7.25 / 1e6, charge.high, 1e-12)
        assertTrue(paid.fish.copy(exchange = "").charge(28).incomplete)
        assertEquals(0.0, cfg.speechCharge(28).high, 0.0)
        assertFalse(cfg.speechCharge(28).incomplete)
    }

    @Test
    fun encryptedSettingsAndPortableKeysRespectTheSelectedEngine() {
        val cfg = designing.copy(fish = designing.fish.copy(designRank = 3))
        val aes = KeyGenerator.getInstance("AES").generateKey()
        val store = Vault(app) { aes }
        store.save(cfg)
        val prefs = app.getSharedPreferences("options", 0)
        assertFalse(prefs.all.toString().contains(cfg.fish.key))
        assertEquals(cfg.fish, store.read().fish)
        val services = ArchiveServices(store, EngineStore(app) { aes })
        val backup = services.collect()!!
        assertEquals("fish", backup.getString("speech"))
        assertEquals(cfg.fish.key, backup.getJSONObject("fish").getString("key"))
        store.save(Options())
        services.prepare(backup).forEach { assertTrue(it.commit()) }
        assertTrue(store.read().usesFish)
        assertEquals(cfg.fish, store.read().fish)
        assertEquals(cfg.moss, store.read().moss)
        val old = JSONObject().put("moss","old-token").put("speech","moss")
        services.prepare(old).forEach { assertTrue(it.commit()) }
        assertEquals(MossSpeech, store.read().provider)
        assertEquals(cfg.fish, store.read().fish)
        assertTrue(runCatching { store.save(cfg.copy(direction = cfg.fish.key)) }.isFailure)
    }

    @Test
    fun freeProfilesRequireOptInForPaidDesignAndRespectSavedSettings() {
        val old = JSONObject().put("model", cfg.fish.model.id)
        assertFalse(FishSettings.decode(old, "").design)
        assertTrue(FishSettings.decode(old.put("design", true), "").design)
        assertTrue(FishSettings(model = FishModel.DRAMA).design)
        val aes = KeyGenerator.getInstance("AES").generateKey()
        val store = Vault(app) { aes }
        assertFalse(store.read().fish.design)
        val off = cfg.copy(fish = cfg.fish.copy(design = false))
        store.save(off)
        assertEquals(off.fish, store.read().fish)
        val archive = ArchiveServices(store, EngineStore(app) { aes })
        val backup = archive.collect()!!
        store.save(designing)
        assertTrue(store.read().fish.design)
        archive.prepare(backup).forEach { assertTrue(it.commit()) }
        assertEquals(off.fish, store.read().fish)
    }

    @Test
    fun automaticCastingRespectsManualBindingsAndNeverCreatesVoices() = runBlocking {
        val api = service {
            it.reply("""{"items":[{"type":"tts","state":"trained","_id":"$guest","title":"晴天",
                "visibility":"public","tags":["female","young"]}]}""".toByteArray(), "application/json")
        }
        Library(app).use { db ->
            val id = db.add(Importer.text("月光", "起风了。\n回家吧。"))
            val ch = db.chapters(id).single()
            val rows = listOf(Cue(1, "起风了。"), Cue(2, "回家吧。", role = "小夏"))
            val actors = listOf(Actor(NARRATOR, voice = "moss-original"), Actor("小夏",gender = "female"))
            db.append(ch, Page(actors, rows), 2)
            val cast = fishCast(db,api,ch,rows,cfg) {}
            assertEquals(narrator, cast.getValue(NARRATOR).fishVoice()!!.id)
            assertEquals(guest, cast.getValue("小夏").fishVoice()!!.id)
            val role = db.cast(id).first { it.name == "小夏" }
            db.changeActor(id, role.withHubBinding(fishScope, cfg.soloBinding()))
            val again = fishCast(db,api,ch,rows,cfg) {}
            assertEquals(narrator, again.getValue("小夏").fishVoice()!!.id)
            assertEquals(1, sent.size)
            assertEquals("GET", sent.single().method)
            assertEquals("moss-original", db.boundVoice(id, NARRATOR, false))
        }
    }
}
