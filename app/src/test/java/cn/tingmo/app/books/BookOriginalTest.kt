package cn.tingmo.app

import android.app.Application
import android.net.Uri
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BookOriginalTest {
    private val app
        get() = RuntimeEnvironment.getApplication()

    private lateinit var db: Library

    @Before
    fun setup() {
        db = Library(app)
    }

    @After
    fun done() {
        db.close()
    }

    private fun book(text: String, doc: String = text): BookOriginal {
        val id = db.add(Importer.text(text, text + "。"))
        val uri = Uri.parse("content://books/document/" + doc)
        return BookOriginal(id, uri, uri.toString(), doc + ".txt", text.digest()).also {
            db.recordOriginal(it)
        }
    }

    @Test
    fun keepIsDefaultAndClearingAudioDoesNotForgetOrigin() {
        val o = book("春天")
        val ids = setOf(o.book)
        db.clearShelfBooks(ids, false)
        assertEquals(o, db.originals(ids).single())
        var touched = false
        assertEquals(
            RemovalResult(0, 0),
            db.removeBooks(app, ids) {
                touched = true
                true
            },
        )
        assertFalse(touched)
        assertTrue(db.originals(ids).isEmpty())
        assertTrue(db.books().isEmpty())
    }

    @Test
    fun explicitSelectionOnlyDeletesChosenBooksAndReportsFailures() {
        val a = book("a")
        val b = book("b")
        val c = book("c")
        val d = book("d")
        val touched = mutableSetOf<BookOriginal>()
        val r =
            db.removeBooks(app, setOf(a.book, b.book, c.book), setOf(a, b, d)) {
                touched += it
                if (it == b) throw SecurityException()
                true
            }
        assertEquals(setOf(a, b), touched)
        assertEquals(RemovalResult(2, 1), r)
        assertEquals(d.book, db.books().single().id)
        assertEquals(d, db.originals(setOf(d.book)).single())
    }

    @Test
    fun sameFilenameWithNewContentDoesNotMatchAndSecondCopyCannotRetargetDelete() {
        val a = book("山")
        assertTrue(a.matches("山".byteInputStream()))
        assertFalse(a.matches("水".byteInputStream()))
        assertEquals(a.book, book("山", "copy").book)
        assertEquals(a, db.originals(setOf(a.book)).single())
        val r =
            db.removeBooks(app, setOf(a.book), setOf(a.copy(hash = "changed"))) {
                fail("stale selection")
                true
            }
        assertEquals(0, r.deleted)
    }

    @Test
    fun aSharedFileSurvivesAsLongAsAnotherBookReferencesIt() {
        val a = book("简体", "shared")
        val b = book("繁体", "shared")
        assertEquals(
            0,
            db.removeBooks(app, setOf(a.book), setOf(a)) {
                    fail("shared")
                    true
                }
                .deleted,
        )
        assertEquals(1, db.removeBooks(app, setOf(b.book), setOf(b)) { it == b }.deleted)
    }

    @Test
    fun noInferredTargetsOnUpgradeOrForPastedAndArchiveContent() {
        val existing = db.add(Importer.text("旧书", "海风。"))
        db.writableDatabase.apply {
            execSQL("DROP TABLE shelf_original")
            version = 12
        }
        db.close()
        db = Library(app)
        val ids = setOf(existing)
        assertEquals(Library.VERSION, db.writableDatabase.version)
        assertEquals(existing, db.books().single().id)
        db.rememberOriginal(
            app,
            existing,
            Uri.parse("content://books/document/stories.zip"),
            "stories.ZIP",
            "hi".digest(),
        )
        assertTrue(db.originals(ids).isEmpty())
        val r =
            db.removeBooks(app, ids) {
                fail("no file")
                true
            }
        assertEquals(RemovalResult(0, 0), r)
    }
}
