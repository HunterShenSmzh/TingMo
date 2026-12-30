package cn.tingmo.desktop

import cn.tingmo.app.Part
import cn.tingmo.app.openText
import java.io.File
import java.nio.charset.Charset
import java.sql.DriverManager
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun retainedBodyAndPreciseOffsetAfterReopenAndDuplicate() {
        val root = temp.newFolder()
        val file = temp.newFile("人工样例.txt")
        val content = "第一章 雨\r\n雨声。\n第一章 雨\r走到𠀀之后。\n"
        file.writeText(content)
        val body = "走到𠀀之后。"
        val anchor = body.indexOf("𠀀") + "𠀀".length
        val id =
            Library(root).use { db ->
                val id = db.importTxt(file)
                assertEquals(
                    listOf(
                        Chapter(1, "第一章 雨", units = 3),
                        Chapter(2, "第一章 雨", units = body.length),
                    ),
                    db.chapters(id),
                )
                assertEquals("雨声。", db.passage(id, 1).body)
                assertEquals(body, db.passage(id, 2).body)
                assertEquals(anchor, db.saveReading(id, 2, anchor).offset)
                db.markOpened(id)
                id
            }
        assertTrue(file.delete())
        Library(root).use { db ->
            assertEquals(id, db.activeBook())
            assertEquals(Reading(2, anchor), db.reading(id))
            assertEquals(body, db.passage(id, 2).body)
            assertEquals(anchor, db.passage(id, 2).offset)
            file.writeText(content)
            assertEquals(id, db.importTxt(file))
            assertEquals(1, db.books().size)
            assertEquals(Reading(2, anchor), db.reading(id))
            assertEquals(anchor - 2, db.saveReading(id, 2, anchor - 1).offset)
        }
    }

    @Test
    fun allEncodingsAndSameTitleDifferentBooks() {
        val root = temp.newFolder()
        val file = temp.newFile("一书.txt")
        val content = "第一章 江\r\n底。\r第二章 海\n岸。"
        val expected = listOf(Part("第一章 江", "底。"), Part("第二章 海", "岸。"))
        Library(root).use { db ->
            var id = 0L
            for (name in listOf("UTF-8", "UTF-16LE", "UTF-16BE", "GB18030")) {
                file.writeText(
                    (if (name.startsWith("UTF")) "\uFEFF" else "") + content,
                    Charset.forName(name),
                )
                val parsed = openText(file, "一书", "自动", null)
                assertEquals("TXT · $name", parsed.format)
                assertEquals(expected, parsed.materialize().parts)
                val result = db.importTxt(file)
                if (id != 0L) assertEquals(id, result) else id = result
            }
            file.writeText(content.replace("底。", "江面。"))
            assertNotEquals(id, db.importTxt(file))
            assertEquals(2, db.books().size)
        }
    }

    @Test
    fun failedImportIsInvisibleAndTransactionRollsBack() {
        val root = temp.newFolder()
        val file = temp.newFile("错误.txt")
        Library(root).use { db ->
            file.writeText("文字\u0000错误")
            assertThrows(IllegalArgumentException::class.java) { db.importTxt(file) }
            assertTrue(db.books().isEmpty())
            file.writeText("第一章 雨\n正文。\n第二章 风\n另一个段落。")
            DriverManager.getConnection("jdbc:sqlite:" + File(root, "library.sqlite").path).use {
                it.createStatement().use { s ->
                    s.execute(
                        "CREATE TRIGGER test_fail BEFORE INSERT ON chapters WHEN NEW.num=2 BEGIN SELECT RAISE(ABORT,'test'); END"
                    )
                }
            }
            assertThrows(java.sql.SQLException::class.java) { db.importTxt(file) }
            assertTrue(db.books().isEmpty())
            DriverManager.getConnection("jdbc:sqlite:" + File(root, "library.sqlite").path).use {
                it.createStatement().use { s ->
                    s.executeQuery("SELECT count(*) FROM books").use { r ->
                        r.next()
                        assertEquals(0, r.getInt(1))
                    }
                    s.executeQuery("SELECT count(*) FROM chapters").use { r ->
                        r.next()
                        assertEquals(0, r.getInt(1))
                    }
                    s.execute("DROP TRIGGER test_fail")
                }
            }
            val id = db.importTxt(file)
            assertEquals(2, db.chapters(id).size)
            assertTrue(root.listFiles().orEmpty().none { it.name.startsWith("txt-") })
        }
    }

    @Test
    fun longLineDoesNotSplitSurrogateOrInventHeading() {
        val file = temp.newFile("长段.txt")
        val body = "甲".repeat(6999) + "𠀀" + "乙".repeat(1600) + "第一章 假标题。"
        file.writeText("第一章 雨\n" + body)
        Library(temp.newFolder()).use { db ->
            val id = db.importTxt(file)
            val parts = db.chapters(id).map { db.passage(id, it.number).body }
            assertEquals(body, parts.joinToString(""))
            assertTrue(parts.none { it.last().isHighSurrogate() || it.first().isLowSurrogate() })
        }
    }
}
