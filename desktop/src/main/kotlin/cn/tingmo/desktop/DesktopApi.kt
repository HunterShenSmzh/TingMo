package cn.tingmo.desktop

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Local studio operations. Only the main process may supply filesystem paths. */
internal class DesktopApi(directory: File) : AutoCloseable {
    private val library = Library(directory)
    private val journal = library.journal

    @Synchronized
    fun call(method: String, params: JSONObject): JSONObject {
        fun bookId() = params.getLong("book")
        fun chapter() = params.getInt("chapter")
        fun offset() = params.getInt("offset")
        return when (method) {
            "manageAudio" -> library.manageAudio(params)
            "editAudioDraft" -> library.editAudioDraft(params)
            "soundPlan" -> library.soundPlan(params)
            "applyBackupSettings" -> applyBackupSettings(params)
            "textTools" -> library.textTools(params)
            "bookOriginals" -> library.bookOriginals(params)
            "roleRecordings" ->
                obj(
                    "chapters" to
                        JSONArray(library.roleRecordings(bookId(), params.text("role", 64)))
                )
            "sourceUpdate" -> library.sourceUpdate(params)
            "shelfEdit" -> library.shelfEdit(params)
            "readyChapters" -> obj("chapters" to JSONArray(library.readyChapters(bookId())))
            "inlineImage" ->
                obj(
                    "image" to
                        BookImages.encode(library.chapterArt.image(bookId(), params.getInt("id")))
                )
            "inlineNote" -> obj("note" to library.chapterArt.note(bookId(), params.getInt("id")))
            "workState" -> {
                val name = params.getString("name")
                require(
                    name in
                        setOf(
                            "production",
                            "listenQueue",
                            "casting",
                            "language",
                            "themes",
                            "reading",
                            "continuous",
                            "shelf",
                            "folders",
                            "immersion",
                        )
                ) {
                    "未知工作区"
                }
                val edit = params.optJSONObject("data")
                if (edit != null) {
                    validateSettings(edit)
                    val text = edit.toString()
                    require(text.toByteArray().size <= 4 * 1024 * 1024) { "工作区数据过大，请减少待办或清理历史。" }
                    library.state(name, text)
                    obj("ok" to true)
                } else JSONObject(library.state(name))
            }
            "recordingStats" -> {
                val (count, versions) =
                    library.recordingStats(if (params.isNull("book")) null else bookId())
                obj("cues" to count, "versions" to JSONArray(versions))
            }
            "snapshot" ->
                library
                    .snapshot(File(params.getString("path")), params.optBoolean("audio", true))
                    .json()
            "verifySnapshot" -> verifySnapshot(File(params.getString("path"))).json()
            "library" ->
                obj(
                    "books" to JSONArray(library.books().map { it.json() }),
                    "groups" to JSONArray(library.shelfGroups()),
                    "activeBook" to library.activeBook(),
                    "settings" to JSONObject(library.settings()),
                )
            "importTxt" ->
                obj("id" to library.importTxt(File(params.getString("path")), params.encoding()))
            "importBook" -> {
                val selected =
                    if (params.isNull("selected")) null
                    else {
                        val values = params.getJSONArray("selected")
                        require(values.length() in 1..100) { "请选择 1 到 100 本书" }
                        List(values.length()) {
                                val index = values.getDouble(it)
                                require(index in 0.0..99.0 && index == index.toInt().toDouble()) {
                                    "无效的压缩包书籍序号"
                                }
                                index.toInt()
                            }
                            .toSet()
                    }
                library
                    .importBooks(
                        File(params.getString("path")),
                        params.encoding(),
                        selected,
                        params.optString("originStamp"),
                    )
                    .json()
            }
            "archiveEntries" ->
                obj("entries" to JSONArray(archiveEntries(File(params.getString("path")))))
            "importText" ->
                obj(
                    "id" to
                        library.importText(
                            params.optionalText("title", 160).orEmpty(),
                            params.text("text", 12 * 1024 * 1024),
                        )
                )
            "updateBook" -> updateBook(bookId(), params)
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
            "open" ->
                open(
                    bookId(),
                    if (params.isNull("chapter")) null else chapter(),
                    params.optString("mode", "read"),
                    params.optBoolean("compact"),
                    params.optBoolean("readOnly"),
                    params.optBoolean("includeArt"),
                )
            "saveReading" -> {
                val saved = library.saveReading(bookId(), chapter(), offset())
                obj("chapter" to saved.chapter, "offset" to saved.offset)
            }
            "saveListening" ->
                journal
                    .saveListening(
                        bookId(),
                        chapter(),
                        params.getInt("id"),
                        params.getLong("ms"),
                        if (params.isNull("offset")) null else offset(),
                        params.optionalText("version", 64)?.ifEmpty { null },
                        params.optBoolean("history"),
                    )
                    .json()
            "saveStudio" ->
                Selection(chapter(), params.getInt("id"))
                    .also { journal.saveStudio(bookId(), it) }
                    .json()
            "history" -> obj("history" to JSONArray(journal.history(bookId()).map { it.json() }))
            "flagCue" -> {
                val note =
                    if (params.getBoolean("enabled")) params.optionalText("note", 1000).orEmpty()
                    else null
                journal.flagCue(bookId(), chapter(), params.getInt("id"), note)
                obj("flags" to flags(bookId()))
            }
            "search" -> {
                val limit = params.optInt("limit", 300).coerceIn(1, 300)
                val hits = journal.search(bookId(), params.text("query", 256), limit + 1)
                obj(
                    "hits" to
                        JSONArray(
                            hits.take(limit).map {
                                obj(
                                    "chapter" to it.chapter,
                                    "title" to it.title,
                                    "offset" to it.offset,
                                    "label" to it.label,
                                )
                            }
                        ),
                    "truncated" to (hits.size > limit),
                )
            }
            "notebook" -> {
                val notes = journal.notebook(params.text("query", 256), params.optInt("start"))
                obj(
                    "more" to (notes.size > 100),
                    "notes" to
                        JSONArray(
                            notes.take(100).map {
                                obj(
                                    "book" to it.book,
                                    "title" to it.title,
                                    "chapter" to it.chapter,
                                    "heading" to it.heading,
                                    "offset" to it.offset,
                                    "label" to it.label,
                                    "note" to it.note,
                                )
                            }
                        ),
                )
            }
            "roles" ->
                obj(
                    "roles" to
                        JSONArray(
                            journal.roles(bookId()).map { (role, count) ->
                                obj("role" to role, "count" to count)
                            }
                        )
                )
            "bookOverview" ->
                if (params.has("metric")) library.shelfMetric(params.getString("metric"))
                else library.bookOverview(bookId())
            "scriptReview" -> library.scriptReview(params)
            "scriptPage" ->
                library.scriptPage(
                    bookId(),
                    params.text("query", 256),
                    params.getString("filter"),
                    params.optInt("start"),
                )
            "updateCue" ->
                obj(
                    "cue" to
                        library
                            .updateCues(
                                bookId(),
                                chapter(),
                                listOf(params.cueEdit()),
                                params.optJSONObject("expectedScript")?.cueEdit(),
                                params.optBoolean("clearTake", false),
                                params.optBoolean("markPending", false),
                                params.optionalText("expectedCurrent", 96),
                            )
                            .single()
                            .json()
                )
            "updateCues" -> updateCues(bookId(), chapter(), params.getJSONArray("cues"))
            "recording" -> library.recording(bookId(), chapter(), params.getInt("id")).json()
            "setRecordingGroup" -> {
                val list = params.getJSONArray("items")
                require(list.length() in 2..3) { "合句数量无效" }
                val start = list.getJSONObject(0).getInt("id")
                library.recordingBatch {
                    val rows = JSONArray()
                    for (i in 0 until list.length()) {
                        val row = list.getJSONObject(i)
                        require(
                            row.getInt("id") == start + i &&
                                row.getLong("book") == bookId() &&
                                row.getInt("chapter") == chapter() &&
                                row.isNull("expected") ==
                                    list.getJSONObject(0).isNull("expected") &&
                                row.isNull("draft") &&
                                !row.optBoolean("editAudio") &&
                                !row.optBoolean("restore") &&
                                row.has("expectedScript")
                        ) {
                            "只能合成同章连续且录音状态相同的台词"
                        }
                        rows.put(call("setRecording", row))
                    }
                    obj("items" to rows)
                }
            }
            "setRecording" ->
                library
                    .setRecording(
                        bookId(),
                        chapter(),
                        params.getInt("id"),
                        if (params.isNull("expected")) null else params.getString("expected"),
                        params.getString("version"),
                        if (params.isNull("durationMs")) null else params.getLong("durationMs"),
                        params.optBoolean("restore", false),
                        params.optBoolean("editAudio", false),
                        params.optJSONObject("expectedScript")?.cueEdit(),
                        params.optJSONObject("route")?.let {
                            val route =
                                obj(
                                    "voice" to it.text("voice", 512),
                                    "profileId" to it.optString("profileId", "").take(128),
                                    "routeScope" to
                                        it.optString("routeScope", "")
                                            .takeIf { s -> s.matches(Regex("[a-f0-9]{64}")) }
                                            .orEmpty(),
                                    "input" to
                                        it.optString("input", "")
                                            .takeIf { s -> s.matches(Regex("[a-f0-9]{64}")) }
                                            .orEmpty(),
                                    "joined" to it.optBoolean("joined", false),
                                    "direct" to it.optBoolean("direct", false),
                                    "solo" to it.optBoolean("solo", false),
                                    "language" to it.optString("language", "").take(32),
                                )
                            val renderedPause = it.optInt("renderedPauseMs", 0)
                            if (renderedPause in 1..10000)
                                route.put("renderedPauseMs", renderedPause)
                            if (
                                params.optBoolean("localRetake") &&
                                    params.has("draft") &&
                                    route.getString("voice").startsWith("在线 · ")
                            )
                                route.put("localVersion", params.getString("expected"))
                            validateSettings(route)
                            route.toString()
                        } ?: "",
                        params.optJSONObject("draft")?.cueEdit(),
                    )
                    .json()
            "bookmark" -> {
                val label = if (params.getBoolean("enabled")) params.text("label", 200) else null
                library.bookmark(
                    bookId(),
                    chapter(),
                    offset(),
                    label,
                    params.optionalText("note", 1000),
                )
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

    private fun book(book: Long) = requireNotNull(library.books(book).singleOrNull()) { "书籍不存在" }

    private fun updateBook(id: Long, params: JSONObject): JSONObject {
        val before = book(id)
        val title = params.optionalText("title", 160)?.trim() ?: before.title
        require(title.isNotEmpty()) { "书名不能为空" }
        val old = before.details
        val groups = params.editedGroups(old.groups)
        val volume =
            if (params.isNull("volume")) old.volume
            else {
                val n = params.getDouble("volume")
                require(n in 0.0..1_000_000.0 && n == n.toInt().toDouble()) { "卷号应为非负整数" }
                n.toInt()
            }
        val details =
            BookDetails(
                params.optionalText("author", 120)?.trim() ?: old.author,
                groups.firstOrNull().orEmpty(),
                params.optionalText("series", 120)?.trim() ?: old.series,
                volume,
                if (params.isNull("pinned")) old.pinned else params.getBoolean("pinned"),
                if (params.isNull("hidden")) old.hidden else params.getBoolean("hidden"),
                groups,
                params.optionalText("description", 4000)?.trim() ?: old.description,
            )
        library.updateBook(id, title, details)
        return book(id).json()
    }

    private fun open(
        book: Long,
        chapter: Int?,
        mode: String,
        compact: Boolean,
        readOnly: Boolean,
        includeArt: Boolean,
    ): JSONObject {
        val current = this.book(book)
        val resume =
            when (mode) {
                "read",
                "peek" -> current.chapter
                "listen" -> current.listening?.chapter ?: current.chapter
                "studio" -> current.studio?.chapter ?: current.chapter
                else -> throw IllegalArgumentException("打开方式无效")
            }
        val number = chapter ?: resume
        val passage =
            if (mode == "read") library.openPassage(book, number) else library.passage(book, number)
        val omitLists = compact && mode == "peek"
        // A real read can backfill legacy lengths. Resolve the directory before reporting
        // the book so its progress already reflects those lengths on the first open.
        val directory =
            if (omitLists) emptyList() else library.chapters(book, fillLengths = mode == "read")
        val recordings = library.recordings(book, number)
        return obj(
                "book" to (if (mode == "read") this.book(book) else current).json(),
                "listening" to current.listening?.json(),
                "studio" to
                    (if (mode == "studio" && chapter != null) journal.studio(book, number)
                        else current.studio)
                        ?.json(),
                "chapters" to
                    if (omitLists) JSONArray()
                    else
                        JSONArray(
                            directory.map {
                                obj(
                                    "number" to it.number,
                                    "title" to it.title,
                                    "extraReason" to it.extraReason,
                                    "units" to it.units,
                                )
                            }
                        ),
                "chapter" to passage.chapter.number,
                "body" to passage.body,
                "art" to
                    if (omitLists && !(readOnly && includeArt)) JSONArray()
                    else library.chapterArt.marks(book, number),
                "offset" to passage.offset,
                "cues" to
                    JSONArray(
                        library.cues(book, passage, persist = !readOnly || mode != "peek").map {
                            val recording = recordings[it.id]
                            it.json()
                                .put("current", recording?.current ?: JSONObject.NULL)
                                .put("previous", recording?.previous ?: JSONObject.NULL)
                                .put("durationMs", recording?.durationMs ?: JSONObject.NULL)
                                .put(
                                    "route",
                                    recording?.route?.let { raw -> JSONObject(raw) }
                                        ?: JSONObject.NULL,
                                )
                        }
                    ),
                "bookmarks" to if (omitLists) JSONArray() else bookmarks(book),
                "flags" to if (omitLists) JSONArray() else flags(book),
            )
            .let(library::decorateTexts)
    }

    private fun bookmarks(book: Long) =
        JSONArray(
            library.bookmarks(book).map {
                obj(
                    "chapter" to it.chapter,
                    "offset" to it.offset,
                    "label" to it.label,
                    "note" to it.note,
                )
            }
        )

    private fun flags(book: Long) =
        JSONArray(
            journal.flags(book).map {
                obj(
                    "chapter" to it.chapter,
                    "id" to it.id,
                    "offset" to it.offset,
                    "note" to it.note,
                    "updated" to it.updated,
                )
            }
        )

    private fun updateCues(book: Long, chapter: Int, changes: JSONArray): JSONObject {
        require(changes.length() in 1..8500) { "请选择本章要修订的台词" }
        val edits = List(changes.length()) { changes.getJSONObject(it).cueEdit() }
        require(edits.distinctBy { it.id }.size == edits.size) { "本次修订中包含重复台词" }
        require(edits.sumOf { it.speech?.length ?: 0 } <= 250_000) { "本次修订的朗读稿过长" }
        val expected = mutableMapOf<Int, CueEdit>()
        edits.forEachIndexed { i, edit ->
            changes.getJSONObject(i).optJSONObject("expectedDraft")?.let { row ->
                val old = row.cueEdit()
                require(old.id == edit.id && edit.delivery != null) { "译稿对应的台词无效" }
                expected[edit.id] = old
            }
        }
        val edited = library.updateCues(book, chapter, edits, expectedDrafts = expected)
        return obj("cues" to JSONArray(edited.map { it.json() }))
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

private fun JSONObject.optionalText(key: String, limit: Int) =
    if (isNull(key)) null else text(key, limit)

private fun JSONObject.encoding() =
    optString("encoding", "自动").also {
        require(it in textEncodings) {
            "不支持的文本编码"
        }
    }

private fun JSONObject.cueEdit(): CueEdit {
    val role = optionalText("role", 64)?.trim()
    val mood = optionalText("mood", 32)?.trim()
    val speech = optionalText("speech", 8500)
    val pause = if (isNull("pause")) null else getDouble("pause")
    require(role != "" && mood != "") { "角色和情绪不能为空" }
    require(pause == null || pause in 0.0..10.0) { "停顿应在 0 到 10 秒之间" }
    require(role != null || mood != null || speech != null || pause != null || !isNull("checked")) {
        "修订内容为空"
    }
    return CueEdit(
        getInt("id"),
        role,
        mood,
        pause,
        if (isNull("checked")) false else getBoolean("checked"),
        speech,
        delivery(),
    )
}

internal fun CueRecording.json() =
    obj("current" to current, "previous" to previous).apply {
        route?.let { put("route", JSONObject(it)) }
        if (pending) put("pending", true)
        script?.let {
            put(
                "script",
                obj(
                    "id" to it.id,
                    "role" to it.role,
                    "mood" to it.mood,
                    "pause" to it.pause,
                    "checked" to it.checked,
                    "speech" to it.speech,
                    "delivery" to it.delivery?.let { raw -> JSONObject(raw) },
                ),
            )
        }
    }

private fun LibrarySnapshot.json() = obj("versions" to JSONArray(versions), "books" to books)

private fun ImportBatch.json() =
    obj(
        "id" to entries.first().id,
        "ids" to JSONArray(entries.map { it.id }.distinct()),
        "entries" to JSONArray(entries.map { obj("id" to it.id, "name" to it.name) }),
        "failures" to JSONArray(failures.map { obj("name" to it.name, "error" to it.error) }),
    )

private fun Selection.json() = obj("chapter" to chapter, "id" to id)

private fun Listening.json() =
    obj(
        "chapter" to chapter,
        "id" to id,
        "ms" to ms,
        "offset" to offset,
        "version" to version,
        "updated" to updated,
    )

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
        "author" to details.author,
        "group" to details.group,
        "groups" to JSONArray(details.groups),
        "description" to details.description,
        "series" to details.series,
        "volume" to details.volume,
        "pinned" to details.pinned,
        "hidden" to details.hidden,
        "visited" to visited,
        "listening" to listening?.json(),
        "studio" to studio?.json(),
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
        .apply { delivery?.let { put("delivery", JSONObject(it)) } }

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
