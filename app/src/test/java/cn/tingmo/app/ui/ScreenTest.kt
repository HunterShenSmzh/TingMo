package cn.tingmo.app

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import java.io.File
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w412dp-h860dp-normal-long-port-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenTest {
    @get:Rule val ui = returningReaderRule()

    private fun waitFor(text: String) {
        try {
            ui.waitUntil(8000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: ComposeTimeoutException) {
            val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
            throw AssertionError(
                "Waiting for $text, loaded=${vm.data.loaded}, books=${vm.data.books.size}, stored=${vm.db.books().size}, changes=${vm.db.changes.value}, route=${vm.route}\n" +
                    ui.onAllNodes(isRoot()).printToString(),
                e,
            )
        }
    }

    private fun capture(name: String) {
        ui.waitForIdle()
        val file = File("build/reports/screens/$name.png")
        file.parentFile!!.mkdirs()
        val bitmap = ui.runOnIdle { captureWithDialog(ui.activity.window.decorView) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @After
    fun closeTestLibrary() {
        val app = ui.activity.application as TingMo
        val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
        Assert.assertSame(app, vm.app)
        ui.runOnUiThread {
            app.listening.value = null
            vm.go(Screen.Home)
        }
        app.db.books().filter { it.name == "晚风过海" }.forEach { app.db.clear(it.id, true) }
        waitFor("导入第一本书")
        app.db.close()
    }

    @Test
    fun appearanceIsSharedAcrossDestinationsAndKeepsBothPapers() {
        waitFor("导入第一本书")
        val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
        ui.runOnIdle {
            vm.preferences.theme(6)
            vm.preferences.theme(2)
        }
        ui.onNodeWithContentDescription("切换到夜间模式").performClick()
        ui.onNodeWithContentDescription("切换到日间模式").assertIsDisplayed()
        capture("home-night")
        Assert.assertEquals(6, ReadingSettings(vm.app).theme)
        Assert.assertEquals(6, ThemeFile.capture(vm.preferences).target)
        ui.onNodeWithText("统计").performClick()
        waitFor("阅读与用量")
        ui.onNodeWithContentDescription("切换到日间模式").performClick()
        Assert.assertEquals(2, ReadingSettings(vm.app).theme)
        ui.onNodeWithText("设置").performClick()
        waitFor("本机")
        ui.onNodeWithText("本机").performClick()
        ui.onNodeWithText("日间").assertIsSelected()
        ui.onNodeWithText("夜间").performClick()
        ui.onNodeWithContentDescription("切换到日间模式").assertExists()
        Assert.assertEquals(6, ReadingSettings(vm.app).theme)
        ui.onNodeWithText("跟随系统").performClick()
        Assert.assertEquals(0, ReadingSettings(vm.app).mode)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h680dp-normal-long-port-240dpi")
    fun playerKeepsOneToolbarAndRevealsPausedOrTappedControls() {
        waitFor("导入第一本书")
        val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
        val app = vm.app
        val words = "她在街角停了下来，回头看了看远处的小巷。"
        val id = app.db.add(Importer.text("晚风过海", words))
        val lines = listOf(Cue(1, words, duration = 60000))
        val state = Listening(
            app.db.books().single(), app.db.chapters(id).first(), lines, starts(lines), playing = true
        )
        ui.runOnIdle {
            app.immersion.select(SoundPack.MUSIC, "auto")
            app.immersion.select(SoundPack.AMBIENCE, "auto")
            app.immersion.nowPlaying.value = SceneMix("rain", "tense")
            app.listening.value = state
            vm.go(Screen.Play)
        }
        waitFor("正在收听")
        val title = ui.onNodeWithText("正在收听").getUnclippedBoundsInRoot()
        for (button in listOf("收听记录", "播放队列", "声音混合", "播放设置")) {
            val bounds = ui.onNodeWithContentDescription(button).getUnclippedBoundsInRoot()
            Assert.assertTrue(button, bounds.top < title.bottom && bounds.bottom > title.top)
        }
        ui.onNodeWithText("悬念", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("雨夜", useUnmergedTree = true).assertIsDisplayed()
        capture("player-narrow")
        fun waitForHide() {
            ui.mainClock.advanceTimeBy(PLAYER_HIDE_MS + 600)
            ui.waitForIdle()
            ui.onNodeWithText("正在收听").assertDoesNotExist()
            ui.onNodeWithContentDescription("播放或暂停").assertDoesNotExist()
            ui.onNodeWithText(words, useUnmergedTree = true).assertIsDisplayed()
        }
        waitForHide()
        capture("player-immersive")
        ui.onNodeWithText(words, useUnmergedTree = true).performTouchInput { click() }
        waitFor("正在收听")
        ui.onNodeWithContentDescription("播放或暂停").assertIsDisplayed()
        waitForHide()
        ui.runOnIdle { app.listening.value = state.copy(playing = false) }
        waitFor("正在收听")
        ui.mainClock.advanceTimeBy(PLAYER_HIDE_MS + 600)
        ui.onNodeWithContentDescription("播放或暂停").assertIsDisplayed()
        ui.onNodeWithText("悬念", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun immersionUsesTheSavedLanguageModelFromServices() {
        waitFor("导入第一本书")
        val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
        val saved = Options(textApi = TextApi.MIMO, mimo = MiMoSettings(key = "fixture"))
        ui.runOnIdle {
            vm.options = saved
            vm.go(Screen.Settings)
            vm.draft = saved.copy(textApi = TextApi.OPENAI)
        }
        waitFor("语言模型")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("沉浸音效"))
        val entry = ui.onNodeWithText("沉浸音效")
        entry.assert(hasText("已关闭")).performClick()
        waitFor(saved.soundModelLabel)
        ui.onNodeWithText("AI 编排").assertIsOff().performClick()
        ui.onNodeWithText("AI 编排").assertIsOn()
        Assert.assertTrue(vm.app.immersion.settings.value.directed)
        Assert.assertFalse(vm.app.immersion.settings.value.enabled)
        entry.performClick()
        entry.assert(hasText("已开启")).performClick()
        ui.onNodeWithText("AI 编排").performClick()
        ui.runOnIdle { vm.app.immersion.select(SoundPack.EFFECTS, "auto") }
        Assert.assertTrue(vm.app.immersion.settings.value.enabled)
        entry.performClick()
        entry.assert(hasText("已关闭"))
        ui.onNodeWithText("本机").performClick()
        ui.onNodeWithText("沉浸音效").assertDoesNotExist()
    }

    @Test
    fun longListeningCardFollowsSeeksAndYieldsToTouchInNightMode() {
        waitFor("导入第一本书")
        val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
        val app = vm.app
        val words = (1..32).joinToString("") { "第${it}次望向海面时，远处的灯塔还亮着。" }
        val id = app.db.add(Importer.text("晚风过海", words))
        val book = app.db.books().single()
        val ch = app.db.chapters(id).first()
        val lines = listOf(Cue(1, words, duration = 60000), Cue(2, "小船靠岸了。", duration = 2000))
        val state =
            Listening(
                book,
                ch.copy(total = 2, marked = 2, ready = 2),
                lines,
                starts(lines),
                playing = true,
            )
        ui.runOnIdle {
            app.listening.value = state
            vm.go(Screen.Play)
        }
        waitFor("正在收听")
        fun top(): Float {
            ui.waitForIdle()
            return ui.onNodeWithText(words, useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
                .top
                .value
        }
        val start = top()
        ui.runOnIdle { app.listening.value = state.copy(time = 30000) }
        val middle = top()
        Assert.assertTrue("Expected upward movement $start -> $middle", middle < start - 100)
        ui.onNodeWithContentDescription("切换到夜间模式").performClick()
        ui.onNodeWithContentDescription("切换到日间模式").assertExists()
        Assert.assertEquals(2, ReadingSettings(app).mode)
        Assert.assertEquals(middle, top(), 3f)
        capture("player-night-long")
        ui.onNodeWithText(words, useUnmergedTree = true).performTouchInput { swipeUp() }
        waitFor("回到当前句")
        val dragged = top()
        ui.runOnIdle { app.listening.value = state.copy(time = 6000) }
        Assert.assertEquals(dragged, top(), 3f)
        ui.onNodeWithText("回到当前句").performClick()
        Assert.assertTrue(top() > middle)
        ui.runOnIdle { app.listening.value = state.copy(time = 59500, playing = false) }
        Assert.assertTrue(top() < middle - 100)
        ui.runOnIdle { app.listening.value = state.copy(time = 0, playing = false) }
        Assert.assertEquals(start, top(), 3f)
        ui.onNodeWithContentDescription("播放设置").performClick()
        ui.onNodeWithText("夜间").assertIsSelected()
        ui.onNodeWithText("跟随系统").performClick()
        Assert.assertEquals(0, ReadingSettings(app).mode)
    }

    @Test
    fun localVoiceLabAndControls() {
        waitFor("导入第一本书")
        val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
        ui.runOnIdle {
            vm.options = Options(moss = "test", parallelism = 3)
            vm.draft = vm.options
            vm.go(Screen.Settings)
        }
        waitFor("语音合成")
        ui.onNodeWithText("语音合成").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("声音工作室"))
        ui.onNodeWithText("声音工作室").performScrollTo().performClick()
        waitFor("刷新私有音色")
        ui.onNodeWithText("设计").performClick()
        waitFor("声音描述")
        ui.onNodeWithText("声音描述").performTextInput("平静温柔")
        ui.onNodeWithText("生成并保存音色", substring = true).assertIsNotEnabled()
        ui.onNodeWithText("音色名称 · 仅在听墨显示").performTextInput("林晓")
        ui.onNodeWithText("生成并保存音色", substring = true).performScrollTo().performClick()
        waitFor("生成并保存到 MOSS")
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("注册").performClick()
        waitFor("选择本机录音")
        ui.onNodeWithContentDescription("关闭").performClick()
        ui.onNodeWithText("制作").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("合并同角色短句"))
        ui.onNodeWithText("合并同角色短句").assertIsDisplayed()
        ui.onNodeWithText("4 路").performClick()
        Assert.assertEquals(4, vm.draft.parallelism)
    }

    @Test
    fun chooseVoicePolicyAndEditBrief() {
        waitFor("导入第一本书")
        val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
        ui.runOnIdle { vm.go(Screen.Settings) }
        waitFor("语音合成")
        ui.onNodeWithText("选声").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("自动设计专属音色"))
        ui.onNodeWithText("自动设计专属音色").performScrollTo()
        ui.onNodeWithText("自动设计专属音色").assertIsOff().performClick()
        waitFor("客串")
        ui.onAllNodesWithText("公用")[2].performScrollTo().performClick()
        ui.onNodeWithText("5 个").performScrollTo().performClick()
        ui.onNodeWithText("音色偏好 · 可选").performScrollTo().performTextInput("自然、克制")
        capture("auto-voices")
        Assert.assertEquals(VoiceMode.PUBLIC, vm.draft.casting.guest)
        Assert.assertEquals(VoiceMode.CUSTOM, vm.draft.casting.support)
        Assert.assertEquals(5, vm.draft.casting.limit)
        ui.onNodeWithText("保存").performClick()
        waitFor("设置已保存，密钥已加密")
        Assert.assertTrue(vm.options.casting.enabled)
        ui.runOnIdle {
            vm.options = vm.options.copy(llm = "example", moss = "example")
            vm.draft = vm.options
            vm.paste("晚风过海", "“出发吧，我们一起去海边。”")
        }
        waitFor("开始听书")
        val book = vm.db.books().single().id
        val ch = vm.db.chapters(book).single()
        vm.db.append(
            ch,
            Page(listOf(Actor("林夏", lead = true)), listOf(Cue(1, vm.db.body(ch.id), "林夏"))),
            1,
        )
        ui.onNodeWithText("开始听书").performClick()
        waitFor("开始朗读")
        ui.onNodeWithText("系统文字转语音").assertIsDisplayed()
        ui.onNodeWithContentDescription("关闭").performClick()
        ui.onNodeWithText("制作有声书").performClick()
        waitFor("自动配音")
        ui.onNodeWithText("自动配音").performClick()
        ui.onNodeWithText("生成离线音频").performScrollTo().performClick()
        waitFor("生成离线音频 · 1 章")
        // The estimate and the finished confirmation share the same title.
        ui.waitUntil(8000) { ui.onAllNodesWithText("正在估算费用…").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithText("本次最多新增 5 个", substring = true).assertExists()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("角色与音色").performClick()
        waitFor("林夏")
        ui.onNodeWithContentDescription("编辑林夏").performClick()
        waitFor("编辑专属音色描述")
        ui.onNodeWithText("编辑专属音色描述").performClick()
        ui.onNodeWithText("用 DeepSeek 拟写").performScrollTo().performClick()
        waitFor("用 DeepSeek 拟写声音描述？")
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("专属音色描述").performScrollTo().performTextInput("清亮、舒缓、克制")
        ui.onNodeWithText("保存 · 自动选声").performClick()
        waitFor("按描述设计专属音色")
        Assert.assertTrue(vm.db.cast(book).any { it.brief == "清亮、舒缓、克制" })
        Assert.assertTrue(vm.db.cast(book).all { it.voice.isBlank() })
    }

    @Test
    fun optionalAfterwordAndRoleDesign() {
        waitFor("导入第一本书")
        val app = ui.activity.application as TingMo
        val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
        ui.runOnIdle {
            vm.options = Options(llm = "offline", moss = "offline")
            vm.draft = vm.options
            vm.paste("晚风过海", "第一章 出发\n“我会在大桥那一头等你。”\n后记\n写给读者的信。")
        }
        waitFor("开始听书")
        ui.onNodeWithText("制作有声书").performClick()
        waitFor("选章节")
        ui.onNodeWithText("选章节").performClick()
        ui.onNodeWithText("全选").performClick()
        ui.onNodeWithText("选好 2 章").assertIsEnabled()
        ui.onNodeWithText("2  后记").performClick()
        ui.onNodeWithText("选好 1 章").performClick()
        ui.onNodeWithText("自动配音").performClick()
        ui.onNodeWithText("自动补齐台本并配音，保留已有录音。").assertExists()
        ui.onNodeWithText("生成离线音频").performClick()
        waitFor("生成离线音频 · 1 章")
        ui.onNodeWithText("取消").performClick()
        val book = app.db.books().single().id
        val chapter = app.db.chapters(book).first()
        app.db.append(
            chapter,
            Page(
                listOf(Actor("林晓", "female", "adult", "清亮")),
                listOf(Cue(1, "“我会在大桥那一头等你。”", "林晓")),
            ),
            1,
        )
        ui.onNodeWithText("角色与音色").performClick()
        waitFor("林晓")
        ui.onNodeWithContentDescription("编辑林晓").performClick()
        waitFor("用文字设计音色")
        ui.onNodeWithText("用文字设计音色").performClick()
        waitFor("用本书台词试听")
        ui.onNodeWithText("青年，女声，清亮", substring = true).assertExists()
        ui.onNodeWithText("用本书台词试听").performClick()
        ui.onNodeWithText("“我会在大桥那一头等你。”").assertExists()
        ui.onNodeWithText("仅生成试听", substring = true).performScrollTo().performClick()
        waitFor("仅设计试听")
        ui.onNodeWithText("取消").performClick()
        Assert.assertTrue(app.db.personal("offline").isEmpty())
    }

    @Test
    fun readAndResume() {
        waitFor("导入第一本书")
        val app = ui.activity.application as TingMo
        val vm = androidx.lifecycle.ViewModelProvider(ui.activity)[Reader::class.java]
        val text =
            listOf(
                    "渡口的最后一班船开走时，天还没有黑。云的边缘亮着，像一张刚从水里捞起的薄纸。",
                    "林夏把手伸进口袋，摸到了那枚有些发凉的铜钥匙。父亲的来信上只写了一行字。",
                    "“涨潮之前，到灯塔来。”",
                    "海面上拂来一阵风，几只白色的水鸟掠过船尾，消失在暮色里。",
                    "“可我已经好多年没有见过他了。”她轻声说。",
                )
                .joinToString("\n")
        val original =
            "第一章 渡口\n" + (1..12).joinToString("\n") { text } + "\n第二章 灯火\n她在暮色中终于看见了远方的灯火。"
        ui.runOnIdle { vm.paste("晚风过海", original) }
        waitFor("开始阅读")
        val bookId = app.db.books().single().id
        val chapters = app.db.chapters(bookId)
        val units = Script.segments(app.db.body(chapters[0].id))
        app.db.append(
            chapters[0],
            Page(
                listOf(Actor(NARRATOR), Actor("林夏"), Actor("父亲")),
                units.map { u ->
                    Cue(
                        u.id,
                        u.text,
                        when {
                            "涨潮" in u.text -> "父亲"
                            u.quoted -> "林夏"
                            else -> NARRATOR
                        },
                        start = u.start,
                    )
                },
            ),
            units.size,
        )
        Assert.assertEquals(units.size, app.db.chapter(chapters[0].id)!!.marked)
        ui.onNodeWithText("开始阅读").performClick()
        waitFor("排版")
        ui.waitUntil(8000) { vm.session.point.count > 2 }
        ui.runOnIdle { Assert.assertEquals(units.size, vm.data.chapters.first().marked) }
        capture("reader-controls")
        ui.onNodeWithText("排版").performClick()
        waitFor("阅读排版")
        ui.onNodeWithContentDescription("增大字号").performClick()
        ui.runOnIdle { Assert.assertEquals(22, vm.preferences.appearance(bookId).type.size) }
        ui.onNodeWithText("翻页").performClick()
        ui.onNodeWithText("平移").performClick()
        ui.onNodeWithContentDescription("关闭面板").performClick()
        waitFor("排版")
        ui.onNodeWithText("夜间").performClick()
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        ui.waitUntil(6000) { !vm.session.menu }
        capture("reader-night")
        ui.onNodeWithContentDescription("阅读正文").performTouchInput {
            click(centerRight - androidx.compose.ui.geometry.Offset(30f, 0f))
        }
        ui.waitUntil(6000) { vm.session.point.index > 0 }
        val anchor = vm.session.anchor
        Assert.assertTrue(anchor > 0)
        val oldPage = vm.session.point.index
        ui.runOnIdle {
            vm.preferences.put("volume", true)
        }
        ui.waitForIdle()
        fun key(code: Int) {
            ui.runOnIdle {
                val press = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code)
                val release = android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code)
                Assert.assertTrue(ui.activity.onKeyDown(code, press))
                Assert.assertTrue(ui.activity.onKeyUp(code, release))
            }
        }
        key(android.view.KeyEvent.KEYCODE_VOLUME_DOWN)
        ui.waitUntil(6000) { vm.session.point.index == oldPage + 1 }
        key(android.view.KeyEvent.KEYCODE_VOLUME_UP)
        ui.waitUntil(6000) { vm.session.point.index == oldPage }
        ui.onNodeWithContentDescription("阅读正文").performTouchInput { click(center) }
        waitFor("日间")
        ui.onNodeWithText("日间").performClick()
        ui.onNodeWithContentDescription("添加书签").performClick()
        ui.onNodeWithText("笔记 · 可选").performTextInput("阅读测试")
        ui.onNodeWithText("保存书签").performClick()
        ui.waitUntil(6000) { app.db.bookmarks(bookId).size == 1 }
        ui.onNodeWithContentDescription("阅读正文").performTouchInput { click(center) }
        waitFor("排版")
        ui.onNodeWithContentDescription("全文搜索").performClick()
        waitFor("在全书原文中查找")
        ui.onNodeWithText("在全书原文中查找").performTextInput("终于")
        waitFor("找到 1 处")
        ui.onNodeWithText("第二章 灯火").performClick()
        ui.waitUntil(6000) { vm.session.chapter == chapters[1].id }
        ui.waitUntil(6000) {
            ui.onAllNodesWithContentDescription("阅读正文").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithContentDescription("阅读正文").performTouchInput { click(center) }
        waitFor("目录")
        ui.onNodeWithText("目录").performClick()
        ui.runOnIdle { Assert.assertEquals("toc", vm.session.panel) }
        waitFor("书签 1")
        ui.onNodeWithText("书签 1").performClick()
        waitFor("阅读测试")
        ui.onNodeWithText("阅读测试").performClick()
        ui.waitUntil(8000) { vm.session.chapter == chapters[0].id && vm.session.point.index > 0 }
        capture("reader")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("继续阅读")
        ui.waitUntil(5000) { app.db.books().single().anchor > 0 }
        ui.onNodeWithText("继续阅读").performClick()
        ui.waitUntil(8000) { vm.session.point.index > 0 }
        Assert.assertEquals(anchor, vm.session.anchor)
    }

    @Test
    fun navigate() {
        waitFor("导入第一本书")
        capture("shelf")
        ui.onNodeWithText("导入第一本书").performClick()
        ui.onNodeWithText("粘贴文本").performClick()
        ui.onNodeWithText("原文直读 · 合成音频").assertIsNotEnabled()
        ui.onNodeWithText("书名").performTextInput("晚风过海")
        ui.onNodeWithText("粘贴小说正文")
            .performTextInput("第一章 渡口\n夜里，下了一场小雨。\n林夏抬眼问道：“船还会回来吗？”\n第二章 灯火\n远处有一星灯火。")
        ui.onNodeWithText("原文直读 · 合成音频").assertIsEnabled()
        capture("paste")
        ui.onNodeWithText("加入书架").performClick()
        waitFor("开始听书")
        capture("book")
        ui.onNodeWithText("制作有声书").performClick()
        waitFor("自动配音")
        ui.onNodeWithText("自动配音").performClick()
        waitFor("生成离线音频")
        capture("production")
        ui.onNodeWithText("生成离线音频").performClick()
        waitFor("语音合成")
        capture("settings")
        ui.onNodeWithText("语音合成").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("请求体模板 · 默认"))
        ui.onNodeWithText("请求体模板 · 默认").performScrollTo().performClick()
        waitFor("MOSS 请求体")
        ui.onNodeWithText("应用到设置").performScrollTo().performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("语言模型"))
        ui.onNodeWithText("语言模型").performScrollTo().performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("保存并检查余额"))
        waitFor("保存并检查余额")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("角色与音色")
        ui.onNodeWithText("角色与音色").performClick()
        waitFor("旁白")
        ui.onNodeWithContentDescription("添加角色").performClick()
        ui.onNodeWithText("角色名").performTextInput("林夏")
        ui.onNodeWithText("保存 · 自动选声").performClick()
        waitFor("林夏")
        capture("cast")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("制作有声书")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("开始听书")
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("听墨")
        ui.onNodeWithText("晚风过海").assertExists()
        val app = ui.activity.application as TingMo
        val book = app.db.books().single()
        val ch = app.db.chapters(book.id).first()
        val cues =
            listOf(
                Cue(1, "夜里，下了一场小雨。", duration = 2900),
                Cue(2, "林夏抬眼问道：", duration = 2300),
                Cue(3, "“船还会回来吗？”", "林夏", 9, duration = 2500),
            )
        ui.runOnIdle {
            app.listening.value =
                Listening(
                    book,
                    ch.copy(total = 3, marked = 3, ready = 3),
                    cues,
                    starts(cues),
                    2,
                    6000,
                )
        }
        waitFor("第一章 渡口")
        ui.onNodeWithText("第一章 渡口").performClick()
        waitFor("正在收听")
        capture("player")
        ui.onNodeWithText("定时").performClick()
        ui.onNodeWithText("播完本章").assertExists()
        ui.onNodeWithText("关闭计时").performClick()
        ui.onNodeWithText("1.0×").performClick()
        ui.onNodeWithText("随情绪微调语速").assertExists()
        ui.onNodeWithText("缩短长静音").assertExists()
        ui.onNodeWithText("句间停顿").assertExists()
        ui.onNodeWithContentDescription("句间停顿").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("325 毫秒").assertIsDisplayed()
    }
}
