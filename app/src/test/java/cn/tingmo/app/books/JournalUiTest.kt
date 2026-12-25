package cn.tingmo.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h860dp-normal-long-port-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class JournalUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val vm
        get() = ViewModelProvider(ui.activity)[Reader::class.java]

    private fun waitFor(label: String) {
        ui.waitUntil(10000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun selectOneBookAndSwitchTimeWindows() {
        waitFor("导入第一本书")
        val reader = vm
        val db = reader.db
        val reading = db.add(Importer.text("月下", "树下的影子。"))
        val audio = db.add(Importer.text("雨声", "窗前的雨。"))
        try {
            db.recordTime(reading, false, 300000L)
            db.recordTime(audio, true, 100000L)
            ui.runOnIdle { reader.go(Screen.Stats) }
            ui.waitUntil(10000) { reader.route.page == Screen.Stats && reader.data.books.size == 2 }
            waitFor("阅读统计")
            waitFor("累计")
            ui.onNodeWithText("累计").performClick()
            waitFor("5 分 0 秒")
            waitFor("1 分 40 秒")
            ui.onNodeWithText("全部书籍").performClick()
            waitFor("雨声")
            ui.onNodeWithText("雨声").performClick()
            waitFor("0 秒")
            ui.onNodeWithText("5 分 0 秒").assertDoesNotExist()
            ui.onNodeWithText("月").performClick()
            ui.onNodeWithContentDescription("上个月").performClick()
            ui.onNodeWithContentDescription("下个月").assertIsEnabled().performClick()
            ui.onNodeWithContentDescription("下个月").assertIsNotEnabled()
        } finally {
            ui.runOnIdle { reader.go(Screen.Home) }
            db.clear(reading, true)
            db.clear(audio, true)
            waitFor("导入第一本书")
            db.close()
        }
    }
}
