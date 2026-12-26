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
    fun backupIncludesKeysByDefaultAndAllowsBookOnlyExports() {
        waitFor("导入第一本书")
        val db = ViewModelProvider(ui.activity)[Reader::class.java].db
        try {
            ui.onNodeWithText("设置").performClick()
            waitFor("本机")
            ui.onNodeWithText("本机").performClick()
            val label = "包含已保存的 API 密钥和对应接口"
            ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("创建备份"))
            ui.onNodeWithText(label).assertIsOn()
            ui.onNodeWithText("ZIP 内的密钥为明文", substring = true).assertExists()
            capture("24")
            ui.onNodeWithText(label).performScrollTo().performClick().assertIsOff()
            ui.onNodeWithText("不含 API 密钥", substring = true).assertExists()
            ui.onNodeWithText("阅读样式、字体、背景和应用设置").performScrollTo().performClick()
            ui.onNodeWithText(label).assertDoesNotExist()
            ui.onNodeWithText("创建备份").assertIsEnabled()
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    fun appendAndSwitchBooksWithoutStarting() {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        try {
            val first = db.add(Importer.text("江南", "第一章\n风起。\n第二章\n雨落。"))
            val second = db.add(Importer.text("塞北", "雪停了。"))
            val ids = db.chapters(first).map { it.id }.reversed()
            db.enqueue(ids, 2)
            db.pauseAll()
            val tasks = db.chapters(second)
            ui.runOnIdle {
                vm.options = Options(moss = "offline", llm = "offline")
                vm.go(Screen.Book, second)
            }
            waitFor("批量制作")
            ui.runOnIdle { vm.prepare(tasks) }
            waitFor("仅追加到待办，不启动")
            ui.onNodeWithText("仅追加到待办，不启动").performScrollTo().performClick()
            waitFor("切换待办（2 组）")
            waitFor("继续制作")
            ui.onNodeWithText("塞北 · 合成音频 · 1 章").assertExists()
            ui.onNodeWithText("切换待办（2 组）").performClick()
            ui.onNodeWithText("江南 · 合成音频 · 2 章").performClick()
            waitFor("第二章")
            capture("22")
            ui.onNodeWithText("继续制作").performScrollTo().performClick()
            waitFor("生成 2 章音频")
            Assert.assertEquals(ids, vm.confirm.map { it.id })
            ui.onNodeWithText("取消").performClick()
            Assert.assertNull(db.pending())
            Assert.assertNull(vm.app.active.value)
            Assert.assertEquals(2, db.jobGroups().size)
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    fun cancelBeforeBillingPreservesRecordingAndText() {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        try {
            val book = db.add(Importer.text("重配", "小雨。"))
            val ch = db.chapters(book).single()
            db.append(ch, Page(listOf(Actor(NARRATOR, voice = "v")), listOf(Cue(1, "小雨。"))), 1)
            val hash = "first".digest()
            db.file(hash).parentFile!!.mkdirs()
            db.file(hash).writeBytes(ByteArray(250))
            db.clip(ch.id, 1, hash, 900, 250)
            val original = db.lines(ch.id)
            ui.runOnIdle {
                vm.options = Options(moss = "offline")
                vm.go(Screen.Chapter, book, ch.id)
            }
            waitFor("小雨。")
            ui.onNodeWithText("小雨。").performClick()
            ui.onNodeWithText("手工朗读稿 · 留空读原文").performTextReplacement("阵雨。")
            ui.onNodeWithText("保存并配音").performClick()
            waitFor("生成本句音频")
            ui.onNodeWithText("预计合成 1 句 · 3 字符", substring = true).assertExists()
            ui.onNodeWithText("取消").performClick()
            Assert.assertEquals(original, db.lines(ch.id))
            Assert.assertTrue(db.file(hash).exists())
            Assert.assertNull(db.pending())
            val next = "second".digest()
            db.file(next).writeBytes(ByteArray(180))
            val cue = original.single()
            db.commitClips(
                ch.id,
                listOf(Library.Saved(1, next, 1300, 180)),
                revision = CueRevision(cue, cue.copy(speech = "小阵雨。")),
            )
            waitFor("00:01")
            Assert.assertEquals(next, vm.data.lines.single().clip)
            ui.onNodeWithText("小雨。").performClick()
            waitFor("试听上版")
            ui.onNodeWithText("试听当前").assertExists()
            capture("23")
            ui.onNodeWithText("恢复上版").performScrollTo().performClick()
            ui.onNodeWithText("恢复").performClick()
            waitFor("00:00")
            ui.waitUntil(7000) { ui.onAllNodesWithText("恢复上版").fetchSemanticsNodes().isEmpty() }
            Assert.assertEquals(original, db.lines(ch.id))
            Assert.assertEquals(original, vm.data.lines)
            Assert.assertTrue(db.file(hash).exists())
            Assert.assertFalse(db.file(next).exists())
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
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
