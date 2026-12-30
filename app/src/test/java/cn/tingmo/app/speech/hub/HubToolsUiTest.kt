package cn.tingmo.app

import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h760dp-normal-long-port-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HubToolsUiTest {
    @get:Rule val ui = returningReaderRule()
    private val server = MockWebServer()
    private val instances =
        """[
        {"id":"a","modelId":"stable_audio","status":"READY","instanceName":"A","backend":"cpu"},
        {"id":"b","modelId":"stable_audio","status":"READY","instanceName":"B","backend":"cpu"}
    ]"""

    private fun respond(json: String) = server.enqueue(MockResponse().setBody(json))

    private fun take(path: String) =
        checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)).also {
            assertEquals("/api/" + path, it.path)
        }

    private fun waitFor(label: String) {
        ui.waitUntil(10000) {
            ui.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Before
    fun start() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After
    fun stop() {
        server.shutdown()
    }

    @Test
    fun browseAllGroupsWithoutNetworkThenConfirmOnlyTheChosenInstance() {
        waitFor("导入第一本书")
        val reader = ViewModelProvider(ui.activity)[Reader::class.java]
        try {
            ui.runOnIdle { reader.go(Screen.Settings) }
            ui.onNodeWithText("语音合成").performScrollTo().performClick()
            ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("AudioCppHub"))
            ui.onNodeWithText("AudioCppHub").performClick()
            ui.onNodeWithText("服务器地址")
                .performScrollTo()
                .performTextReplacement("127.0.0.1:" + server.port)
            ui.onNodeWithText("音频工具").performScrollTo().performClick()
            ui.onNodeWithText("Hub 音频工具").assertIsDisplayed()
            ui.onNodeWithText("Citrinet ASR", substring = true).performClick()
            ui.onNodeWithText("Qwen3 ASR").performClick()
            ui.onNodeWithText("识别上下文（可选）").assertExists()
            ui.onNodeWithText("对齐").performClick()
            ui.onNodeWithText("逐字原文").assertExists()
            ui.onNodeWithText("识别上下文（可选）").assertDoesNotExist()
            ui.onNodeWithText("分离").performClick()
            ui.onNodeWithText("HTDemucs", substring = true).performClick()
            ui.onNodeWithText("Mel-Band RoFormer").performClick()
            ui.onNodeWithText("换声").performClick()
            ui.onNodeWithText("选择原音 WAV").assertExists()
            ui.onNodeWithText("选择参考音 WAV").assertExists()
            ui.onNodeWithText("Vevo 2").performClick()
            ui.onNodeWithText("换声 · 保留风格", substring = true).performClick()
            ui.onNodeWithText("参考音朗读").performClick()
            ui.onNodeWithText("文本").assertExists()
            ui.onNodeWithText("确认任务").assertIsNotEnabled()
            assertEquals(0, server.requestCount)

            respond(instances)
            ui.onNodeWithText("查找实例").performClick()
            waitFor("当前模型没有就绪实例")
            assertEquals("GET", take("instances").method)
            ui.onNodeWithText("音频生成").performClick()
            ui.onNodeWithText("选择参考音 WAV").assertDoesNotExist()
            ui.onNodeWithText("A · a", substring = true).performClick()
            ui.onNodeWithText("B · b", substring = true).performClick()
            ui.onNodeWithText("英文提示词").performScrollTo().performTextInput("rain")
            ui.onNodeWithText("确认任务").performScrollTo().assertIsEnabled().performClick()
            ui.onNodeWithText("发送到 Hub？").assertIsDisplayed()
            ui.onNodeWithText("取消").performClick()
            ui.waitForIdle()
            assertEquals(1, server.requestCount)

            val wave = Base64.getEncoder().encodeToString(Pcm(24000, ByteArray(400), 0).wav())
            respond(instances)
            respond("""{"id":"job","modelId":"stable_audio","instanceId":"b"}""")
            respond("""{"id":"job","modelId":"stable_audio","status":"DONE"}""")
            respond("""{"audio":"$wave"}""")
            ui.onNodeWithText("确认任务").performScrollTo().performClick()
            ui.onNodeWithText("发送并处理").performClick()
            waitFor("保存 WAV")
            ui.onNodeWithText("保存 WAV").performScrollTo().performClick()
            waitFor("同意并导出")
            ui.onNodeWithText("取消").performClick()
            assertEquals("GET", take("instances").method)
            val payload = JSONObject(take("tasks").body.readUtf8())
            assertEquals("b", payload.getString("instanceId"))
            assertEquals("rain", payload.getJSONObject("request").getString("text"))
            take("tasks/job")
            take("tasks/job/result")
            assertEquals(5, server.requestCount)
            ui.onNodeWithText("返回工具").performClick()
            ui.onNodeWithText("B · b", substring = true).assertExists()
            respond("""[{"id":"a","modelId":"stable_audio","status":"READY","instanceName":"A"}]""")
            ui.onNodeWithText("刷新实例").performScrollTo().performClick()
            waitFor("上次选择的实例已离线")
            ui.onNodeWithText("确认任务").assertIsNotEnabled()
            assertEquals("GET", take("instances").method)
            assertEquals(6, server.requestCount)
        } finally {
            ui.activityRule.scenario.close()
            reader.db.close()
        }
    }
}
