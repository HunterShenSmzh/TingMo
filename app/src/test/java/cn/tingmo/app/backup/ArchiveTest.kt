package cn.tingmo.app

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ArchiveTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private fun Library.prepare(): Chapter {
        val id = add(Importer.text("原书", "下雨了。走吧！"), ByteArray(51000) { (it % 256).toByte() })
        val ch = chapters(id).single()
        append(
            ch,
            Page(
                listOf(Actor("晴", voice = "bound", locked = true)),
                listOf(Cue(1, "下雨了。"), Cue(2, "走吧！", "晴")),
            ),
            2,
        )
        for ((index, rate) in listOf(16000, 24000).withIndex()) {
            val key = "cache-$index".digest()
            val parent = file(key).parentFile!!
            parent.mkdirs()
            val wav = File(parent, "$key.wav")
            wav.writeBytes(Pcm(rate, ByteArray(rate / 5), 0).wav())
            clip(ch.id, index + 1, key, 100, wav.length(), MossSpeech.charge(3))
        }
        readPosition(id, ch.id, 1)
        position(id, ch.id, 2, 45)
        bookmark(Passage(ch.id, ch.title, 1, "雨", "笔记"))
        saveGroup(0, "试读")
        assignGroup(setOf(id), shelfIndex().groups.keys.single(), true)
        pinBooks(setOf(id), true)
        saveRule(TextRule(id, "雨", "雪", DISPLAY))
        return chapter(ch.id)!!
    }

    private fun Library.backup(spec: ArchiveSpec = ArchiveSpec()) =
        ByteArrayOutputStream()
            .also {
                LocalArchive.write(app, this, spec, it, listOf("dummy-private"))
            }
            .toByteArray()

    private fun ByteArray.entries() =
        ZipInputStream(inputStream()).use { input ->
            buildMap {
                while (true) {
                    val name = input.nextEntry?.name ?: break
                    put(name, input.readBytes())
                }
            }
        }

    private fun Map<String, ByteArray>.pack() =
        ByteArrayOutputStream()
            .also { out ->
                ZipOutputStream(out).use { zip ->
                    for ((name, bytes) in this) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                }
            }
            .toByteArray()

    @Test
    fun translationRoundTripKeepsOriginalAndRecordedMode() {
        Library(app).use { db ->
            val book = db.add(Importer.text("序", "A new day."))
            val mode = ListeningLanguage("Chinese", "Japanese")
            db.setListeningLanguage(book, mode)
            val ch = db.chapters(book).single()
            db.append(ch, Page(emptyList(), listOf(Cue(1, "A new day.", lang = "English"))), 1)
            db.startLanguage(ch)
            val draft = Dub("Chinese", "新的一天。", "source".digest())
            db.saveDubs(ch.id, mapOf(1 to draft))
            val copy = db.backup()
            db.setListeningLanguage(book, ListeningLanguage())
            db.clear(book, true)
            LocalArchive.restore(app, db, copy.inputStream())
            val restored = db.chapter(ch.id)!!
            assertEquals(mode, restored.listeningLanguage)
            assertEquals(mode, restored.recordedLanguage)
            val line = db.lines(ch.id).single()
            assertEquals("A new day.", line.text)
            assertEquals(draft, line.dub)
        }
    }

    @Test
    fun fullRoundTripAndNoCredentials() {
        Library(app).use { db ->
            val ch = db.prepare()
            val prefs = app.getSharedPreferences("options", 0)
            val reading = app.getSharedPreferences("reading-v1", 0)
            reading
                .edit()
                .putInt("seconds.${ch.book}", 160)
                .putInt("size", 25)
                .putBoolean("spread", false)
                .putBoolean("continuous", false)
                .commit()
            db.recordTime(ch.book, true, 45000L)
            db.spend(
                ch.book,
                DeepSeekBilling.receipt(
                    FLASH,
                    PriceBook.defaults,
                    JSONObject(
                        """{"usage":{"prompt_cache_hit_tokens":12,"prompt_cache_miss_tokens":10,"completion_tokens":19}}"""
                    ),
                    System.currentTimeMillis(),
                ),
            )
            val charges = db.charges(ch.book)
            db.playlist(ch.book, listOf(ch.id))
            val custom = PriceBook(speech = UnitPrice(.33, 10000))
            prefs
                .edit()
                .putString("prices", custom.encode())
                .putString("moss", "dummy-secret")
                .putString("direction", "dummy-private")
                .putString("model", "test-model")
                .commit()
            db.saveVoices(listOf(Voice("test", "晴", sample = "https://local.invalid/dummy-voice")))
            db.enqueue(listOf(ch.id), 2)
            val copy = db.backup()
            assertEquals(1, LocalArchive.inspect(copy.inputStream()).books)
            for (entry in copy.entries().values) assertFalse(
                entry.decodeToString().contains("dummy-")
            )
            db.clear(ch.book, true)
            prefs
                .edit()
                .remove("prices")
                .putString("moss", "new-secret")
                .putString("model", "changed")
                .commit()
            reading.edit().clear().commit()
            LocalArchive.restore(app, db, copy.inputStream())
            assertEquals("new-secret", prefs.getString("moss", ""))
            assertEquals("test-model", prefs.getString("model", ""))
            assertEquals(custom, PriceBook.decode(prefs.getString("prices", "").orEmpty()))
            assertEquals(25, reading.getInt("size", 0))
            assertFalse(reading.getBoolean("spread", true))
            assertFalse(reading.getBoolean("continuous", true))
            assertEquals(45000L, db.days(ch.book).sumOf { it.listening })
            assertEquals(listOf(ch.id), db.playlist(ch.book))
            assertTrue(db.jobs().ids.isEmpty())
            assertEquals(160, reading.getInt("seconds.${ch.book}", 0))
            val book = db.books().single()
            assertEquals(1, book.anchor)
            assertEquals(2, book.line)
            assertEquals(45L, book.offset)
            assertTrue(book.id in db.shelfIndex().pinned)
            assertEquals("试读", db.shelfIndex().groups.values.single())
            assertEquals("雪", db.filters(book.id).single().replacement)
            assertEquals("笔记", db.bookmarks(book.id).single().note)
            assertTrue(db.cast(book.id).any { it.voice == "bound" && it.locked })
            assertTrue(db.lines(ch.id).all { it.size > 0 && db.file(it.clip).length() == it.size })
            assertEquals(0, db.chapter(ch.id)!!.queue)
            assertEquals(6L, db.bill().chars)
            assertEquals(charges, db.charges(ch.book))
            db.recover()
            assertTrue(db.chapter(ch.id)!!.done)
        }
    }

    @Test
    fun selectiveRestoreAndAtomicFailure() {
        Library(app).use { db ->
            val ch = db.prepare()
            val light = db.backup(ArchiveSpec(false, true, false))
            val copy = db.backup().entries()
            val key = "cache-0".digest()
            val extra = db.add(Importer.text("第二本", "另外一册。"))
            val dangerous = copy.toMutableMap()
            val prefs = JSONObject(copy.getValue("preferences.json").decodeToString())
            prefs.getJSONObject("options").put("ds", "untrusted")
            dangerous["preferences.json"] = prefs.toString().toByteArray()
            val modified = copy.toMutableMap()
            modified["tables.bin"] =
                copy.getValue("tables.bin").copyOf().also { it[2] = '!'.code.toByte() }
            for (data in
                listOf(
                    dangerous,
                    modified,
                    copy - "complete.json",
                    copy - "audio/$key.wav",
                    copy + ("other" to byteArrayOf(1)),
                )) {
                assertTrue(
                    runCatching { LocalArchive.restore(app, db, data.pack().inputStream()) }
                        .isFailure
                )
                assertTrue(db.books().any { it.id == extra })
                assertTrue(db.file(key).exists())
                assertTrue(db.chapter(ch.id)!!.done)
            }
            val settings = db.backup(ArchiveSpec(true, false, false))
            LocalArchive.restore(app, db, settings.inputStream())
            assertEquals(2, db.books().size)
            assertTrue(db.file(key).exists())
            LocalArchive.restore(app, db, light.inputStream())
            assertEquals(1, db.books().size)
            assertFalse(db.file(key).exists())
            assertEquals(2, db.lines(ch.id).size)
            assertTrue(db.lines(ch.id).all { it.clip.isBlank() && it.size == 0L })
            assertEquals(0, db.chapter(ch.id)!!.ready)
        }
    }

    @Test
    fun chapterFileResamplesAndAppliesThePlayerPause() {
        Library(app).use { db ->
            val ch = db.prepare()
            for (mode in listOf(0, Pacing.NORMAL)) {
                val out = ByteArrayOutputStream()
                ArchiveAudio.export(app, db, listOf(ch), mode, out)
                val result = out.toByteArray()
                val wav = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(48000, wav.getInt(24))
                val padding =
                    if (mode == 0) 0 else 165 // 365ms dialogue join minus two silent 100ms clips.
                assertEquals(96 * (200 + padding), wav.getInt(40))
                assertEquals(44 + wav.getInt(40), result.size)
                assertEquals(result.size - 8, wav.getInt(4))
            }
        }
    }
}
