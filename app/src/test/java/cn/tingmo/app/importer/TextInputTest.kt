package cn.tingmo.app

import java.io.RandomAccessFile
import java.nio.charset.Charset
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TextInputTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun repeatedMissingAndDescendingNumbersAreLabelsOnly() {
        val file = temp.newFile("本书.txt")
        val titles = listOf("第一章 风", "第四章 雨", "第四章 雨", "番外 雾", "第二章 雪", "第90章 晴")
        val expected = titles.mapIndexed { i, title -> Part(title, "段落 $i。") }
        val text = expected.joinToString("\r\n") { "　" + it.name + "\r " + it.body + "　\n" }
        for (charset in listOf("UTF-8", "UTF-16LE", "UTF-16BE", "GB18030")) {
            val bom = if (charset.startsWith("UTF")) "\uFEFF" else ""
            file.writeText(bom + text, Charset.forName(charset))
            val input = Importer.open(file, file.name)
            assertEquals("TXT · $charset", input.format)
            assertEquals(expected, input.materialize().parts)
            assertEquals(expected, input.materialize().parts)
        }
    }

    @Test
    fun decoderAndHeadingsCanCrossByteAndCharacterBuffers() {
        val file = temp.newFile("次序.txt")
        val prefix = " ".repeat(16381)
        file.writeText(prefix + "甲\r\n第一章　江\n底。\n第二章　海\n岸。")
        assertEquals(listOf(Part("前言", "甲"), Part("第一章　江", "底。"), Part("第二章　海", "岸。")),
            Importer.fromFile(file, file.name).parts)
        val late = "x".repeat(32767) + "汉字。"
        file.writeText(late, charset("GB18030"))
        val book = Importer.fromFile(file, file.name)
        assertEquals("TXT · GB18030", book.format)
        assertEquals(late, book.parts.joinToString("") { it.body })
        file.writeText("读取\u0000失败")
        assertThrows(IllegalArgumentException::class.java) { Importer.open(file, file.name) }
    }

    @Test
    fun oversizedLinesRemainOneLogicalLineAndDoNotCreateMidlineHeadings() {
        val file = temp.newFile("长段.txt")
        val inner = "　".repeat(4100)
        val paragraph = "甲".repeat(6999) + "𠀀" + "乙".repeat(1180) + "第一章 假标题" +
            "雨".repeat(1600) + inner.take(90) + "落。"
        file.writeText("第一章 风\r\n" + inner + paragraph + inner + "\r" + inner + "\r\n第三章 夜\n终。")
        val parts = Importer.fromFile(file, file.name).parts
        assertEquals(listOf("第一章 风", "第一章 风 · 2", "第三章 夜"), parts.map { it.name })
        assertEquals(paragraph, parts.dropLast(1).joinToString("") { it.body })
        assertTrue(parts.none { it.body.last().isHighSurrogate() || it.body.first().isLowSurrogate() })
        assertEquals("终。", parts.last().body)
        file.writeText("引文\n第四章" + inner + "\n下一页。")
        assertEquals(
            listOf(Part("前言", "引文"), Part("第四章", "下一页。")),
            Importer.fromFile(file, file.name).parts,
        )
    }

    @Test
    fun numericMarkdownCustomAndEmptyHeadingsKeepTheirOrder() {
        val file = temp.newFile("篇章.txt")
        val block = "字".repeat(600)
        for ((first, second, rule) in listOf(
            Triple("9. 雨", "2. 风", null),
            Triple("## 雨", "## 风", null),
            Triple("上篇", "下篇", Regex("[上下]篇")),
        )) {
            file.writeText(first + "\n" + block + "\n" + second + "\n" + first)
            val parts = Importer.fromFile(file, file.name, custom = rule).parts
            val a = first.trimStart('#', ' ')
            val b = second.trimStart('#', ' ')
            assertEquals(listOf(Part(a, block), Part(b, b), Part(a, a)), parts)
        }
    }

    @Test
    fun largerThanOldLimitWithoutAnyLineBreaks() {
        val file = temp.newFile("长篇.txt")
        val block = "夏".repeat(1024)
        file.bufferedWriter().use { out -> repeat(4097) { out.write(block) } }
        assertTrue(file.length() > 12L * 1024 * 1024)
        var count = 0
        var chars = 0
        Importer.open(file, file.name).forEachPart {
            assertEquals("第 " + (++count) + " 节", it.name)
            assertTrue(it.body.length in 1..8500 && it.body.all { ch -> ch == '夏' })
            chars += it.body.length
        }
        assertEquals(4097 * block.length, chars)
        RandomAccessFile(file, "rw").use { it.setLength(MAX_BOOK_BYTES + 1) }
        assertThrows(IllegalArgumentException::class.java) { Importer.open(file, file.name) }
    }
}
