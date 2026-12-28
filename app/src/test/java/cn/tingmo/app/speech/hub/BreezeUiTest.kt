package cn.tingmo.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import java.net.InetAddress
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h760dp-normal-long-port-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BreezeUiTest {
    private val hub = MockWebServer()

    @Before
    fun start() {
        hub.start(InetAddress.getByName("127.0.0.1"), 0)
        hub.enqueue(
            MockResponse()
                .setBody(
                    """[{"modelId":"breeze-tts","status":"READY","id":"local","backend":"vulkan"}]"""
                )
        )
    }

    @After
    fun end() {
        hub.shutdown()
    }

    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val vm
        get() = ViewModelProvider(ui.activity)[Reader::class.java]

    private fun show(label: String) {
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        ui.onNodeWithText(label).assertIsDisplayed()
    }

    private fun capture(name: String) {
        ui.waitForIdle()
        val file = java.io.File("build/reports/screens/$name.png")
        file.parentFile!!.mkdirs()
        val image = ui.runOnIdle {
            val view = ui.activity.window.decorView
            android.graphics.Bitmap.createBitmap(
                    view.width,
                    view.height,
                    android.graphics.Bitmap.Config.ARGB_8888,
                )
                .also {
                    view.draw(android.graphics.Canvas(it))
                }
        }
        file.outputStream().use {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun allSpeechModelsAreVisibleOfflineAndOptionsFollowSelection() {
        ui.waitUntil(10000) { ui.onAllNodesWithText("导入第一本书").fetchSemanticsNodes().isNotEmpty() }
        val reader = vm
        try {
            ui.runOnIdle { reader.go(Screen.Settings) }
            show("语音合成")
            ui.onNodeWithText("语音合成").performClick()
            show("AudioCppHub")
            ui.onNodeWithText("AudioCppHub").performClick()
            ui.onNodeWithText("服务器地址")
                .performScrollTo()
                .performTextReplacement("127.0.0.1:" + hub.port)
            ui.onNodeWithText("切换").performScrollTo().performClick()
            for (m in HubModels.speech) ui.onNode(hasText(m.label) and hasAnyAncestor(isDialog()))
                .assertExists()
            ui.onNodeWithText("搜索模型").performTextInput("customvoice")
            ui.onNodeWithText("Qwen3 TTS CustomVoice").performClick()
            ui.onNodeWithText("合成参数").performScrollTo().performClick()
            ui.onNodeWithText("附加参数 · JSON").performTextReplacement("""{"top_k":25}""")
            ui.onNodeWithText("应用到设置").performScrollTo().performClick()
            ui.runOnIdle {
                Assert.assertEquals("qwen3_tts_customvoice", reader.draft.hub.modelId)
                Assert.assertEquals("""{"top_k":25}""", reader.draft.hub.extra)
            }
            ui.onNodeWithText("音频工具").performScrollTo()
            capture("hub-service")
            ui.onNodeWithText("保存").assertIsEnabled().performClick()
            ui.waitUntil(10000) {
                ui.onAllNodesWithText("AudioCppHub 设置已保存").fetchSemanticsNodes().isNotEmpty()
            }
            Assert.assertEquals("qwen3_tts_customvoice", reader.app.vault.read().hub.modelId)
            ui.mainClock.advanceTimeBy(5000)
            ui.onNodeWithText("选声").performClick()
            ui.onNodeWithText("Vivian").performScrollTo().assertIsSelected()
            capture("hub-voice")
            ui.onNodeWithText("自动分配内置音色，已有绑定保留。").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("保存").assertIsDisplayed()
            ui.onNodeWithText("保存选声设置").assertDoesNotExist()
            capture("hub-voice-bottom")
            ui.onNodeWithText("固定样音").assertDoesNotExist()
            ui.onNodeWithText("选择参考音").assertDoesNotExist()
            ui.onNodeWithText("Aiden").performScrollTo().performClick()
            ui.onNodeWithText("服务").performClick()
            show("语音合成")
            ui.onNodeWithText("语音合成").performClick()
            show("AudioCppHub")
            ui.onNodeWithText("切换").performScrollTo().performClick()
            ui.onNodeWithText("MioTTS").performScrollTo().performClick()
            ui.onNodeWithText("选声").performClick()
            ui.onNodeWithText("指定参考音 · 可选").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("发送样句到 Hub 试听").assertIsEnabled()
            ui.onNodeWithText("声音描述").assertDoesNotExist()
            Assert.assertTrue(reader.draft.hub.extra.isBlank())
            Assert.assertEquals(
                "Aiden",
                reader.draft.hub.switchModel("qwen3_tts_customvoice").speaker,
            )
            Assert.assertEquals(0, hub.requestCount)
        } finally {
            ui.activityRule.scenario.close()
            reader.db.close()
        }
    }

    @Test
    fun changeProviderAndUseSoloWithoutCloudKeys() {
        ui.waitUntil(10000) { ui.onAllNodesWithText("导入第一本书").fetchSemanticsNodes().isNotEmpty() }
        val reader = vm
        ui.runOnIdle { reader.go(Screen.Settings) }
        show("语音合成")
        ui.onNodeWithText("语音合成").performClick()
        show("AudioCppHub")
        ui.onNodeWithText("AudioCppHub").performClick()
        show("保存并检测连接")
        ui.onNodeWithText("MOSS API Key").assertDoesNotExist()
        val address = "127.0.0.1:" + hub.port
        ui.onNodeWithText("服务器地址").performScrollTo().performTextReplacement(address)
        ui.runOnIdle { Assert.assertEquals(address, reader.draft.hub.address) }
        ui.onNodeWithText("保存并检测连接").performScrollTo().assertIsEnabled().performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("已保存 · BreezeTTS 2 就绪", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        Assert.assertTrue(reader.app.notice.value, reader.options.usesHub)
        Assert.assertEquals(address, reader.app.vault.read().hub.address)
        Assert.assertEquals(1, hub.requestCount)
        ui.mainClock.advanceTimeBy(5000)
        ui.onNodeWithText("选声").performClick()
        show("固定样音")
        ui.onNodeWithText("制作").performClick()
        show("制作模式、费用和预制")
        ui.onNodeWithText("制作模式、费用和预制").performClick()
        ui.onNodeWithText("单音色").performClick()
        ui.onNodeWithText("MOSS 音色 ID").assertDoesNotExist()
        ui.onNodeWithText("保存制作设置").performScrollTo().performClick()
        val id = reader.db.add(Importer.text("小巷", "傍晚，街灯亮了。"))
        try {
            val chapters = reader.db.chapters(id)
            ui.runOnIdle { reader.prepare(chapters) }
            ui.onNodeWithText("单音色配音").assertExists()
            ui.onNodeWithText("语音 · 本地记账 ¥0").assertExists()
            ui.onNodeWithText(reader.options.llmName + " · ", substring = true).assertDoesNotExist()
            ui.runOnIdle {
                Assert.assertFalse(reader.options.llmReady)
                Assert.assertEquals(chapters.map { it.id }, reader.confirm.map { it.id })
            }
            ui.runOnIdle { reader.confirm = emptyList() }
        } finally {
            reader.db.clear(id, true)
            ui.activityRule.scenario.close()
            reader.db.close()
        }
    }
}
