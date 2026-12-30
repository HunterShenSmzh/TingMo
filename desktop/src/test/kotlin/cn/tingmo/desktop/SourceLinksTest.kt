package cn.tingmo.desktop

import java.io.File
import java.sql.DriverManager
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SourceLinksTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun domainAndIdentifiersAreCheckedWithoutRequests() {
        val host = "books.example"
        val base = "https://$host"
        for (url in
            listOf(
                "$base/123/467.html",
                "$base/story?book_id=8&chapter=2",
                "$base/read/%E6%98%9F",
            )) assertTrue(url, portableSourceLink(host, url))
        for (url in
            listOf(
                "http://$host/read",
                "https://person@$host/1",
                "https://other.example/read",
                "$base/account/144",
                "$base/123?token=1",
                "$base/123?visitor=7",
                "$base/123?chapter=mine",
                "$base/secret-key/v",
                "$base/1?bid=8&bid=9",
                "$base/signature/55",
                "$base/a%40b.example",
                "$base/%2575ser/123",
                "$base/hidden#auth",
                "$base/" + "x".repeat(35),
            )) assertFalse(url, portableSourceLink(host, url))
    }

    private fun network(name: String, book: Long = 0, index: Int = 0): JSONObject =
        JSONObject()
            .put("action", "network")
            .put("book", book)
            .put("title", name)
            .put("host", "books.example")
            .put("url", "https://books.example/$name")
            .put(
                "order",
                JSONArray(listOf("https://books.example/$name/1", "https://books.example/$name/2")),
            )
            .put(
                "entries",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("index", index)
                            .put("title", "第" + (index + 1) + "章")
                            .put("body", "海边吹来了风。")
                    ),
            )

    @Test
    fun backupPreservesPublicSubscriptionsAndCanResumeWithoutNetworkOrRules() {
        val out = temp.newFolder()
        val file = File(out, "library.sqlite")
        val privateMarker = "omit-private-session-value"
        val id =
            Library(temp.newFolder()).use { db ->
                val id = db.sourceUpdate(network("bay")).getLong("id")
                db.sourceUpdate(network(privateMarker))
                val other = network("clouds")
                other.getJSONArray("order").put(0, "https://books.example/clouds/1?visitor=93")
                db.sourceUpdate(other)
                db.journal.saveListening(
                    id,
                    1,
                    db.cues(id, db.passage(id, 1)).first().id,
                    0L,
                    null,
                    null,
                    true,
                )
                val snapshot = db.snapshot(file, false)
                assertEquals(3L, snapshot.books)
                assertEquals(
                    3,
                    db.sourceUpdate(JSONObject().put("action", "subscriptions")).rows("books").size,
                )
                id
            }
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("visitor=93"))
        Library(out).use { db ->
            val item =
                db.sourceUpdate(JSONObject().put("action", "subscriptions")).rows("books").single()
            assertEquals(id, item.getLong("id"))
            assertEquals(1, item.getInt("count"))
            assertEquals(3, db.books().size)
            db.sourceUpdate(network("bay", id, 1))
            assertEquals(2, db.chapters(id).size)
            assertEquals(1, db.books(id).single().listening?.chapter)
        }
    }

    @Test
    fun androidUsesChapterKeysAndSkipsBrokenLinksWithoutBlockingOtherBooks() {
        val out = temp.newFolder()
        val file = File(out, "library.sqlite")
        emptyBackupDatabase(file)
        DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { db ->
            db.createStatement().use { s ->
                s.execute("CREATE TEMP TABLE m_source_books(book INTEGER,host TEXT,link TEXT)")
                s.execute("CREATE TEMP TABLE m_source_entries(ch INTEGER,link TEXT)")
                s.execute("CREATE TEMP TABLE m_chapters(id INTEGER,book INTEGER,num INTEGER)")
                for (id in 1..4) {
                    s.execute(
                        "INSERT INTO books(id,title,format,fingerprint) VALUES($id,'海$id','TXT','imported-$id')"
                    )
                    s.execute(
                        "INSERT INTO m_source_books VALUES($id,'books.example','https://books.example/b/$id')"
                    )
                    for (chapter in 1..2) {
                        val key = id * 1000 + chapter * 7
                        s.execute("INSERT INTO chapters VALUES($id,$chapter,'第$chapter','月色。')")
                        s.execute("INSERT INTO m_chapters VALUES($key,$id,$chapter)")
                        if (id == 2 && chapter == 2) continue
                        val site = if (id == 3 && chapter == 1) "other.example" else "books.example"
                        val url = "https://$site/b/$id/$chapter"
                        s.execute("INSERT INTO m_source_entries VALUES($key,'$url')")
                        if (id == 4 && chapter == 1)
                            s.execute("INSERT INTO m_source_entries VALUES($key,'$url')")
                    }
                }
            }
            db.copySourceLinks(true)
            db.createStatement().use { s ->
                s.executeQuery("SELECT book,chapter,link FROM source_entries ORDER BY book,chapter")
                    .use { row ->
                        for (chapter in 1..2) {
                            assertTrue(row.next())
                            assertEquals(1, row.getInt(1))
                            assertEquals(chapter, row.getInt(2))
                            assertEquals("https://books.example/b/1/$chapter", row.getString(3))
                        }
                        assertFalse(row.next())
                    }
            }
        }
    }
}
