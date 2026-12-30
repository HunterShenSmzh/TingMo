package cn.tingmo.app

import android.content.ClipData
import android.content.ClipboardManager
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.activity.compose.setContent
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h760dp-normal-long-port-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CompatibleUiTest {
    @get:Rule val ui = returningReaderRule()

    private fun show(label: String) {
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        ui.onNodeWithText(label).performScrollTo().assertIsDisplayed()
    }

    private fun capture(name: String) {
        ui.waitForIdle()
        val file = java.io.File("build/reports/screens/$name.png")
        file.parentFile!!.mkdirs()
        val bitmap = ui.runOnIdle {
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
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test
    fun languageAndSpeechTimeoutPickersUseTheServiceDraft() {
        ui.waitUntil(10000) { ui.onAllNodesWithText("导入第一本书").fetchSemanticsNodes().isNotEmpty() }
        val reader = ViewModelProvider(ui.activity)[Reader::class.java]
        fun choose(label: String, duration: String) {
            show(label)
            ui.onNodeWithText(label).performClick()
            show("请求超时")
            ui.onNodeWithText("请求超时").performClick()
            ui.onNodeWithText(duration).performScrollTo().performClick()
        }
        try {
            ui.runOnIdle { reader.go(Screen.Settings) }
            choose("语言模型", "10 分钟")
            ui.onNodeWithText("撤销").performClick()
            ui.runOnIdle { Assert.assertEquals(0, reader.draft.llmTimeoutSeconds) }
            ui.onNodeWithText("请求超时").performScrollTo().performClick()
            ui.onNodeWithText("10 分钟").performClick()
            choose("语音合成", "30 分钟")
            ui.runOnIdle {
                Assert.assertEquals(600, reader.draft.llmTimeoutSeconds)
                Assert.assertEquals(1800, reader.draft.ttsTimeoutSeconds)
                Assert.assertEquals(0, reader.options.llmTimeoutSeconds)
                Assert.assertEquals(0, reader.options.ttsTimeoutSeconds)
            }
            ui.onNodeWithText("保存").assertIsEnabled().performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithText("撤销").fetchSemanticsNodes().isEmpty() }
            Assert.assertEquals(1800, reader.options.ttsTimeoutSeconds)
            Assert.assertEquals(600, reader.app.vault.read().llmTimeoutSeconds)
            Assert.assertEquals(1800, reader.app.vault.read().ttsTimeoutSeconds)
        } finally {
            ui.activityRule.scenario.close()
        }
    }

    @Test
    fun pasteKeyWithoutOpeningKeyboardAndKeepChangesInDraft() {
        ui.waitUntil(10000) { ui.onAllNodesWithText("导入第一本书").fetchSemanticsNodes().isNotEmpty() }
        val reader = ViewModelProvider(ui.activity)[Reader::class.java]
        val clipboard = ui.activity.getSystemService(ClipboardManager::class.java)!!
        fun copy(text: String) = ui.runOnIdle {
            clipboard.setPrimaryClip(ClipData.newPlainText("fixture", text))
        }
        fun paste() = ui.onNodeWithContentDescription("粘贴密钥").performScrollTo().performClick()
        try {
            ui.runOnIdle { reader.go(Screen.Settings) }
            show("语言模型")
            ui.onNodeWithText("语言模型").performClick()
            show("DeepSeek API Key")
            val field = ui.onNodeWithText("DeepSeek API Key")
            field.assertIsNotFocused()
            copy("two\nlines")
            paste()
            Assert.assertTrue(reader.draft.llm.isEmpty())
            copy("  sample-ABC_xyz+/=\r\n")
            paste()
            field
                .assertIsNotFocused()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            Assert.assertEquals("sample-ABC_xyz+/=", reader.draft.llm)
            Assert.assertTrue(reader.options.llm.isEmpty())
            ui.onNodeWithContentDescription("清空密钥").performClick()
            Assert.assertTrue(reader.draft.llm.isEmpty())
            show("OpenAI")
            ui.onNodeWithText("OpenAI").performClick()
            paste()
            Assert.assertEquals("sample-ABC_xyz+/=", reader.draft.openAi.access.key)
            Assert.assertTrue(reader.draft.llm.isEmpty())
            ui.onNodeWithText("基础地址或完整接口地址")
                .performScrollTo()
                .performTextReplacement("https://example.invalid/v1")
            Assert.assertTrue(reader.draft.openAi.access.key.isEmpty())
        } finally {
            ui.activityRule.scenario.close()
            reader.db.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun keyFieldRequestsTextKeyboardAndSupportsSystemPaste() {
        ui.waitUntil(10000) { ui.onAllNodesWithText("导入第一本书").fetchSemanticsNodes().isNotEmpty() }
        val reader = ViewModelProvider(ui.activity)[Reader::class.java]
        try {
            // Compose tests intercept the IME session before it reaches the activity's focused
            // view.
            val info = EditorInfo()
            val inspect = PlatformTextInputInterceptor { request, next ->
                request.createInputConnection(info)
                next.startInputMethod(request)
            }
            ui.runOnIdle {
                val activity = ui.activity
                activity.setContent {
                    InterceptPlatformTextInput(inspect) { PrivateScreen(activity, reader) }
                }
                reader.go(Screen.Settings)
            }
            show("语音合成")
            ui.onNodeWithText("语音合成").performClick()
            show("MOSS API Key")
            val field = ui.onNodeWithText("MOSS API Key").performClick().assertIsFocused()
            ui.runOnIdle {
                ui.activity
                    .getSystemService(ClipboardManager::class.java)!!
                    .setPrimaryClip(ClipData.newPlainText("fixture", "sample-MOSS"))
            }
            Assert.assertEquals(
                InputType.TYPE_CLASS_TEXT,
                info.inputType and InputType.TYPE_MASK_CLASS,
            )
            Assert.assertEquals(
                InputType.TYPE_TEXT_VARIATION_NORMAL,
                info.inputType and InputType.TYPE_MASK_VARIATION,
            )
            Assert.assertEquals(0, info.inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
            Assert.assertNotEquals(0, info.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            Assert.assertNotEquals(
                0,
                info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING,
            )
            field.performSemanticsAction(SemanticsActions.PasteText)
            ui.runOnIdle {
                Assert.assertEquals("sample-MOSS", reader.draft.moss)
                Assert.assertTrue(reader.options.moss.isEmpty())
            }
        } finally {
            ui.activityRule.scenario.close()
            reader.db.close()
        }
    }

    @Test
    fun switchProfilesAndEditSpeechTemplateOffline() {
        ui.waitUntil(10000) { ui.onAllNodesWithText("导入第一本书").fetchSemanticsNodes().isNotEmpty() }
        val reader = ViewModelProvider(ui.activity)[Reader::class.java]
        try {
            ui.runOnIdle { reader.go(Screen.Settings) }
            show("语言模型")
            ui.onNodeWithText("语言模型").performClick()
            show("OpenAI")
            ui.onNodeWithText("OpenAI").performClick()
            ui.onNodeWithText("模型 ID").performScrollTo().performTextReplacement("model-o")
            show("保存并测试")
            capture("compatible-llm")
            ui.onNodeWithText("Anthropic").performScrollTo().performClick()
            ui.onNodeWithText("模型 ID").performScrollTo().performTextReplacement("model-a")
            ui.onNodeWithText("DeepSeek").performScrollTo().performClick()
            show("保存并检查余额")
            show("语音合成")
            ui.onNodeWithText("语音合成").performClick()
            show("自定义")
            ui.onNodeWithText("自定义").performClick()
            show("模板与返回格式")
            ui.onNodeWithText("模板与返回格式").performClick()
            show("请求体模板与预览")
            ui.onNodeWithText("完整语音接口地址 · POST")
                .performScrollTo()
                .performTextReplacement("http://127.0.0.1:9876/speech")
            show("本地费率")
            ui.onNodeWithText("本地费率").performClick()
            ui.onNodeWithContentDescription("元 / 万字符").performTextReplacement("0.3")
            ui.onNodeWithText("应用到设置").performClick()
            Assert.assertEquals("0.3", reader.draft.custom.price)
            capture("compatible-tts")
            ui.onNodeWithText("请求体模板与预览").performScrollTo().performClick()
            ui.onNodeWithText("带情绪与停顿").performScrollTo().performClick()
            ui.onNodeWithText("应用模板").performScrollTo().assertIsEnabled().performClick()
            ui.runOnIdle {
                reader.draft.custom.validate()
                reader.draft.validateApiSecrets()
                Assert.assertEquals("http://127.0.0.1:9876/speech", reader.draft.custom.access.url)
            }
            ui.onNodeWithText("保存").assertIsEnabled().performClick()
            try {
                ui.waitUntil(10000) {
                    ui.onAllNodesWithText("设置已保存，密钥已加密").fetchSemanticsNodes().isNotEmpty()
                }
            } catch (e: ComposeTimeoutException) {
                throw AssertionError(
                    "save: ${reader.busy}, ${reader.app.notice.value}, selected=${reader.options.usesCustom}\n" +
                        ui.onRoot().printToString(),
                    e,
                )
            }
            Assert.assertEquals(reader.draft, reader.app.vault.read())
            Assert.assertTrue(reader.options.usesCustom)
            ui.mainClock.advanceTimeBy(5000)
            ui.onNodeWithText("选声").performClick()
            show("DeepSeek 拟写主配角声音")
            ui.runOnIdle {
                Assert.assertEquals("model-o", reader.draft.openAi.model)
                Assert.assertEquals("model-a", reader.draft.anthropic.model)
                Assert.assertEquals(TextApi.DEEPSEEK, reader.draft.textApi)
                Assert.assertTrue(reader.draft.usesCustom)
                Assert.assertEquals(RICH_TEMPLATE, reader.draft.custom.template)
            }
        } finally {
            ui.activityRule.scenario.close()
            reader.db.close()
        }
    }
}
