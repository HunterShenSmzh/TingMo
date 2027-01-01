package cn.tingmo.app

import android.app.Application
import android.content.Intent
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ExportMixTest {
    @get:Rule val tmp = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val all = SoundPack.entries.sumOf { it.exportBit }
    private val fixture = Chapter(1, 1, 1, "夜行", 12, 2, 2, 2, 3000, 0, "")
    private val lines = listOf(Cue(1, "雨夜，他敲了敲门。", duration = 1500), Cue(2, "回来了。", duration = 1500))
    private val plan = DirectorPlan(listOf(
        SoundEvent("music", "tense", 1, .1, 0, 0, 2),
        SoundEvent("beds", "rain", 0, .2, 0, 1000, 3),
        SoundEvent("shots", "wx_door", 1, .2, -50, 0, 2),
        SoundEvent("stings", "mx_bell", 1, .4, 0, 0, 1),
    ))

    private fun export(
        mask: Int = all, source: PlanSource? = PlanSource.MANUAL, find: (String) -> File? = { null },
    ) = ExportMix(ImmersionSettings(pureVoice = true).forExport(mask),
        EffectLibrary.Empty, scoreIds, true, find) { _, _ -> source?.let { it to plan } }

    @Test fun timelineUsesActualGapsAndManualOffsetsAndSeparatesTracks() {
        val starts = listOf(0L, 1950L, 3450L)
        val events = export().spans(fixture, lines, starts, SceneMix())
        assertEquals(listOf("tense", "rain", "wx_door", "mx_bell"), events.map { it.id })
        assertEquals(listOf(0L, 300L, 2200L, 2550L), events.map { it.start })
        assertEquals(3450L, events.first().end)
        assertEquals(1700L, events[1].end)
        assertEquals(.425f, events[2].gain, .00001f)
        assertEquals(3, export(source = PlanSource.MODEL).spans(fixture, lines, starts, SceneMix()).size)
        for (pack in SoundPack.entries) {
            val selected = export(pack.exportBit).spans(fixture, lines, starts, SceneMix())
            assertEquals(events.filter { it.layer == pack }, selected)
        }
        val local = export(source = null).spans(fixture, lines, starts, SceneMix())
        assertEquals(setOf("rain", "calm"), local.map { it.id }.toSet())
    }

    @Test fun repeatingTrackAndShortActionAreBoundedWithNoClippingOrExtraSamples() {
        val out = tmp.newFile("voice.wav")
        out.writeBytes(Pcm(48000, ByteArray(96000 * 7), 0).wav())
        val length = out.length()
        val spans = listOf(
            MixSpan("song", SoundPack.MUSIC, 0, 7000, 1f, 0, 0),
            MixSpan("shot", SoundPack.EFFECTS, 1000, 7000, 1f, 0, 0),
        )
        mixWave(out, spans, {}) { name ->
            if (name == "song") ShortArray(48000 * 4) { 12000 }
            else ShortArray(4800) { 30000 }
        }
        assertEquals(length, out.length())
        val data = ByteBuffer.wrap(out.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        fun sample(ms: Int) = data.getShort(44 + ms * 96).toInt()
        assertEquals(12000, sample(999))
        assertTrue(sample(1020) in 30000..32767)
        for (i in 1100..6999) assertEquals(12000, sample(i))
    }

    private fun Library.recorded(): Chapter {
        val id = add(Importer.text("听墨测试", "雨夜，他敲了敲门。回来了。"))
        val ch = chapters(id).single()
        append(ch, Page(cast(id), lines), lines.size)
        for (line in lines) {
            val key = "voice-${line.id}".digest()
            val f = File(file(key).parentFile!!.apply { mkdirs() }, "$key.wav")
            f.writeBytes(Pcm(24000, ByteArray(72000), 0).wav())
            clip(ch.id, line.id, key, 1500, f.length())
        }
        return chapter(ch.id)!!
    }

    @Test fun personalMusicAndShotsWorkWithoutOfficialPacksOrDisclosureToModels() {
        val store = PersonalSounds(app)
        val input = sine(24000, 490, 340)
        val song = store.add(input.inputStream(), "我的测试配乐", true)
        val hit = store.add(input.inputStream(), "我的测试音效", false)
        assertTrue(song.id.personalMusic())
        assertTrue(hit.id.personalShot())
        assertNotEquals(song.id, hit.id)
        val again = store.add(input.inputStream(), "我的测试配乐", true)
        assertEquals(song.id, again.id)
        assertEquals(2, store.list().size)
        assertThrows(Exception::class.java) { store.add(ByteArray(8).inputStream(), "无效", false) }
        val manager = Immersion(app)
        manager.reload()
        manager.select(SoundPack.MUSIC, song.id)
        manager.switchTrack(SoundPack.EFFECTS, true)
        val available = manager.exportLayers()
        assertEquals(SoundPack.MUSIC.exportBit or SoundPack.EFFECTS.exportBit, available)
        assertEquals(song.id, SceneTimeline().at(lines, 0, manager.settings.value).score)
        val library = DirectorLibrary(ScoreLibrary.Empty, EffectLibrary.Empty, emptyMap(), manager.personal)
        val builtIn = DirectorLibrary(ScoreLibrary.Empty, EffectLibrary.Empty, false)
        assertEquals(builtIn.fingerprint, library.fingerprint)
        val request = library.request(FLASH, "test", lines).toString()
        assertFalse(request.contains("我的测试") || request.contains(song.id) || request.contains(hit.id))
        val events = listOf(SoundEvent("music", song.id, 1, 0.0, 0, 0, 1),
            SoundEvent("shots", hit.id, 0, 0.0, 0, 0, 2))
        val plan = DirectorPlan(events).validated(lines, library)
        val timeline = DirectorTimeline(plan, lines)
        val auto = ImmersionSettings(score = "auto", effects = true)
        assertNotEquals(song.id, timeline.at(0, 0, auto).score)
        assertEquals(song.id, timeline.at(1, 0, auto).score)
        assertEquals(hit.id, timeline.at(0, 0, auto).shot)
        Library(app).use { db ->
            val ch = db.recorded()
            val mix = ExportMix(auto, EffectLibrary.Empty, emptySet(), false, manager::file) { _, _ ->
                PlanSource.MANUAL to plan
            }
            val out = ByteArrayOutputStream()
            ArchiveAudio.export(app, db, listOf(ch), 0, out, false, false, mix)
            assertTrue(mix.used)
            val bytes = out.toByteArray()
            assertTrue(bytes.sliceArray(44 until 20000).any { it.toInt() != 0 })
            assertTrue(bytes.sliceArray(96044 until 120044).all { it.toInt() == 0 })
            assertTrue(bytes.sliceArray(192044 until 210000).any { it.toInt() != 0 })
        }
        store.remove(song.id)
        assertTrue(hit.file.isFile)
        assertFalse(song.file.exists())
    }

    @Test fun personalStereoDownmixUsesBoundedPagesAndRejectsOversizedShots() {
        val store = PersonalSounds(app)
        val frames = 48000 * 5
        val wav = Pcm(48000, ByteArray(4 * frames), 0).wav()
        val stereo = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        stereo.putShort(22, 2).putInt(28, 48000 * 4).putShort(32, 4)
        stereo.position(44)
        repeat(frames) { i ->
            val value = i % 14000
            stereo.putShort((value + 300).toShort()).putShort((value - 300).toShort())
        }
        val song = store.add(wav.inputStream(), "立体声", true)
        val track = TrackSamples(song.file)
        assertEquals(frames, track.size)
        assertTrue(track.storage <= 256 * 1024)
        for (i in intArrayOf(0, 65535, 65536, 131071, 131072, frames - 1, 17, 65678))
            assertEquals(i % 14000, track[i].toInt())
        val tooLong = Pcm(8000, ByteArray(8000 * 2 * 60 + 2), 0).wav()
        assertThrows(IllegalArgumentException::class.java) {
            store.add(tooLong.inputStream(), "超长", false)
        }
        assertEquals(setOf(song.id), store.list().keys)
        store.remove(song.id)
        assertTrue(store.list().isEmpty())
    }

    @Test fun aacAndM4bReceiveExactlyTheMixedSamplesBeforeEncoding() {
        // Robolectric has no hardware encoder. Capture its input, and supply a known AAC unit
        // to exercise the ADTS and M4B writers independently of the device codec.
        val received = ByteArrayOutputStream()
        val codec = ShadowMediaCodec.CodecConfig(2048, 2048) { input, output ->
            if (input.hasRemaining()) {
                val pcm = ByteArray(input.remaining())
                input.get(pcm)
                received.write(pcm)
                output.put(byteArrayOf(1, 24, 32, 7))
            }
        }
        ShadowMediaCodec.addEncoder(MediaFormat.MIMETYPE_AUDIO_AAC, codec)
        val sound = tmp.newFile("song.wav").apply { writeBytes(sine(24000, 500, 350)) }
        Library(app).use { db ->
            val chapter = db.recorded()
            val mix = export { sound }
            val wav = ByteArrayOutputStream()
            ArchiveAudio.export(app, db, listOf(chapter), Pacing.NORMAL, wav, false, false, mix)
            val expected = wav.toByteArray().copyOfRange(44, wav.size())
            assertTrue(expected.any { it != 0.toByte() })
            for (format in listOf(EditionFormat.M4B, EditionFormat.AAC)) {
                received.reset()
                val out = ByteArrayOutputStream()
                AudioEdition.export(app, db, db.editionVolumes(chapter.book, false), format,
                    out, Pacing.NORMAL, false, mix) {}
                assertArrayEquals(expected, received.toByteArray())
                ZipInputStream(out.toByteArray().inputStream()).use { zip ->
                    val contents = buildMap {
                        while (true) {
                            val item = zip.nextEntry ?: break
                            put(item.name.substringAfterLast('.'), zip.readBytes())
                        }
                    }
                    assertTrue(contents.getValue(format.name.lowercase()).isNotEmpty())
                    val finalTime = srtTime(expected.size / 96L)
                    assertTrue(contents.getValue("srt").decodeToString().contains(" --> " + finalTime))
                }
            }
        }
    }

    @Test fun chapterShareBatchAndBookUseTheMixAndLeaveNarrationUntouched() {
        val sound = tmp.newFile("sound.wav").apply { writeBytes(sine(24000, 490, 600)) }
        Library(app).use { db ->
            val chapter = db.recorded()
            val mix = export { sound }
            fun audio(overlay: ExportMix?, mp3: Boolean = false, count: Int = 1): ByteArray {
                val out = ByteArrayOutputStream()
                ArchiveAudio.export(app, db, List(count) { chapter.copy(no = it + 1) }, 0, out, false, mp3, overlay)
                return out.toByteArray()
            }
            val dry = audio(null)
            val wet = audio(mix)
            assertTrue(mix.used)
            assertEquals(dry.size, wet.size)
            assertTrue(dry.drop(44).all { it == 0.toByte() })
            assertTrue(wet.drop(44).any { it != 0.toByte() })
            assertFalse(audio(null, true).contentEquals(audio(mix, true)))
            ZipInputStream(audio(mix, count = 2).inputStream()).use { zip ->
                repeat(2) {
                    assertNotNull(zip.nextEntry)
                    assertArrayEquals(wet, zip.readBytes())
                }
            }
            val chooser = shareChapter(app, db, chapter, false, 0, false, mix)
            val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
            val uri = send.clipData!!.getItemAt(0).uri
            assertArrayEquals(wet, app.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
            val out = ByteArrayOutputStream()
            AudioEdition.export(app, db, db.editionVolumes(chapter.book, false), EditionFormat.MP3,
                out, 0, false, mix) {}
            ZipInputStream(out.toByteArray().inputStream()).use { zip ->
                val files = buildMap {
                    while (true) {
                        val item = zip.nextEntry ?: break
                        put(item.name.substringAfterLast('.'), zip.readBytes())
                    }
                }
                assertTrue(files.getValue("srt").decodeToString().contains("00:00:01,500 --> 00:00:03,000"))
                assertTrue(files.getValue("mp3").size > 30000)
            }
            assertArrayEquals(dry, audio(null))
            assertThrows(IllegalStateException::class.java) { audio(export()) }
            assertTrue(app.cacheDir.listFiles().orEmpty().none {
                it.name.startsWith("chapter-") || it.name.startsWith("sound-")
            })
        }
    }
}
