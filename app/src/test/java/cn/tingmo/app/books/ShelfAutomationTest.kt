package cn.tingmo.app

import android.app.Application
import android.net.Uri
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ShelfAutomationTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var db: Library

    @Before fun open() { db = Library(app) }
    @After fun close() { db.close() }

    private fun volume(value: String) = db.add(Importer.text("第一卷", "不同的原文$value。"))

    @Test
    fun scanRepairsUnassignedBooksWithoutDuplicatingOrUndoingUserMoves() {
        val a = ShelfFolder("a", "山")
        val b = ShelfFolder("b", "海")
        val ids = (1..7).map { volume("序号$it") }
        val ch = db.chapters(ids[0]).first()
        db.position(ch.book, ch.id, 1, 667)
        val batch = FolderImport()
        for ((i, name) in listOf("第一卷", "第二卷", "第十卷").withIndex().reversed()) {
            val source = ShelfSource(Uri.parse("content://shelf/a/$i"), "$name.epub", 42, 404, a)
            db.markScanned(source, "自动", ids[i])
            batch.add(source.folder, source.name, checkNotNull(db.scanMatch(source, "自动")))
        }
        batch.add(b, "02.txt", ids[4])
        batch.add(b, "01.txt", ids[3])
        batch.add(b, "另外的故事.epub", ids[5])
        assertEquals(5, batch.apply(db))
        assertEquals(0, batch.apply(db))
        val first = db.seriesFor(ids[0])!!
        assertEquals("山", first.title)
        assertEquals(ids.take(3), first.books)
        assertEquals(ids.slice(3..4), db.seriesFor(ids[3])!!.books)
        assertNull(db.seriesId(ids[5]))
        db.reorderVolumes(first, first.books.reversed())
        db.moveToShelf(db.seriesFor(ids[0])!!, ids[1])
        batch.add(a, "第十一卷.epub", ids.last())
        assertEquals(1, batch.apply(db))
        assertNull(db.seriesId(ids[1]))
        assertEquals(listOf(ids[2], ids[0], ids.last()), db.seriesFor(ids[0])!!.books)
        assertEquals(667L, db.books().single { it.id == ch.book }.offset)
        db.dissolveSeries(first.id)
        assertEquals(0, batch.apply(db))
        assertNull(db.seriesId(ids[0]))
        assertEquals(ids.size, db.books().size)
    }

    @Test
    fun numericSeriesSurvivesOtherTitlesWithTheSameVolumeNumbers() {
        val folder = ShelfFolder("source", "海边")
        val files = listOf("00", "01", "02", "03", "远山 Vol. 1", "远山 Vol. 2", "2卷10卷合订", "3")
        val ids = files.indices.map { volume("独立故事$it") }
        val batch = FolderImport()
        for (i in files.indices.reversed()) batch.add(folder, files[i] + ".epub", ids[i])
        assertEquals(3, batch.apply(db))
        assertEquals(ids.take(3), db.allSeries().single().books)
        assertEquals(0, batch.apply(db))
        ids.drop(3).forEach { assertNull(db.seriesId(it)) }
    }

    @Test
    fun mixedVolumeNamesSortNumericallyAndLeaveStandaloneEditionsAlone() {
        val directory = ShelfFolder("root", "正文")
        val ids = (1..5).map { volume("分卷 $it") }
        val files = listOf("1", "海湾之城 002", "[某版][海湾之城][03][归途]", "第十卷", "初版短篇")
        val batch = FolderImport()
        for (i in listOf(3, 2, 0, 1, 4)) batch.add(directory, files[i] + ".epub", ids[i])
        assertEquals(4, batch.apply(db))
        assertEquals(ids.take(4), db.allSeries().single().books)
        assertNull(db.seriesId(ids.last()))
        val next = volume("中间一卷")
        batch.add(directory, "第四卷.txt", next)
        assertEquals(1, batch.apply(db))
        assertEquals(ids.take(3) + next + ids[3], db.allSeries().single().books)
    }

    @Test
    fun sameFolderLabelDifferentParentsAndAmbiguousFilesStaySeparate() {
        val batch = FolderImport()
        val ids = (1..8).map { volume("目录$it") }
        val uri = Uri.parse("content://example/document/1")
        for ((i, label) in listOf("甲/正文", "乙/正文").withIndex()) {
            val folder = ShelfFolder.document(uri, label, "正文")
            batch.add(folder, "卷2.txt", ids[i * 2 + 1])
            batch.add(folder, "卷1.txt", ids[i * 2])
            batch.add(folder, "第三卷.epub", ids[4])
        }
        val root = ShelfFolder("mix", "书库")
        batch.add(root, "旅行 第一卷.epub", ids[5])
        batch.add(root, "平原 第二卷.epub", ids[6])
        batch.add(root, "独立书籍.epub", ids[7])
        assertEquals(4, batch.apply(db))
        assertEquals(listOf(ids.take(2), ids.slice(2..3)), db.allSeries().map { it.books })
        assertEquals(2, db.allSeries().map { it.title }.distinct().size)
        assertEquals(0, batch.apply(db))
    }

    @Test
    fun archivePathsOnlyProvideGroupingAndNeverBecomeBookTitles() {
        val file = File(app.cacheDir, "folder.zip")
        ZipOutputStream(file.outputStream()).use { out ->
            for (name in listOf("东/第二卷.txt", "西/第一卷.txt", "东/第一卷.txt", "西/第二卷.txt")) {
                out.putNextEntry(ZipEntry(name))
                out.write("原文 $name".toByteArray())
                out.closeEntry()
            }
        }
        val batch = FolderImport()
        val uri = Uri.fromFile(file)
        ExtraFormats.expand(file, file.name, includeParent = true) { part, path ->
            val name = path.substringAfterLast('/')
            val id = db.add(Importer.fromFile(part, name, "自动"))
            batch.add(ShelfFolder.zip(uri, file.name, path), name, id)
        }
        assertEquals(4, batch.apply(db))
        val books = db.books().associateBy { it.id }
        assertEquals(setOf("东", "西"), db.allSeries().map { it.title }.toSet())
        for (s in db.allSeries()) {
            assertEquals(listOf("第一卷", "第二卷"), s.books.map { books.getValue(it).name })
        }
    }

    @Test
    fun unrelatedTitleAndShortStoryAreNotEnoughToExcludeText() {
        for (name in listOf("番外", "尾声", "正文里的版权页", "序章", "第一章 目录", "幕间", "后记", "附录"))
            assertNull(name, Part(name, "门开了。").extraReason())
        assertNull(Part("封面", "「她说过会回来。」").extraReason())
        assertNull(Part("广告", "他没有再说话。").extraReason())
        assertNull(Part("彩页", "「下次要去哪儿？」").extraReason())
        assertNull(Part("标题", "她拿着插画问：「画得像吗？」").extraReason())
        assertNotNull(Part("标题", "夜航\n插 画／佚名").extraReason())
        assertNotNull(Part("制作信息", "作者：佚名\n译者：佚名\n仅供试读。请支持正版。").extraReason())
        assertNull(Part("第十章", "校对：甲\n排版：乙\nISBN 123456").extraReason())
        assertNotNull(Part("目录", "第1章\n第2章").extraReason())
        assertNotNull(Part("扉页", "风之国").extraReason())
        assertNotNull(Part("开篇", "A title", "titlepage").extraReason())
        assertNotNull(Part("书讯", "版权所有\nISBN 123456\n出版社：甲\n定价：乙").extraReason())
        assertNotNull(Part("新刊预告", "下月发售").extraReason())
        assertNotNull(Part("制作名单", "甲乙丙").extraReason())
    }

    @Test
    fun automaticScopeIsSharedByRecordingBufferAndBothDirectionsAcrossVolumes() {
        fun make(text: String) = db.add(Manuscript(text, "", "EPUB", listOf(
            Part("扉页", text), Part("序章", "故事$text。"), Part("版权页", "版权所有 $text"))))
        val a = make("春")
        val b = make("夏")
        val other = make("秋")
        db.saveSeries(Series(0, "四季", listOf(a, b)))
        val (_, start, last) = db.chapters(a)
        val (cover, next) = db.chapters(b)
        db.append(start, Page(emptyList(), listOf(Cue(1, db.body(start.id)))), 1)
        db.clip(start.id, 1, "start".digest(), 1000, 100)
        val plan = ListeningPlan(generate = true, series = true, ahead = 1)
        val cursor = AutoCursor(start.id)
        assertEquals(next.id, db.following(start, plan).list.first().id)
        assertEquals(start.id, db.following(next, plan, -1).list.first().id)
        assertEquals(next.id, db.bufferTarget(cursor, plan)!!.chapter.id)
        assertNull(db.bufferTarget(cursor, plan.copy(series = false)))
        assertEquals(cover.id, db.bufferTarget(AutoCursor(cover.id), plan)!!.chapter.id)
        fun draft() = workshopPlan(db.chapters(b).automaticScope(db.skipExtras(b)), null, false).targets
        assertEquals(listOf(next), draft())
        val scope = db.editionVolumes(a, true)
        assertEquals(listOf(start.id, next.id), scope.flatMap { it.chapters }.map { it.id })
        assertTrue(db.editionVolumes(a, false).single().chapters.single().done)
        assertFalse(db.editionVolumes(a, false, skip = false).single().chapters.all { it.done })
        assertEquals(6, db.editionVolumes(a, true, skip = false).sumOf { it.chapters.size })
        assertTrue(db.skipExtras(a))
        assertEquals(listOf(cover), workshopPlan(listOf(cover), null, true).targets)
        db.setSkipExtras(b, false)
        assertFalse(db.skipExtras(a))
        assertTrue(db.skipExtras(other))
        assertEquals(last.id, db.following(start, plan).list.first().id)
        assertEquals(last.id, db.bufferTarget(cursor, plan)!!.chapter.id)
        assertEquals(db.chapters(b), draft())
        db.setSkipExtras(a, true)
        assertEquals(listOf(next), draft())
        assertEquals(3, db.chapters(b).size)
    }

    @Test
    fun lastListenUsesAudioTimeEvenWithNoCompleteChapter() {
        val old = volume("旧书")
        val current = volume("新书")
        val one = db.chapters(old).first()
        val two = db.chapters(current).first()
        db.position(old, one.id, 1, 111)
        db.writableDatabase.execSQL("UPDATE books SET recent=1 WHERE id=$old")
        db.append(two, Page(emptyList(), listOf(Cue(1, "上。"), Cue(2, "下。"))), 2)
        val key = "cue".digest()
        db.file(key).parentFile!!.mkdirs()
        db.file(key).writeBytes(ByteArray(12))
        db.clip(two.id, 1, key, 1000, 12)
        db.position(current, two.id, 1, 450)
        db.readPosition(old, one.id, 2)
        db.writableDatabase.execSQL("UPDATE reading SET opened=9000000000000")
        assertEquals(old, db.books().first().id)
        val last = db.books().lastListened()!!
        assertEquals(current, last.id)
        assertEquals(0, last.ready)
        assertTrue(db.playableCue(last.chapter, last.line))
        assertEquals(450L, last.offset)
        assertFalse(db.playableCue(two.id, 2))
    }

    @Test
    fun migrationClassifiesOldBooksAndLeavesExplicitQueueIntact() {
        val id = db.add(Manuscript("归程", "", "EPUB", listOf(
            Part("序章", "春天来了。"), Part("版权页", "版权所有"), Part("终章", "花开了。"))))
        val before = db.chapters(id)
        for (ch in before) {
            val hash = "sound-${ch.no}".digest()
            db.append(ch, Page(emptyList(), listOf(Cue(1, db.body(ch.id)))), 1)
            db.file(hash).parentFile!!.mkdirs()
            db.file(hash).writeBytes(ByteArray(12))
            db.clip(ch.id, 1, hash, 1000, 12)
        }
        db.position(id, before.first().id, 1, 300)
        db.writableDatabase.apply {
            automationTables.forEach { execSQL("DROP TABLE $it") }
            execSQL("DROP TABLE shelf_folders")
            version = 20
        }
        db.close()
        db = Library(app)
        assertTrue(db.skipExtras(id))
        val after = db.chapters(id)
        assertEquals(before.map { it.id }, after.map { it.id })
        assertEquals(before.map { it.extraReason }, after.map { it.extraReason })
        assertEquals(300L, db.books().single().offset)
        assertEquals(after.last(), db.following(after.first(), ListeningPlan()).list.single())
        db.playlist(id, after.map { it.id })
        assertEquals(after[1], db.following(after.first(), ListeningPlan()).list.first())
        assertTrue(after.all { db.playableCue(it.id, 1) })
    }

    @Test
    fun absentLeadAndLockedPublicVoicesAreSoftReservations() {
        val a = volume("第一部")
        val b = volume("第二部")
        db.actors(a, listOf(Actor("前辈", voice = "v1", lead = true), Actor("远客", voice = "v2", locked = true)))
        db.saveSeries(Series(0, "湖", listOf(a, b)))
        val reserved = db.seriesVoiceIds(b)
        assertEquals(setOf("v1", "v2"), reserved)
        assertTrue(db.cast(b).none { it.name == "前辈" })
        val pool = listOf(Voice("v1", "甲"), Voice("v2", "乙"), Voice("v3", "丙"))
        val newcomer = listOf(Actor("新角色"))
        assertEquals("v3", Casting.assign(newcomer, pool, reserved = reserved).single().voice)
        assertEquals("v1", Casting.assign(newcomer, pool.take(1), reserved = reserved).single().voice)
    }
}
