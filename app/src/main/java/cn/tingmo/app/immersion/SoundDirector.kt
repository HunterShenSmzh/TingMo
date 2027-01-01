package cn.tingmo.app

import android.content.Context
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal val Options.soundModelLabel: String
    get() {
        val selected = when (textApi) {
            TextApi.DEEPSEEK -> if (model == FLASH) "Flash" else "V4 Pro"
            TextApi.MIMO -> mimo.modelLabel
            else -> chat.model
        }
        return listOf(llmName, selected).filter { it.isNotBlank() }.joinToString(" · ")
    }

/** Only production or an explicit request may contact the configured language model. */
internal class SoundDirector(
    private val context: Context,
    private val catalog: Immersion,
    private val scope: CoroutineScope,
    private val complete: suspend (TingMo, Long, JSONObject, Options) -> String =
        { app, book, request, cfg -> app.api.complete(request, cfg) { charge ->
            val label = charge.meter.model.take(144) + " · AI 音效编排"
            app.db.spend(book, charge.copy(meter = charge.meter.copy(model = label)))
        } },
) {
    private val queue = Mutex()
    private val plans = ChapterSoundPlans(context.noBackupFilesDir)
    private val edits = Mutex()
    private val pending = ConcurrentHashMap.newKeySet<Long>()
    private val states = MutableStateFlow<Map<Long, String>>(emptyMap())
    val status = states.asStateFlow()
    private val version = MutableStateFlow(0)
    val revision = version.asStateFlow()

    private fun state(id: Long, message: String) {
        states.update {
            if (it[id] == message) it
            else (it - id).entries.toList().takeLast(48).associate { entry -> entry.toPair() } + (id to message)
        }
    }

    @Synchronized
    private fun begin(id: Long): Boolean {
        if (!pending.add(id)) return false
        state(id, "编排中")
        return true
    }

    // A listener observing a completed match may immediately ask for an AI arrangement.
    @Synchronized
    private fun finish(id: Long, message: String) {
        pending.remove(id)
        state(id, message)
    }

    private fun library() = DirectorLibrary(catalog.music, catalog.effects, catalog.installedScenes(), catalog.personal)
    fun currentLines(ch: Chapter) = (context as TingMo).db.lines(ch.id)

    // Count saved requests, never playback/seek events. Replacing a chapter replaces its votes.
    suspend fun gapCounts(): List<Pair<SoundGap, Int>> = withContext(Dispatchers.IO) {
        val db = (context as TingMo).db
        val lib = library()
        val counts = mutableMapOf<SoundGap, Int>()
        for (id in plans.modelChapters()) {
            ensureActive()
            val chapter = db.chapter(id)?.takeIf { it.scripted } ?: continue
            val lines = db.lines(id)
            if (lines.size != chapter.total) continue
            val plan = plans.read(chapter, lines, PlanSource.MODEL, lib) ?: continue
            for (gap in plan.gaps) counts[gap] = counts.getOrDefault(gap, 0) + 1
        }
        counts.toList().sortedWith(compareByDescending<Pair<SoundGap, Int>> { it.second }
            .thenBy { it.first.name })
    }
    private fun read(ch: Chapter, lines: List<Cue>, source: PlanSource, lib: DirectorLibrary) =
        plans.read(ch, lines, source, lib)

    fun hasEdits(ch: Chapter, lines: List<Cue>) =
        read(ch, lines, PlanSource.MANUAL, library()) != null

    fun cached(ch: Chapter, lines: List<Cue>, includeModel: Boolean = true) =
        cachedSource(ch, lines, includeModel)?.second

    fun cachedSource(ch: Chapter, lines: List<Cue>, includeModel: Boolean = true) =
        findPlan(ch, lines, includeModel)?.also { (source, _) ->
            if (ch.id !in pending) state(ch.id, source.label)
        }

    private fun findPlan(ch: Chapter, lines: List<Cue>, includeModel: Boolean): Pair<PlanSource, DirectorPlan>? {
        if (lines.isEmpty()) return null
        val lib by lazy(LazyThreadSafetyMode.NONE) { library() }
        for (source in PlanSource.entries) {
            if (source == PlanSource.MODEL && !includeModel) continue
            if (!plans.available(ch.id, source)) continue
            val result = read(ch, lines, source, lib) ?: continue
            // A manually chosen recording is always literal, including the original generic takes.
            return source to if (source == PlanSource.MANUAL) result else resolveVoices(ch, lines, result)
        }
        return null
    }

    fun reactionCast(book: Long) = (context as? TingMo)?.db?.reactionCast(book) ?: ReactionCast.Empty

    private fun resolveVoices(ch: Chapter, lines: List<Cue>, plan: DirectorPlan) =
        reactionCast(ch.book).resolve(plan, lines, catalog.effects)

    // Rendering neighbouring pages must not announce a different arrangement to the player.
    fun editable(ch: Chapter, lines: List<Cue>, includeModel: Boolean = true) =
        findPlan(ch, lines, includeModel)?.second ?: resolveVoices(ch, lines, catalog.localPlan(lines))

    private fun checkCurrent(ch: Chapter, lines: List<Cue>) {
        val db = (context as TingMo).db
        val now = db.chapter(ch.id)
        val current = db.lines(ch.id)
        check(now?.book == ch.book && now.scripted && now.total == lines.size &&
            current.size == lines.size && lines.indices.all {
                lines[it].id == current[it].id && lines[it].text == current[it].text
            }) { "台本已变更，请重新打开本章" }
    }

    suspend fun saveEdits(ch: Chapter, lines: List<Cue>, plan: DirectorPlan) = withContext(Dispatchers.IO) {
        edits.withLock {
            checkCurrent(ch, lines)
            val lib = library()
            val source = PlanSource.MANUAL
            // A missing reference from a restored chapter must not block fixing the others.
            val retained = read(ch, lines, source, lib)?.events.orEmpty().toSet()
            plans.write(ch.id, source, plans.key(ch, lines, lib, source), plan.validated(lines, lib, retained))
            state(ch.id, source.label)
            version.update { it + 1 }
        }
    }

    suspend fun discardEdits(ch: Chapter, lines: List<Cue>) = withContext(Dispatchers.IO) {
        edits.withLock {
            checkCurrent(ch, lines)
            if (hasEdits(ch, lines)) plans.discardManual(ch.id)
            state(ch.id, "")
            cached(ch, lines, catalog.settings.value.directed)
            version.update { it + 1 }
        }
    }

    // A saved local match must not block a later AI arrangement. An explicit manual edit always wins.
    fun needsPlan(ch: Chapter, lines: List<Cue>, ai: Boolean): Boolean {
        if (ch.id in pending || !ch.scripted || lines.size != ch.total || ch.queue == DIRECT_TEXT)
            return false
        val lib = library()
        if (!lib.usable(catalog.settings.value) || read(ch, lines, PlanSource.MANUAL, lib) != null ||
            read(ch, lines, PlanSource.MODEL, lib) != null) return false
        return ai || (read(ch, lines, PlanSource.LOCAL, lib) == null &&
            lines.none { it.scene.isNotEmpty() || it.score.isNotEmpty() || it.hints.keepScore || it.hints.keepScene })
    }

    fun matchLocally(ch: Chapter) {
        val app = context as? TingMo ?: return
        if (!begin(ch.id)) return
        scope.launch {
            var result = ""
            try {
                val lines = app.db.lines(ch.id)
                val lib = library()
                val plan = catalog.localPlan(lines)
                result = edits.withLock {
                    checkCurrent(ch, lines)
                    if (hasEdits(ch, lines)) return@withLock PlanSource.MANUAL.label
                    val source = PlanSource.LOCAL
                    plans.write(ch.id, source, plans.key(ch, lines, lib, source), plan.validated(lines, lib))
                    version.update { it + 1 }
                    source.label
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                result = "本地匹配失败"
            } finally {
                finish(ch.id, result)
            }
        }
    }

    fun arrange(ch: Chapter, options: Options? = null) {
        val app = context as? TingMo ?: return
        if (!catalog.settings.value.arrange || options?.textOnly == true ||
            ch.queue == DIRECT_TEXT || !begin(ch.id)) return
        scope.launch {
            var result = ""
            try {
                result = queue.withLock {
                    catalog.status.first { packs -> packs.values.none { it.busy } }
                    val settings = catalog.settings.value
                    if (!settings.arrange) return@withLock ""
                    val library = library()
                    if (!library.usable(settings)) return@withLock "请先启用自动音轨"
                    val current = app.db.chapter(ch.id)
                    if (current == null || current.book != ch.book || !current.scripted ||
                        current.queue == DIRECT_TEXT) return@withLock "台本未完成"
                    val lines = app.db.lines(ch.id)
                    if (lines.size != current.total) return@withLock "台本未完成"
                    if (hasEdits(current, lines)) return@withLock PlanSource.MANUAL.label
                    val source = PlanSource.MODEL
                    val key = plans.key(ch, lines, library, source)
                    if (read(ch, lines, source, library) != null) return@withLock source.label
                    val cfg = options ?: app.vault.activeOptions()
                    if (!cfg.llmReady || cfg.textOnly)
                        return@withLock "请先配置${cfg.llmName}"
                    val rules = app.db.filters(ch.book)
                    val clean = lines.map { it.copy(text = rules.clean(it.text, ANALYSIS)) }
                    val prompt = context.assets.open("sound-director.txt").bufferedReader().use { it.readText() }
                    val memory = app.db.soundMemory(current, clean, plans, library)
                    val palette = library.prepare(clean, memory)
                    val request = palette.request(cfg, prompt, clean)
                    if (!catalog.settings.value.arrange) return@withLock ""
                    app.backgroundProduction.run(BackgroundTask.SOUND, { status ->
                        state(ch.id, status ?: "编排中")
                    }) {
                        val response = complete(app, ch.book, request, cfg)
                        val plan = palette.parse(response, clean)
                        checkCurrent(ch, lines)
                        plans.write(ch.id, source, key, plan)
                        version.update { it + 1 }
                    }
                    if (hasEdits(ch, lines)) PlanSource.MANUAL.label else source.label
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.productionLog.record("音效编排中断 · " + e.productionReason())
                result = "编排失败，使用本地匹配"
            } finally {
                finish(ch.id, result)
            }
        }
    }
}
