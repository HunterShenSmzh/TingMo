package cn.tingmo.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.content.Intent
import org.robolectric.Robolectric
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.Base64
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
class CompressedBookTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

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

    private fun tap(label: String) {
        waitFor(label)
        val button = ui.onNodeWithText(label)
        if (!button.isDisplayed()) button.performScrollTo()
        button.performClick()
        ui.waitForIdle()
    }

    @Test fun importedSeriesToPackToRetakeAndBack() {
        val manifest = System.getenv("TINGMO_SHELF_TSV")
        Assume.assumeTrue(!manifest.isNullOrBlank())
        val output = System.getenv("TINGMO_SHELF_PREVIEW")?.let { File(it).apply { mkdirs() } }
        val vm = ViewModelProvider(ui.activity)[Reader::class.java]
        val db = vm.db
        waitFor("导入第一本书")
        val groups = linkedMapOf<String, MutableList<Long>>()
        val books = File(checkNotNull(manifest)).readLines().filter { it.isNotBlank() }
        for (entry in books) {
            val file = File(entry.substringAfter('\t'))
            val id = db.add(Importer.open(file, file.name))
            check(id > 0 && db.chapters(id).isNotEmpty())
            groups.getOrPut(entry.substringBefore('\t')) { mutableListOf() }.add(id)
        }
        val series = groups.filterKeys { it != "-" }
        for ((name, ids) in series) if (ids.size > 1) db.saveSeries(Series(0, name, ids))
        val volumes = series.values.maxBy { it.size }
        val book = volumes.first()
        check(db.seriesFor(book)?.books == volumes)
        val chapters = db.chapters(book).filter { it.chars > 0 }
        val primary = chapters.firstOrNull { it.title.trim().endsWith("5") && it.chars > 1800 }
            ?: chapters.first { it.chars > 1800 }
        val chosen = (chapters.filter { it != primary }.sortedBy { it.chars }.take(8) + primary)
        // Use the complete real script and distinct, measurable audio from a local speech double.
        for (ch in chosen) {
            val cues = db.scriptUnits(ch, emptyList()).map { Cue(it.id, it.text, start = it.start) }
            db.append(ch, Page(db.cast(book), cues), cues.size)
            val clips = cues.map { cue ->
                val key = "offline-${ch.id}-${cue.id}".digest()
                val wav = File(db.file(key).parentFile!!.apply { mkdirs() }, "$key.wav")
                val ms = 240 + 40 * (cue.id % 5)
                wav.writeBytes(sine(24000, ms, 350 + (cue.id % 11) * 80))
                Library.Saved(cue.id, key, ms.toLong(), wav.length(), key)
            }
            db.commitClips(ch.id, clips)
        }
        val original = db.lines(primary.id)
        check(original.size >= 3)
        val mark = original[original.size / 2]
        db.position(book, primary.id, mark.id, 101)
        db.changed()
        val before = db.audioBytes(book)
        ui.runOnIdle { vm.go(Screen.Book, book) }
        waitFor("继续收听")
        ui.onNodeWithContentDescription("管理书籍").performClick()
        waitFor("缓存管理")
        ui.onNodeWithText("清空本书音频").assertDoesNotExist()
        ui.onNodeWithText("本书估算费用").assertIsDisplayed()
        ui.onNodeWithText(before.storageLabel()).assertIsDisplayed()
        capture("management")
        tap("置顶")
        waitFor("已置顶")
        check(book in db.shelfIndex().pinned)
        capture("management-pinned")
        tap("已置顶")
        waitFor("置顶")
        tap("按章导出与分享 · ${chosen.size} 章可选")
        waitFor("分享所选章")
        capture("share")
        tap("全选")
        waitFor("导出 ZIP")
        capture("batch")
        ui.onAllNodesWithContentDescription("关闭").onLast().performClick()
        tap("缓存管理")
        capture("cache")
        tap("清空本书音频")
        waitFor("确认清空")
        tap("取消")
        check(db.audioBytes(book) == before)
        tap("压缩录音")
        waitFor("开始压缩")
        capture("keep")
        tap("压缩并校验成功后删除原始录音")
        capture("drop")
        tap("压缩并删除原音（${chosen.size} 章）")
        waitFor("确认删除原音")
        capture("confirm")
        tap("确认删除原音")
        ui.waitUntil(90000) { ui.onAllNodesWithText("完成").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        capture("done")
        check(db.compressionChoices(book).isEmpty()) { "incomplete compression" }
        tap("完成")
        db.recover()
        val after = db.audioBytes(book)
        check(after < before)
        val live = db.chapter(primary.id)!!
        val cues = db.lines(primary.id)
        check(cues.map { it.text } == original.map { it.text })
        check(cues.all { db.recording(it.clip).packed })
        check(db.contiguous(cues, 0).size == cues.size)
        val copy = db.recording(cues.first().clip).file
        val saved = db.books().first { it.id == book }
        check(saved.line == mark.id && saved.offset == 101L && saved.chapter == live.id)
        for (mode in Pacing.labels.indices) {
            val offsets = Pacing.times(cues, cues.map { db.recording(it.clip).silence }, mode)
            val player = Listening(saved, live, cues, offsets)
            for ((i, cue) in cues.withIndex()) {
                for (time in listOf(0L, 101L, cue.duration - 1)) {
                    check(player.seekPoint(offsets[i] + time) == (i to player.lead(i) + time))
                }
            }
        }
        val ctrl = Robolectric.buildService(ListenService::class.java).create()
        try {
            val service = ctrl.get()
            ui.runOnIdle {
                service.onStartCommand(Intent(vm.app, ListenService::class.java)
                    .setAction("listen").putExtra("ch", live.id), 0, 1)
            }
            ui.waitUntil(15000) {
                ui.waitForIdle()
                vm.app.listening.value != null
            }
            ui.runOnIdle {
                service.pause()
                val session = checkNotNull(vm.app.listening.value)
                check(session.lines[session.index].id == mark.id)
                for (i in listOf(0, cues.lastIndex, 1, cues.size / 2)) {
                    service.seek(session.starts[i] + 101)
                    check(vm.app.listening.value?.index == i)
                }
                service.close()
            }
        } finally {
            ctrl.destroy()
        }
        fun mp3(): ByteArray = ByteArrayOutputStream().also {
            ArchiveAudio.export(vm.app, db, listOf(db.chapter(live.id)!!), 0, it, false, true)
        }.toByteArray()
        val first = mp3()
        check(first.contentEquals(copy.readBytes()))
        val current = cues[mark.id - 1]
        MockWebServer().use { local ->
            local.start(InetAddress.getByName("127.0.0.1"), 0)
            val root = local.url("/").toString().trimEnd('/')
            val wave = sine(24000, 740, 1670)
            val pcm = Base64.getEncoder().encodeToString(wave.copyOfRange(44, wave.size))
            val reply = listOf(
                """{"type":"speech.created","format":"pcm","channels":1,"bit_depth":16,"sample_rate":24000}""",
                """{"type":"speech.audio.delta","audio":"$pcm"}""",
                """{"type":"speech.audio.done","usage":{"input_characters":1}}""",
            ).joinToString("") { "data: $it\n\n" }
            local.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(reply))
            val edited = current.copy(clip = "", duration = 0, size = 0, mood = 1)
            val queue = AudioQueue(db, Cloud(ds = root, moss = root), { error("expected PCM") }, RequestGate(0))
            runBlocking {
                queue.run(live, listOf(edited), mapOf(NARRATOR to Actor(NARRATOR, voice = "local")),
                    Options(moss = "local", streaming = true), CueRevision(current, edited)) { _, _ -> }
            }
            check(local.requestCount == 1)
        }
        db.prune()
        val replaced = db.lines(live.id)
        check(replaced.filter { it.id != mark.id } == cues.filter { it.id != mark.id })
        check(replaced[mark.id - 1].clip != current.clip && replaced.all(db::hasClip))
        check(replaced[mark.id - 1].duration == 740L)
        val next = mp3()
        val part = db.recording(current.clip)
        val end = part.start.toInt()
        val tail = first.size - end - part.size.toInt()
        check(first.copyOf(end).contentEquals(next.copyOf(end)))
        check(first.copyOfRange(first.size - tail, first.size).contentEquals(
            next.copyOfRange(next.size - tail, next.size)))
        check(next.size > first.size)
        val previous = checkNotNull(db.previousRecording(live.id, current.id))
        db.restoreRecording(live.id, previous)
        db.recover()
        check(db.lines(live.id) == cues && mp3().contentEquals(first))
        output?.let {
            File(it, "initial.mp3").writeBytes(first)
            File(it, "retake.mp3").writeBytes(next)
            File(it, "cues.tsv").writeText(cues.joinToString("\n") { c ->
                "${c.id}\t${c.duration}\t${350 + c.id % 11 * 80}"
            })
            File(it, "checks.txt").writeText(
                "books=${books.size} volumes=${volumes.size} imports=${db.books().sumOf { b -> b.count }}" +
                    " ready=${chosen.size} primary=${live.no} lines=${cues.size} retake=${mark.id}" +
                    " before=$before after=$after seeks=${cues.size * 12}"
            )
        }
    }
}
