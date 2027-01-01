package cn.tingmo.app

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class Screen {
    Home,
    Find,
    Stats,
    Settings,
    Book,
    Workshop,
    Chapter,
    Cast,
    Play,
    Read,
}

data class PageData(
    val books: List<Book> = emptyList(),
    val book: Book? = null,
    val chapters: List<Chapter> = emptyList(),
    val ch: Chapter? = null,
    val body: String = "",
    val lines: List<Cue> = emptyList(),
    val people: List<Actor> = emptyList(),
    val voices: List<Voice> = emptyList(),
    val bill: Bill = Bill(),
    val loaded: Boolean = false,
    val series: Series? = null,
    val skipExtras: Boolean = true,
    val readers: Map<String, RoleReader> = emptyMap(),
    val origins: Map<String, List<VoiceOrigin>> = emptyMap(),
)

data class Route(
    val page: Screen = Screen.Home,
    val book: Long = 0,
    val chapter: Long = 0,
    val cue: Int = 0,
)

class Reader(application: Application) : AndroidViewModel(application) {
    val app = application as TingMo
    val db = app.db
    internal val access = Access(app)
    val speech = EnginePlayer(app, viewModelScope)
    var production by mutableStateOf(Production.read(app))
    var showJobs by mutableStateOf(false)
    var planned by mutableStateOf(Production())
    var preferences by mutableStateOf(ReadingSettings(app))
    val shelfImport = ShelfImport()
    internal val sourceFeeds by lazy { SourceFeeds(app, db) }
    internal val bookSearch by lazy { SourceSearch(viewModelScope) }
    var textRevision by mutableIntStateOf(0)
    var selectedPassage by mutableStateOf<ReadingSelection?>(null)
    var incoming by mutableStateOf<Uri?>(null)

    fun openSelection(ch: Long, offset: Int, text: String, source: IntArray? = null) {
        selectedPassage = ReadingSelection(ch, offset, text, source)
    }

    fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_VIEW) return
        val u = intent.data ?: return
        if (u.scheme == "content" && u.authority != app.packageName) incoming = u
    }

    var session by mutableStateOf(ReadSession())

    fun read(
        book: Book,
        chapter: Long,
        offset: Int = if (chapter == book.reading) book.anchor else 0,
    ) {
        session = ReadSession(chapter, offset)
        go(Screen.Read, book.id)
    }

    internal fun turnVolume(book: Book, step: Int, fromEnd: Boolean) {
        val source = session
        val auto = source.auto
        run("打开相邻卷") {
            val target = io { db.volumeEdge(book.id, step) }
            if (session !== source || route != Route(Screen.Read, book.id)) return@run
            if (target == null) {
                source.auto = false
                say(if (step > 0) "已读到系列末尾" else "已经是第一卷")
                return@run
            }
            session =
                ReadSession(target.id, if (fromEnd) Int.MAX_VALUE else 0).also { it.auto = auto }
            navigate(Route(Screen.Read, target.book))
        }
    }

    // Switching between transcript and paper should not build a loop in the back stack.
    fun readAlong() {
        val current = app.listening.value ?: return
        val line = current.current
        val pos =
            if (line.start < 0) 0
            else
                line.start +
                    ((line.text.length - 1).coerceAtLeast(0) * current.speechFraction()).toInt()
        session =
            ReadSession(current.ch.id, pos).also {
                it.follow = true
                it.deckShown = true
            }
        val target = Route(Screen.Read, current.book.id)
        when {
            route.page == Screen.Read -> navigate(target)
            stack.lastOrNull() == target -> back()
            else -> go(target.page, target.book)
        }
    }

    fun openPlayer() {
        session.menu = false
        session.panel = ""
        if (stack.lastOrNull()?.page == Screen.Play) back() else go(Screen.Play)
    }

    private val readingWrites = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var pendingPosition: Job? = null

    fun record(book: Long, ch: Long, at: Int, immediate: Boolean = false) {
        pendingPosition?.cancel()
        fun save() {
            if (!readingWrites.isShutdown)
                readingWrites.execute {
                    runCatching {
                        db.readPosition(book, ch, at)
                        if (immediate) db.changed()
                    }
                        .onFailure { say("无法保存阅读进度") }
                }
        }
        if (immediate) save()
        else
            pendingPosition = viewModelScope.launch {
                delay(300)
                save()
            }
    }

    override fun onCleared() {
        speech.stop()
        readingWrites.shutdown()
        super.onCleared()
    }

    private var stack = mutableListOf<Route>()
    val fromCast
        get() = stack.lastOrNull()?.page == Screen.Cast

    val fromBook
        get() = stack.lastOrNull()?.book?.let { it > 0 } == true

    var route by mutableStateOf(Route())
        private set

    private val routing = MutableStateFlow(route)
    var data by mutableStateOf(PageData())
        private set

    var options by mutableStateOf(Options())
    var draft by mutableStateOf(Options())

    data class SetupNeeds(val script: Boolean, val speech: Boolean, val solo: Boolean)

    var setupNeeds by mutableStateOf<SetupNeeds?>(null)
        private set

    var busy by mutableStateOf("")
    var confirm by mutableStateOf<List<Chapter>>(emptyList())
    internal var pagePlan by mutableStateOf<PageListenPlan?>(null)
    internal var revision by mutableStateOf<CueRevision?>(null)
    var action by mutableIntStateOf(2)
    var follow by mutableStateOf(false)
    var onlyCue by mutableIntStateOf(0)
    val working
        get() = app.active.value != null || busy.isNotBlank()

    init {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { app.startup.await() }
                try {
                    options = io { app.vault.activeOptions() }
                    draft = options
                } catch (e: Exception) {
                    say(e.userMessage())
                }
                combine(routing, db.changes) { page, _ -> page }
                    .collectLatest { r ->
                        val result = io {
                            val books = db.books()
                            val book = books.firstOrNull { it.id == r.book }
                            val chapters =
                                if (book != null) {
                                    val rules = db.filters(r.book)
                                    db.chapters(r.book).map { c ->
                                        val title = runCatching {
                                            rules.clean(c.title, TITLE)
                                        }
                                            .getOrDefault(c.title)
                                        if (title == c.title) c
                                        else c.copy(title = title.ifBlank { "第 ${c.no} 章" })
                                    }
                                } else emptyList()
                            val chapter = chapters.firstOrNull { it.id == r.chapter }
                            PageData(
                                books,
                                book,
                                chapters,
                                chapter,
                                if (chapter == null) "" else db.body(r.chapter),
                                if (chapter == null) emptyList() else db.lines(r.chapter),
                                if (
                                    r.page == Screen.Cast ||
                                        r.page == Screen.Chapter ||
                                        r.page == Screen.Read
                                )
                                    db.cast(r.book)
                                else emptyList(),
                                if (r.page == Screen.Cast || r.page == Screen.Settings)
                                    (db.personal(options.moss) + db.voices()).distinctBy { it.id }
                                else emptyList(),
                                if (r.page == Screen.Book) db.bill(r.book) else Bill(),
                                true,
                                if (book != null) db.seriesFor(book.id) else null,
                                book == null || db.skipExtras(book.id),
                                if (book != null) db.roleReaders(book.id) else emptyMap(),
                                if (book != null && r.page == Screen.Cast) db.roleOrigins(book.id) else emptyMap(),
                            )
                        }
                        if (r == route) data = result
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say(e.userMessage())
            }
        }
    }

    suspend fun <T> io(block: suspend () -> T) = withContext(Dispatchers.IO) { block() }

    fun say(s: String) {
        app.notice.value = s
    }

    fun run(label: String, block: suspend () -> Unit) {
        if (busy.isNotBlank()) return
        busy = label
        viewModelScope.launch {
            try {
                db.autoMp3.foreground(block)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say(e.userMessage())
            } finally {
                busy = ""
            }
        }
    }

    private fun navigate(next: Route) {
        if (next.page != Screen.Settings) setupNeeds = null
        route = next
        routing.value = next
    }

    fun go(page: Screen, book: Long = 0, ch: Long = 0, cue: Int = 0) {
        if (route == Route(page, book, ch, cue)) return
        if (page == Screen.Home) stack.clear()
        else if (
            page in listOf(Screen.Find, Screen.Settings, Screen.Stats) &&
                route.page in listOf(Screen.Home, Screen.Find, Screen.Stats, Screen.Settings)
        ) {
            stack.clear()
            stack += Route()
        } else stack += route
        navigate(Route(page, book, ch, cue))
    }

    fun back() = navigate(stack.removeLastOrNull() ?: Route())

    fun play(ch: Long, line: Int = 0, offset: Long = 0) {
        if (ch == 0L) return
        val redub = app.active.value?.revoiceBook ?: 0L
        if (redub > 0 && data.chapters.any { it.id == ch && it.book == redub }) {
            say("请先暂停本书的重配")
            return
        }
        val now = app.listening.value?.takeIf { it.sampleEnd == 0 }
        if (now?.ch?.id == ch && line == 0 && route.page == Screen.Home) {
            if (!now.playing) app.deck?.toggle()
            go(Screen.Play)
            return
        }
        if (
            now?.ch?.id == ch &&
                line == 0 &&
                now.lines.size == data.chapters.firstOrNull { it.id == ch }?.ready
        ) {
            if (!now.playing) app.deck?.toggle()
        } else
            app.startService(
                Intent(app, ListenService::class.java)
                    .setAction("listen")
                    .putExtra("ch", ch)
                    .putExtra("line", line)
                    .putExtra("offset", offset)
            )
        go(Screen.Play)
    }

    internal var zipPrompt by mutableStateOf<ZipChoice?>(null)

    private suspend fun <T> withImportFile(uri: Uri, block: (File, String, String) -> T): T = io {
        val resolver = app.contentResolver
        val name =
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: "新书.txt"
        val file = File.createTempFile("import-", ".tmp", app.cacheDir)
        try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            (resolver.openInputStream(uri) ?: error("无法读取文件")).use { source ->
                file.outputStream().use { target ->
                    val buf = ByteArray(32768)
                    var total = 0L
                    while (true) {
                        val n = source.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_BOOK_BYTES) { "文件超过 64 MB" }
                        digest.update(buf, 0, n)
                        target.write(buf, 0, n)
                    }
                }
            }
            block(file, name, digest.originalHash())
        } finally {
            file.delete()
        }
    }

    internal suspend fun importBooks(
        uri: Uri,
        encoding: String,
        cancel: () -> Boolean = { false },
        fail: ((String, Exception) -> Unit)? = null,
        selection: ZipChoice? = null,
        review: Boolean = false,
        folders: FolderImport? = null,
        folder: ShelfFolder? = null,
    ): List<Long> {
        var pending: ZipChoice? = null
        val result =
            withImportFile(uri) { file, name, hash ->
                val choices = ExtraFormats.entries(file, name)
                if (selection != null) check(choices == selection.entries) { "压缩包目录发生了变化，请重新选择" }
                if (review && choices.isNotEmpty()) {
                    pending = ZipChoice(uri, encoding, choices)
                    return@withImportFile emptyList<Long>()
                }
                val books = mutableListOf<Long>()
                fun add(part: File, title: String, parent: ShelfFolder?) {
                    if (cancel()) return
                    val id = try {
                        val m = Importer.open(part, title, encoding, cancel = cancel)
                        db.add(m, cancel)
                    } catch (e: CancellationException) {
                        if (cancel()) return
                        throw e
                    }
                    books += id
                    folders?.add(parent, title, id)
                }
                // A ZIP can contain other people's books and arbitrary unrelated files.
                val zip = ExtraFormats.expand(file, name, selection?.chosen, cancel, fail,
                    includeParent = true) { part, path ->
                    add(part, path.substringAfterLast('/'), ShelfFolder.zip(uri, name, path))
                }
                if (!zip) {
                    add(file, name, folder)
                    books.singleOrNull()?.let { db.rememberOriginal(app, it, uri, name, hash) }
                }
                books.toList()
            }
        pending?.let { zipPrompt = it }
        return result
    }

    fun pick(uri: Uri, encoding: String) =
        run("解析书籍") {
            val ids = importBooks(uri, encoding, review = true)
            ids.firstOrNull()?.let { go(Screen.Book, it) }
        }

    fun paste(title: String, body: String, textOnly: Boolean = false) =
        run("导入文本") {
            val id = io { db.add(Importer.text(title, body), body.toByteArray()) }
            go(Screen.Book, id)
            if (textOnly) {
                val chapters = io { db.chapters(id) }
                if (route.page == Screen.Book && route.book == id) {
                    busy = ""
                    prepare(chapters, mode = DIRECT_TEXT, expand = false)
                }
            }
        }

    private fun saveLabel(test: Int) =
        when (test) {
            1 -> "检查 DeepSeek"
            2 -> "同步中文音色"
            3 -> "检查 audio.cpp Hub"
            4 -> "检查 " + draft.llmName
            5 -> "连接 Fish Audio"
            else -> "保存配置"
        }

    fun save(test: Int = 0, afterSave: () -> Unit = {}) =
        run(saveLabel(test)) {
            val initial = draft
            val clean = initial.copy(moss = initial.moss.trim(), llm = initial.llm.trim(),
                fish = initial.fish.copy(key = initial.fish.key.trim()))
            val selectNarrator = test == 0 && clean.usesFish && clean.fish.key.isNotBlank() &&
                clean.fish.voice.isBlank() && clean.narratorRef.isEmpty() && !clean.importsSamples
            val config = if (test == 5 || selectNarrator) {
                require(clean.usesFish)
                clean.validateApiSecrets()
                clean.copy(fish = app.api.fish.connect(clean.fish, clean.importsSamples))
            } else clean
            val ready =
                if (test == 3)
                    io {
                        config.hub.validate()
                        AudioCppHub(config.hub.address)
                            .ready(config.hub.instance, config.hub.modelId)
                    }
                else null
            io {
                app.vault.save(config)
                db.autoMp3.clearIfDisabled()
            }
            options = config
            setupNeeds = null
            db.changed()
            if (draft == initial) draft = config
            when (test) {
                4 -> say(io { ChatCompatibility.probe(config) })
                5 -> say(if (config.importsSamples) "Fish Audio 已连接"
                    else "Fish Audio 已连接 · 旁白 " + (config.shelfNarrator(VoiceShelf(app)) ?: config.fish.narrator()).fishLabel())
                1 -> say(io { app.api.balance(config.llm) })
                2 -> {
                    val count = io {
                        val voices = config.provider.voices(app.api, config)
                        db.saveVoices(voices)
                        voices.size
                    }
                    say("已同步 $count 个中文音色")
                }
                3 ->
                    say(
                        "已保存 · ${config.hub.model.label} 就绪 · " +
                            ready!!.name.ifBlank { ready.id } +
                            " " +
                            ready.backend
                    )
                else -> say(if (config.usesHub) "AudioCppHub 设置已保存" else "设置已保存，密钥已加密")
            }
            afterSave()
        }

    internal fun prepare(
        chapters: List<Chapter>,
        mode: Int = 2,
        listen: Boolean = false,
        only: Int = 0,
        expand: Boolean = true,
        page: PageListenPlan? = null,
        edit: CueRevision? = null,
    ) {
        if (working) {
            say("已有任务运行，请先暂停或等待完成")
            return
        }
        val textOnly = mode == DIRECT_TEXT
        if (textOnly && (only != 0 || chapters.any { it.listeningLanguage.enabled })) {
            say("原文直读不调用文字模型，请先把配音语言设为原文")
            return
        }
        planned =
            if (mode == 1) production.copy(voice = "", ahead = 0)
            else if (textOnly) production.directText(options)
            else production.forPlayback(options)
        val selected =
            if (mode == 2 && expand && only == 0)
                planned.expand(chapters, data.chapters.automaticScope(data.skipExtras))
            else chapters
        val target =
            if (only != 0 || page != null) listOf(chapters.single())
            else if (mode == 1)
                chapters.filter {
                    it.marked == 0 ||
                        it.marked < it.total ||
                        it.listeningLanguage.enabled && !it.done
                }
            else selected.filter { !it.done }
        if (target.isEmpty()) {
            say("已全部完成")
            return
        }
        val language = target.first().listeningLanguage
        if (mode == REVIEWED_AUDIO && target.any { !it.scripted }) {
            say("还有未完成的台本，请先分析")
            return
        }
        if (target.any { it.languageConflict }) {
            say("第 ${target.first { it.languageConflict }.no} 章已有其他语言的音频，请先在台本页清除该章音频")
            return
        }
        if (language.split && planned.solo) {
            say("分开配音需要在设置的制作模式中选择多角色")
            return
        }
        if (mode != 1)
            try {
                options.checkRoleLanguages(language, if (planned.solo || target.first().book != data.book?.id) emptyMap() else data.readers)
            } catch (e: Exception) {
                say(e.userMessage())
                return
            }
        if (mode != 1 && target.any { it.ready > 0 && !it.sameEngine(options) }) {
            say("已有其他模型的音频，请切回原模型或在台本页清除本章音频")
            return
        }
        val needsText =
            mode != REVIEWED_AUDIO &&
                (mode == 1 && language.enabled ||
                    (!planned.solo || language.enabled) && target.any { !it.scripted })
        val needsSolo = mode != 1 && planned.solo && planned.voice == "@hub"
        if (
            needsText && !options.llmReady ||
                mode != 1 && !options.speechReady ||
                needsSolo && !options.externalVoice
        ) {
            setupNeeds = SetupNeeds(needsText, mode != 1, needsSolo)
            go(Screen.Settings)
            return
        }
        action = mode
        onlyCue = only
        follow = listen && (mode == 2 || textOnly)
        pagePlan = page
        revision = edit
        confirm = target
    }

    internal fun deferProduction() {
        val tasks = confirm
        val mode = action
        if (tasks.isEmpty() || working || onlyCue != 0 || pagePlan != null) return
        confirm = emptyList()
        run("追加待办") {
            io { db.enqueue(tasks.map { it.id }, mode, start = false) }
            showJobs = true
        }
    }

    internal fun configureTranslation() {
        setupNeeds = SetupNeeds(script = true, speech = true, solo = false)
        go(Screen.Settings)
    }

    fun start() {
        val tasks = confirm
        confirm = emptyList()
        val edit = revision
        revision = null
        val page = pagePlan
        pagePlan = null
        if (tasks.isEmpty() || working) return
        val serviceRoute = options.productionRoute()
        run("准备队列") {
            if (onlyCue > 0 && app.listening.value?.ch?.id == tasks.first().id) app.deck?.close()
            app.active.value =
                Progress(
                    tasks.first().id,
                    tasks.first().title,
                    "准备队列",
                    pageFirst = page?.first ?: 0,
                    sampleEnd = page?.sampleEnd ?: 0,
                    queueMode = action,
                    onlyCue = onlyCue,
                )
            var queued = false
            try {
                io {
                    if (page == null) db.enqueue(tasks.map { it.id }, action, onlyCue)
                    else db.beginPage(page.chapter.id)
                }
                queued = true
                val intent =
                    Intent(app, GenerateService::class.java)
                        .putExtra("route", serviceRoute)
                        .putExtra("mode", action)
                        .putExtra("stream", follow)
                        .putExtra("only", onlyCue)
                        .putExtra("voice", planned.voice)
                        .putExtra("cap", planned.cap)
                if (edit != null) intent.putExtra("edit", edit.bundle())
                if (page != null)
                    intent
                        .setAction("page")
                        .putExtra("ch", page.chapter.id)
                        .putExtra("line", page.first)
                        .putExtra("sampleEnd", page.sampleEnd)
                ContextCompat.startForegroundService(app, intent)
            } catch (e: Exception) {
                app.active.value = null
                if (queued)
                    io {
                        if (page != null) db.endPage(page.chapter.id)
                        else db.pauseAll("无法启动任务，请回到前台重试")
                    }
                throw e
            }
            if (page != null) playPage(page, true, planned.textOnly)
            else if (follow) {
                app.startService(
                    Intent(app, ListenService::class.java)
                        .setAction("follow")
                        .putExtra("ch", tasks.first().id)
                        .putExtra("textOnly", planned.textOnly)
                )
                go(Screen.Play)
            }
        }
    }

    internal fun startRetakes(plan: RetakePlan) {
        if (working) return say("请先暂停当前任务")
        if (app.listening.value?.book?.id == plan.book) app.deck?.close()
        app.retakes.set(plan)
        app.active.value = plan.progress()
        try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, GenerateService::class.java)
                    .setAction("retakes")
                    .putExtra("route", options.productionRoute())
                    .putExtra("cap", production.cap),
            )
        } catch (e: Exception) {
            app.retakes.set(null)
            app.active.value = null
            say(e.userMessage())
        }
    }

    internal fun startRevoice(plan: RevoicePlan) {
        if (working) {
            say("请先暂停当前任务")
            return
        }
        if (app.listening.value?.book?.id == plan.book) app.deck?.close()
        app.active.value = plan.progress()
        try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, GenerateService::class.java)
                    .setAction("revoice")
                    .putExtra("route", options.productionRoute())
                    .putExtra("book", plan.book)
                    .putExtra("role", plan.role)
                    .putExtra("signature", plan.signature)
                    .putExtra("cap", production.cap),
            )
        } catch (e: Exception) {
            app.active.value = null
            say(e.userMessage())
        }
    }

    fun pause() {
        if (app.active.value?.automatic == true) {
            app.deck?.holdBuffer()
            return
        }
        app.startService(Intent(app, GenerateService::class.java).setAction("pause"))
    }

    fun change(book: Long, op: () -> Unit, after: () -> Unit = {}) {
        if (working) {
            say("请暂停合成后再修改")
            return
        }
        if (app.listening.value?.book?.id == book) app.deck?.close()
        run("保存修改") {
            io {
                op()
                db.prune()
            }
            textRevision++
            busy = ""
            after()
        }
    }
}
