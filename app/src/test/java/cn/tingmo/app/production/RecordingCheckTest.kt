package cn.tingmo.app

import android.app.Application
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RecordingCheckTest {
    private val voice = VoiceGroup(NARRATOR, "Chinese")
    private val line = Cue(1, "渡船慢慢驶入雾中。", start = 0)

    private fun pcm(vararg spans: Pair<Int, Int>, hz: Int = 48000): ByteArray {
        val data = ByteBuffer.allocate(spans.sumOf { it.first } * (hz / 1000) * 2).order(ByteOrder.LITTLE_ENDIAN)
        for ((ms, amplitude) in spans) repeat(ms * (hz / 1000)) {
            data.putShort((if (it % 96 < 48) amplitude else -amplitude).toShort())
        }
        return data.array()
    }

    private fun stats(vararg spans: Pair<Int, Int>): TakeStats {
        val meter = TakeMeter()
        val data = ByteBuffer.wrap(pcm(*spans)).order(ByteOrder.LITTLE_ENDIAN)
        while (data.hasRemaining()) {
            val end = minOf(data.capacity(), data.position() + 3166)
            data.limit(end)
            meter.accept(data)
            data.limit(data.capacity())
        }
        return meter.finish()
    }

    private fun check(s: TakeStats, cue: Cue = line, next: Cue? = null, ref: VoiceReference? = null) =
        recordingConcerns(cue, next, MeasuredLine(voice, cue.transcript.count { it.isLetterOrDigit() }, s, 100), ref).map { it.type }

    @Test fun gapsAreLocatedInsideTheTakeAndDramaticPausesAreRespected() {
        val s = stats(400 to 3100, 2600 to 0, 600 to 2600, 60 to 0)
        assertEquals(400, s.gapStart)
        assertEquals(2600, s.gap)
        assertEquals(listOf(AudioConcern.GAP), check(s))
        assertTrue(check(s, line.copy(text = "渡船……驶入雾中。")).isEmpty())
        assertTrue(check(s, line.copy(hints = LineHints(pauses = listOf(2 to 2500)))).isEmpty())
        assertEquals(listOf(AudioConcern.GAP), check(stats(3100 to 0, 600 to 900, 40 to 0)))
        assertEquals(listOf(AudioConcern.GAP), check(stats(900 to 1200, 2600 to 0)))
        assertTrue(check(stats(900 to 1200, 550 to 0)).isEmpty())
        assertTrue(check(stats(900 to 1200, 2600 to 0), line.copy(pause = 6)).isEmpty())
    }

    @Test fun withinLineLevelStepsNeedSustainedSound() {
        assertEquals(listOf(AudioConcern.LEVEL), check(stats(600 to 320, 600 to 5300, 50 to 0)))
        assertEquals(listOf(AudioConcern.LEVEL), check(stats(600 to 5300, 600 to 320, 50 to 0)))
        assertTrue(check(stats(600 to 2100, 10 to 18000, 590 to 2100, 100 to 0)).isEmpty())
    }

    @Test fun volumeReferenceSeparatesRolesAndLanguagesAndIgnoresOneOutlier() {
        val ordinary = stats(1200 to 2200, 100 to 0)
        val loud = stats(1200 to 9000, 100 to 0)
        val base = MeasuredLine(voice, 8, ordinary, 100)
        val others = listOf(base.copy(group = voice.copy(role = "乙"), stats = loud),
            base.copy(group = voice.copy(language = "Japanese"), stats = loud))
        assertTrue(referenceVoices(List(4) { base } + others).isEmpty())
        val reference = referenceVoices(List(5) { base } + base.copy(stats = loud) + others).getValue(voice)
        assertEquals(ordinary.level, reference.level, .01)
        assertEquals(listOf(AudioConcern.LEVEL), check(loud, ref = reference))
        assertTrue(check(loud, cue = line.copy(text = "终于到了！"), ref = reference).isEmpty())
        assertTrue(check(ordinary, ref = reference).isEmpty())
    }

    @Test fun endRisksDoNotFlagNormalDecayOrContinuouslySplitDialogue() {
        val hard = stats(820 to 2200)
        assertEquals(listOf(AudioConcern.END), check(hard))
        assertTrue(check(stats(820 to 2200, 80 to 0)).isEmpty())
        val joined = line.copy(text = "渡船慢慢驶入")
        assertTrue(check(hard, joined, Cue(2, "雾中。", start = joined.text.length)).isEmpty())
        assertTrue(check(hard, line.copy(text = "嗯。"), ref = null).isEmpty())
        val short = stats(350 to 2200, 30 to 0)
        assertEquals(listOf(AudioConcern.END), check(short, ref = VoiceReference(short.level, 0.0, 220.0)))
    }

    @Test fun incompleteAndMissingFilesDoNotTurnIntoFakeSilence() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        Library(app).use { db ->
            val book = db.add(Importer.text("旧码头", "风停了。船走了。"))
            val ch = db.chapters(book).single()
            db.append(ch, Page(db.cast(book), listOf(Cue(1, "风停了。"), Cue(2, "船走了。"))), 2)
            val key = "short-file".digest()
            val take = File(db.file(key).parentFile!!.apply { mkdirs() }, "$key.wav")
            take.writeBytes(Pcm(24000, ByteArray(4800), 0).wav())
            db.clip(ch.id, 1, key, 300, take.length() + 7200)
            db.clip(ch.id, 2, "not-on-disk".digest(), 100, 4844)
            val report = db.scanRecordings(listOf(book))
            assertEquals(1, report.unreadable)
            assertEquals(1, report.inspected)
            assertEquals(AudioConcern.END, report.issues.single().evidence.single().type)
            assertEquals(4844L, take.length())
        }
    }

    @Test fun packedAndStandaloneMp3UseOnlyTheirOwnDecoderOutput() {
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "inspection.mp3")
        file.writeBytes(ByteArray(2048))
        val mime = android.media.MediaFormat.MIMETYPE_AUDIO_MPEG
        val format = android.media.MediaFormat.createAudioFormat(mime, 24000, 1)
        val decoded = pcm(500 to 2000, 100 to 0, hz = 24000)
        ShadowMediaCodec.addDecoder(mime, ShadowMediaCodec.CodecConfig(2048, 32768) { input, output ->
            if (input.hasRemaining()) {
                val nonzero = input.get().toInt() == 1
                input.position(input.limit())
                output.put(if (nonzero) decoded else ByteArray(decoded.size))
            }
        })
        DataSource.setFileDescriptorTransform { _, offset -> "fixture-$offset" }
        val packed = file.inputStream().use { DataSource.toDataSource(it.fd, 512, 1024) }
        ShadowMediaExtractor.addTrack(packed, format, byteArrayOf(1))
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(file.path), format, byteArrayOf(0))
        val part = TakeMeter()
        ArchiveAudio.inspect(Recording(file, 512, 1024, true), part::accept)
        val all = TakeMeter()
        ArchiveAudio.inspect(Recording(file), all::accept)
        assertTrue(part.finish().voiced >= 490)
        assertEquals(0, all.finish().voiced)
    }

    @Test fun scanIsLocalCachesByTakeAndKeepsUserFlagsAndStoredAudioUntouched() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        Library(app).use { db ->
            val id = db.add(Importer.text("渡船", "小船来了。水面平静。船靠岸了。风停了。"))
            val ch = db.chapters(id).single()
            val cues = listOf("小船来了。", "水面平静。", "船靠岸了。", "风停了。").mapIndexed { n, t -> Cue(n + 1, t) }
            db.append(ch, Page(db.cast(id), cues), cues.size)
            fun add(num: Int, key: String, bytes: ByteArray): File {
                val f = File(db.file(key).parentFile!!.apply { mkdirs() }, "$key.wav")
                f.writeBytes(Pcm(24000, bytes, 0).wav())
                db.clip(ch.id, num, key, bytes.size / 48L, f.length())
                return f
            }
            val normal = pcm(600 to 2000, 100 to 0, hz = 24000)
            val blank = ByteArray(24000)
            add(1, "one".digest(), normal)
            val bad = add(2, "gap".digest(), blank)
            add(3, "three".digest(), normal)
            add(4, SILENT_CLIP, ByteArray(3840))
            val original = bad.readBytes()
            db.flagCue(ch.id, 2, true)
            val before = db.lines(ch.id)
            val paused = kotlinx.coroutines.CompletableDeferred<Unit>()
            val proceed = kotlinx.coroutines.CompletableDeferred<Unit>()
            var visits = 0
            val task = async {
                db.scanRecordings(listOf(id), beforeTake = {
                    if (++visits == 2) {
                        paused.complete(Unit)
                        proceed.await()
                    }
                })
            }
            paused.await()
            assertFalse(task.isCompleted)
            proceed.complete(Unit)
            val first = task.await()
            assertEquals(0, first.reused)
            assertEquals(3, first.inspected)
            assertEquals(1, first.skipped)
            val issue = first.issues.single()
            assertEquals(AudioConcern.GAP, issue.evidence.single().type)
            assertEquals(2, issue.line)
            assertEquals(3, db.auditContext(issue).size)
            assertArrayEquals(original, bad.readBytes())
            assertEquals(before, db.lines(ch.id))
            assertEquals(setOf(2), db.flaggedLines(ch.id))
            assertEquals(3, db.scanRecordings(listOf(id), ch.id).reused)
            add(2, "replacement".digest(), normal)
            val next = db.scanRecordings(listOf(id))
            assertEquals(2, next.reused)
            assertTrue(next.issues.isEmpty())
            assertThrows(IllegalStateException::class.java) { db.auditContext(issue) }
            assertEquals(0, db.scanRecordings(listOf(id), Long.MAX_VALUE).inspected)
            try {
                db.scanRecordings(listOf(id)) { throw CancellationException("stop") }
                fail("Scan should stop")
            } catch (_: CancellationException) { }
        }
    }
}
