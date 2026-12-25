package cn.tingmo.app

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import java.io.File
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h760dp-normal-long-port-240dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BookToolsUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun waitFor(label: String) {
        ui.waitUntil(7000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(id: String) {
        val image = ui.runOnIdle {
            val frame = ui.activity.window.decorView
            Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also {
                val canvas = Canvas(it)
                frame.draw(canvas)
                for (dialog in ShadowDialog.getShownDialogs().distinct().filter { it.isShowing }) {
                    val top = dialog.window?.decorView ?: continue
                    if (top.width <= 0) continue
                    canvas.save()
                    canvas.drawColor(0x66000000)
                    canvas.translate(
                        (frame.width - top.width) / 2f,
                        (frame.height - top.height) / 2f,
                    )
                    top.draw(canvas)
                    canvas.restore()
                }
            }
        }
        File("build/reports/screens/review/$id.png")
            .also { it.parentFile!!.mkdirs() }
            .outputStream()
            .use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun pasteSourceWithoutNetworkAndChooseLanguageForOneBook() {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        try {
            capture("01")
            ui.onNodeWithText("导入第一本书").performClick()
            capture("02")
            ui.onNodeWithText("书源").performClick()
            waitFor("添加书源")
            capture("03")
            ui.onNodeWithText("添加书源").performClick()
            capture("04")
            ui.onNodeWithText("粘贴 JSON").performClick()
            capture("05")
            ui.onNodeWithText("JSON 对象或数组")
                .performTextReplacement(fixtureSource().json().toString())
            ui.onNodeWithText("核对规则").performScrollTo().performClick()
            waitFor("确认导入")
            capture("06")
            ui.onNodeWithText("确认导入").performScrollTo().performClick()
            waitFor("书名或作者")
            ui.onNodeWithText("TXT 编码").assertDoesNotExist()
            Assert.assertEquals("books.example", vm.db.sourceProfiles().single().rule.origin)
            capture("08")
            ui.onNodeWithText("管理书源").performClick()
            waitFor("搜索此站点")
            capture("07")
            val id =
                vm.db.add(
                    Manuscript(
                        "晚风过海",
                        "林青",
                        "EPUB",
                        listOf("第一章 车站", "第二章 旧雨伞", "第三章 灯塔", "后记").map {
                            Part(
                                it,
                                "The train stopped at the last station.\n「Will you still be here tomorrow?」\nThe rain had finally stopped.\n「Of course.」",
                            )
                        },
                    )
                )
            ui.runOnIdle {
                vm.options = Options(llm = "offline", moss = "offline")
                vm.go(Screen.Book, id)
            }
            waitFor("批量制作")
            capture("09")
            ui.onNodeWithText("开始听书").performClick()
            waitFor("生成首章音频")
            capture("10")
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithText("批量制作").performClick()
            capture("11")
            ui.onNodeWithText("配音语言").performScrollTo().performClick()
            capture("12")
            ui.onNodeWithText("全文翻译").performClick()
            capture("13")
            ui.onNodeWithText("旁白与对白").performClick()
            capture("14")
            ui.onNodeWithText("保存配音语言").performScrollTo().performClick()
            waitFor("旁白中文 · 对白日语")
            Assert.assertEquals(
                ListeningLanguage("Chinese", "Japanese"),
                vm.db.chapters(id).first().listeningLanguage,
            )
            capture("15")
            ui.onNodeWithText("生成离线音频").performClick()
            waitFor("生成 4 章音频")
            ui.onNodeWithText("拆分、翻译另计", substring = true).assertIsDisplayed()
            capture("16")
            ui.onNodeWithText("取消").performClick()
            Assert.assertNull(vm.db.pending())
        } finally {
            ui.activityRule.scenario.close()
            vm.db.close()
        }
    }

    @Test
    fun reviseTranslationAndCheckAudioVersionBeforeClearing() {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        try {
            val lines =
                listOf(
                    "The train stopped at the last station.",
                    "「Will you still be here tomorrow?」",
                    "The rain had finally stopped.",
                    "「Of course.」",
                )
            val id =
                db.add(
                    Manuscript(
                        "晚风过海",
                        "林青",
                        "EPUB",
                        listOf(
                            Part("第一章 车站", lines.joinToString("\n")),
                            Part("第二章 旧雨伞", "A train arrived."),
                        ),
                    )
                )
            val old = db.chapters(id).last()
            db.append(
                old,
                Page(emptyList(), listOf(Cue(1, "A train arrived.", lang = "English"))),
                1,
            )
            val hash = "preview".digest()
            db.file(hash).parentFile!!.mkdirs()
            db.file(hash).writeBytes(ByteArray(180))
            db.clip(old.id, 1, hash, 1000, 180)
            db.setListeningLanguage(id, ListeningLanguage("Chinese", "Japanese"))
            val c = db.chapters(id).first()
            db.startLanguage(c)
            val cues = lines.mapIndexed { i, s ->
                Cue(i + 1, s, if (i % 2 == 0) NARRATOR else "林夏", lang = "English")
            }
            db.append(c, Page(listOf(Actor("林夏")), cues), cues.size)
            val words = listOf("列车在终点站停了下来。", "「明日もここにいてくれる？」", "雨终于停了。", "「もちろん。」")
            db.saveDubs(
                c.id,
                cues.associate {
                    it.id to
                        Dub(c.listeningLanguage.target(it.role), words[it.id - 1], it.text.digest())
                },
            )
            ui.runOnIdle { vm.go(Screen.Chapter, id, c.id) }
            waitFor("开始配音")
            capture("17")
            ui.onNodeWithText(lines[1]).performScrollTo().performClick()
            waitFor("修订第 2 句")
            ui.onNodeWithText("保存修订").assertIsDisplayed()
            ui.onNodeWithText("手工朗读稿 · 留空跟随本书").assertIsDisplayed()
            ui.onNodeWithText("本句配音").assertIsDisplayed()
            capture("18")
            ui.onNodeWithText("用译稿修订").performClick()
            ui.onNodeWithText("语气与停顿").performClick()
            ui.onNodeWithText("保存修订").assertIsDisplayed()
            ui.onNodeWithText("保存并配音").assertIsDisplayed()
            capture("19")
            ui.onNodeWithText("保存修订").performClick()
            ui.waitUntil(7000) { db.lines(c.id)[1].speech == words[1] }
            ui.runOnIdle { vm.go(Screen.Chapter, id, old.id) }
            waitFor("下次配音")
            ui.onNodeWithText("已有音频 · 原文", substring = true).assertIsDisplayed()
            capture("20")
            ui.onNodeWithText("清除音频").performClick()
            waitFor("清除本章音频？")
            capture("21")
            ui.onNodeWithText("取消").performClick()
            Assert.assertEquals(1, db.chapter(old.id)!!.ready)
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }
}
