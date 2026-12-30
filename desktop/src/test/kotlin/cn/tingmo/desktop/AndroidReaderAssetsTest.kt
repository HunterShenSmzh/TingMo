package cn.tingmo.desktop

import java.io.File
import java.nio.ByteBuffer
import java.sql.DriverManager
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AndroidReaderAssetsTest {
    @get:Rule val temp = TemporaryFolder()

    // Synthetic directory only. No installed fonts or actual font rendering.
    private fun directory(): ByteArray {
        val bytes = ByteBuffer.allocate(1024)
        val tags = listOf("head", "name", "cmap", "hhea", "hmtx", "maxp", "loca", "glyf")
        bytes.putInt(0x00010000).putShort(tags.size.toShort())
        bytes.position(12)
        for ((i, tag) in tags.withIndex()) {
            bytes.put(tag.toByteArray()).putInt(0).putInt(256 + i * 64).putInt(64)
        }
        bytes.putInt(256 + 12, 0x5f0f3cf5)
        return bytes.array()
    }

    @Test
    fun invalidDirectoriesAreSkippedAndExistingFilesAreProtected() {
        val target = temp.newFolder()
        val assets = AndroidReaderAssets()
        val bytes = directory()
        assertTrue(portableFont(bytes))
        assertFalse(portableFont(ByteBuffer.wrap(bytes.copyOf()).putInt(20, Int.MAX_VALUE).array()))
        assertFalse(portableFont(ByteBuffer.wrap(bytes.copyOf()).putInt(24, -1).array()))
        assertFalse(portableFont(ByteArray(5)))
        assets.add(target, "paper", byteArrayOf(1, 2, 3))
        assets.add(target, "font", byteArrayOf(1, 2, 3))
        assertEquals(2, assets.skipped)
        assertFalse(File(target, "reader-assets").exists())
        assets.add(target, "font", bytes)
        val path = File(File(target, "reader-assets"), assets.ids.getString("font") + ".font")
        assertArrayEquals(bytes, path.readBytes())
        assertTrue(runCatching { assets.add(target, "font", bytes) }.isFailure)
        assertArrayEquals(bytes, path.readBytes())
    }

    @Test
    fun onlyLastTwoAlignedCompletedChaptersSupplyNonPrivateContext() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { s ->
                s.execute("CREATE TABLE desktop_state(name TEXT, data TEXT)")
                s.execute("CREATE TABLE m_chapter_notes(ch INTEGER, summary TEXT)")
                s.execute(
                    "CREATE TABLE m_chapters(id INTEGER,book INTEGER,num INTEGER,marked INTEGER,total INTEGER)"
                )
                s.execute("CREATE TABLE m_match(ch INTEGER)")
                s.execute("CREATE TABLE m_lines(ch INTEGER)")
                for (n in 1..7) {
                    s.execute(
                        "INSERT INTO m_chapters VALUES($n,1,$n,1," + (if (n == 4) 2 else 1) + ")"
                    )
                    if (n != 5) s.execute("INSERT INTO m_match VALUES($n)")
                    s.execute("INSERT INTO m_lines VALUES($n)")
                    val text =
                        when (n) {
                            2 -> "星".repeat(119) + "🌤"
                            6 -> "https://example.org"
                            7 -> "token=fixture"
                            else -> "场景 $n"
                        }
                    s.execute("INSERT INTO m_chapter_notes VALUES($n,'$text')")
                }
            }
            val summary = JSONObject()
            db.mobileScenes(summary)
            assertEquals(2, summary.getInt("scenes"))
            db.createStatement().use { s ->
                s.executeQuery("SELECT data FROM desktop_state WHERE name='language'").use { r ->
                    assertTrue(r.next())
                    val scenes =
                        JSONObject(r.getString(1))
                            .getJSONObject("books")
                            .getJSONObject("1")
                            .getJSONArray("scenes")
                    assertEquals("星".repeat(119), scenes.getJSONObject(0).getString("event"))
                    assertEquals("场景 3", scenes.getJSONObject(1).getString("event"))
                }
            }
        }
    }
}
