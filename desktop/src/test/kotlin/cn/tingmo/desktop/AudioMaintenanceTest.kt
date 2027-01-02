package cn.tingmo.desktop

import java.sql.Connection
import java.sql.DriverManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AudioMaintenanceTest {
    private val old = "a".repeat(64)
    private val previous = "b".repeat(64)
    private val next = "c".repeat(64)

    private fun database() =
        DriverManager.getConnection("jdbc:sqlite::memory:").apply {
            createStatement().use {
                it.execute("CREATE TABLE books(id INTEGER,title TEXT)")
                it.execute("INSERT INTO books VALUES(1,'雾港'),(2,'渡口')")
                it.execute("CREATE TABLE cues(book,chapter,id,start,end,PRIMARY KEY(book,chapter,id))")
                it.execute("CREATE TABLE cue_recordings(book,chapter,cue,current,previous)")
                it.execute("CREATE TABLE recording_scripts(book,chapter,cue,version)")
                it.execute("INSERT INTO recording_scripts VALUES(1,1,1,'$old')")
                it.execute(
                    "INSERT INTO cue_recordings VALUES(1,1,1,'$old','$previous'),(1,1,2,'$old',NULL),(2,1,1,'$previous',NULL)"
                )
                it.execute("CREATE TABLE recording_lengths(version TEXT PRIMARY KEY,ms INTEGER)")
                it.execute("INSERT INTO recording_lengths VALUES('$old',350),('$previous',500)")
                for (table in listOf("listening", "listen_history")) {
                    it.execute("CREATE TABLE $table(book,chapter,cue,version,ms)")
                    it.execute(
                        "INSERT INTO $table VALUES(1,1,1,'$old',250),(2,1,1,'$previous',110)"
                    )
                }
            }
            audioDraftTable()
        }

    private fun Connection.value(sql: String) =
        createStatement().use {
            it.executeQuery(sql).use { row ->
                check(row.next())
                row.getString(1)
            }
        }

    private fun swap() =
        JSONObject()
            .put("action", "swap")
            .put("book", 1)
            .put("old", old)
            .put("next", next)
            .put("count", 2)
            .put("durationMs", 350)

    @Test
    fun remainingStorageCountsSharedCuesButDoesNotReuseAnOlderPosition() {
        database().use { db ->
            db.createStatement().use {
                it.execute("CREATE TABLE chapters(book,num,PRIMARY KEY(book,num))")
                it.execute("CREATE TABLE cue_delivery(book,chapter,cue,pending)")
                it.execute("CREATE TABLE book_details(book INTEGER PRIMARY KEY,series TEXT)")
                it.execute("INSERT INTO book_details VALUES(1,'沿岸'),(2,'沿岸'),(3,'远山')")
                it.execute(
                    "INSERT INTO cue_recordings VALUES(1,2,1,'$next',NULL),(3,1,1,'$old',NULL)"
                )
                it.execute("CREATE TABLE mp3_copies(wav TEXT PRIMARY KEY,mp3 TEXT NOT NULL)")
                it.execute("INSERT INTO mp3_copies VALUES('$previous','$next')")
            }
            val request =
                JSONObject()
                    .put("book", 1)
                    .put("action", "compression")
                    .put("operation", "copies")
                    .put("storage", true)
            fun storage() = db.manageAudio(request).getJSONObject("storage")
            val result = storage()
            val rows = result.getJSONArray("durations")
            assertEquals(2, rows.length())
            val first = rows.getJSONArray(0)
            assertEquals(old, first.getString(0))
            assertEquals(700, first.getInt(1))
            assertEquals(450, first.getInt(2))
            assertEquals(1, rows.getJSONArray(1).getInt(3))
            assertEquals(setOf(previous, next), result.getJSONArray("siblings").toList().toSet())
            db.createStatement().use {
                it.execute("UPDATE listening SET version='$previous' WHERE book=1")
                it.execute("INSERT INTO cue_delivery VALUES(1,1,2,1)")
                it.execute("INSERT INTO recording_lengths VALUES('$next',1200)")
            }
            val changed = storage().getJSONArray("durations")
            assertEquals(350, changed.getJSONArray(0).getInt(1))
            assertEquals(350, changed.getJSONArray(0).getInt(2))
            assertEquals(1200, changed.getJSONArray(1).getInt(2))
            db.createStatement().use {
                it.execute("UPDATE listening SET chapter=2,version='$next',ms=5000 WHERE book=1")
            }
            val end = storage().getJSONArray("durations")
            assertEquals(0, end.getJSONArray(0).getInt(2))
            assertEquals(0, end.getJSONArray(1).getInt(2))
        }
    }

    @Test
    fun clearOldOnlyPreservesOtherChaptersAndTheirScripts() {
        database().use { db ->
            db.createStatement().use {
                it.execute("INSERT INTO cue_recordings VALUES(1,2,1,'$previous','$next')")
                it.execute(
                    "INSERT INTO recording_scripts VALUES(1,1,1,'$previous'),(1,2,1,'$previous')"
                )
            }
            val scope =
                JSONObject()
                    .put("book", 1)
                    .put("first", 1)
                    .put("last", 1)
                    .put("older", true)
                    .put("action", "scan")
            val snapshot = db.manageAudio(scope)
            val prior = snapshot.getJSONArray("entries").getJSONArray(1)
            assertEquals(1, prior.getInt(2))
            assertEquals(2, prior.getInt(3))
            scope.put("action", "clear").put("revision", snapshot.getString("revision"))
            assertThrows(IllegalArgumentException::class.java) {
                db.manageAudio(scope.put("last", 2))
            }
            assertEquals(1, db.manageAudio(scope.put("last", 1)).getInt("changed"))
            assertEquals(old, db.value("SELECT version FROM recording_scripts WHERE chapter=1"))
            assertEquals("2", db.value("SELECT count(*) FROM recording_scripts"))
            assertEquals("250", db.value("SELECT ms FROM listening WHERE book=1"))
            assertEquals("4", db.value("SELECT count(*) FROM cue_recordings"))
            val revised = db.manageAudio(scope.put("older", false).put("action", "scan"))
            scope.put("action", "clear").put("revision", revised.getString("revision"))
            assertEquals(2, db.manageAudio(scope).getInt("changed"))
            assertEquals("2", db.value("SELECT count(*) FROM cue_recordings"))
            assertEquals(previous, db.value("SELECT version FROM recording_scripts WHERE book=1"))
            assertEquals(next, db.value("SELECT previous FROM cue_recordings WHERE chapter=2"))
        }
    }

    @Test
    fun historyRemovalNeverChangesListeningOrOtherBooks() {
        database().use { db ->
            db.createStatement().use {
                it.execute("ALTER TABLE listen_history ADD COLUMN seq INTEGER")
                it.execute("ALTER TABLE listen_history ADD COLUMN offset INTEGER DEFAULT 0")
                it.execute("ALTER TABLE listen_history ADD COLUMN updated INTEGER DEFAULT 1")
                it.execute("UPDATE listen_history SET seq=book")
                it.execute("INSERT INTO listen_history VALUES(1,1,1,'$old',120,3,0,2)")
                it.execute("CREATE TABLE chapters(book,num,body)")
                it.execute("INSERT INTO chapters VALUES(1,1,'🛶起风了。')")
                it.execute("INSERT INTO cues VALUES(1,1,1,2,6)")
            }
            val request = JSONObject().put("action", "points").put("book", 1)
            val rows = db.manageAudio(request).getJSONArray("points")
            assertEquals(2, rows.length())
            assertEquals("起风了。", rows.getJSONObject(0).getString("text"))
            assertEquals(3, rows.getJSONObject(0).getInt("seq"))
            request.put("action", "removePoint").put("seq", 1)
            assertEquals(1, db.manageAudio(request).getInt("changed"))
            assertEquals(
                1,
                db.manageAudio(request.put("seq", 3).put("all", true)).getInt("changed"),
            )
            assertEquals("2", db.value("SELECT book FROM listen_history"))
            assertEquals("250", db.value("SELECT ms FROM listening WHERE book=1"))
        }
    }

    @Test
    fun swapPreservesPreviousTakeAndMillisecondBookmarks() {
        database().use { db ->
            assertEquals(2, db.manageAudio(swap()).getInt("changed"))
            assertEquals("2", db.value("SELECT count(*) FROM cue_recordings WHERE current='$next'"))
            assertEquals(
                previous,
                db.value("SELECT previous FROM cue_recordings WHERE book=1 AND cue=1"),
            )
            assertEquals(next, db.value("SELECT version FROM listening WHERE book=1"))
            assertEquals(next, db.value("SELECT version FROM recording_scripts WHERE book=1"))
            assertEquals("250", db.value("SELECT ms FROM listen_history WHERE book=1"))
            assertEquals("350", db.value("SELECT ms FROM recording_lengths WHERE version='$next'"))
        }
    }

    @Test
    fun staleOrSharedSwapCannotLoseAReference() {
        database().use { db ->
            assertThrows(IllegalArgumentException::class.java) {
                db.manageAudio(swap().put("count", 1))
            }
            assertEquals(old, db.value("SELECT version FROM listen_history WHERE book=1"))
            assertEquals(0, db.manageAudio(swap().put("next", previous)).getInt("changed"))
            val shared = swap().put("book", 2).put("old", previous).put("count", 1)
            assertEquals(0, db.manageAudio(shared).getInt("changed"))
            db.createStatement().use {
                it.execute("UPDATE cue_recordings SET current='$old' WHERE book=2")
            }
            assertEquals(0, db.manageAudio(swap()).getInt("changed"))
            assertEquals("3", db.value("SELECT count(*) FROM cue_recordings WHERE current='$old'"))
        }
    }

    @Test
    fun clearRequiresExactSelectionAndDoesNotClearOtherBooks() {
        database().use { db ->
            val scan = JSONObject().put("action", "scan").put("book", 1)
            val snapshot = db.manageAudio(scan)
            assertEquals("雾港", snapshot.getString("title"))
            val rows = snapshot.getJSONArray("entries")
            assertEquals(2, rows.length())
            assertEquals(2, rows.getJSONArray(0).getInt(1))
            assertEquals(1, rows.getJSONArray(1).getInt(2))
            assertEquals(1, rows.getJSONArray(1).getInt(3))
            val clear =
                JSONObject().put("action", "clear").put("revision", snapshot.getString("revision"))
            assertThrows(IllegalArgumentException::class.java) { db.manageAudio(clear) }
            clear.put("book", 1)
            db.manageAudio(swap())
            assertThrows(IllegalArgumentException::class.java) { db.manageAudio(clear) }
            clear.put("revision", db.manageAudio(scan).getString("revision"))
            assertEquals(2, db.manageAudio(clear).getInt("changed"))
            assertEquals("1", db.value("SELECT count(*) FROM cue_recordings"))
            assertEquals(previous, db.value("SELECT current FROM cue_recordings WHERE book=2"))
            assertEquals(
                "500",
                db.value("SELECT ms FROM recording_lengths WHERE version='$previous'"),
            )
            assertEquals("0", db.value("SELECT ms FROM listening WHERE book=1"))
            assertEquals("110", db.value("SELECT ms FROM listen_history WHERE book=2"))
        }
    }
}
