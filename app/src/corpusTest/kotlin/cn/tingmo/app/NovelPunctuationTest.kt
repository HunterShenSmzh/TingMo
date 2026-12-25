package cn.tingmo.app

import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional local corpus check. No network, credentials, source text or titles in test output. */
class NovelPunctuationTest {
    @Test
    fun inspectSpeechInputs() {
        val path = System.getenv("TINGMO_NOVEL")
        assumeTrue(!path.isNullOrBlank())
        val file = File(path!!)
        val book = Importer.fromFile(file, file.name)
        val cfg = Options()
        var segments = 0
        var quoted = 0
        var trailing = 0
        var chunks = 0
        fun verify(text: String, where: String) {
            assertTrue(where, text.isNotBlank())
            assertFalse(
                where,
                text.startsWith("。") || "。。" in text || text.any { it in "「」『』“”（）" },
            )
        }
        for ((n, part) in book.parts.withIndex()) {
            val raw = part.body
            val units = Script.segments(raw)
            for (u in units) {
                val where = "Chapter " + (n + 1) + ", segment " + u.id
                assertTrue(where, raw.startsWith(u.text, u.start))
                if (u.quoted) quoted++
                if (
                    u.text.zipWithNext().any { (a, b) -> a in closingMarks && b in punctuationTail }
                )
                    trailing++
                val cue = Cue(u.id, u.text, start = u.start)
                val moss = MossSpeech.render(cue, "test", cfg)
                val breeze = HubSpeech.render(cue, "compare", cfg)
                verify(moss.body.getString("input"), where)
                verify(breeze.body.getString("text"), where)
                segments++
            }
            val parts = Filtered(raw, IntArray(raw.length + 1) { it }).chunks(n.toLong(), 200)
            for ((i, p) in parts.withIndex()) {
                verify(p.text, "Chapter " + (n + 1) + ", chunk " + i)
                for (j in p.steps.indices) {
                    val span = p.steps[j].span
                    assertTrue(span.start in raw.indices && span.end in span.start + 1..raw.length)
                    assertEquals(j, p.stepAt(p.start(j, 15271L), 15271L))
                }
                chunks++
            }
        }
        assertTrue(segments > 0)
        println(
            "Chapters=" +
                book.parts.size +
                ", segments=" +
                segments +
                ", quoted=" +
                quoted +
                ", trailing punctuation=" +
                trailing +
                ", temporary chunks=" +
                chunks
        )
    }
}
