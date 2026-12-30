package cn.tingmo.app

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Existing screen tests start with the same device state as a returning user. */
internal fun returningReaderRule() = createAndroidComposeRule<MainActivity>().also {
    UserAgreement.accept(RuntimeEnvironment.getApplication())
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h760dp-normal-long-port-240dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgreementTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun tap(label: String) = ui.onNodeWithText(label).performClick()

    private fun await(label: String) {
        ui.waitUntil(10000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(name: String) {
        ui.waitForIdle()
        val bitmap = ui.runOnIdle { captureWithDialog(ui.activity.window.decorView) }
        File("build/reports/screens/$name.png").also { it.parentFile!!.mkdirs() }.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun firstLaunchAndRecreationOnlyRequireOneAcceptance() {
        await("听墨用户协议")
        capture("agreement-start")
        ui.onNodeWithText("导入第一本书").assertDoesNotExist()
        tap("查看用户协议")
        await("听墨用户协议 1.0")
        ui.onNodeWithText("返回").performScrollTo().performClick()
        assertFalse(UserAgreement.accepted(ui.activity))
        ui.activityRule.scenario.recreate()
        await("同意并继续")
        tap("同意并继续")
        await("导入第一本书")
        assertTrue(UserAgreement.accepted(ui.activity))
        ui.activityRule.scenario.recreate()
        await("导入第一本书")
        ui.onNodeWithText("同意并继续").assertDoesNotExist()
        tap("设置")
        tap("本机")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("用户协议"))
        tap("用户协议")
        await("听墨用户协议 1.0")
        ui.onNodeWithText("同意并继续").assertDoesNotExist()
    }

    @Test fun decliningDoesNotRecordAcceptance() {
        val activity = ui.activity
        tap("不同意，退出")
        ui.waitForIdle()
        assertTrue(activity.isFinishing || activity.isDestroyed)
        assertFalse(UserAgreement.accepted(activity.applicationContext))
    }

    @Test fun everyExportAndShareRequiresSeparateConfirmation() {
        tap("同意并继续")
        await("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        val book = db.add(Importer.text("清晨", "天亮了。"))
        val ch = db.chapters(book).single()
        db.append(ch, Page(db.cast(book), listOf(Cue(1, "天亮了。"))), 1)
        val key = "agreement".digest()
        val f = File(db.file(key).parentFile!!.apply { mkdirs() }, "$key.wav")
        f.writeBytes(Pcm(48000, ByteArray(96000), 0).wav())
        db.clip(ch.id, 1, key, 1000, f.length())
        ui.runOnIdle { vm.go(Screen.Book, book) }
        await("书籍详情")
        ui.onNodeWithContentDescription("管理书籍").performClick()
        ui.onNodeWithText("导出有声书与字幕").performScrollTo().performClick()
        await("保存 ZIP")
        ui.waitUntil(8000) { ui.onAllNodes(hasText("保存 ZIP") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        tap("保存 ZIP")
        await("确认导出")
        tap("取消")
        ui.onAllNodesWithContentDescription("关闭").onLast().performClick()
        ui.onNodeWithText("按章导出与分享 · 1 章可选").performScrollTo().performClick()
        await("分享所选章")
        tap("分享所选章")
        await("确认分享")
        tap("取消")
        tap("导出 MP3")
        await("确认导出")
        capture("agreement-export")
        assertNull(shadowOf(ui.activity).nextStartedActivityForResult)
        tap("同意并导出")
        ui.waitForIdle()
        val request = shadowOf(ui.activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.intent.action)
        ui.runOnIdle { shadowOf(ui.activity).receiveResult(request.intent, 0, null) }
        tap("导出 MP3")
        await("确认导出")
        tap("取消")
        assertNull(shadowOf(ui.activity).nextStartedActivityForResult)
    }
}
