package cn.tingmo.desktop

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Local studio operations. Only the native file picker may supply an import path. */
internal class DesktopApi(directory: File) : AutoCloseable {
    private val library = Library(directory)

    @Synchronized
    fun call(method: String, params: JSONObject): JSONObject {
        fun bookId() = params.getLong("book")
        fun chapter() = params.getInt("chapter")
        fun offset() = params.getInt("offset")
        return when (method) {
            "library" ->
                obj(
                    "books" to JSONArray(library.books().map { it.json() }),
                    "activeBook" to library.activeBook(),
                    "settings" to JSONObject(library.settings()),
                )
            "importTxt" -> obj("id" to library.importTxt(File(params.getString("path"))))
            "importBook" -> obj("id" to library.importBook(File(params.getString("path"))))
            "prepareImage" ->
                obj(
                    "image" to
                        BookImages.encode(
                            BookImages.prepare(
                                File(params.getString("path")),
                                params.getBoolean("banner"),
                            )
                        )
                )
            "image" ->
                obj("image" to BookImages.encode(library.image(bookId(), params.getString("slot"))))
            "saveImages" -> {
                library.updateImages(bookId(), BookImages.changes(params))
                library.books(bookId()).single().json()
            }
            "open" -> open(bookId(), if (params.isNull("chapter")) null else chapter())
            "saveReading" -> {
                val saved = library.saveReading(bookId(), chapter(), offset())
                obj("chapter" to saved.chapter, "offset" to saved.offset)
            }
            "updateCue" -> updateCue(bookId(), chapter(), params)
            "recording" -> library.recording(bookId(), chapter(), params.getInt("id")).json()
            "setRecording" -> library.setRecording(
                bookId(), chapter(), params.getInt("id"),
                if (params.isNull("expected")) null else params.getString("expected"),
                params.getString("version"),
            ).json()
            "bookmark" -> {
                val label = if (params.getBoolean("enabled")) params.text("label", 200) else null
                library.bookmark(bookId(), chapter(), offset(), label)
                obj("bookmarks" to bookmarks(bookId()))
            }
            "saveSettings" -> {
                val settings = params.getJSONObject("settings")
                validateSettings(settings)
                val data = settings.toString()
                require(data.toByteArray().size <= 64 * 1024) { "设置数据过大" }
                library.saveSettings(data)
                obj("settings" to settings)
            }
            else -> throw IllegalArgumentException("不支持的书库操作")
        }
    }

    private fun open(book: Long, chapter: Int?): JSONObject {
        val passage = library.openPassage(book, chapter ?: library.reading(book).chapter)
        return obj(
            "book" to library.books(book).single().json(),
            "chapters" to
                JSONArray(
                    library.chapters(book).map { obj("number" to it.number, "title" to it.title) }
                ),
            "chapter" to passage.chapter.number,
            "body" to passage.body,
            "offset" to passage.offset,
            "cues" to JSONArray(library.cues(book, passage).map { it.json() }),
            "bookmarks" to bookmarks(book),
        )
    }

    private fun bookmarks(book: Long) =
        JSONArray(
            library.bookmarks(book).map {
                obj("chapter" to it.chapter, "offset" to it.offset, "label" to it.label)
            }
        )

    private fun updateCue(book: Long, chapter: Int, params: JSONObject): JSONObject {
        val id = params.getInt("id")
        val role = params.text("role", 64).trim()
        val mood = params.text("mood", 32).trim()
        val pause = params.getDouble("pause")
        require(role.isNotEmpty() && mood.isNotEmpty()) { "角色和情绪不能为空" }
        require(pause in 0.0..10.0) { "停顿应在 0 到 10 秒之间" }
        val speech = params.text("speech", 8500)
        val checked = params.getBoolean("checked")
        // Never accept source text or source boundaries from the client.
        val edited = library.updateCue(book, chapter, id, role, mood, pause, checked, speech)
        return obj("cue" to edited.json())
    }

    @Synchronized override fun close() = library.close()
}

private fun obj(vararg entries: Pair<String, Any?>): JSONObject =
    JSONObject().apply {
        for ((key, value) in entries) put(key, value ?: JSONObject.NULL)
    }

private fun JSONObject.text(key: String, limit: Int): String =
    getString(key).also {
        require(
            it.length <= limit && '\u0000' !in it && Charsets.UTF_8.newEncoder().canEncode(it)
        ) {
            "文本过长或含有无效字符"
        }
    }

private fun CueRecording.json() = obj("current" to current, "previous" to previous)

private fun Book.json() =
    obj(
        "id" to id,
        "title" to title,
        "format" to format,
        "count" to count,
        "chapter" to chapter,
        "offset" to offset,
        "progress" to progress,
        "original" to original,
        "cover" to cover,
        "banner" to banner,
    )

private fun DesktopCue.json() =
    obj(
        "id" to id,
        "start" to start,
        "end" to end,
        "text" to text,
        "role" to role,
        "mood" to mood,
        "pause" to pause,
        "checked" to checked,
        "speech" to speech,
    )

private val sensitiveName =
    Regex(
        "apiKey|secret|password|passphrase|token|authorization|privateKey|credential|cookie|密钥|密码|令牌",
        RegexOption.IGNORE_CASE,
    )

private val sensitiveValue =
    Regex(
        """(?:^|\s)(?:bearer\s+\S+|sk-\S+|-----BEGIN [A-Z ]*PRIVATE KEY)|://[^/\s]+:[^/\s]+@""",
        RegexOption.IGNORE_CASE,
    )

/** The preference store is plain SQLite. Do not use it for account or provider credentials. */
private fun validateSettings(value: Any?, depth: Int = 0) {
    require(depth <= 16) { "设置层级过多" }
    when (value) {
        is JSONObject ->
            for (key in value.keySet()) {
                val name = key.filter(Char::isLetterOrDigit)
                require(
                    !sensitiveName.containsMatchIn(name) && !name.equals("key", ignoreCase = true)
                ) {
                    "本地偏好设置不保存密钥"
                }
                validateSettings(value.get(key), depth + 1)
            }
        is JSONArray -> for (item in value) validateSettings(item, depth + 1)
        is String -> require(!sensitiveValue.containsMatchIn(value)) { "本地偏好设置不保存密钥" }
    }
}
