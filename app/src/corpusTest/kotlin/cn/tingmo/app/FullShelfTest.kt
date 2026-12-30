package cn.tingmo.app

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w360dp-h760dp-normal-long-port-240dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FullShelfTest {
    @get:Rule val ui = returningReaderRule()

    private fun waitFor(label: String) {
        ui.waitUntil(7000) { ui.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(id: String) {
        if (System.getenv("TINGMO_SHELF_PREVIEW").isNullOrBlank()) return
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
        File(System.getenv("TINGMO_SHELF_PREVIEW") ?: return, "$id.png")
            .also { it.parentFile!!.mkdirs() }
            .outputStream()
            .use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /**
     * Each line is a series name (or - for a standalone book), a tab and a local path. Import
     * entire files with real titles and covers. Never call a cloud service.
     */
    @Test
    fun fullVolumesOnTheShelf() {
        val manifest = System.getenv("TINGMO_SHELF_TSV")
        Assume.assumeTrue(!manifest.isNullOrBlank())
        val rows =
            File(checkNotNull(manifest))
                .readLines()
                .filter { it.isNotBlank() }
                .map {
                    it.substringBefore('\t') to File(it.substringAfter('\t'))
                }
        val sizes = rows.filter { it.first != "-" }.groupingBy { it.first }.eachCount()
        val largest = sizes.maxBy { it.value }.key
        val db = ViewModelProvider(ui.activity)[Reader::class.java].db
        val groups = linkedMapOf<String, MutableList<Long>>()
        val errors = mutableListOf<Int>()
        val log = System.getenv("TINGMO_SHELF_PREVIEW")?.let { File(it, "stats.txt") }
        try {
            waitFor("导入第一本书")
            log?.writeText("inputs=${rows.size}\n")
            // Import the two drag targets last so both remain visible with a large standalone shelf.
            for ((i, row) in rows.withIndex().sortedBy { sizes[it.value.first] ?: 0 }) {
                val (group, file) = row
                val id =
                    try {
                        db.add(Importer.open(file, file.name))
                    } catch (e: Exception) {
                        errors.add(i + 1)
                        log?.appendText("error=${i+1} ${e.javaClass.simpleName}\n")
                        continue
                    }
                groups.getOrPut(group) { mutableListOf() }.add(id)
                if (i % 10 == 0) log?.appendText("processed=${groups.values.sumOf { it.size }}\n")
            }
            val books = db.books()
            val index = books.associateBy { it.id }
            val solos = groups.remove("-").orEmpty().distinct()
            for ((name, ids) in groups) db.saveSeries(Series(0, name, ids.distinct()))
            val original = groups.getValue(largest).distinct()
            val covers = books.count { db.coverImage(it.id) != null }
            log?.appendText(
                "books=${books.size} chapters=${books.sumOf { it.count }} chars=${books.sumOf { it.chars }} covers=$covers series=${groups.size} sizes=${groups.values.map { it.distinct().size }}\n"
            )
            Assert.assertTrue(original.size >= 10)
            val singles =
                solos.filter { db.coverImage(it) != null }.distinctBy { db.coverImage(it) }.take(2)
            if (singles.size == 2) db.pinBooks(singles.toSet(), true)
            val label = "系列 · ${original.size} 卷"
            waitFor(label)
            ui.waitUntil(12000) {
                singles.all { id ->
                    ui.onAllNodesWithContentDescription(
                            index.getValue(id).name + " 封面",
                            useUnmergedTree = true,
                        )
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
            }
            capture("home")
            if (singles.size == 2) {
                checkShelfPlacement(
                    db,
                    singles.map { index.getValue(it) },
                    db.seriesFor(original.first())!!,
                )
                log?.appendText("shelf-order=ok folder=ok cancel=ok restore=ok quick-pass=ok\n")
            }
            val folder = ui.onNodeWithText(label).assertIsDisplayed()
            if (singles.size == 2) {
                val names = singles.map { index.getValue(it).name }
                val source = ui.onNodeWithText(names[0]).assertIsDisplayed()
                val a = source.fetchSemanticsNode().boundsInRoot.center
                val b =
                    ui.onNodeWithText(names[1])
                        .assertIsDisplayed()
                        .fetchSemanticsNode()
                        .boundsInRoot
                        .center
                source.performTouchInput {
                    down(center)
                    advanceEventTime(700)
                    moveBy(b - a, 64)
                }
                ui.onNodeWithTag("shelf-lift").assertIsDisplayed()
                ui.mainClock.advanceTimeBy(650)
                capture("hover")
                ui.onRoot().performTouchInput { up() }
                waitFor("保存系列")
                capture("pair")
                // An unconfirmed merge must not edit any saved membership.
                ui.onNodeWithTag("folder-pages").performTouchInput {
                    down(Offset(width / 6f, height / 2f))
                    advanceEventTime(700)
                    moveTo(Offset(width / 6f, -center.y), 48)
                    up()
                }
                ui.onNodeWithText("保存系列").assertIsDisplayed()
                ui.onNodeWithText("松手移回书架").assertDoesNotExist()
                ui.onNodeWithContentDescription("关闭系列").performClick()
                ui.waitForIdle()
                Assert.assertNull(db.seriesId(singles.first()))
            }
            checkTransfers(db, original, singles)
            log?.appendText("transfer=ok\n")
            folder.performClick()
            val pages = ui.onNodeWithTag("folder-pages").assertIsDisplayed()
            val expected = original.take(9).count { db.coverImage(it) != null }
            if (expected > 0)
                ui.waitUntil(10000) {
                    ui.onAllNodes(
                            hasContentDescription(" 封面", substring = true) and
                                hasAnyAncestor(hasTestTag("folder-pages")),
                            useUnmergedTree = true,
                        )
                        .fetchSemanticsNodes()
                        .size >= expected
                }
            capture("page-1")
            val count = (original.size + 8) / 9
            for (i in 2..count) {
                pages.performTouchInput { swipeLeft() }
                ui.waitForIdle()
                capture("page-$i")
            }
            repeat(count - 1) {
                pages.performTouchInput { swipeRight() }
                ui.waitForIdle()
            }
            Assert.assertEquals(original, db.seriesFor(original.first())!!.books)
            pages.performTouchInput {
                down(androidx.compose.ui.geometry.Offset(width / 6f, height / 6f))
                advanceEventTime(700)
                moveTo(androidx.compose.ui.geometry.Offset(width - 6f, height / 6f), 48)
            }
            // Staying on the same edge longer than two dwell intervals must not skip a page.
            ui.mainClock.advanceTimeBy(1850)
            pages.performTouchInput {
                moveTo(androidx.compose.ui.geometry.Offset(width * .5f, height / 6f), 48)
            }
            ui.onNodeWithTag("shelf-lift").assertIsDisplayed()
            capture("cross-page")
            pages.performTouchInput { up() }
            ui.onNodeWithTag("shelf-lift").assertDoesNotExist()
            val moved = original.moveVolume(original.first(), original[10])
            ui.waitUntil(7000) { db.seriesFor(original.first())?.books != original }
            Assert.assertEquals(moved, db.seriesFor(original.first())?.books)
            ui.onNodeWithContentDescription("关闭系列").performClick()
            folder.performClick()
            ui.onNodeWithTag("folder-pages").assertIsDisplayed()
            capture("reopened")
            Assert.assertEquals(moved, db.seriesFor(original.first())?.books)
            checkTwoHands(db, pages, moved, count)
            log?.appendText("two-hand=ok reverse=ok primary-first=ok cancelled=ok edge-block=ok\n")
            checkExit(db, pages, moved)
            log?.appendText("exit=ok reenter=ok cancel=ok saved-data=ok stale=ok\n")
            log?.appendText("cross-page=ok reopened=ok rejects=${errors.size}\n")
            checkVoiceRoute(db, db.allSeries().maxBy { it.books.size })
            log?.appendText(
                "manual=ok series-voice=ok private=ok independent=ok alias=ok archived-audio=ok\n"
            )
            // The last-volume test leaves this series empty. Restore its real order to
            // exercise the shared production and listening preference on the first volume.
            val empty = db.allSeries().single { it.title == largest }
            db.saveSeries(empty.copy(books = original))
            checkProduction(db, original.first())
            log?.appendText(
                "details=ok read-anchor=ok sample=ok select=ok direct=ok analyze=ok proof=ok reviewed=ok play=ok\n"
            )
            Assert.assertTrue("Unimported rows: $errors", errors.isEmpty())
        } finally {
            ui.activityRule.scenario.close()
            db.close()
        }
    }

    private fun checkProduction(db: Library, id: Long) {
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val chapters = db.chapters(id).filter { it.chars > 0 }
        val reading = chapters.first { it.chars > 300 }
        val chosen = listOf(chapters.first(), chapters[2])
        val lines = Script.segments(db.body(reading.id))
        val anchor = lines[1].start
        db.readPosition(id, reading.id, anchor)
        db.changed()
        ui.runOnIdle {
            vm.options = Options(llm = "offline-script", moss = "offline-speech")
            vm.draft = vm.options
            vm.go(Screen.Home)
        }
        waitFor("听墨")
        ui.runOnIdle { vm.go(Screen.Book, id) }
        waitFor("继续阅读")
        if (db.coverImage(id) != null)
            ui.waitUntil(7000) {
                ui.onAllNodesWithContentDescription(
                        vm.data.book!!.name + " 封面",
                        useUnmergedTree = true,
                    )
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        fun tap(label: String) {
            waitFor(label)
            ui.onNodeWithText(label).performClick()
        }
        fun icon(label: String) = ui.onNodeWithContentDescription(label).performClick()
        fun cancel() {
            tap("取消")
            ui.waitForIdle()
            Assert.assertTrue(vm.confirm.isEmpty())
            Assert.assertNull(db.pending())
        }
        for (old in listOf("试配一段", "从阅读处听", "整书制作", "批量制作", "生成首章音频", "台本")) ui.onNodeWithText(old)
            .assertDoesNotExist()
        ui.onNodeWithText("制作有声书").assertIsDisplayed()
        ui.onNode(hasText("目录") and !hasClickAction()).assertIsDisplayed()
        capture("book")
        tap("开始听书")
        waitFor("开始朗读")
        capture("narrate")
        Assert.assertTrue(vm.confirm.isEmpty())
        icon("关闭")
        if (chapters.size > 6) {
            icon("搜索章节")
            ui.onNode(hasSetTextAction()).performTextInput(reading.no.toString())
            waitFor(reading.title)
            capture("search")
            icon("关闭搜索")
        }
        icon("筛选章节")
        tap("已缓存")
        tap("查看全部章节")
        icon("读听进度")
        capture("links")
        tap("从阅读处听")
        waitFor("查看预计费用")
        Assert.assertTrue(vm.confirm.isEmpty())
        capture("linked")
        tap("查看预计费用")
        waitFor("开始收听")
        Assert.assertEquals(reading.id, vm.pagePlan?.chapter?.id)
        Assert.assertEquals(2, vm.pagePlan?.first)
        capture("listen-estimate")
        cancel()
        ui.runOnIdle { vm.back() }
        waitFor("书籍详情")
        tap("制作有声书")
        waitFor("分析整本书")
        capture("make")
        val scope = "自动跳过非正文"
        ui.onNodeWithText(scope).assertIsOn()
        val automatic = chapters.automaticScope(true)
        if (automatic.size < chapters.size) {
            tap("本系列 · 本卷跳过 ${chapters.size - automatic.size} 章 · 查看")
            waitFor("跳过的章节")
            capture("skipped")
            icon("关闭")
        }
        tap("分析整本书")
        waitFor("立即生成台本")
        Assert.assertEquals(1, vm.action)
        Assert.assertEquals(automatic.map { it.id }, vm.confirm.map { it.id })
        cancel()
        tap(scope)
        ui.waitUntil(7000) {
            ui.onAllNodes(hasText(scope) and isOff()).fetchSemanticsNodes().isNotEmpty() &&
                !vm.working
        }
        Assert.assertFalse(db.skipExtras(id))
        Assert.assertFalse(vm.data.skipExtras)
        tap("分析整本书")
        waitFor("立即生成台本")
        Assert.assertEquals(chapters.map { it.id }, vm.confirm.map { it.id })
        cancel()
        ui.runOnIdle { vm.back() }
        waitFor("书籍详情")
        icon("管理书籍")
        tap("连续收听")
        waitFor(scope)
        ui.onNodeWithText(scope).assertIsOff()
        tap(scope)
        capture("continuous-scope")
        tap("自动合成")
        waitFor("确认开启自动合成")
        ui.onAllNodesWithContentDescription("关闭").onLast().assertIsDisplayed()
        ui.onNodeWithText("确认开启自动合成").assertIsDisplayed().assertIsNotEnabled()
        val limit = ui.onNode(hasSetTextAction() and hasText("限额（元）"))
        limit.performScrollTo().performTextReplacement("2.5")
        ui.onNodeWithText("确认开启自动合成").assertIsEnabled()
        ui.onNodeWithText("仅本书 · 提前 2 章 · 上限 ¥2.5").assertIsDisplayed()
        limit.performTextClearance()
        ui.onNodeWithText("确认开启自动合成").assertIsNotEnabled()
        ui.onNodeWithText("不限额").performScrollTo().performClick()
        ui.onNodeWithText("确认开启自动合成").assertIsEnabled()
        ui.onNodeWithText("全系列").performScrollTo().performClick()
        ui.onNodeWithText("确认开启自动合成").assertIsNotEnabled()
        ui.onNodeWithText("仅本书").performScrollTo().performClick()
        ui.onNodeWithText("不限额").performScrollTo().performClick()
        ui.onNodeWithText("仅本书 · 提前 2 章 · 不限额").assertIsDisplayed()
        capture("continuous-options")
        ui.onAllNodesWithContentDescription("关闭").onLast().performClick()
        waitFor("连续收听")
        Assert.assertFalse(vm.app.plans.read(id).enabled)
        tap("连续收听")
        waitFor(scope)
        ui.onNodeWithText(scope).assertIsOff().performClick()
        ui.onNodeWithText("保存").assertIsDisplayed().performClick()
        ui.waitUntil(7000) {
            ui.onAllNodesWithText(scope).fetchSemanticsNodes().isEmpty() &&
                vm.data.skipExtras && !vm.working
        }
        Assert.assertTrue(db.skipExtras(id))
        icon("关闭")
        tap("制作有声书")
        waitFor("分析整本书")
        ui.onNodeWithText(scope).assertIsOn()
        tap("试配一段")
        waitFor("查看试配用量")
        capture("sample")
        if (ui.onAllNodesWithContentDescription("展开试配原文").fetchSemanticsNodes().isNotEmpty()) {
            icon("展开试配原文")
            icon("收起试配原文")
        }
        ui.onNodeWithText("查看试配用量").performScrollTo().performClick()
        waitFor("开始试配")
        Assert.assertTrue((vm.pagePlan?.sampleEnd ?: 0) > 0)
        cancel()
        tap("选章节")
        waitFor("选择章节")
        val from = ui.onNode(hasSetTextAction() and hasText("起始序号"))
        val to = ui.onNode(hasSetTextAction() and hasText("结束序号"))
        from.performTextReplacement(chapters[2].no.toString())
        to.performTextReplacement(chapters.first().no.toString())
        ui.onNodeWithText("选好 0 章").assertIsNotEnabled()
        from.performTextReplacement(chapters.first().no.toString())
        to.performTextReplacement(chapters[2].no.toString())
        tap("${chapters[1].no}  ${chapters[1].title}")
        capture("pick")
        tap("选好 2 章")
        tap("自动配音")
        capture("direct")
        tap("生成离线音频")
        waitFor("生成 2 章音频")
        Assert.assertEquals(2, vm.action)
        Assert.assertEquals(chosen.map { it.id }, vm.confirm.map { it.id })
        ui.onNodeWithText("台本拆分另计").assertIsDisplayed()
        capture("estimate")
        ui.onNodeWithText("费用与用量详情").performScrollTo().performClick()
        ui.onNodeWithText(MOSS_RETRY_NOTICE).performScrollTo().assertIsDisplayed()
        capture("estimate-details")
        cancel()
        val original = vm.options
        ui.runOnIdle {
            vm.options = Options(provider = MiMoSpeech, mimo = MiMoSettings(key = "offline-speech"))
        }
        tap("原文直读")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("其他制作设置"))
        ui.onNodeWithText("旁白 · 冰糖").assertExists()
        ui.onNodeWithText("角色与音色").assertDoesNotExist()
        tap("其他制作设置")
        ui.onNodeWithText("角色与音色").assertExists()
        ui.onNodeWithText("配音语言").assertExists()
        tap("收起设置")
        tap("直接合成原文")
        waitFor("生成 2 章音频")
        ui.onNodeWithText("限时免费估算", substring = true).assertExists()
        ui.onNodeWithText("原文直读 · 不调用文字模型").assertExists()
        Assert.assertEquals(DIRECT_TEXT, vm.action)
        Assert.assertTrue(vm.planned.solo && vm.planned.textOnly && !vm.options.llmReady)
        Assert.assertEquals(chosen.map { it.id }, vm.confirm.map { it.id })
        capture("direct-text")
        cancel()
        ui.runOnIdle { vm.options = original }
        tap("先做台本")
        tap("分析 2 章")
        waitFor("立即生成台本")
        Assert.assertEquals(1, vm.action)
        Assert.assertEquals(chosen.map { it.id }, vm.confirm.map { it.id })
        cancel()
        for (ch in chosen) {
            val cues = Script.segments(db.body(ch.id)).map { Cue(it.id, it.text, start = it.start) }
            db.append(ch, Page(listOf(Actor(NARRATOR, voice = "local-narrator")), cues), cues.size)
        }
        db.flagCue(chosen.first().id, 1, true)
        waitFor("按校对稿配音")
        tap("校对台本")
        waitFor("解除标错")
        capture("proof")
        tap("制作")
        waitFor("按校对稿配音")
        capture("reviewed")
        tap("按校对稿配音")
        waitFor("立即配音")
        Assert.assertEquals(REVIEWED_AUDIO, vm.action)
        Assert.assertEquals(chosen.map { it.id }, vm.confirm.map { it.id })
        cancel()
        if (chapters.size >= 6) {
            val batch = chapters.drop(3).take(3)
            val retry = listOf(batch.first().id, batch.last().id)
            db.enqueue(batch.map { it.id }, 1)
            val skips = runBlocking {
                db.processQueue { ch ->
                    if (ch.id == retry.first()) throw MarkError("模型返回被截断或拒绝")
                    if (ch.id == retry.last()) throw MarkError("缺少引语标记 2")
                    val cues =
                        db.scriptUnits(ch, emptyList()).map {
                            Cue(it.id, it.text, start = it.start)
                        }
                    db.append(ch, Page(emptyList(), cues), cues.size)
                }
            }
            Assert.assertEquals(2, skips)
            Assert.assertEquals(retry, db.jobs().ids)
            Assert.assertTrue(db.chapter(batch[1].id)!!.scripted)
            icon("制作队列")
            waitFor("重试失败的 2 章")
            ui.onNodeWithText("模型返回被截断或拒绝").assertIsDisplayed()
            ui.onNodeWithText("缺少引语标记 2").assertIsDisplayed()
            capture("retry-errors")
            tap("重试失败的 2 章")
            waitFor("立即生成台本")
            Assert.assertEquals(retry, vm.confirm.map { it.id })
            cancel()
            Assert.assertEquals(retry, db.jobs().ids)
            db.reorderJobs(emptyList())
        }
        ui.runOnIdle { vm.back() }
        waitFor("书籍详情")
        val recorded = chosen.first()
        for (cue in db.lines(recorded.id)) {
            val key = "offline-${recorded.id}-${cue.id}".digest()
            db.file(key).parentFile!!.mkdirs()
            db.file(key).writeBytes(ByteArray(110))
            db.clip(recorded.id, cue.id, key, 1200, 110)
        }
        db.position(id, recorded.id, 1, 100)
        db.changed()
        waitFor("继续收听")
        capture("cached")
        tap("继续收听")
        waitFor("正在收听")
        Assert.assertNull(db.pending())
        Assert.assertTrue(vm.confirm.isEmpty())
    }

    private fun checkVoiceRoute(db: Library, series: Series) {
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val (first, second, third, fourth) = series.books
        val name = db.books().single { it.id == first }.name
        val role = Actor("主角", aliases = listOf("别名"), voice = "prior", locked = true)
        val chapter = db.chapters(second).first()
        db.append(
            chapter,
            Page(listOf(role), listOf(Cue(1, db.body(chapter.id).take(20), role.name))),
            1,
        )
        val clip = "audio-$second".digest()
        db.clip(chapter.id, 1, clip, 900, 200)
        db.actors(third, listOf(Actor("别名")))
        db.chooseMossVoice(fourth, role.copy(voice = "independent"), series.id, false)
        val publicVoice = Voice("public-one", "清朗男声", "male")
        db.saveVoices(listOf(publicVoice))
        val personal = Voice("local-one", "主角专属", personal = true)
        val key = "offline-voice-library"
        db.rememberVoices(key, listOf(personal), label = personal.name)
        ui.runOnIdle { vm.go(Screen.Settings) }
        waitFor("选声")
        ui.onNodeWithText("选声").performClick()
        ui.onNodeWithText("自动设计专属音色").performClick()
        ui.onAllNodesWithText("手选")[0].performClick()
        capture("voice-settings")
        ui.onNodeWithText("保存设置并手选音色").performScrollTo().performClick()
        waitFor("选择要配音的书")
        Assert.assertEquals(VoiceMode.MANUAL, vm.app.vault.read().casting.narrator)
        ui.onNode(hasSetTextAction() and hasText("书名或作者")).performTextInput(name)
        waitFor(name)
        capture("voice-find")
        ui.onNode(hasText(name) and !hasSetTextAction()).performClick()
        waitFor("角色与音色")
        capture("voice-cast")
        ui.onNodeWithText("选音色").performScrollTo().performClick()
        ui.onNodeWithText("保存 · 待手选").assertIsDisplayed()
        capture("voice-volume")
        ui.onNodeWithText(publicVoice.name).performScrollTo().performClick()
        ui.onNodeWithText("保存 · ${publicVoice.name}").performClick()
        ui.waitUntil(10000) {
            db.cast(first).any { it.name == NARRATOR && it.voice == publicVoice.id }
        }
        ui.runOnIdle { vm.options = vm.options.copy(moss = key) }
        val options = vm.options.copy(hub = HubSettings(address = "127.0.0.1:9001"))
        fun narratorState(volume: Long) = PageData(origins = db.roleOrigins(volume))
            .bindingState(db.cast(volume).single { it.name == NARRATOR }, options)
        Assert.assertEquals(BindingState.MANUAL, narratorState(first))
        Assert.assertEquals(BindingState.MANUAL, narratorState(second))
        db.setRoleReader(first, NARRATOR, RoleReader("hub:$BREEZE_MODEL"), options)
        Assert.assertEquals(BREEZE_MODEL, db.roleRouting(first, options)[NARRATOR].voiceScope)
        Assert.assertSame(MossSpeech, db.roleRouting(first, options)[role.name].provider)
        Assert.assertTrue(series.books.drop(1).all { db.roleReaders(it).isEmpty() })
        db.setRoleReader(first, NARRATOR, null, options)
        Assert.assertEquals(BindingState.MANUAL, narratorState(first))
        Assert.assertEquals(publicVoice.id, db.cast(first).single { it.name == NARRATOR }.voice)
        ui.onNodeWithText("系列角色档案").performScrollTo().performClick()
        waitFor("全系列选声")
        capture("profiles")
        fun pick() {
            ui.onNode(hasText("全系列选声") and hasAnyAncestor(hasText(role.name))).performClick()
            waitFor("绑定全系列")
            waitFor("同时让 1 卷独立音色改为跟随")
        }
        fun bindSelectedVoice() {
            waitFor("已选 · ${personal.name}")
            val submit = hasText("绑定全系列") and isEnabled()
            ui.waitUntil(7000) { ui.onAllNodes(submit).fetchSemanticsNodes().size == 1 }
            ui.onNode(submit).performClick()
            // Synchronize with the UI coroutine before checking the committed series bindings.
            ui.waitUntil(10000) { ui.onAllNodesWithText("绑定全系列").fetchSemanticsNodes().isEmpty() }
        }
        pick()
        ui.onNode(hasText("私有") and isNotSelected()).performClick()
        ui.onNodeWithText(personal.name).performClick()
        capture("series-voice")
        bindSelectedVoice()
        fun voice(book: Long) = db.cast(book).single { it.name != NARRATOR }.voice
        Assert.assertEquals(personal.id, voice(second))
        Assert.assertEquals(personal.id, voice(third))
        Assert.assertEquals("independent", voice(fourth))
        Assert.assertTrue(db.cast(first).none { it.name == role.name })
        Assert.assertEquals(
            personal.id,
            db.analysisCast(first).single { it.name == role.name }.voice,
        )
        pick()
        ui.onNodeWithText("同时让 1 卷独立音色改为跟随").performClick()
        bindSelectedVoice()
        Assert.assertEquals(personal.id, voice(fourth))
        Assert.assertTrue(role.name !in db.localVoices(fourth))
        Assert.assertEquals(clip, db.lines(chapter.id).single().clip)
        Assert.assertTrue(
            series.books.all { id ->
                db.cast(id).single { it.name == NARRATOR }.voice == publicVoice.id
            }
        )
        Assert.assertEquals(series, db.seriesFor(first))
    }

    private fun checkShelfPlacement(db: Library, singles: List<Book>, series: Series) {
        val prefs = ui.activity.shelfPrefs()
        fun tile(label: String) = ui.onNodeWithText(label).assertIsDisplayed()
        fun point(label: String) = tile(label).fetchSemanticsNode().boundsInRoot.center
        val (one, two) = singles.sortedBy { point(it.name).x }
        val a = one.name
        val b = two.name
        val c = series.title
        val before = db.allSeries()
        fun lift(label: String, end: Offset) {
            val start = point(label)
            tile(label).performTouchInput {
                down(center)
                advanceEventTime(700)
                moveBy(end - start, 48)
            }
            ui.onNodeWithTag("shelf-lift").assertIsDisplayed()
        }
        fun release(cancelled: Boolean = false) {
            ui.onRoot().performTouchInput { if (cancelled) cancel() else up() }
            ui.waitForIdle()
            ui.onNodeWithText("保存系列").assertDoesNotExist()
            ui.onNodeWithTag("incoming-pages").assertDoesNotExist()
        }
        fun order(x: String, y: String, z: String) {
            Assert.assertTrue(point(x).x < point(y).x && point(y).x < point(z).x)
            Assert.assertEquals(before, db.allSeries())
        }
        order(a, b, c)
        tile(a).performTouchInput {
            down(center)
            advanceEventTime(700)
            moveBy(Offset(width.toFloat() + 18f, 0f), 32)
            up()
        }
        ui.waitForIdle()
        ui.onNodeWithText("保存系列").assertDoesNotExist()
        val gap = (point(b) + point(c)) / 2f
        lift(a, gap)
        ui.mainClock.advanceTimeBy(650)
        capture("shelf-gap")
        order(b, a, c)
        release(true)
        order(a, b, c)
        Assert.assertFalse(prefs.contains("positions"))
        lift(a, gap)
        release()
        order(b, a, c)
        Assert.assertEquals(ShelfOrder.MANUAL.ordinal, prefs.getInt("sort", -1))
        lift(c, (point(b) + point(a)) / 2f)
        ui.mainClock.advanceTimeBy(650)
        capture("shelf-folder")
        release()
        order(b, c, a)
        Assert.assertEquals(
            listOf(two.id.toString(), "series-${series.id}", one.id.toString()),
            prefs.getString("positions", "")!!.split(",").take(3),
        )
        capture("shelf-saved")
        val next =
            db.allSeries()
                .filter { it.id != series.id && it.books.size >= 14 }
                .first { ui.onNodeWithText(it.title).isDisplayed() }
        val firstGap = (point(c) + point(a)) / 2f
        lift(a, Offset((point(b).x + point(c).x) / 2f, point(next.title).y))
        ui.mainClock.advanceTimeBy(650)
        release()
        Assert.assertEquals(one.id.toString(), prefs.getString("positions", "")!!.split(",")[3])
        Assert.assertTrue(point(a).y > point(c).y)
        lift(a, firstGap)
        release()
        order(b, c, a)
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        ui.runOnIdle { vm.go(Screen.Settings) }
        waitFor("选声")
        ui.runOnIdle { vm.back() }
        waitFor(c)
        order(b, c, a)
        fun sort(label: String) {
            ui.onNodeWithContentDescription("书架管理").performClick()
            ui.onNodeWithText(label).performScrollTo().performClick()
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.waitForIdle()
        }
        sort("最近使用")
        order(a, b, c)
        sort("手动排序")
        order(b, c, a)
        sort("最近使用")
        order(a, b, c)
    }

    private fun checkTransfers(db: Library, original: List<Long>, singles: List<Long>) {
        val source = db.seriesFor(original.first())!!
        val other =
            db.allSeries()
                .filter { it.id != source.id && it.books.size >= 14 }
                .sortedByDescending { it.books.size }
                .first { ui.onNodeWithText(it.title).isDisplayed() }
        val all = db.books().map { it.id }.sorted()
        val lift = ui.onNodeWithTag("shelf-lift")
        val incoming = ui.onNodeWithTag("incoming-pages")
        val pages = ui.onNodeWithTag("folder-pages")
        val hint = ui.onNodeWithText("松手移回书架")
        fun folder(s: Series) = ui.onNodeWithText(s.title).assertIsDisplayed()
        fun open(s: Series, into: Series, slot: Int): Offset {
            val center = folder(into).fetchSemanticsNode().boundsInRoot.center
            folder(s).performClick()
            repeat(slot / 9) {
                pages.performTouchInput { swipeLeft() }
                ui.waitForIdle()
            }
            val box = pages.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val panel = ui.onNodeWithTag("series-panel").fetchSemanticsNode().boundsInRoot
            pages.performTouchInput {
                down(7, Offset(width * (slot % 3 + .5f) / 3, height * (slot % 9 / 3 + .5f) / 3))
                advanceEventTime(700)
                moveTo(7, Offset(panel.right - box.left + 12f, height * .5f), 60)
            }
            lift.assertIsDisplayed()
            hint.assertIsDisplayed()
            return center - box.topLeft
        }
        fun hover(at: Offset) {
            pages.performTouchInput { moveTo(7, at, 95) }
            capture("hover-folder")
            ui.mainClock.advanceTimeBy(800)
            incoming.assertIsDisplayed()
            lift.assertIsDisplayed()
            ui.onNodeWithText("保存系列").assertDoesNotExist()
        }
        fun verify(book: Long, target: Series, expected: List<Long>) {
            ui.waitUntil(6000) {
                ui.onAllNodesWithTag("shelf-lift").fetchSemanticsNodes().isEmpty() &&
                    db.seriesId(book) == target.id
            }
            ui.waitForIdle()
            Assert.assertEquals(expected, db.seriesFor(book)!!.books)
            Assert.assertEquals(all, db.books().map { it.id }.sorted())
            Assert.assertEquals(1, db.allSeries().sumOf { it.books.count { id -> id == book } })
            Assert.assertTrue(shelfRows(db.books(), db.allSeries()).none { it.gridKey == book })
        }
        fun close() {
            ui.onNodeWithContentDescription("关闭系列").performClick()
            ui.waitUntil(6000) {
                ui.onAllNodesWithTag("folder-pages").fetchSemanticsNodes().isEmpty()
            }
        }
        val first = original.first()
        val voice = Actor("旁白", voice = "local", locked = true)
        db.chooseMossVoice(first, voice, source.id, false)
        val local = db.localVoices(first)
        val cast = db.cast(first)
        Assert.assertTrue(voice.name in local)
        hover(open(source, other, 0))
        capture("incoming")
        incoming.performTouchInput {
            moveTo(7, center, 64)
            moveTo(7, Offset(-28f, height * .5f), 100)
        }
        incoming.assertDoesNotExist()
        lift.assertIsDisplayed()
        pages.performTouchInput { cancel() }
        lift.assertDoesNotExist()
        incoming.assertDoesNotExist()
        Assert.assertEquals(source, db.seriesFor(first))
        Assert.assertEquals(other, db.seriesFor(other.books.first()))
        close()
        hover(open(source, other, 0))
        incoming.performTouchInput {
            down(2, Offset(width * .86f, height * .83f))
            moveTo(2, Offset(width * .52f, height * .83f), 84)
            moveTo(2, Offset(width * .12f, height * .83f), 84)
            up(2)
        }
        lift.assertIsDisplayed()
        incoming.performTouchInput { moveTo(7, center, 80) }
        ui.onNodeWithText("松手放到第 14 位").assertIsDisplayed()
        ui.onNodeWithTag("incoming-slot").assertIsDisplayed()
        capture("incoming-page-2")
        Assert.assertEquals(source, db.seriesFor(first))
        Assert.assertEquals(other, db.seriesFor(other.books.first()))
        incoming.performTouchInput { up(7) }
        val moved = other.books.toMutableList().apply { add(13, first) }
        verify(first, other, moved)
        Assert.assertEquals(local, db.localVoices(first))
        Assert.assertEquals(cast, db.cast(first))
        Assert.assertEquals(original.drop(1), db.seriesFor(original[1])!!.books)
        ui.onNodeWithContentDescription(
                db.books().first { it.id == first }.name + " 封面",
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
        capture("incoming-saved")
        close()
        // A stale source cannot partially update the destination.
        Assert.assertTrue(
            runCatching { db.moveVolume(VolumeMove(original[1], source, other, 0, true)) }.isFailure
        )
        Assert.assertEquals(moved, db.seriesFor(first)!!.books)
        hover(open(other, source, 13))
        incoming.performTouchInput {
            moveTo(7, Offset(width / 6f, height / 6f), 80)
            up(7)
        }
        verify(first, source, original)
        close()
        ui.waitUntil(6000) {
            ui.onAllNodesWithText("系列 · ${original.size} 卷").fetchSemanticsNodes().isNotEmpty()
        }
        if (singles.isNotEmpty()) {
            val id = singles.first()
            val name = db.books().first { it.id == id }.name
            val dest = folder(other).fetchSemanticsNode().boundsInRoot.center
            val solo = ui.onNodeWithText(name).assertIsDisplayed()
            val start = solo.fetchSemanticsNode().boundsInRoot.center
            solo.performTouchInput {
                down(7, center)
                advanceEventTime(700)
                moveBy(7, dest - start, 80)
            }
            ui.mainClock.advanceTimeBy(900)
            incoming.assertIsDisplayed()
            incoming.performTouchInput {
                moveTo(7, center, 80)
                up(7)
            }
            verify(id, other, other.books.toMutableList().apply { add(4, id) })
            close()
            db.moveToShelf(db.seriesFor(id)!!, id)
            waitFor(name)
            solo.performTouchInput {
                down(center)
                advanceEventTime(700)
                moveBy(dest - start, 80)
                up()
            }
            verify(id, other, other.books + id)
            ui.onNodeWithText("保存系列").assertDoesNotExist()
            ui.onNodeWithText(name).assertDoesNotExist()
            capture("solo-appended")
            db.moveToShelf(db.seriesFor(id)!!, id)
            waitFor(name)
        }
        Assert.assertEquals(source, db.seriesFor(first))
        Assert.assertEquals(other, db.seriesFor(other.books.first()))
    }

    private fun checkExit(db: Library, pages: SemanticsNodeInteraction, order: List<Long>) {
        // The previous gesture left us on page two. Use the first slot of that page.
        val id = order[9]
        val series = db.seriesFor(id)!!
        val chapter = db.chapters(id).first()
        val actor = Actor("旁白", voice = "local", locked = true)
        db.append(
            chapter,
            Page(listOf(actor), listOf(Cue(1, db.body(chapter.id).take(20), actor.name))),
            1,
        )
        db.chooseMossVoice(id, actor, series.id, false)
        db.chooseMossVoice(order.first(), actor, series.id, false)
        val clip = "cached-$id".digest()
        db.clip(chapter.id, 1, clip, 1000, 150)
        db.readPosition(id, chapter.id, 3)
        val before = db.books().first { it.id == id }
        val cast = db.cast(id)
        val shared = db.seriesPeople(series.id)
        val others = db.allSeries().filter { it.id != series.id }
        val lift = ui.onNodeWithTag("shelf-lift")
        val hint = ui.onNodeWithText("松手移回书架")
        val panel = ui.onNodeWithTag("series-panel").fetchSemanticsNode().boundsInRoot
        val grid = pages.fetchSemanticsNode().boundsInRoot
        val start = Offset(grid.width / 6f, grid.height / 6f)
        // Stay in the shelf margin. The center may cover a real destination folder, whose
        // hover preview correctly supersedes the return-to-shelf hint.
        val margin = panel.left - grid.left + 2f
        val top = Offset(margin, panel.top - grid.top - 10f)
        val bottom = Offset(margin, panel.bottom - grid.top + 10f)
        val left = Offset(panel.left - grid.left - 10f, grid.height / 2)
        val right = Offset(panel.right - grid.left + 10f, grid.height / 2)
        fun pickUp() {
            pages.performTouchInput {
                down(7, start)
                advanceEventTime(700)
                moveBy(7, Offset(1f, 0f), 16)
            }
            lift.assertIsDisplayed()
        }
        pickUp()
        pages.performTouchInput {
            down(2, top)
            up(2)
            down(2, center)
            moveTo(2, bottom.copy(x = center.x), 100)
            up(2)
            moveTo(7, Offset(start.x, -8f), 64)
        }
        // Neither the second finger nor the header just outside the grid can detach a volume.
        hint.assertDoesNotExist()
        lift.assertIsDisplayed()
        for (outside in listOf(top, left, right, bottom)) {
            pages.performTouchInput { moveTo(7, outside, 90) }
            lift.assertIsDisplayed()
            hint.assertIsDisplayed()
            Assert.assertEquals(series, db.seriesFor(id))
            if (outside == bottom) capture("exit-preview")
            pages.performTouchInput { moveTo(7, start, 90) }
            hint.assertDoesNotExist()
        }
        pages.performTouchInput { up(7) }
        lift.assertDoesNotExist()
        Assert.assertEquals(series, db.seriesFor(id))
        pickUp()
        pages.performTouchInput { moveTo(7, top, 80) }
        hint.assertIsDisplayed()
        pages.performTouchInput { cancel() }
        lift.assertDoesNotExist()
        hint.assertDoesNotExist()
        Assert.assertEquals(series, db.seriesFor(id))
        pickUp()
        pages.performTouchInput { moveTo(7, right, 72) }
        hint.assertIsDisplayed()
        capture("exit-right")
        pages.performTouchInput { up(7) }
        ui.waitUntil(7000) { ui.onAllNodesWithTag("folder-pages").fetchSemanticsNodes().isEmpty() }
        lift.assertDoesNotExist()
        Assert.assertNull(db.seriesFor(id))
        Assert.assertEquals(order - id, db.seriesFor(order.first())!!.books)
        Assert.assertEquals(others, db.allSeries().filter { it.id != series.id })
        db.readableDatabase
            .rawQuery(
                "SELECT ord FROM series_books WHERE sid=? ORDER BY ord",
                arrayOf(series.id.toString()),
            )
            .use { rows ->
                while (rows.moveToNext()) Assert.assertEquals(rows.position, rows.getInt(0))
            }
        Assert.assertEquals(before, db.books().first { it.id == id })
        Assert.assertEquals(cast, db.cast(id))
        Assert.assertEquals(shared, db.seriesPeople(series.id))
        Assert.assertTrue(actor.name in db.localVoices(order.first()))
        Assert.assertEquals(clip, db.lines(chapter.id).single().clip)
        Assert.assertTrue(runCatching { db.moveToShelf(series, order.first()) }.isFailure)
        Assert.assertEquals(order - id, db.seriesFor(order.first())!!.books)
        ui.onNodeWithText("系列 · ${order.size - 1} 卷").assertIsDisplayed()
        Assert.assertTrue(ui.onAllNodesWithText(before.name).fetchSemanticsNodes().isNotEmpty())
        capture("returned")

        // Keep a real shared profile through the last-volume case. Just one original volume
        // remains in the fixture after preparing this edge case in the isolated database.
        val last = order.first()
        db.saveSeries(series.copy(books = listOf(last)))
        val people = db.seriesPeople(series.id)
        val voices = db.cast(last)
        // Open the folder while pinned, then exercise a landing outside the visible shelf.
        db.pinBooks(setOf(last), true)
        waitFor("系列 · 1 卷")
        ui.onNodeWithText("系列 · 1 卷").performClick()
        val singlePage = ui.onNodeWithTag("folder-pages").assertIsDisplayed()
        db.pinBooks(setOf(last), false)
        val frame = ui.onNodeWithTag("series-panel").fetchSemanticsNode().boundsInRoot
        val area = singlePage.fetchSemanticsNode().boundsInRoot
        singlePage.performTouchInput {
            down(Offset(width / 6f, height / 2f))
            advanceEventTime(700)
            moveTo(Offset(frame.left - area.left + 2f, frame.bottom - area.top + 12f), 80)
            up()
        }
        ui.waitUntil(7000) { ui.onAllNodesWithTag("folder-pages").fetchSemanticsNodes().isEmpty() }
        capture("last-volume")
        ui.onNodeWithText(db.books().first { it.id == last }.name).assertIsDisplayed()
        val empty = db.allSeries().single { it.id == series.id }
        Assert.assertTrue(empty.books.isEmpty())
        Assert.assertEquals(people, db.seriesPeople(series.id))
        Assert.assertEquals(voices, db.cast(last))
        Assert.assertNull(db.seriesId(last))
        val shelf = shelfRows(db.books(), db.allSeries())
        Assert.assertTrue(shelf.none { it.series?.id == series.id })
        Assert.assertTrue(shelf.any { it.gridKey == last })
    }

    private fun checkTwoHands(
        db: Library,
        pages: SemanticsNodeInteraction,
        order: List<Long>,
        count: Int,
    ) {
        val book = 7
        val swipe = 2
        val lift = ui.onNodeWithTag("shelf-lift")
        fun page(n: Int) {
            ui.onNode(hasStateDescription("第 $n 页，共 $count 页"), useUnmergedTree = true)
                .assertIsDisplayed()
        }
        fun hold() {
            pages.performTouchInput {
                down(book, Offset(width / 6f, height / 6f))
                advanceEventTime(700)
                moveBy(book, Offset(1f, 0f), 16)
            }
            lift.assertIsDisplayed()
        }
        fun turn(forward: Boolean) {
            pages.performTouchInput {
                down(swipe, Offset(width * (if (forward) .84f else .16f), height * .79f))
                moveTo(swipe, Offset(width * .5f, height * .79f), 72)
                moveTo(swipe, Offset(width * (if (forward) .16f else .84f), height * .79f), 72)
                up(swipe)
            }
            lift.assertIsDisplayed()
        }
        fun checkOrder(expected: List<Long>) {
            lift.assertDoesNotExist()
            ui.waitUntil(6000) { db.seriesFor(order.first())?.books == expected }
        }
        hold()
        val start = lift.fetchSemanticsNode().boundsInRoot.center
        pages.performTouchInput {
            down(swipe, center)
            moveBy(swipe, Offset(-width * .08f, 0f), 260)
            up(swipe)
            down(swipe, center)
            moveBy(swipe, Offset(1f, height * .3f), 100)
            up(swipe)
        }
        page(1)
        turn(false)
        page(1)
        turn(true)
        page(2)
        Assert.assertEquals(start, lift.fetchSemanticsNode().boundsInRoot.center)
        capture("two-hand-hold")
        if (count >= 3) {
            turn(true)
            page(3)
            turn(false)
            page(2)
        }
        Assert.assertEquals(order, db.seriesFor(order.first())?.books)
        pages.performTouchInput { up(book) }
        val atSecondPage = order.moveVolume(order.first(), order[9])
        checkOrder(atSecondPage)
        page(2)

        // Release the book first while the other finger is still swiping back.
        hold()
        pages.performTouchInput {
            down(swipe, Offset(width * .15f, height * .8f))
            moveTo(swipe, Offset(width * .84f, height * .8f), 190)
            up(book)
            up(swipe)
        }
        checkOrder(order)
        page(1)
        // Incomplete multi-touch and a system CANCEL must never change the order.
        hold()
        pages.performTouchInput {
            down(swipe, Offset(width * .85f, height * .75f))
            moveTo(swipe, Offset(width * .48f, height * .73f), 72)
            moveTo(book, Offset(width * .49f, height * .5f), 32)
        }
        capture("two-hand-slide")
        pages.performTouchInput { cancel() }
        checkOrder(order)
        page(1)

        if (count in 2..9) {
            // Tap the second page dot with another pointer, without moving the book.
            hold()
            ui.onNode(hasStateDescription("第 1 页，共 $count 页"), useUnmergedTree = true)
                .onChildren()[1]
                .performTouchInput {
                    down(swipe, center)
                    up(swipe)
                }
            page(2)
            lift.assertIsDisplayed()
            pages.performTouchInput { up(book) }
            checkOrder(atSecondPage)
            hold()
            turn(false)
            pages.performTouchInput { up(book) }
            checkOrder(order)
            page(1)
        }

        // A manual turn takes precedence even if the book is parked on the right edge.
        hold()
        // Don't let waitForIdle auto-advance through the 530 ms dwell between touch events.
        ui.mainClock.autoAdvance = false
        try {
            pages.performTouchInput { moveTo(book, Offset(width - 5f, height / 6f), 32) }
            ui.mainClock.advanceTimeBy(160)
            page(1)
            turn(true)
            ui.mainClock.advanceTimeBy(1300)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        page(2)
        lift.assertIsDisplayed()
        pages.performTouchInput { cancel() }
        checkOrder(order)
    }
}
