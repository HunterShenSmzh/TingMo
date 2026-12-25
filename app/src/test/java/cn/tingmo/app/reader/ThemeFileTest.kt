package cn.tingmo.app

import android.app.Application
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ThemeFileTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun capturesDisplayWithoutBookTextAndAppliesPerTheme() {
        val p = ReadingSettings(app)
        p.theme(2)
        p.put("shared", false)
        p.put(p.key("size"), 27)
        p.put("paper.2", 0xffabcdee.toInt())
        p.put("ink.2", 0xff114422.toInt())
        p.put("bottom2", 3)
        p.put("turn", Turn.Scroll.ordinal)
        p.put("rules.7", "private-rule")
        p.put("seconds.7", 100)
        val original = ThemeFile.capture(p, "晴天")
        val t = original.change("image", true).change("font", 4)
        val json = ThemeFile.encode(listOf(t))
        assertFalse("private-rule" in json)
        assertFalse("seconds" in json)
        assertEquals(t, ThemeFile.read(json.byteInputStream()).single())
        p.theme(3)
        p.put(p.key("size"), 33)
        ThemeFile.apply(app, t)
        val restored = ReadingSettings(app)
        assertEquals(2, restored.theme)
        assertEquals(27, restored.appearance(0).type.size)
        assertEquals(0, restored.appearance(0).type.font)
        assertFalse(restored.flag("image.2"))
        assertEquals(3, restored.int("bottom2"))
        assertEquals(Turn.Scroll, restored.turn)
        assertEquals(0xffabcdee.toInt(), restored.color(false))
        assertEquals("private-rule", restored.str("rules.7"))
        restored.theme(3)
        assertEquals(33, restored.appearance(0).type.size)
    }

    @Test
    fun settingsArchiveIncludesProfilesWithoutReplacingLibrary() {
        val t = ThemeFile.capture(ReadingSettings(app), "原版")
        val merged = ThemeFile.merge(listOf(t), listOf(t, t.change("size", 34)))
        assertEquals(listOf("原版", "原版 (2)"), merged.map { it.name })
        ThemeFile.save(app, merged)
        Library(app).use { db ->
            val backup = ByteArrayOutputStream()
            LocalArchive.write(app, db, ArchiveSpec(true, false, false), backup)
            ThemeFile.save(app, emptyList())
            val id = db.add(Importer.text("测试", "春光明媚。"))
            LocalArchive.restore(app, db, backup.toByteArray().inputStream())
            assertEquals(id, db.books().single().id)
            assertEquals(merged, ThemeFile.all(app))
        }
    }

    @Test
    fun rejectsInvalidRangesUnknownSettingsAndOversizeFiles() {
        val t = ThemeFile.capture(ReadingSettings(app), "原版")
        val json = ThemeFile.encode(listOf(t))
        for ((k, v) in
            listOf("size" to 50000, "top1" to 98, "ds" to "secret", "font" to -1, "split" to 0)) {
            val data = JSONObject(json)
            data.getJSONArray("themes").getJSONObject(0).getJSONObject("display").put(k, v)
            assertTrue(runCatching { ThemeFile.decode(data.toString()) }.isFailure)
        }
        assertTrue(runCatching { ThemeFile.encode(listOf(t.copy(ink = t.paper))) }.isFailure)
        assertTrue(runCatching { ThemeFile.read(ByteArray(210_000).inputStream()) }.isFailure)
        assertTrue(runCatching { ThemeFile.save(app, listOf(t, t)) }.isFailure)
        assertTrue(ThemeFile.all(app).isEmpty())
    }
}
