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
@Config(sdk = [35], qualifiers = "zh-rCN-w392dp-h814dp-normal-long-port-240dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DesignReviewTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val vm
        get() = ViewModelProvider(ui.activity)[Reader::class.java]

    @After
    fun closeTestLibrary() {
        val db = vm.db
        ui.activityRule.scenario.close()
        db.close()
    }

    private fun waitFor(label: String) {
        ui.waitUntil(10000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(name: String) {
        ui.waitForIdle()
        val bitmap = ui.runOnIdle {
            val frame = ui.activity.window.decorView
            val top = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView
            Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also {
                val canvas = Canvas(it)
                frame.draw(canvas)
                if (top != null && top.width > 0) {
                    canvas.drawColor(0x66000000)
                    canvas.translate(
                        (frame.width - top.width) / 2f,
                        (frame.height - top.height) / 2f,
                    )
                    top.draw(canvas)
                }
            }
        }
        File("build/reports/screens/$name.png")
            .also { it.parentFile!!.mkdirs() }
            .outputStream()
            .use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun listenPanelStaysInReaderAndCachedSuffixNeedsNoKeys() {
        waitFor("导入第一本书")
        val reader = vm
        val db = reader.db
        val body = "雨停了。\n林夏把伞靠在门边。\n「我们出发吧。」"
        val book = db.add(Manuscript("晚风过海", "", "TXT", listOf(Part("第一章 车站", body))))
        val ch = db.chapters(book).single()
        val lines = Script.segments(body).map { Cue(it.id, it.text, start = it.start) }
        db.append(ch, Page(emptyList(), lines), lines.size)
        ui.runOnIdle {
            reader.options = Options(moss = "test")
            reader.read(db.books().single(), ch.id)
        }
        waitFor("朗读")
        ui.onNodeWithText("朗读").performClick()
        waitFor("从本页边配边听")
        capture("page-listen")
        ui.runOnIdle { reader.session.anchor = body.indexOf("林夏") + 1 }
        ui.onNodeWithText("从本页边配边听").performClick()
        waitFor("开始")
        ui.onNodeWithText("从第 2 句听到本章末尾，补配 2 句", substring = true).assertExists()
        capture("page-confirm")
        ui.onNodeWithText("取消").performClick()
        Assert.assertNull(reader.app.active.value)
        for (n in 2..3) {
            val hash = "page-cache-$n".digest()
            db.file(hash).parentFile!!.mkdirs()
            db.file(hash).writeBytes(ByteArray(180))
            db.clip(ch.id, n, hash, 1000, 180)
        }
        Assert.assertEquals(2, db.chapter(ch.id)!!.ready)
        ui.runOnIdle {
            reader.options = Options()
            reader.session.panel = "listen"
        }
        waitFor("从本页播放配音")
        ui.runOnIdle { reader.session.anchor = body.indexOf("林夏") }
        ui.onNodeWithText("从本页边配边听").performClick()
        ui.waitUntil(8000) {
            ui.onAllNodesWithText("朗读").fetchSemanticsNodes().isEmpty() &&
                reader.session.follow &&
                reader.busy.isEmpty()
        }
        val command =
            org.robolectric.Shadows.shadowOf(reader.app as android.app.Application)
                .nextStartedService
        Assert.assertEquals("listen", command.action)
        Assert.assertEquals(2, command.getIntExtra("line", 0))
        Assert.assertEquals(ch.id, command.getLongExtra("ch", 0))
        Assert.assertEquals(Screen.Read, reader.route.page)
        Assert.assertTrue(reader.confirm.isEmpty())
        Assert.assertNull(reader.app.active.value)
    }

    @Test
    fun pageConfirmationStartsOnlyThisChapterAndSendsTheSameLineToBothServices() {
        waitFor("导入第一本书")
        val reader = vm
        val db = reader.db
        val body = "远处有一条船。\n夜色渐深。\n海面亮起了灯光。"
        val book =
            db.add(Manuscript("晚风过海", "", "TXT", listOf(Part("一", body), Part("二", "这里不应预制。"))))
        val chapters = db.chapters(book)
        val ch = chapters.first()
        ui.runOnIdle {
            reader.options = Options(moss = "test", llm = "test")
            reader.production = Production(ahead = 3, cap = 1.0)
            reader.read(db.books().single(), ch.id)
        }
        waitFor("朗读")
        ui.onNodeWithText("朗读").performClick()
        waitFor("从本页边配边听")
        ui.runOnIdle { reader.session.anchor = body.indexOf("夜色") }
        ui.onNodeWithText("从本页边配边听").performClick()
        waitFor("开始")
        ui.onNodeWithText("从第 2 句听到本章末尾，补配 2 句", substring = true).assertExists()
        ui.onNodeWithText("开始").performClick()
        ui.waitUntil(8000) {
            ui.onAllNodesWithText("开始").fetchSemanticsNodes().isEmpty() &&
                reader.session.follow &&
                reader.busy.isEmpty()
        }
        val shadow = org.robolectric.Shadows.shadowOf(reader.app as android.app.Application)
        val actions =
            listOf(shadow.nextStartedService, shadow.nextStartedService).associateBy { it.action }
        Assert.assertEquals(setOf("page", "follow"), actions.keys)
        for (intent in actions.values) {
            Assert.assertEquals(ch.id, intent.getLongExtra("ch", 0))
            Assert.assertEquals(2, intent.getIntExtra("line", 0))
        }
        Assert.assertEquals(listOf(2, 0), db.chapters(book).map { it.queue })
        Assert.assertEquals(Screen.Read, reader.route.page)
        db.endPage(ch.id)
        ui.runOnIdle { reader.app.active.value = null }
    }

    @Test
    fun settingsAllowScreenshotsWhileLockStillProtectsBooks() {
        waitFor("导入第一本书")
        val reader = vm
        fun protectedWindow() =
            ui.activity.window.attributes.flags and
                android.view.WindowManager.LayoutParams.FLAG_SECURE != 0
        ui.onNodeWithText("设置").performClick()
        waitFor("服务")
        ui.runOnIdle {
            Assert.assertFalse(protectedWindow())
            reader.access.verified("enable")
        }
        ui.runOnIdle {
            Assert.assertFalse(protectedWindow())
            reader.go(Screen.Home)
        }
        waitFor("导入第一本书")
        ui.runOnIdle {
            Assert.assertTrue(protectedWindow())
            reader.access.verified("disable")
        }
    }

    @Test
    fun replacingVoiceOffersOnlyTheOldAudioAndCancelPreservesIt() {
        waitFor("导入第一本书")
        val reader = vm
        val db = reader.db
        val id = db.add(Importer.text("晚风过海", "风起了。"))
        val ch = db.chapters(id).single()
        val a = Actor(NARRATOR, voice = "original", locked = true)
        db.append(ch, Page(listOf(a), listOf(Cue(1, "风起了。"))), 1)
        val hash = "cached-book".digest()
        db.file(hash).parentFile!!.mkdirs()
        db.file(hash).writeBytes(ByteArray(128))
        db.clip(ch.id, 1, hash, 1500, 128)
        db.saveVoices(listOf(Voice("original", "旧声"), Voice("new", "远山")))
        ui.runOnIdle {
            reader.options = Options(moss = "test")
            reader.go(Screen.Cast, id)
        }
        waitFor("选音色")
        ui.onNodeWithText("重配旧音频", substring = true).assertDoesNotExist()
        ui.onNodeWithText("选音色").performClick()
        ui.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
            .performScrollToNode(hasText("音色 ID · 可粘贴私有音色"))
        ui.onNodeWithText("音色 ID · 可粘贴私有音色").performTextReplacement("new")
        ui.onNodeWithText("保存 · 远山").performClick()
        waitFor("重配旧音频 · 1 句")
        ui.onNodeWithText("重配旧音频 · 1 句").performScrollTo().assertIsEnabled()
        capture("revoice")
        ui.onNodeWithText("重配旧音频 · 1 句").performClick()
        waitFor("开始重配")
        ui.onNodeWithText("1 章 · 1 句 · 4 字符", substring = true).assertExists()
        capture("revoice-confirm")
        ui.onNodeWithText("取消").performClick()
        Assert.assertEquals(hash, db.lines(ch.id).single().clip)
        Assert.assertEquals(128L, db.file(hash).length())
        Assert.assertNull(reader.app.active.value)
    }

    @Test
    fun speakerColumnsAndReadingSliders() {
        waitFor("导入第一本书")
        val reader = vm
        val db = reader.db
        val body =
            listOf(
                    "「最后一班船已经开走了。」",
                    "「别急，灯塔那边还有人。」",
                    "林小夏沿着堤岸走了几步，回头望着旧码头。海风掀起了长椅上的报纸。",
                    "「看，灯又亮起来了。」",
                    "程远把钥匙递过去，轻声说：「你来开门吧。」",
                    "「好。」",
                    "她握紧那枚小小的钥匙。",
                )
                .joinToString("\n")
        val book =
            db.add(
                Importer.text("晚风过海", "第一章 灯塔\n" + body + "\n" + "灯塔的灯在海面上投下了一条金色的小路。\n".repeat(20))
            )
        val ch = db.chapters(book).first()
        val lines =
            Script.segments(db.body(ch.id)).map { u ->
                Cue(
                    u.id,
                    u.text,
                    when {
                        !u.quoted -> NARRATOR
                        "别急" in u.text || "开门" in u.text -> "程远"
                        else -> "林小夏"
                    },
                    start = u.start,
                )
            }
        db.append(ch, Page(listOf(Actor("林小夏"), Actor("程远")), lines), lines.size)
        ui.runOnIdle { reader.go(Screen.Book, book) }
        waitFor("开始阅读")
        ui.onNodeWithText("开始阅读").performClick()
        waitFor("排版")
        ui.waitUntil(8000) {
            reader.session.point.count > 1 && reader.data.chapters.first().marked == lines.size
        }
        ui.runOnIdle { reader.session.menu = false }
        ui.waitForIdle()
        capture("badges")
        ui.runOnIdle {
            reader.session.menu = true
            reader.session.panel = "style"
        }
        waitFor("阅读排版")
        ui.onNodeWithText("阅读排版").assertIsDisplayed()
        ui.onNodeWithText("边距").performScrollTo().performClick()
        waitFor("左边距")
        ui.onNodeWithContentDescription("左边距").performSemanticsAction(
            androidx.compose.ui.semantics.SemanticsActions.SetProgress
        ) {
            it(27f)
        }
        ui.runOnIdle { Assert.assertEquals(27, reader.preferences.appearance(book).type.left) }
        ui.onNodeWithContentDescription("减小左边距").performClick()
        ui.runOnIdle { Assert.assertEquals(26, reader.preferences.appearance(book).type.left) }
        capture("margins")
        ui.runOnIdle { reader.session.panel = "auto" }
        waitFor("每屏用时")
        capture("autopage")
        ui.onNodeWithContentDescription("关闭面板").performClick()
        ui.runOnIdle { reader.go(Screen.Home) }
        ui.waitForIdle()
    }

    @Test
    fun readingTransportTracksTheCurrentSentenceWithoutCoveringText() {
        waitFor("导入第一本书")
        val reader = vm
        val db = reader.db
        val paragraphs =
            listOf(
                "「最后一班船已经开走了。」",
                "「别急，灯塔那边还有人。」",
                "林小夏沿着堤岸走了几步，回头望着旧码头。海风掀起了长椅上的报纸。",
                "「看，灯又亮起来了。等那束光再绕回来，我们就能看清对岸的路了。」",
                "程远把钥匙递过去，轻声说：「你来开门吧。」",
                "「好。」",
                "她握紧那枚小小的钥匙。",
            )
        val body = paragraphs.joinToString("\n")
        val id = db.add(Manuscript("晚风过海", "叶青", "TXT", listOf(Part("第一章  灯塔", body))))
        val ch = db.chapters(id).first()
        val lines =
            Script.segments(body).map { seg ->
                Cue(
                    seg.id,
                    seg.text,
                    when {
                        !seg.quoted -> NARRATOR
                        "别急" in seg.text || "开门" in seg.text -> "程远"
                        else -> "林小夏"
                    },
                    start = seg.start,
                    duration = 3000,
                )
            }
        db.append(ch, Page(listOf(Actor("林小夏"), Actor("程远")), lines), lines.size)
        val book = db.books().single()
        val item =
            Listening(
                book,
                db.chapter(ch.id)!!,
                lines,
                starts(lines),
                index = 3,
                time = 10000L,
                playing = true,
            )
        ui.runOnIdle {
            reader.preferences.put("guided", true)
            reader.app.listening.value = item
            reader.read(book, ch.id)
            reader.session.follow = true
        }
        ui.waitUntil(8000) {
            ui.onAllNodesWithContentDescription("阅读正文").fetchSemanticsNodes().isNotEmpty()
        }
        val pause = ui.onNodeWithContentDescription("暂停朗读").assertIsDisplayed()
        pause.assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(56f))
        val bodyRect = ui.onNodeWithContentDescription("阅读正文").fetchSemanticsNode().boundsInRoot
        val rect = pause.fetchSemanticsNode().boundsInRoot
        Assert.assertTrue(rect.top >= bodyRect.bottom)
        Assert.assertEquals(ui.activity.window.decorView.width / 2f, rect.center.x, 2f)
        val prev = ui.onNodeWithContentDescription("上一句").assertIsDisplayed().assertIsEnabled()
        val next = ui.onNodeWithContentDescription("下一句").assertIsDisplayed().assertIsEnabled()
        Assert.assertTrue(prev.fetchSemanticsNode().boundsInRoot.right <= rect.left)
        Assert.assertTrue(next.fetchSemanticsNode().boundsInRoot.left >= rect.right)
        val spaced = item.retime(Pacing.NORMAL)
        Assert.assertEquals(2 to spaced.lead(2), spaced.seekPoint(spaced.adjacent(-1)!!))
        Assert.assertEquals(4 to spaced.lead(4), spaced.seekPoint(spaced.adjacent(1)!!))
        ui.waitUntil(8000) { reader.data.chapters.firstOrNull()?.marked == lines.size }
        capture("reading-speech")
        ui.onNodeWithContentDescription("关闭朗读跟随").performClick()
        ui.onNodeWithContentDescription("回到朗读位置并跟随").assertIsDisplayed()
        ui.runOnIdle {
            reader.app.listening.value = item.copy(index = 4, time = 12000L, playing = false)
        }
        waitFor("播放器")
        ui.onNodeWithText("播放器")
            .assert(
                SemanticsMatcher.expectValue(
                    androidx.compose.ui.semantics.SemanticsProperties.StateDescription,
                    "已暂停",
                )
            )
        ui.onNodeWithContentDescription("继续朗读").assertIsDisplayed()
        capture("reading-paused")
        ui.runOnIdle { reader.preferences.toggleNight() }
        capture("reading-paused-night")
        ui.onNodeWithText("播放器").performClick()
        waitFor("读原文")
        ui.onNodeWithText("读原文").performClick()
        waitFor("播放器")
        Assert.assertTrue(reader.session.deckShown && reader.session.follow)
        Assert.assertEquals(Screen.Read, reader.route.page)
        ui.onNodeWithContentDescription("关闭朗读跟随").performClick()
        ui.runOnIdle {
            reader.app.listening.value = item.copy(index = 0, time = 0, playing = false)
        }
        prev.assertIsNotEnabled()
        next.assertIsEnabled()
        ui.runOnIdle {
            reader.app.listening.value =
                item.copy(index = lines.lastIndex, time = item.total, playing = false)
        }
        prev.assertIsEnabled()
        next.assertIsNotEnabled()
        ui.onNodeWithContentDescription("继续朗读").assertIsDisplayed()
        ui.onNodeWithContentDescription("回到朗读位置并跟随").performClick()
        ui.runOnIdle {
            Assert.assertTrue(reader.session.follow)
            reader.app.listening.value = null
        }
        ui.onNodeWithContentDescription("继续朗读").assertDoesNotExist()
    }

    @Test
    fun pausedSentenceStepsCanCrossRequestsBeforeTheEngineIsReady() {
        val raw = "「来吧」。船开了。\n准备靠岸。"
        val parts = Filtered(raw, IntArray(raw.length + 1) { it }).chunks(8, 10)
        Assert.assertEquals(2, parts.size)
        // Hold the renderer on the main queue. No real engine or network is needed for navigation.
        val reader = vm
        ui.runOnIdle {
            val engine =
                EnginePlayer(
                    reader.app,
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main),
                )
            engine.begin("渡口", parts, EngineConfig(), 1)
            try {
                engine.pause()
                engine.step(-1)
                Assert.assertFalse(engine.status!!.hasPrevious)
                engine.step(1)
                Assert.assertEquals(parts[0].steps.last().span, engine.status!!.spoken)
                engine.step(1)
                Assert.assertEquals(1, engine.status!!.index)
                Assert.assertFalse(engine.status!!.hasNext)
                engine.step(1)
                engine.step(-1)
                Assert.assertEquals(parts[0].steps.last().span, engine.status!!.spoken)
                Assert.assertTrue(engine.status!!.paused)
            } finally {
                engine.stop()
            }
        }
    }

    @Test
    fun catalogGoesBackDownAndSupportsDragAndOutsideDismiss() {
        waitFor("导入第一本书")
        val reader = vm
        val db = reader.db
        val id =
            db.add(
                Manuscript(
                    "晚风过海",
                    "叶青",
                    "TXT",
                    listOf("渡口", "灯塔", "旧时光", "陌生人", "海盐", "信笺", "雨后").mapIndexed { i, n ->
                        Part("第${i+1}章  $n", "海面上拂来一阵风，几只水鸟掠过船尾。".repeat(20))
                    },
                )
            )
        val book = db.books().single()
        val first = db.chapters(id).first()
        ui.runOnIdle { reader.read(book, first.id) }
        waitFor("目录")
        fun open() {
            ui.onNodeWithText("目录").performClick()
            waitFor("目录与书签")
            ui.waitForIdle()
        }
        open()
        val heading = ui.onNodeWithText("目录与书签")
        val before = heading.fetchSemanticsNode().boundsInRoot.top
        capture("reading-catalog")
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithContentDescription("关闭面板").performClick()
            ui.waitForIdle()
            ui.runOnIdle { Assert.assertEquals("", reader.session.panel) }
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            ui.mainClock.advanceTimeBy(112)
            capture("reading-catalog-exit")
            val during = heading.fetchSemanticsNode().boundsInRoot.top
            Assert.assertTrue("Expected downward exit $before -> $during", during > before + 5)
            ui.mainClock.advanceTimeBy(240)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        heading.assertDoesNotExist()
        open()
        heading.performTouchInput {
            swipe(center, center + androidx.compose.ui.geometry.Offset(0f, 200f), 300)
        }
        heading.assertDoesNotExist()
        open()
        ui.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(120f, 100f)) }
        heading.assertDoesNotExist()
        open()
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        heading.assertDoesNotExist()
        ui.runOnIdle { Assert.assertTrue(reader.session.menu) }
    }

    @Test
    fun distinctReadingAndListeningPositions() {
        waitFor("导入第一本书")
        capture("welcome")
        val reader = vm
        val db = reader.db
        val text =
            listOf(
                "渡口的最后一班船开走时，天还没有黑。",
                "云的边缘亮着，像一张刚从水里捞起的薄纸。",
                "林夏把手伸进口袋，摸到了那枚有些发凉的钥匙。",
                "“涨潮之前，到灯塔来。”",
                "海面上拂来一阵风，几只水鸟掠过船尾。",
                "“可我已经好多年没有见过他了。”",
                "她轻声说。",
            )
        val body = text.joinToString("\n")
        db.add(Manuscript("山居手记", "周桉", "TXT", listOf(Part("初春", body + "春天。"))))
        db.add(Manuscript("星期四的图书馆", "程林", "EPUB", listOf(Part("第一章", body + "潮湿的书页。"))))
        val id =
            db.add(
                Manuscript(
                    "晚风过海",
                    "叶青",
                    "EPUB",
                    listOf("渡口", "灯塔", "旧时光", "陌生人", "海盐", "信笺", "雨后", "微光", "归来", "后记")
                        .mapIndexed { i, n ->
                            Part("第${i+1}章  $n", if (i == 0) body else (body + "\n").repeat(6))
                        },
                )
            )
        val (first, second) = db.chapters(id)
        val cues = text.mapIndexed { i, l ->
            Cue(
                i + 1,
                l,
                if (i == 3) "程远" else if (i == 5) "林夏" else NARRATOR,
                if (i == 5) 3 else 0,
                start = body.indexOf(l),
            )
        }
        db.append(
            first,
            Page(
                listOf(Actor("林夏", "female", "adult", "清亮"), Actor("程远", "male", "adult", "沉稳")),
                cues,
            ),
            cues.size,
        )
        cues.forEach { db.clip(first.id, it.id, "0".repeat(64), 3200, 12000) }
        db.readPosition(id, second.id, 0)
        db.position(id, first.id, 4, 1000)
        val now = java.time.LocalDate.now()
        val zone = java.time.ZoneId.systemDefault()
        val week = now.minusDays(now.dayOfWeek.value - 1L)
        val readingMinutes = listOf(3, 6, 2, 5, 4, 3, 1)
        for (i in 0..6) {
            val day = week.plusDays(i.toLong())
            val end = day.atTime(16, 0).atZone(zone).toInstant().toEpochMilli()
            db.recordTime(
                id,
                false,
                readingMinutes[i] * 60000L + (if (i == 0) 30000 else 0),
                end,
                zone,
            )
            db.recordTime(
                id,
                true,
                listOf(4, 7, 10, 2, 16, 6, 9)[i] * 60000L + (if (i == 0) 20000 else 0),
                end,
                zone,
            )
            db.spend(id, MossSpeech.charge(listOf(500, 850, 1600, 270, 1100, 580, 750)[i]), day)
            val band = if (i == 0 || i == 2 || i == 4) RateBand.PEAK else RateBand.OFF_PEAK
            val amount = PriceBook.defaults.flash.price(Tokens(300, 1700, 600), band)
            db.spend(
                id,
                Charge(
                    Meter(ServiceKind.LLM, "DeepSeek", FLASH, "Token"),
                    2600,
                    amount,
                    hit = 300,
                    miss = 1700,
                    output = 600,
                    origin = UsageOrigin.API,
                    band = band,
                ),
                day,
            )
        }
        db.spend(
            id,
            Charge(Meter(ServiceKind.TTS, "海风语音", "studio-tts", "秒"), 680, .018),
            week.plusDays(4),
        )
        val book = db.books().first { it.id == id }
        val lines = db.lines(first.id)
        val listening = Listening(book, db.chapter(first.id)!!, lines, starts(lines), 3, 10500)
        ui.runOnIdle { reader.go(Screen.Stats) }
        waitFor("阅读统计")
        waitFor("24 分 30 秒")
        capture("insights")
        ui.onNodeWithContentDescription("筛选服务").performScrollTo().performClick()
        waitFor("DeepSeek")
        ui.onNode(hasText(FLASH) and hasAnyAncestor(isPopup())).performScrollTo().performClick()
        waitFor("¥0.0411")
        ui.onNodeWithText("24 分 30 秒").assertExists()
        ui.onNodeWithContentDescription("筛选服务").performClick()
        ui.onNodeWithText("全部服务").performClick()
        ui.onNodeWithContentDescription("${week.plusDays(4)}，语音服务", substring = true).performClick()
        waitFor("4 分 0 秒")
        waitFor("取消选中")
        capture("selected-date")
        ui.onNodeWithText("取消选中").performClick()
        waitFor("24 分 30 秒")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("用量明细"))
        ui.onNodeWithContentDescription("展开 $FLASH").performScrollTo().performClick()
        ui.onNodeWithText("缓存命中 2100  ·  未命中 11900").performScrollTo()
        ui.onNodeWithText("接口用量 · 高峰").assertExists()
        ui.onNodeWithText("接口用量 · 空闲").assertExists()
        capture("usage-details")
        ui.onNodeWithText("查看 MOSS 单价").assertDoesNotExist()
        ui.onNodeWithText("查看分时价格").assertDoesNotExist()
        ui.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        ui.onNodeWithText("月").performClick()
        ui.waitForIdle()
        capture("usage-month")
        ui.runOnIdle { reader.go(Screen.Home) }
        val resume = "续听 · ${first.title}"
        waitFor(resume)
        capture("bookshelf")
        ui.runOnIdle { reader.app.listening.value = listening }
        waitFor(first.title)
        ui.onNodeWithText(resume).assertDoesNotExist()
        ui.onNodeWithText("继续阅读").performClick()
        waitFor("朗读")
        ui.onNodeWithText("朗读").performClick()
        waitFor("上次听到 · ${first.title}")
        ui.onNodeWithText("用系统语音朗读本章").assertIsDisplayed()
        ui.onNodeWithText("跟随朗读翻页").assertDoesNotExist()
        capture("read-or-listen")
        ui.onNodeWithText("打开播放器").performScrollTo().performClick()
        waitFor("正在收听")
        Assert.assertEquals(22400L, listening.total)
        Assert.assertEquals(11900L, listening.remaining)
        ui.onNodeWithText("00:10").assertIsDisplayed()
        ui.onNodeWithText("余 00:11").assertIsDisplayed()
        ui.onNodeWithText("第 4 / 7 句").assertIsDisplayed()
        capture("listening")
        ui.onNodeWithText("目录").performClick()
        waitFor("播放目录")
        ui.onNodeWithText("当前").assertIsDisplayed()
        capture("catalog")
        ui.onNodeWithContentDescription("关闭").performClick()
        ui.onNodeWithText("1.0×").performClick()
        ui.onNodeWithText("2.0×").assertIsDisplayed()
        ui.onNodeWithText("响度对齐").performScrollTo().assertIsOn().performClick()
        Assert.assertFalse(reader.app.getSharedPreferences("listen", 0).getBoolean("align", true))
        ui.onNodeWithText("响度对齐").performClick()
        capture("sound-controls")
        ui.onNodeWithContentDescription("关闭").performScrollTo().performClick()
        ui.runOnIdle {
            reader.app.listening.value = null
            reader.go(Screen.Book, id)
        }
        waitFor("书籍详情")
        capture("contents")
        ui.onNodeWithContentDescription("第1章台本与配音").performScrollTo().performClick()
        waitFor("配音台本")
        capture("voices")
        ui.runOnIdle { reader.go(Screen.Home) }
        ui.waitForIdle()
    }

    @Test fun workshopStages() = workshop(false)

    @Config(qualifiers = "zh-rCN-w320dp-h680dp-normal-long-port-night-240dpi")
    @Test
    fun workshopCompact() = workshop(true)

    private fun workshop(night: Boolean) {
        waitFor("导入第一本书")
        val reader = vm
        val db = reader.db
        val book =
            db.add(
                Manuscript(
                    "雾港 第二卷 归灯",
                    "听墨",
                    "TXT",
                    listOf(
                        Part("雾中的轮渡", "夜色笼罩渡口。\n“船长，回港吗？”"),
                        Part("海风", "远方传来雾笛声。"),
                    ),
                )
            )
        val chapters = db.chapters(book)
        val name = if (night) "compact" else "day"
        fun shot(stage: String) = capture("workshop/$name-$stage")
        fun scroll(label: String) {
            ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        }
        val people = listOf(Actor(NARRATOR, voice = "n"), Actor("沈澜", voice = "a"))
        ui.runOnIdle {
            reader.options = Options(llm = "test", moss = "test")
            reader.go(Screen.Book, book)
        }
        waitFor("制作有声书")
        shot("book")
        ui.onNodeWithText("制作有声书").performClick()
        waitFor("分析整本书")
        shot("start")
        ui.onNodeWithText("分析整本书").performClick()
        waitFor("立即生成台本")
        Assert.assertEquals(1, reader.action)
        Assert.assertEquals(2, reader.confirm.size)
        shot("confirm")
        ui.onNodeWithText("取消").performClick()
        for (ch in chapters) {
            val lines =
                Script.segments(db.body(ch.id)).map { Cue(it.id, it.text, start = it.start) }
            db.append(ch, Page(people, lines, "离港"), lines.size)
        }
        db.flagCue(chapters.first().id, 2, true)
        waitFor("按校对稿配音")
        shot("ready")
        ui.onNodeWithText("校对台本").performClick()
        waitFor("解除标错")
        shot("proof")
        ui.onNodeWithText("修订").performClick()
        waitFor("修订第 2 句")
        shot("edit")
        ui.onNodeWithContentDescription("关闭").performClick()
        ui.runOnIdle { reader.back() }
        waitFor("解除标错")
        ui.onNodeWithText("解除标错").performClick()
        ui.waitUntil(8000) { db.flaggedLines(chapters.first().id).isEmpty() }
        ui.onNodeWithText("制作").performClick()
        waitFor("按校对稿配音")
        scroll("按校对稿配音")
        shot("audio")
        ui.onNodeWithText("按校对稿配音").performClick()
        waitFor("立即配音")
        Assert.assertEquals(REVIEWED_AUDIO, reader.action)
        Assert.assertEquals(2, reader.confirm.size)
        shot("estimate")
        ui.onNodeWithText("取消").performClick()
        val hash = "workshop".digest()
        db.file(hash).parentFile!!.mkdirs()
        db.file(hash).writeBytes(ByteArray(120))
        db.commitClips(
            chapters.first().id,
            listOf(Library.Saved(1, hash, 1200, 120, "earlier".digest())),
        )
        ui.onNodeWithText("按句重配").performClick()
        waitFor("选中有变化的句子")
        ui.onNodeWithText("选中有变化的句子").performClick()
        waitFor("核对费用 · 已选 1 句")
        shot("retake")
        ui.onNodeWithText("核对费用 · 已选 1 句").performClick()
        waitFor("确认重配")
        shot("replace")
        Assert.assertNull(reader.app.active.value)
        ui.onNodeWithContentDescription("关闭").performClick()
        for (ch in chapters) {
            for (line in db.lines(ch.id).filter { it.clip.isBlank() }) db.clip(
                ch.id,
                line.id,
                hash,
                1200,
                120,
            )
        }
        ui.onNodeWithText("制作").performClick()
        waitFor("全书录音已就绪")
        scroll("导出有声书与字幕")
        ui.onNodeWithText("导出有声书与字幕").performClick()
        waitFor("保存 ZIP")
        shot("export")
    }

    @Config(qualifiers = "zh-rCN-w340dp-h730dp-normal-long-port-night-240dpi")
    @Test
    fun nightUsageWithDenseDaysAndLongModelNames() {
        waitFor("导入第一本书")
        val reader = vm
        val db = reader.db
        val id = db.add(Importer.text("有点长的书名和它的副标题", "一盏灯。"))
        val now = java.time.LocalDate.now().withDayOfMonth(1)
        for (i in 1..now.lengthOfMonth()) {
            val date = now.withDayOfMonth(i)
            val end =
                date
                    .atTime(16, 0)
                    .atZone(java.time.ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
            db.recordTime(id, false, 30000L * (i % 7 + 1), end)
            db.recordTime(id, true, 90000L * (i % 5), end)
            db.spend(id, MossSpeech.charge(i * 100), date)
            db.spend(
                id,
                Charge(
                    Meter(ServiceKind.LLM, "长名称服务商", "language-model-test-2026.12", "Token"),
                    5670,
                    .0005 * i,
                    .001 * i,
                    500,
                    4670,
                    500,
                ),
                date,
            )
        }
        ui.runOnIdle { reader.go(Screen.Stats) }
        waitFor("阅读统计")
        ui.onNodeWithText("月").performClick()
        ui.onNodeWithText("全部书籍").performClick()
        waitFor("有点长的书名和它的副标题")
        ui.onNodeWithText("有点长的书名和它的副标题").performClick()
        waitFor("阅读统计")
        ui.waitForIdle()
        capture("night-month")
        ui.onNodeWithContentDescription("${now.withDayOfMonth(15)}，阅读", substring = true)
            .performClick()
        waitFor("取消选中")
        ui.onNodeWithText("取消选中").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("离线存储"))
        capture("night-cost")
        ui.runOnIdle { reader.go(Screen.Home) }
        ui.waitForIdle()
    }

    @Test
    fun editRatesWithoutSubmittingNetworkRequests() {
        waitFor("导入第一本书")
        val reader = vm
        ui.runOnIdle { reader.go(Screen.Settings) }
        waitFor("本地费率")
        ui.onNodeWithText("本地费率").performClick()
        waitFor("DeepSeek Flash · 元 / 百万 Token")
        capture("pricing")
        ui.onNodeWithContentDescription("空闲命中").performTextReplacement("-1")
        ui.onNodeWithText("应用到设置").assertIsNotEnabled()
        ui.onNodeWithText("恢复本页默认").performClick()
        ui.onNodeWithContentDescription("高峰输出").performTextReplacement("8.5")
        ui.onNode(hasText("MOSS") and hasAnyAncestor(isDialog())).performClick()
        waitFor("MOSS · 元 / 万字符")
        ui.onNodeWithContentDescription("语音合成").performTextReplacement("0.36")
        capture("pricing-moss")
        ui.onNodeWithText("应用到设置").performClick()
        waitFor("本地费率 · 自定义")
        Assert.assertEquals(.36, reader.draft.prices.speech.price, 0.0)
        ui.onNodeWithText("保存").assertIsEnabled().performClick()
        waitFor("设置已保存，密钥已加密")
        Assert.assertEquals(reader.app.notice.value, .36, reader.options.prices.speech.price, 0.0)
        Assert.assertEquals(.36, reader.app.vault.read().prices.speech.price, 0.0)
        Assert.assertEquals(8.5, reader.app.vault.read().prices.flash.peak.output, 0.0)
        ui.runOnIdle { reader.go(Screen.Home) }
        ui.waitForIdle()
    }

    @Config(qualifiers = "zh-rCN-w340dp-h730dp-normal-long-port-night-240dpi")
    @Test
    fun nightOnCompactScreen() {
        waitFor("导入第一本书")
        ui.onNodeWithText("听墨").assertIsDisplayed()
        capture("compact-night")
        ui.onNodeWithText("设置").performClick()
        waitFor("DeepSeek")
        capture("services-night")
        ui.onNodeWithText("本机").performClick()
        waitFor("响度对齐")
        capture("device-night")
        val versionLabel = "听墨  ${BuildConfig.VERSION_NAME}"
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(versionLabel))
        ui.onNodeWithText(versionLabel).assertIsDisplayed()
        ui.onNodeWithText("GitHub 仓库").performScrollTo().assertIsDisplayed()
        capture("device-links-night")
        val app = org.robolectric.Shadows.shadowOf(vm.app as android.app.Application)
        for ((label, expected) in listOf(
            "软件更新" to "https://github.com/HunterShenSmzh/TingMo/releases/latest",
            "GitHub 仓库" to "https://github.com/HunterShenSmzh/TingMo",
        )) {
            ui.onNodeWithText(label).performScrollTo().assertIsDisplayed().performClick()
            val intent = checkNotNull(app.nextStartedActivity) { label }
            Assert.assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
            Assert.assertEquals(expected, intent.dataString)
        }
        ui.runOnIdle { vm.go(Screen.Home) }
        ui.waitForIdle()
    }
}
