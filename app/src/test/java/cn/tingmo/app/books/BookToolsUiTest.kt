package cn.tingmo.app

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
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
                    if (dialog.window?.attributes?.dimAmount != 0f) canvas.drawColor(0x66000000)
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

    private fun checkShelfHeader(shot: String, singleRow: Boolean) {
        waitFor("导入第一本书")
        val db = ViewModelProvider(ui.activity)[Reader::class.java].db
        try {
            db.add(Importer.text("晚风过海", "第一章\n风起。\n第二章\n雨落。"))
            waitFor("我的书架")
            ui.onNodeWithContentDescription("搜索书架").performClick()
            waitFor("书名或作者")
            capture(shot)
            // The semantics label still says 听墨 even when the screen shows only an ellipsis.
            val title = ui.onNodeWithText("听墨").assertIsDisplayed()
            val results = mutableListOf<TextLayoutResult>()
            title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val layout = results.single()
            val brand = title.fetchSemanticsNode().boundsInRoot
            val fullWidth = layout.multiParagraph.intrinsics.maxIntrinsicWidth
            Assert.assertFalse("听墨标题显示了省略号", layout.isLineEllipsized(0))
            Assert.assertTrue(
                "标题需要 $fullWidth px，实际宽度 ${brand.width} px",
                brand.width + 1 >= fullWidth,
            )
            val actions = listOf("切换到夜间模式", "全部笔记", "搜索书架", "导入书籍")
            val bounds = actions.map {
                ui.onNodeWithContentDescription(it)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
            }
            Assert.assertTrue(
                "顶栏按钮应同排且不遮挡标题",
                bounds.all {
                    !it.overlaps(brand) && bounds.first().center.y in it.top..it.bottom
                },
            )
            if (singleRow)
                Assert.assertTrue(brand.center.y in bounds.first().top..bounds.first().bottom)
            else Assert.assertTrue(brand.bottom <= bounds.first().top)
            ui.onNodeWithText("多选").assertIsDisplayed()
            ui.onNodeWithContentDescription("书架管理").performClick()
            waitFor("批量管理")
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test fun shelfTitleFitsWithSearchOpen() = checkShelfHeader("25", singleRow = true)

    @Test
    fun dragCreatesFolderThenAppendWithoutEnteringSelection() {
        waitFor("导入第一本书")
        val db = ViewModelProvider(ui.activity)[Reader::class.java].db
        fun drag(from: String, to: String, shot: String, creating: Boolean = true) {
            val source = ui.onNodeWithText(from).assertIsDisplayed()
            val start = source.fetchSemanticsNode().boundsInRoot.center
            val end =
                ui.onNodeWithText(to).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
            source.performTouchInput {
                down(center)
                advanceEventTime(700)
                moveBy((end - start) / 2f, 24)
                moveBy((end - start) / 2f, 24)
            }
            // The hover timer starts when the drag overlay enters composition.
            ui.onNodeWithTag("shelf-lift").assertIsDisplayed()
            if (creating) ui.mainClock.advanceTimeBy(650)
            ui.waitForIdle()
            capture(shot)
            ui.onRoot().performTouchInput { up() }
            if (creating) waitFor("保存系列")
        }
        try {
            val a = db.add(Importer.text("雾港·灯塔", "灯亮了。"))
            db.changeActor(a, Actor("江雨", voice = "captain", locked = true))
            val b = db.add(Importer.text("雾港·来信", "收信了。"))
            db.changeActor(b, Actor("江雨"))
            waitFor("雾港·灯塔")
            waitFor("雾港·来信")
            drag("雾港·来信", "雾港·灯塔", "drag-create")
            Assert.assertTrue(db.allSeries().isEmpty())
            capture("folder-create")
            ui.onNodeWithContentDescription("关闭系列").performClick()
            ui.waitForIdle()
            Assert.assertTrue(db.allSeries().isEmpty())
            drag("雾港·来信", "雾港·灯塔", "drag-create")
            ui.onNodeWithText("保存系列").performClick()
            waitFor("系列 · 2 卷")
            Assert.assertEquals(listOf(a, b), db.allSeries().single().books)
            Assert.assertEquals("captain", db.cast(b).single { it.name == "江雨" }.voice)
            val third = db.add(Importer.text("海风", "船出港了。"))
            waitFor("海风")
            drag("海风", "系列 · 2 卷", "drag-grid", creating = false)
            ui.onNodeWithText("保存系列").assertDoesNotExist()
            waitFor("系列 · 3 卷")
            Assert.assertEquals(listOf(a, b, third), db.allSeries().single().books)
            db.add(Importer.text("新书", "初雪。"))
            waitFor("新书")
            val tile = ui.onNodeWithText("新书")
            val original = tile.fetchSemanticsNode().boundsInRoot
            tile.performTouchInput { longClick() }
            ui.onNodeWithText("已选 1 本").assertDoesNotExist()
            ui.onNodeWithText("保存系列").assertDoesNotExist()
            Assert.assertEquals(original, tile.fetchSemanticsNode().boundsInRoot)
            ui.onNodeWithText("多选").performClick()
            Assert.assertEquals(original, tile.fetchSemanticsNode().boundsInRoot)
            tile.performClick()
            waitFor("已选 1 本")
            ui.onNodeWithText("合为系列").assertIsNotEnabled()
            ui.onNodeWithText("系列 · 3 卷").performClick()
            ui.onNodeWithText("海风").performClick()
            ui.onNodeWithContentDescription("关闭系列").performClick()
            waitFor("已选 2 本")
            capture("shelf-select")
            ui.onNodeWithText("合为系列").assertIsEnabled()
            ui.onNodeWithText("完成").performClick()
            ui.onNodeWithText("系列 · 3 卷").assertIsDisplayed()
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    fun gridDropOutsideCancelsAndHorizontalDragFormsSeries() {
        waitFor("导入第一本书")
        val db = ViewModelProvider(ui.activity)[Reader::class.java].db
        try {
            val first = db.add(Importer.text("小岛·上", "这是上卷。"))
            val last = db.add(Importer.text("小岛·下", "这是下卷。"))
            waitFor("小岛·下")
            val source = ui.onNodeWithText("小岛·下").assertIsDisplayed()
            val start = source.fetchSemanticsNode().boundsInRoot.center
            val end =
                ui.onNodeWithText("小岛·上")
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInRoot
                    .center
            Assert.assertTrue(end.x > start.x)
            source.performTouchInput {
                down(center)
                advanceEventTime(700)
                moveBy(androidx.compose.ui.geometry.Offset(0f, height.toFloat() + 40f), 48)
                up()
            }
            ui.onNodeWithText("保存系列").assertDoesNotExist()
            ui.onNodeWithText("已选 1 本").assertDoesNotExist()
            source.performTouchInput {
                down(center)
                advanceEventTime(700)
                moveBy(end - start, 48)
            }
            ui.mainClock.advanceTimeBy(650)
            ui.onRoot().performTouchInput { up() }
            waitFor("保存系列")
            ui.onNodeWithText("保存系列").performClick()
            waitFor("系列 · 2 卷")
            Assert.assertEquals(listOf(first, last), db.allSeries().single().books)
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    fun folderSwipesAndReordersWithoutLosingVolumes() {
        waitFor("导入第一本书")
        val db = ViewModelProvider(ui.activity)[Reader::class.java].db
        try {
            val names =
                listOf("灯塔", "来信", "归途", "夜雨", "晴空", "长夜", "潮声", "启航", "星光", "破晓", "岛屿", "终章")
            val ids = names.map { db.add(Importer.text(it, "风从海上来，遇到$it。")) }
            db.saveSeries(Series(0, "海上的故事", ids))
            waitFor("系列 · 12 卷")
            ui.onNodeWithText("灯塔").assertDoesNotExist()
            ui.onNodeWithText("系列 · 12 卷").performClick()
            waitFor("灯塔")
            val pages = ui.onNodeWithTag("folder-pages").assertIsDisplayed()
            capture("folder-first")
            pages.performTouchInput { swipeLeft() }
            ui.onNodeWithText("终章").assertIsDisplayed()
            capture("folder-last")
            Assert.assertEquals(ids, db.allSeries().single().books)
            pages.performTouchInput { swipeRight() }
            val first = ui.onNodeWithText("灯塔").assertIsDisplayed()
            val a = first.fetchSemanticsNode().boundsInRoot.center
            val b = ui.onNodeWithText("归途").fetchSemanticsNode().boundsInRoot.center
            first.performTouchInput {
                down(center)
                advanceEventTime(700)
                moveBy((b - a) / 2f, 32)
            }
            ui.onNodeWithTag("shelf-lift").assertIsDisplayed()
            capture("folder-sort")
            pages.performTouchInput { moveBy((b - a) / 2f, 36) }
            capture("folder-drop")
            Assert.assertEquals(ids, db.allSeries().single().books)
            pages.performTouchInput { up() }
            val sorted = ids.moveVolume(ids[0], ids[2])
            ui.onNodeWithTag("shelf-lift").assertDoesNotExist()
            capture("folder-reordered")
            ui.waitUntil(5000) { db.allSeries().single().books != ids }
            Assert.assertEquals(sorted, db.allSeries().single().books)
            ui.onNodeWithContentDescription("关闭系列").performClick()
            ui.onNodeWithText("系列 · 12 卷").performClick()
            waitFor("来信")
            Assert.assertEquals(
                a.x,
                ui.onNodeWithText("来信").fetchSemanticsNode().boundsInRoot.center.x,
                2f,
            )
            ui.onNodeWithText("来信").performTouchInput {
                down(center)
                advanceEventTime(700)
                moveBy(b - a, 40)
                cancel()
            }
            ui.waitForIdle()
            Assert.assertEquals(sorted, db.allSeries().single().books)
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    fun folderDraftReordersBeforeSavingAndCancelLeavesBooksUntouched() {
        waitFor("导入第一本书")
        val db = ViewModelProvider(ui.activity)[Reader::class.java].db
        try {
            val ids = (1..3).map { db.add(Importer.text("远航 第${it}卷", "第$it 次出海。")) }
            waitFor("发现系列 · 远航")
            fun arrange() {
                ui.onNodeWithText("发现系列 · 远航").performClick()
                waitFor("保存系列")
                ui.onNodeWithTag("folder-pages").performTouchInput {
                    down(androidx.compose.ui.geometry.Offset(width / 6f, height / 2f))
                    advanceEventTime(700)
                    moveTo(androidx.compose.ui.geometry.Offset(5f * width / 6, height / 2f), 48)
                    up()
                }
                ui.onNodeWithTag("shelf-lift").assertDoesNotExist()
                val a = ui.onNodeWithText("第1卷").fetchSemanticsNode().boundsInRoot
                val b = ui.onNodeWithText("第3卷").fetchSemanticsNode().boundsInRoot
                Assert.assertTrue(a.left > b.left)
                Assert.assertTrue(db.allSeries().isEmpty())
            }
            arrange()
            ui.onNodeWithContentDescription("关闭系列").performClick()
            ui.waitForIdle()
            Assert.assertTrue(db.allSeries().isEmpty())
            arrange()
            ui.onNodeWithText("保存系列").performClick()
            waitFor("系列 · 3 卷")
            Assert.assertEquals(ids.drop(1) + ids.first(), db.allSeries().single().books)
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    fun folderEdgeCarriesTheBookAcrossPages() {
        waitFor("导入第一本书")
        val db = ViewModelProvider(ui.activity)[Reader::class.java].db
        try {
            val ids = (1..12).map { db.add(Importer.text("故事$it", "海边的第$it 天。")) }
            db.saveSeries(Series(0, "四季", ids))
            waitFor("系列 · 12 卷")
            ui.onNodeWithText("系列 · 12 卷").performClick()
            waitFor("故事1")
            val pages = ui.onNodeWithTag("folder-pages")
            val bounds = pages.fetchSemanticsNode().boundsInRoot
            pages.performTouchInput {
                down(androidx.compose.ui.geometry.Offset(width / 6f, height / 6f))
                advanceEventTime(700)
                moveTo(androidx.compose.ui.geometry.Offset(width - 8f, height / 6f), 40)
            }
            ui.mainClock.advanceTimeBy(970)
            pages.performTouchInput {
                moveTo(
                    androidx.compose.ui.geometry.Offset(bounds.width * .5f, bounds.height / 6f),
                    32,
                )
            }
            ui.waitForIdle()
            capture("folder-edge")
            pages.performTouchInput { up() }
            val sorted = ids.moveVolume(ids.first(), ids[10])
            ui.onNodeWithTag("shelf-lift").assertDoesNotExist()
            ui.waitUntil(5000) { db.allSeries().single().books != ids }
            Assert.assertEquals(sorted, db.allSeries().single().books)
            ui.onNodeWithText("故事1").assertIsDisplayed().performClick()
            ui.waitUntil(5000) {
                ViewModelProvider(ui.activity)[Reader::class.java].route.book == ids[0]
            }
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    fun keepOnlyImportedNamesThenRefresh() {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        val voices =
            (1..22).map {
                Voice(
                    "voice-$it",
                    "Generated Voice " + it.toString().padStart(32, '0'),
                    personal = true,
                )
            }
        val ids = voices.map { it.id }.toSet()
        val key = "local"
        try {
            val book = db.add(Importer.text("远航", "扬帆起航。"))
            db.rememberVoices(key, voices, sync = true)
            for (bad in listOf("{}", """{"甲":"unknown"}""", """{"甲":"voice-1","乙":"voice-1"}""")) {
                Assert.assertTrue(runCatching { readVoiceList(bad, ids) }.isFailure)
            }
            Assert.assertTrue(
                runCatching {
                    db.organizePrivateVoices(key, ids - "voice-9", setOf("voice-1"), emptyMap())
                }
                    .isFailure
            )
            ui.runOnIdle {
                vm.options = Options(moss = key)
                vm.draft = vm.options
                vm.go(Screen.Cast, book)
            }
            waitFor("声音工作室")
            ui.onNodeWithText("声音工作室").performClick()
            waitFor("批量整理")
            ui.onNodeWithText("批量整理").performClick()
            ui.onNodeWithText("导入角色清单").performClick()
            ui.onNodeWithText("角色清单内容")
                .performTextReplacement("""{"旁白":"voice-1","叶雨":"voice-3","许舟":"voice-2"}""")
            ui.onNodeWithText("匹配音色").performClick()
            waitFor("保留所选 · 3/22")
            ui.onNodeWithText("保留所选 · 3/22").performScrollTo().performClick()
            capture("voice-keep")
            ui.onNodeWithText("取消").performClick()
            Assert.assertEquals(0, db.personal(key).count { it.hidden })
            ui.onNodeWithText("保留所选 · 3/22").performScrollTo().performClick()
            ui.onNodeWithText("确认整理").performClick()
            waitFor("已移除 19")
            db.rememberVoices(key, voices.reversed(), sync = true)
            Assert.assertEquals(
                mapOf("voice-1" to "旁白", "voice-3" to "叶雨", "voice-2" to "许舟"),
                db.personal(key).filterNot { it.hidden }.associate { it.id to it.name },
            )
            capture("voice-kept")
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    fun privateVoiceNamesManagementAndPicker() {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        val key = "local"
        val raw = Voice("0000187543399744", "温暖柔和的女声，带少许气声", personal = true)
        try {
            val a = db.add(Importer.text("海风", "初次相遇。"))
            val b = db.add(Importer.text("来信", "后来的一天。"))
            db.changeActor(a, Actor("江雨", voice = raw.id, locked = true))
            db.changeActor(b, Actor("江雨"))
            db.saveSeries(Series(0, "雾港", listOf(a, b)))
            db.rememberVoices(key, listOf(raw, Voice("other", "许舟", personal = true)))
            ui.runOnIdle {
                vm.options = Options(moss = key)
                vm.draft = vm.options
                vm.go(Screen.Cast, a)
            }
            waitFor("声音工作室")
            ui.onNodeWithText("声音工作室").performClick()
            waitFor("刷新私有音色")
            ui.onNodeWithContentDescription("试听江雨").assertExists()
            ui.onNodeWithText(raw.name).assertDoesNotExist()
            capture("voice-list")
            ui.onNodeWithContentDescription("管理江雨").performScrollTo().performClick()
            waitFor("保存名称")
            ui.onNodeWithText("音色名称").performTextReplacement("江雨 · 少年")
            capture("voice-manage")
            ui.onNodeWithText("保存名称").performClick()
            ui.waitUntil(5000) {
                ui.onAllNodesWithContentDescription("管理江雨 · 少年").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithContentDescription("管理江雨 · 少年").performScrollTo().performClick()
            ui.onNodeWithText("从列表移除").performClick()
            ui.onNodeWithText("移除").performClick()
            waitFor("已移除 1")
            ui.onNodeWithContentDescription("试听江雨 · 少年").assertDoesNotExist()
            ui.onNodeWithText("已移除 1").performClick()
            capture("voice-removed")
            ui.onNodeWithContentDescription("恢复江雨 · 少年").performScrollTo().performClick()
            ui.waitUntil(5000) {
                ui.onAllNodesWithContentDescription("管理江雨 · 少年").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithContentDescription("编辑江雨").performScrollTo().performClick()
            waitFor("私有")
            ui.onNode(hasText("私有") and isSelectable()).performClick()
            ui.onNodeWithText("许舟").performScrollTo().performClick()
            waitFor("同步到系列「雾港」")
            capture("voice-picker")
            ui.onNodeWithText("保存 · 许舟").performClick()
            ui.waitUntil(5000) { db.cast(b).any { it.voice == "other" } }
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    private fun seriesUi(suffix: String) {
        waitFor("导入第一本书")
        val db = ViewModelProvider(ui.activity)[Reader::class.java].db
        try {
            val one = db.add(Importer.text("雾港 第一卷 盐与风", "海风吹过堤岸。"))
            db.changeActor(
                one,
                Actor("许舟", aliases = listOf("阿舟"), voice = "captain", locked = true),
            )
            db.add(Importer.text("雾港 第二卷 航标", "远处的灯塔亮了。"))
            waitFor("发现系列 · 雾港")
            capture("series-detect$suffix")
            ui.onNodeWithText("发现系列 · 雾港").performClick()
            waitFor("保存系列")
            capture("series-order$suffix")
            ui.onNodeWithText("保存系列").performClick()
            waitFor("系列 · 2 卷")
            capture("series-home$suffix")
            ui.onNodeWithText("系列 · 2 卷").performClick()
            waitFor("第一卷 盐与风")
            capture("folder-home$suffix")
            ui.onNodeWithContentDescription("系列详情").performClick()
            waitFor("编辑系列")
            capture("series-detail$suffix")
            ui.onNodeWithText("系列角色档案").performScrollTo().performClick()
            waitFor("许舟")
            // Large type can put the separate voice button over the center of the row.
            ui.onNodeWithText("许舟", useUnmergedTree = true)
                .performScrollTo()
                .assertIsDisplayed()
                .performTouchInput { click() }
            waitFor("保存档案")
            capture("series-profile$suffix")
            ui.onNodeWithText("保存档案").assertIsDisplayed()
            ui.onNodeWithText("音色").performClick()
            waitFor("设为系列音色")
            capture("series-voice$suffix")
            ui.onNodeWithText("系列档案").performClick()
            ui.onNodeWithText("性格与身份").performTextInput("领航员，谨慎")
            ui.onNodeWithText("保存档案").performClick()
            waitFor("性格与身份：领航员，谨慎")
            ui.onAllNodesWithContentDescription("关闭").onLast().performClick()
            ui.onNodeWithText("读音词典").performScrollTo().performClick()
            waitFor("保存读音")
            capture("series-dict$suffix")
            ui.onNodeWithText("保存读音").assertIsDisplayed()
            ui.onNodeWithText("系列共享").performTextInput("重庆=chong2 qing4")
            ui.onNodeWithText("保存读音").performClick()
            ui.waitUntil(7000) { db.pronunciation(one).series == "重庆=chong2 qing4" }
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test fun seriesControls() = seriesUi("")

    @Test
    fun seriesReaderFollowsOrderBothWaysWithoutStacking() {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        try {
            val one = db.add(Importer.text("雾港 第一卷", "第一章 雾起\n风起。\n第二章 雾散\n天晴了。"))
            val side = db.add(Importer.text("番外", "灯塔亮了。"))
            val two = db.add(Importer.text("雾港 第二卷", "朝阳升起。"))
            db.saveSeries(Series(0, "雾港", listOf(one, side, two)))
            val first = db.books().single { it.id == one }
            val end = db.chapters(one).last()
            val middle = db.chapters(side).single()
            ui.runOnIdle {
                vm.read(first, end.id)
                vm.session.menu = true
            }
            fun turn(label: String, destination: Chapter, shot: String) {
                waitFor(label)
                ui.waitForIdle()
                capture(shot)
                ui.onNodeWithText(label).assertIsEnabled().assertIsDisplayed().performClick()
                ui.waitUntil(7000) { ui.runOnIdle { vm.busy.isEmpty() } }
                Assert.assertEquals(label, Route(Screen.Read, destination.book), vm.route)
                ui.waitUntil(7000) { ui.runOnIdle { vm.data.book?.id == destination.book } }
                Assert.assertEquals(label, destination.id, vm.session.chapter)
            }
            turn("下一卷", middle, "series-reader-first")
            ui.runOnIdle { vm.session.menu = true }
            turn("上一卷", end, "series-reader")
            ui.runOnIdle { vm.back() }
            waitFor("我的书架")
            Assert.assertTrue(db.jobGroups().isEmpty())
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h700dp-normal-long-port-240dpi", fontScale = 1.6f)
    fun seriesLargeType() = seriesUi("-large")

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h700dp-normal-long-port-240dpi")
    fun narrowShelfHeaderKeepsOneRow() = checkShelfHeader("26", singleRow = true)

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h700dp-normal-long-port-240dpi", fontScale = 2f)
    fun shelfHeaderFitsLargeText() = checkShelfHeader("27", singleRow = false)

    @Test
    fun bookLinksUseIndependentChapterAnchorsWithoutNewRequests() {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        try {
            val book = db.add(Importer.text("月光", "第一章 渡口\n月光落在船头。\n风起。\n第二章 灯火\n落雨。"))
            val chapters = db.chapters(book)
            for (ch in chapters) {
                val units = Script.segments(db.body(ch.id))
                val lines = units.map { Cue(it.id, it.text, start = it.start) }
                db.append(ch, Page(emptyList(), lines), lines.size)
                for (line in lines) {
                    val hash = "fixture-${ch.id}-${line.id}".digest()
                    db.file(hash).parentFile!!.mkdirs()
                    db.file(hash).writeBytes(ByteArray(180))
                    db.clip(ch.id, line.id, hash, 1000, 180)
                }
            }
            db.readPosition(book, chapters[0].id, db.body(chapters[0].id).indexOf("风起"))
            db.position(book, chapters[1].id, 1, 500)
            ui.runOnIdle {
                vm.options = Options()
                vm.go(Screen.Book, book)
            }
            waitFor("书籍详情")
            ui.onNodeWithContentDescription("读听进度").performClick()
            waitFor("从阅读处听")
            capture("book-linked")
            ui.onNodeWithText("从阅读处听").performClick()
            waitFor("正在收听")
            val command =
                org.robolectric.Shadows.shadowOf(vm.app as android.app.Application)
                    .nextStartedService
            Assert.assertEquals("listen", command.action)
            Assert.assertEquals(chapters[0].id, command.getLongExtra("ch", 0))
            Assert.assertEquals(2, command.getIntExtra("line", 0))
            Assert.assertTrue(vm.confirm.isEmpty())
            ui.runOnIdle { vm.back() }
            waitFor("书籍详情")
            ui.onNodeWithContentDescription("读听进度").performClick()
            waitFor("从收听处读")
            ui.onNodeWithText("从收听处读").performClick()
            waitFor("朗读")
            Assert.assertEquals(Screen.Read, vm.route.page)
            Assert.assertEquals(chapters[1].id, vm.session.chapter)
            Assert.assertEquals(chapters[1].id, db.books().single().chapter)
            Assert.assertNull(db.pending())
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test
    fun shelfDensityAndSamplePreview() {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        try {
            val names = listOf("晚风过海", "北岛来信", "十月的风", "春分", "灯塔与候鸟", "归途")
            val id =
                names
                    .map { title ->
                        db.add(
                            Manuscript(
                                title,
                                "林青",
                                "EPUB",
                                listOf(
                                    Part(
                                        "第一章 渡口",
                                        "月光落在船头。\n林夏抬头问道：\n“船会回来吗？”\n远处亮起一盏灯。\n“你瞧，船来了。”\n她笑了。\n$title。",
                                    ),
                                    Part("第二章 灯火", "远处的灯塔还亮着。"),
                                ),
                            )
                        )
                    }
                    .first()
            waitFor("我的书架")
            ui.onNodeWithContentDescription("书架管理").performClick()
            ui.onNodeWithText("大").performClick()
            ui.onNodeWithText("3 本").performClick()
            capture("density")
            ui.onNodeWithContentDescription("关闭").performClick()
            Assert.assertEquals(3, vm.app.shelfPrefs().getInt("columns", 0))
            Assert.assertEquals(2, vm.app.shelfPrefs().getInt("covers", 0))
            capture("grid")
            ui.runOnIdle {
                vm.options = Options(llm = "local", moss = "local")
                vm.go(Screen.Book, id)
            }
            waitFor("制作有声书")
            capture("first-book")
            ui.onNodeWithText("制作有声书").performClick()
            waitFor("试配一段")
            ui.onNodeWithText("试配一段").performClick()
            waitFor("查看试配用量")
            capture("sample")
            ui.onNodeWithContentDescription("下一章").performClick()
            waitFor("远处的灯塔还亮着。")
            ui.onNodeWithText("查看试配用量").performClick()
            ui.waitUntil(7000) {
                ui.onAllNodesWithText("仅试配第 1 句", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            ui.onNodeWithText("整章台本分析另计", substring = true).assertIsDisplayed()
            capture("sample-cost")
            ui.onNodeWithText("取消").performClick()
            Assert.assertNull(db.pending())
            Assert.assertNull(vm.pagePlan)
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    private fun listeningFixture(large: Boolean) {
        waitFor("导入第一本书")
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        try {
            val id = db.add(Importer.text("晚风过海", "第一章 渡口\n月光落在船头。\n“船会回来吗？”\n第二章 灯火\n落雨。"))
            val chapter = db.chapters(id).first()
            val lines =
                listOf(
                    Cue(1, "月光落在船头。", duration = 3200),
                    Cue(2, "“船会回来吗？”", "林夏", duration = 3500),
                )
            db.append(chapter, Page(listOf(Actor("林夏")), lines), 2)
            db.readPosition(id, chapter.id, 0)
            db.position(id, chapter.id, 2, 800)
            db.changed()
            val book = db.books().single()
            val s =
                Listening(
                    book,
                    chapter.copy(ready = 2, marked = 2, total = 2),
                    lines,
                    starts(lines),
                    index = 1,
                    time = 4000,
                )
            db.rememberJump(s)
            ui.runOnIdle { vm.go(Screen.Book, id) }
            waitFor("书籍详情")
            ui.onNodeWithContentDescription("读听进度").performClick()
            waitFor("从收听处读")
            ui.onNodeWithText("从阅读处听").assertExists()
            val tag = if (large) "large" else "regular"
            ui.onNodeWithContentDescription("关闭").performClick()
            capture("book-$tag")
            ui.runOnIdle {
                vm.app.listening.value = s
                vm.go(Screen.Play)
            }
            waitFor("标错")
            ui.onNodeWithContentDescription("播放或暂停").assertIsDisplayed()
            capture("listen-$tag")
            if (large) return
            ui.onNodeWithContentDescription("播放设置").performClick()
            ui.onNodeWithText("快退秒数").performScrollTo()
            ui.onAllNodesWithText("5")[0].performClick()
            capture("skip")
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithContentDescription("快退 5 秒").assertIsDisplayed()
            ui.onNodeWithText("标错").performClick()
            ui.waitUntil(7000) { db.listeningPoints(id, true).isNotEmpty() }
            waitFor("已标")
            ui.onNodeWithContentDescription("收听记录").performClick()
            waitFor("播放历史")
            ui.onNodeWithText("随听标错").performClick()
            waitFor("第 2 句")
            capture("flags")
            ui.onNodeWithText("第 2 句").performClick()
            waitFor("修订第 2 句")
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    @Test fun listeningMarkOpensTheRightCue() = listeningFixture(false)

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h700dp-normal-long-port-240dpi", fontScale = 1.6f)
    fun listeningWithLargeFont() = listeningFixture(true)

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
            waitFor("制作有声书")
            ui.runOnIdle { vm.prepare(tasks) }
            waitFor("加入待办")
            ui.onNodeWithText("加入待办").performClick()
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
            ui.onNodeWithText("费用与用量详情").performScrollTo().performClick()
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
            waitFor("制作有声书")
            capture("09")
            ui.onNodeWithText("开始听书").performClick()
            waitFor("开始朗读")
            capture("10")
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithText("制作有声书").performClick()
            waitFor("自动配音")
            ui.onNodeWithText("自动配音").performClick()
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
            ui.onNodeWithText("台本拆分、翻译，费用另计", substring = true).assertIsDisplayed()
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
