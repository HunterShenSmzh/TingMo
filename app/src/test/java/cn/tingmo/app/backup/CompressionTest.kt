package cn.tingmo.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CompressionTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun Library.setup(): Chapter {
        val book = add(Importer.text("句间定位", "第一章 开始\n小雨。\n有风。\n第二章 结束\n雨停。"))
        val ch = chapters(book).first()
        val cues = (1..3).map { Cue(it, "第 $it 句。") }
        append(ch, Page(cast(book), cues), cues.size)
        val takes = cues.map { cue ->
            val hash = "wav-${cue.id}".digest()
            val parent = file(hash).parentFile!!.apply { mkdirs() }
            val wav = File(parent, "$hash.wav")
            val duration = 210 + cue.id * 80
            wav.writeBytes(sine(24000, duration, 420 + cue.id * 130))
            Library.Saved(cue.id, hash, duration.toLong(), wav.length(), "stamp-${cue.id}".digest())
        }
        commitClips(ch.id, takes)
        position(book, ch.id, 2, 101)
        return chapter(ch.id)!!
    }

    private fun Library.pendingMp3() = query("SELECT ch FROM auto_mp3") { getLong(0) }

    @Test fun recordingSwitchAndDatabaseWriterUseIndependentLocks() {
        Library(app).use { db ->
            val chapter = db.setup()
            // A writer already inside SQLite must still be able to read its chapter while
            // the compression thread holds the recording lock and waits for the write slot.
            val writer = FutureTask { db.write { db.chapter(chapter.id) } }
            val thread = Thread(writer)
            try {
                synchronized(db.recordingLock) {
                    thread.start()
                    assertEquals(chapter, writer.get(5, TimeUnit.SECONDS))
                }
            } finally {
                thread.join(5000)
            }
        }
    }

    @Test fun automaticNeverBackfillsAndCanBeDisabledBeforeSwitching() = runBlocking {
        Library(app).use { db ->
            val ch = db.setup()
            val old = db.lines(ch.id)
            assertFalse(db.autoMp3.enabled)
            Vault(app).save(Options(autoMp3 = true))
            db.autoMp3.drain()
            assertEquals(old, db.lines(ch.id))
            val cue = old.last()
            db.commitClips(ch.id, listOf(Library.Saved(cue.id, cue.clip, cue.duration, cue.size)))
            assertEquals(listOf(ch.id), db.pendingMp3())
            Vault(app).save(Options())
            db.autoMp3.clearIfDisabled()
            assertTrue(db.pendingMp3().isEmpty())
            Vault(app).save(Options(autoMp3 = true))
            db.autoMp3.drain()
            assertEquals(old, db.lines(ch.id))
        }
    }

    @Test fun automaticKeepsLiveWavAndReusesVerifiedCopyAfterRestart() = runBlocking {
        Vault(app).save(Options(autoMp3 = true))
        val pack = Library(app).use { db ->
            val ch = db.setup()
            val old = db.lines(ch.id)
            db.autoMp3.loading(ch.id).use {
                db.autoMp3.drain()
                assertTrue(db.compressionChoices().single().retained)
                assertEquals(old, db.lines(ch.id))
                assertTrue(old.all(db::hasClip))
                assertEquals(listOf(ch.id), db.pendingMp3())
                db.exportClips(ch).first().file
            }
        }
        Library(app).use { db ->
            db.recover()
            val id = db.pendingMp3().single()
            val old = db.lines(id)
            db.autoMp3.drain()
            assertTrue(db.pendingMp3().isEmpty())
            assertTrue(old.none { db.file(it.clip).exists() })
            assertTrue(db.lines(id).all { db.hasClip(it) && db.recording(it.clip).file == pack })
            assertEquals(2, db.books().single().line)
            assertEquals(101L, db.books().single().offset)
        }
    }

    @Test fun automaticIgnoresUnfinishedJobsAndPreservesUndoAcrossNewTakes() = runBlocking {
        Vault(app).save(Options(autoMp3 = true))
        Library(app).use { db ->
            val ch = db.setup()
            val other = db.chapters(ch.book).last()
            val raw = db.lines(ch.id)
            db.append(other, Page(db.cast(ch.book), raw), 3)
            val take = raw.first().let { Library.Saved(it.id, it.clip, it.duration, it.size) }
            db.beginPage(other.id)
            db.commitClips(other.id, listOf(take))
            db.endPage(other.id)
            db.autoMp3.drain()
            assertTrue(db.pendingMp3().isEmpty())
            assertTrue(db.hasClip(raw.first()))
            val old = db.lines(ch.id).last()
            db.autoMp3.editing(ch.id).use {
                db.commitClips(ch.id, listOf(take.copy(id = old.id)),
                    revision = CueRevision(old, old.copy(mood = 2)))
                db.autoMp3.drain()
                assertEquals(raw.first().clip, db.lines(ch.id).last().clip)
            }
            db.autoMp3.drain()
            assertEquals(old, db.previousRecording(ch.id, old.id))
            assertTrue(db.hasClip(old))
            db.restoreRecording(ch.id, old)
            db.recover()
            assertTrue(db.lines(ch.id).all(db::hasClip))
        }
    }

    @Test fun automaticDoesNotPromoteCorruptCopiesOrDeleteTheirSources() = runBlocking {
        Vault(app).save(Options(autoMp3 = true))
        Library(app).use { db ->
            val ch = db.setup()
            val old = db.lines(ch.id)
            db.autoMp3.loading(ch.id).use { db.autoMp3.drain() }
            val pack = db.exportClips(ch).first().file
            RandomAccessFile(pack, "rw").use { it.writeInt(0) }
            db.autoMp3.drain()
            assertEquals(old, db.lines(ch.id))
            assertTrue(old.all(db::hasClip))
            assertEquals(listOf(ch.id), db.pendingMp3())
            assertTrue(db.exportClips(ch).all { it.file.extension == "wav" })
            db.compressChapter(ch, true, app.cacheDir)
            assertTrue(db.pendingMp3().isEmpty())
            assertTrue(db.lines(ch.id).all { db.recording(it.clip).packed })
        }
    }

    @Test fun batchListExcludesQueuedPartialAndAlreadyConvertedChapters() {
        Library(app).use { db ->
            val first = db.setup()
            val other = db.chapters(first.book).last()
            val shared = db.lines(first.id).first()
            db.append(other, Page(emptyList(), listOf(shared)), 2)
            db.clip(other.id, shared.id, shared.clip, shared.duration, shared.size)
            val candidate = db.booksToCompress().single()
            assertEquals(listOf(first.id), candidate.choices.map { it.chapter.id })
            assertTrue(candidate.savings in 1 until candidate.wav)
            db.writableDatabase.execSQL("UPDATE chapters SET queue=2 WHERE id=?", arrayOf(first.id))
            assertTrue(db.booksToCompress().isEmpty())
            db.writableDatabase.execSQL("UPDATE chapters SET queue=0 WHERE id=?", arrayOf(first.id))
            db.compressChapter(first, true, app.cacheDir)
            assertTrue(db.booksToCompress().isEmpty())
            assertTrue(db.hasClip(db.lines(other.id).single()))
        }
    }

    @Test fun keepThenSwitchWithoutEncodingAgainAndRestorePortableClips() {
        Library(app).use { db ->
            val ch = db.setup()
            val old = db.lines(ch.id)
            val before = db.audioBytes()
            val keep = db.compressChapter(ch, false, app.cacheDir)
            assertTrue(keep.added in 1L until before)
            db.recover()
            assertEquals(before + keep.added, db.audioBytes())
            assertTrue(db.compressionChoices(ch.book).single().retained)
            assertEquals(old, db.lines(ch.id))
            val copy = db.exportClips(ch)
            assertEquals(1, copy.map { it.file }.distinct().size)
            assertEquals(0L, db.compressChapter(ch, false, app.cacheDir).added)
            val switch = db.compressChapter(ch, true, app.cacheDir) { _, _ -> fail("duplicate encode") }
            assertEquals(before, switch.removed)
            db.recover()
            val packed = db.lines(ch.id)
            assertTrue(packed.all(db::hasClip))
            assertEquals(copy, packed.map { db.recording(it.clip) })
            assertEquals(keep.added, db.audioBytes())
            assertTrue(db.compressionChoices(ch.book).isEmpty())
            assertEquals(keep.added, db.cacheBytes(listOf(ch.book), 1..1))
            assertEquals(3, db.query("SELECT 1 FROM render_keys k JOIN lines l ON k.ch=l.ch AND k.num=l.num AND k.clip=l.clip") { 1 }.size)
            assertEquals(2, db.books().single().line)
            assertEquals(101L, db.books().single().offset)
            val backup = ByteArrayOutputStream()
            LocalArchive.write(app, db, ArchiveSpec(settings = false, keys = false), backup)
            LocalArchive.restore(app, db, backup.toByteArray().inputStream())
            db.recover()
            assertEquals(packed, db.lines(ch.id))
            assertEquals(keep.added, db.audioBytes())
            assertTrue(packed.all { db.file(it.clip).length() == it.size })
        }
    }

    @Test fun malformedAndStaleAndCancelledJobsPreserveOriginals() {
        Library(app).use { db ->
            val ch = db.setup()
            val old = db.lines(ch.id)
            assertThrows(IllegalStateException::class.java) {
                db.compressChapter(ch, true, app.cacheDir, { true })
            }
            val late = db.file(old.last().clip)
            val bytes = late.readBytes()
            late.writeBytes(ByteArray(bytes.size))
            assertThrows(IllegalArgumentException::class.java) { db.compressChapter(ch, true, app.cacheDir) }
            late.writeBytes(bytes)
            assertEquals(old, db.lines(ch.id))
            assertThrows(IllegalStateException::class.java) {
                db.compressChapter(ch, true, app.cacheDir) { at, _ ->
                    if (at == 2) db.writableDatabase.execSQL("UPDATE lines SET mood=1 WHERE num=3")
                }
            }
            assertTrue(old.all(db::hasClip))
            db.compressChapter(ch, false, app.cacheDir)
            val pack = db.exportClips(ch).first().file
            RandomAccessFile(pack, "rw").use {
                it.seek(301)
                val byte = it.read()
                it.seek(301)
                it.write(byte xor 1)
            }
            assertThrows(IllegalStateException::class.java) { db.compressChapter(ch, true, app.cacheDir) }
            assertTrue(old.all(db::hasClip))
            assertEquals(old.map { it.clip }, db.lines(ch.id).map { it.clip })
        }
    }

    @Test fun sharedOriginalSurvivesAndRetakeUndoStaysAddressable() {
        Library(app).use { db ->
            val ch = db.setup()
            val other = db.chapters(ch.book).last()
            val shared = db.lines(ch.id).first()
            db.append(other, Page(db.cast(ch.book), listOf(shared)), 1)
            db.clip(other.id, 1, shared.clip, shared.duration, shared.size)
            db.compressChapter(ch, true, app.cacheDir)
            db.prune()
            assertTrue(db.hasClip(shared))
            val before = db.lines(ch.id)
            val old = before[1]
            db.commitClips(ch.id, listOf(Library.Saved(old.id, shared.clip, shared.duration, shared.size)),
                revision = CueRevision(old, old.copy(mood = 2)))
            db.prune()
            val current = db.lines(ch.id)
            assertEquals(shared.clip, current[1].clip)
            assertEquals(old, db.previousRecording(ch.id, old.id))
            assertEquals(before.filterNot { it.id == old.id }, current.filterNot { it.id == old.id })
            db.restoreRecording(ch.id, old)
            db.recover()
            assertEquals(before, db.lines(ch.id))
            val pack = db.recording(old.clip).file
            db.clearChapterAudio(ch.id)
            db.prune()
            assertFalse(pack.exists())
            assertTrue(db.hasClip(shared))
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun sourceBoundariesExportZipAndReadOnlyShare() {
        Library(app).use { db ->
            val ch = db.setup()
            val other = db.chapters(ch.book).last()
            val shared = db.lines(ch.id).first()
            db.append(other, Page(db.cast(ch.book), listOf(shared)), 1)
            db.clip(other.id, 1, shared.clip, shared.duration, shared.size)
            db.compressChapter(ch, true, app.cacheDir)
            val middle = db.recording(db.lines(ch.id)[1].clip)
            val data = RecordingSource(middle)
            val spec = DataSpec.Builder().setUri(Uri.fromFile(middle.file)).setPosition(10).build()
            try {
                assertEquals(middle.size - 10, data.open(spec))
                val bytes = ByteArray(middle.file.length().toInt())
                val n = data.read(bytes, 0, bytes.size)
                assertEquals(middle.size - 10, n.toLong())
                assertEquals(-1, data.read(bytes, 0, 1))
                assertArrayEquals(middle.file.readBytes().copyOfRange(middle.start.toInt() + 10,
                    (middle.start + middle.size).toInt()), bytes.copyOf(n))
            } finally {
                data.close()
            }
            val single = ByteArrayOutputStream()
            ArchiveAudio.export(app, db, listOf(ch), 0, single, false, true)
            assertArrayEquals(middle.file.readBytes(), single.toByteArray())
            val zip = ByteArrayOutputStream()
            ArchiveAudio.export(app, db, db.chapters(ch.book), 0, zip, false, true)
            ZipInputStream(zip.toByteArray().inputStream()).use {
                assertEquals(ArchiveAudio.filename(ch, true), it.nextEntry.name)
                assertArrayEquals(single.toByteArray(), it.readBytes())
                assertEquals(ArchiveAudio.filename(other, true), it.nextEntry.name)
                assertTrue(it.readBytes().size > 288)
                assertNull(it.nextEntry)
            }
            for (mp3 in listOf(false, true)) {
                val chapter = if (mp3) ch else db.chapter(other.id)!!
                val chooser = shareChapter(app, db, chapter, mp3, 0, false)
                assertEquals(Intent.ACTION_CHOOSER, chooser.action)
                val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
                assertEquals(Intent.ACTION_SEND, send.action)
                assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags)
                assertEquals(if (mp3) "audio/mpeg" else "audio/wav", send.type)
                val uri = send.clipData!!.getItemAt(0).uri
                assertEquals("content", uri.scheme)
                assertEquals(app.packageName + ".chapters", uri.authority)
                assertEquals(uri, send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
                val bytes = app.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                if (mp3) assertArrayEquals(single.toByteArray(), bytes)
                else assertEquals("RIFF", bytes.decodeToString(0, 4))
            }
        }
    }
}
