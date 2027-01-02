package cn.tingmo.desktop

import java.io.File
import java.sql.DriverManager
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibrarySnapshotTest {
    @get:Rule val temp = TemporaryFolder()

    private fun DesktopApi.save(target: File, audio: Boolean = true) =
        call("snapshot", JSONObject().put("path", target.absolutePath).put("audio", audio))

    @Test
    fun tasksSurviveRestartButAutomaticWorkIsNotRestoredFromBackup() {
        val root = temp.newFolder()
        val backup = File(temp.newFolder(), "library.sqlite")
        val state = JSONObject().put("book", 42)
        fun key(name: String) = JSONObject().put("name", name)
        DesktopApi(root).use { api ->
            for (name in listOf("production", "continuous", "casting")) {
                api.call("workState", key(name).put("data", state))
                assertThrows(IllegalArgumentException::class.java) {
                    api.call(
                        "workState",
                        key(name).put("data", JSONObject().put("credential", "private")),
                    )
                }
            }
            api.save(backup)
        }
        DesktopApi(root).use { api ->
            assertEquals(42, api.call("workState", key("production")).getInt("book"))
        }
        DesktopApi(backup.parentFile).use { api ->
            assertTrue(api.call("workState", key("production")).isEmpty)
            assertTrue(api.call("workState", key("continuous")).isEmpty)
            assertEquals(42, api.call("workState", key("casting")).getInt("book"))
        }
    }

    @Test
    fun snapshotIsIndependentReadOnlyAndScopedToRecordedVersions() {
        val root = temp.newFolder()
        val backup = File(temp.newFolder("备份 # 空格"), "library.sqlite")
        val silentBackup = File(temp.newFolder(), "library.sqlite")
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        val id =
            DesktopApi(root).use { api ->
                val book = api.call("importText", JSONObject().put("text", "明日。后日。")).getLong("id")
                val p = JSONObject().put("book", book).put("chapter", 1)
                api.call("open", p)
                api.call("setRecording", p.put("id", 1).put("version", a).put("durationMs", 700))
                api.call(
                    "setRecording",
                    p.put("version", b).put("expected", a).put("durationMs", 400),
                )
                api.call("saveListening", p.put("ms", 250).put("history", true))
                p.remove("expected")
                api.call("setRecording", p.put("id", 2).put("version", a))
                val manifest = api.save(backup)
                val stats = api.call("recordingStats", JSONObject())
                assertEquals(2, stats.getInt("cues"))
                assertEquals(setOf(a, b), stats.getJSONArray("versions").toList().toSet())
                assertEquals(
                    0,
                    api.call("recordingStats", JSONObject().put("book", book + 1)).getInt("cues"),
                )
                assertEquals(1, manifest.getInt("books"))
                assertEquals(listOf(a, b), manifest.getJSONArray("versions").toList())
                val silent = api.save(silentBackup, false)
                assertTrue(silent.getJSONArray("versions").isEmpty)
                val original = backup.readBytes()
                val verified = api.call("verifySnapshot", JSONObject().put("path", backup.path))
                assertTrue(verified.similar(manifest))
                assertArrayEquals(original, backup.readBytes())
                assertEquals(listOf("library.sqlite"), backup.parentFile.list()?.toList())
                assertThrows(IllegalArgumentException::class.java) { api.save(backup) }
                assertArrayEquals(original, backup.readBytes())
                api.call("importText", JSONObject().put("text", "后来。"))
                assertEquals(2, api.call("library", JSONObject()).getJSONArray("books").length())
                assertEquals(250, api.call("open", p).getJSONObject("listening").getInt("ms"))
                assertEquals(a, api.call("recording", p).getString("current"))
                book
            }
        val p = JSONObject().put("book", id).put("chapter", 1).put("id", 1)
        DesktopApi(backup.parentFile).use { copy ->
            assertEquals(1, copy.call("library", JSONObject()).getJSONArray("books").length())
            assertEquals(b, copy.call("recording", p).getString("current"))
            assertEquals(a, copy.call("recording", p).getString("previous"))
        }
        DesktopApi(silentBackup.parentFile).use { copy ->
            assertTrue(copy.call("recording", p).isNull("current"))
            assertEquals(0, copy.call("open", p).getJSONObject("listening").getInt("ms"))
            assertTrue(
                copy.call("history", p).getJSONArray("history").getJSONObject(0).isNull("version")
            )
        }
    }

    @Test
    fun oldSchema2SnapshotWithoutDraftTableStillOpensAndMigrates() {
        val backup = File(temp.newFolder(), "library.sqlite")
        val source = "a".repeat(64)
        val scope = JSONObject().put("chapter", 1).put("id", 1)
        DesktopApi(temp.newFolder()).use { api ->
            val book = api.call("importText", JSONObject().put("text", "日出。")).getLong("id")
            api.call("open", scope.put("book", book))
            api.call("setRecording", JSONObject(scope.toString()).put("version", source))
            api.save(backup)
        }
        DriverManager.getConnection("jdbc:sqlite:$backup").use { db ->
            db.createStatement().use { it.execute("DROP TABLE cue_audio_drafts") }
        }
        val original = backup.readBytes()
        assertEquals(listOf(source), verifySnapshot(backup).versions)
        assertArrayEquals(original, backup.readBytes())
        DesktopApi(backup.parentFile).use { api ->
            assertEquals(source, api.call("recording", scope).getString("current"))
            assertTrue(api.call("editAudioDraft", scope.put("action", "read")).isNull("draft"))
        }
        assertEquals(listOf(source), verifySnapshot(backup).versions)
    }

    @Test
    fun rejectInvalidFilesSchemasAndUnsafeManifestNames() {
        val broken = temp.newFile("损坏.sqlite").apply { writeText("非数据库") }
        assertThrows(IllegalArgumentException::class.java) { verifySnapshot(broken) }
        val wrong = temp.newFile("缺表.sqlite")
        DriverManager.getConnection("jdbc:sqlite:$wrong").use { db ->
            db.createStatement().use { it.execute("PRAGMA user_version=2") }
        }
        assertThrows(IllegalArgumentException::class.java) { verifySnapshot(wrong) }
        val dbFile = File(temp.newFolder(), "library.sqlite")
        DesktopApi(temp.newFolder()).use { api ->
            val book = api.call("importText", JSONObject().put("text", "山色。")).getLong("id")
            val params = JSONObject().put("book", book).put("chapter", 1).put("id", 1)
            api.call("open", params)
            api.call("setRecording", params.put("version", "c".repeat(64)))
            api.save(dbFile)
        }
        DriverManager.getConnection("jdbc:sqlite:$dbFile").use { db ->
            db.createStatement().use { it.execute("UPDATE cue_recordings SET current='bad'") }
        }
        assertThrows(IllegalArgumentException::class.java) { verifySnapshot(dbFile) }
        assertThrows(IllegalArgumentException::class.java) {
            verifySnapshot(File("relative.sqlite"))
        }
    }
}
