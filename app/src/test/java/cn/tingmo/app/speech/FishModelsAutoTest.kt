package cn.tingmo.app

import android.app.Application
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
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

/** Start with raw prose and no narrator, then open a new Studio for the next volume. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FishModelsAutoTest {
    private val narrator = "1".repeat(32)
    private val designed = "2".repeat(32)
    private val support = "3".repeat(32)
    private val manual = "4".repeat(32)
    private val brief = "标准普通话，清亮年轻的女声，吐字自然，语速适中。"
    private val marking = """
        {"last":5,
         "r":[["林夏","female","adult","清亮",[],1],
              ["老方","male","elder","低沉",[],0],
              ["阿晴","female","adult","温柔",[],1]],
         "m":[[3,"林夏",0,0,0],[4,"老方",0,0,0],[5,"阿晴",0,0,0]]}
    """.trimIndent()
    private val pcm = ByteArray(96000) { if (it % 2 == 0) 0 else 2 }
    private val wav = Base64.getEncoder().encodeToString(Pcm(24000, pcm, 0).wav())

    private fun Request.json() = JSONObject(Buffer().also { body!!.writeTo(it) }.readUtf8())

    private fun Request.reply(data: ByteArray, mime: String): Response =
        Response.Builder().request(this).protocol(Protocol.HTTP_1_1).code(200)
            .message("fixture").body(data.toResponseBody(mime.toMediaType())).build()

    private fun Request.answer(): Response {
        val privateModel = """{"_id":"$designed","title":"林夏","type":"tts","visibility":"private","state":"trained"}"""
        val data = when (url.encodedPath) {
            "/apikey/self" -> """{"effective_scopes":["tts:write","models:read","models:write","voice_design:write"]}"""
            "/chat/completions" -> {
                val prompt = json().getJSONArray("messages").getJSONObject(1).getString("content")
                val content = if (JSONObject(prompt).has("roles"))
                    """{"voices":[[1,"$brief"]]}""" else marking
                """{"choices":[{"finish_reason":"stop","message":{"content":${JSONObject.quote(content)}}}],
                    "usage":{"prompt_tokens":30,"completion_tokens":10}}"""
            }
            "/v1/voice-design" -> """{"candidates":[{"audio_base64":"$wav","duration_ms":2000}]}"""
            "/model/$designed" -> privateModel
            "/model" -> when {
                method == "POST" -> privateModel
                url.queryParameter("title") == "旁白" ->
                    """{"items":[{"_id":"$narrator","title":"讲述者","type":"tts","visibility":"public","state":"trained"}]}"""
                else -> """{"items":[
                    {"_id":"$support","title":"老船长","type":"tts","visibility":"public","state":"trained","tags":["male","old"]}
                ]}"""
            }
            "/v1/tts" -> return if (json().getString("format") == "pcm")
                reply(pcm, "audio/pcm")
            else reply(("ID3" + "x".repeat(4096)).toByteArray(), "audio/mpeg")
            else -> throw java.io.IOException("Unexpected fixture path " + url.encodedPath)
        }
        return reply(data.toByteArray(), "application/json")
    }

    @Test
    fun everyModelCastsFromRawChaptersAndReusesAllFourVoiceSources() = runBlocking {
        Library(RuntimeEnvironment.getApplication()).use { db ->
            for (model in FishModel.entries) {
                val calls = ConcurrentLinkedQueue<Request>()
                val api = Cloud(OkHttpClient.Builder().addInterceptor { chain ->
                    val request = chain.request()
                    calls.add(request)
                    request.answer()
                }.build())
                val settings = api.fish.connect(FishSettings(key = "fixture-fish", model = model, design = true))
                val cfg = Options(llm = "fixture-analysis", provider = FishSpeech, fish = settings)
                assertEquals(model.id, narrator, settings.voice)
                val ids = listOf("春", "秋").map { season ->
                    val text = """
                        第${model.ordinal + 1}阵${season}风吹过山谷。
                        ${season}雨落在窗前。
                        「我喜欢${season}天。」
                        「那是${season}季的风。」
                        「去看${season}季的花吧。」
                    """.trimIndent()
                    db.add(Importer.text(model.id + season, text))
                }
                db.saveSeries(Series(0, model.id, ids))
                val fixed = Actor("阿晴", priority = 1, voice = "moss-kept")
                    .withHubBinding(fishScope, CustomVoice(manual, "用户选择").encode())
                db.actors(ids.first(), listOf(fixed))

                for (id in ids) {
                    val ch = db.chapters(id).single()
                    assertTrue(db.lines(ch.id).isEmpty())
                    Studio(db, api, { 1000L }, interval = 0L).produce(ch, cfg, automatic = true) {}
                    val rows = db.lines(ch.id)
                    assertEquals(listOf(NARRATOR, NARRATOR, "林夏", "老方", "阿晴"), rows.map { it.role })
                    assertTrue(model.id, db.chapter(ch.id)!!.done && rows.all(db::hasClip))
                    val cast = db.cast(id).associateBy { it.name }
                    assertEquals("moss-kept", cast.getValue("阿晴").voice)
                    assertEquals(manual, cast.getValue("阿晴").fishVoice()!!.id)
                    assertEquals(designed, cast.getValue("林夏").fishVoice()!!.id)
                    assertEquals(support, cast.getValue("老方").fishVoice()!!.id)
                }

                // Two marking calls, a single automatic brief and one purchase for the series.
                assertEquals(model.id, 3, calls.count { it.url.encodedPath == "/chat/completions" })
                val design = calls.single { it.url.encodedPath == "/v1/voice-design" }
                assertEquals(model.id, brief, design.json().getString("instruction"))
                assertEquals(1, calls.count { it.url.encodedPath == "/model" && it.method == "POST" })
                assertEquals(2, calls.count { it.url.encodedPath == "/model" && it.method == "GET" })
                val tts = calls.filter { it.url.encodedPath == "/v1/tts" }
                assertTrue(model.id, tts.all { it.header("model") == model.id })
                val voices = listOf(narrator, designed, support, manual)
                assertEquals(model.id, voices + voices, tts.map { it.json().getString("reference_id") })
                assertEquals(2, tts.count { it.json().getString("format") == "pcm" })
            }
        }
    }
}
