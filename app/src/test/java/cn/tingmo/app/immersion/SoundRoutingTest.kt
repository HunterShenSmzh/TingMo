package cn.tingmo.app

import android.app.Application
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SoundRoutingTest {
    @get:Rule val tmp = TemporaryFolder()
    private val library = DirectorLibrary(ScoreLibrary.Original, EffectLibrary.Empty, true)
    private val lines = listOf(Cue(1, "雨落在屋檐上。", duration = 4000))
    private val chapter = Chapter(2, 1, 1, "雨天", 7, 1, 1, 1, 4000, 0, "")
    private val answer = """{"music":[{"name":"静谧","p":1,"a":""}],"beds":[],"shots":[],"stings":[]}"""

    @Test fun addingPacksKeepsTheExistingPaidPlanButChangingTextDoesNot() {
        val old = DirectorLibrary(ScoreLibrary.Original, EffectLibrary.Empty, mapOf("rain" to "雨夜"))
        val expanded = DirectorLibrary(ScoreLibrary.Original,
            EffectLibrary.parse("wd_floor\t${"a".repeat(64)}\tshot\t踱步\t来回踱步"),
            mapOf("rain" to "雨夜", "env_clock" to "摆钟滴答"))
        val store = ChapterSoundPlans(tmp.root)
        val source = PlanSource.MODEL
        val plan = old.parse(answer, lines)
        store.write(chapter.id, source, store.key(chapter, lines, old, source), plan)
        assertEquals(plan.events, store.read(chapter, lines, source, expanded)?.events)
        assertNull(store.read(chapter, listOf(Cue(1, "屋檐下没人。")), source, expanded))
    }

    @Test fun compatibleAndNativeEndpointsReturnTheSameSoundPlan() {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val host = "http://127.0.0.1:${server.port}"
            val api = Cloud(ds = "$host/native", mimoEndpoint = "$host/mimo/v1")
            val configs = listOf(
                Options(llm = "native") to "/native/chat/completions",
                Options(textApi = TextApi.MIMO, mimo = MiMoSettings(key = "mimo")) to
                    "/mimo/v1/chat/completions",
                Options(textApi = TextApi.OPENAI,
                    openAi = ChatEndpoint(ApiAccess("$host/open", "open"), "local-reader")) to
                    "/open/chat/completions",
                Options(textApi = TextApi.ANTHROPIC, anthropic =
                    ChatEndpoint(ApiAccess("$host/claude", "claude", "x-api-key"), "messages-model")) to
                    "/claude/messages",
            )
            val quoted = JSONObject.quote(answer)
            for ((cfg, path) in configs) {
                val response = if (cfg.textApi == TextApi.ANTHROPIC)
                    """{"stop_reason":"end_turn","content":[{"type":"text","text":$quoted}],"usage":{"input_tokens":30,"output_tokens":40}}"""
                else
                    """{"choices":[{"finish_reason":"stop","message":{"content":$quoted}}],"usage":{"prompt_tokens":30,"completion_tokens":40,"prompt_cache_hit_tokens":0,"prompt_cache_miss_tokens":30}}"""
                server.enqueue(MockResponse().setHeader("Content-Type","application/json").setBody(response))
                val usage = mutableListOf<Charge>()
                val result = runBlocking {
                    api.complete(library.request(cfg, "编排测试", lines), cfg) { usage += it }
                }
                val sent = checkNotNull(server.takeRequest(3, TimeUnit.SECONDS))
                assertEquals(path, sent.path)
                val body = JSONObject(sent.body.readUtf8())
                assertEquals(if (cfg.textApi == TextApi.DEEPSEEK) cfg.model else cfg.chat.model,
                    body.getString("model"))
                assertEquals(1, usage.size)
                assertEquals("calm", library.parse(result, lines).events.single().id)
            }
            assertEquals(4, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun manualChangesSurviveRetakesAndDiscardRestoresTheOldModelCache() {
        val store = ChapterSoundPlans(tmp.root)
        val model = library.parse(answer, lines)
        val modelKey = store.key(chapter, lines, library, PlanSource.MODEL)
        val manualKey = store.key(chapter, lines, library, PlanSource.MANUAL)
        store.write(chapter.id, PlanSource.MODEL, modelKey, model)
        store.write(chapter.id, PlanSource.MANUAL, manualKey, DirectorPlan(emptyList()))
        val reopened = ChapterSoundPlans(tmp.root)
        val retake = lines.map { it.copy(clip = "new", duration = 7800, role = "林川") }
        val changedPacks = DirectorLibrary(ScoreLibrary.Empty, EffectLibrary.Empty, false)
        assertEquals(manualKey, reopened.key(chapter, retake, changedPacks, PlanSource.MANUAL))
        assertTrue(reopened.read(chapter.id, PlanSource.MANUAL, manualKey)!!.events.isEmpty())
        val revised = lines.map { it.copy(text = "晴天。") }
        assertNull(reopened.read(chapter.id, PlanSource.MANUAL,
            reopened.key(chapter, revised, library, PlanSource.MANUAL)))
        reopened.discardManual(chapter.id)
        assertNull(reopened.read(chapter.id, PlanSource.MANUAL, manualKey))
        assertEquals(model.events, reopened.read(chapter.id, PlanSource.MODEL, modelKey)!!.events)
    }
}
