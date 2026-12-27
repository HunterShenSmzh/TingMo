package cn.tingmo.app

import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

internal fun Production.forPlayback(options: Options): Production =
    when {
        options.usesCustom && solo ->
            copy(voice = "custom-" + (options.voiceScope + options.custom.solo().encode()).digest())
        options.usesHub && solo -> copy(
            voice = (if (options.hub.modelId == BREEZE_MODEL) "breeze-"
                else "hub-${options.hub.modelId}-") + options.hub.solo().encode().digest()
        )
        else -> this
    }

// A single chapter is leased like a page render, never added to the saved production queue.
internal suspend fun Studio.bufferChapter(
    db: Library,
    target: AutoTarget,
    settings: Options,
    backoff: List<Long> = listOf(3000L, 10000L, 30000L),
    report: (Progress) -> Unit,
) {
    val id = target.chapter.id
    var failure = ""
    db.beginPage(id)
    try {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val chapter = checkNotNull(db.chapter(id))
            if (chapter.done) return
            try {
                produce(chapter, settings, fromCue = target.first, automatic = true, report = report)
                return
            } catch (e: IOException) {
                // Rate limits and gateway errors already use RequestGate's retry policy.
                if (e is ServiceError || attempt == backoff.size) throw e
                val wait = backoff[attempt++]
                report(Progress(id, chapter.title, "网络中断 · ${wait/1000} 秒后重试"))
                delay(wait)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failure = e.userMessage()
        throw e
    } finally {
        db.endPage(id, failure)
    }
}

internal class ListeningBuffer(private val app: TingMo, private val scope: CoroutineScope) {
    private var job: Job? = null
    private var stopping: Job? = null

    suspend fun joinStopped() { stopping?.join() }
    private var cursor: AutoCursor? = null
    private var anchor = 0L
    var suspended = false
        private set

    val running get() = job?.isActive == true
    val completions = MutableStateFlow(0L)

    fun cancel(hold: Boolean = false) {
        suspended = hold
        cursor = null
        anchor = 0
        job?.let { it.cancel(); stopping = it }
        job = null
        app.buffering.value = if (hold) "自动合成已暂停" else ""
    }

    fun follow(book: Long, next: AutoCursor) {
        if (suspended) return
        // Only continued loads can change volumes without first cancelling the buffer.
        // Keep a request already in progress for that volume.
        anchor = book
        if (cursor == next && (running || app.buffering.value.isNotBlank())) return
        cursor = next
        if (running) return
        val db = app.db
        val previous = job ?: stopping
        job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            try {
                app.startup.await()
                val studio = Studio(db, app.api)
                while (isActive) {
                    val point = cursor ?: break
                    val owner = anchor
                    val target = withContext(Dispatchers.IO) {
                        db.bufferTarget(point, app.plans.read(owner))
                    }
                    if (cursor != point) continue
                    if (target == null) break
                    val ch = target.chapter
                    val claim = Progress(ch.id, ch.title, "准备自动合成", automatic = true)
                    if (!app.active.compareAndSet(null, claim)) {
                        app.buffering.value = "等待当前制作任务"
                        app.active.first { it == null }
                        app.buffering.value = ""
                        continue
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            if (db.pending() != null || db.chapter(ch.id)?.queue != 0)
                                error("制作队列正在使用，请稍后继续")
                            val folder = db.file("0".repeat(64)).parentFile!!
                            folder.mkdirs()
                            check(folder.usableSpace > 48L * 1024 * 1024) { "存储空间不足，请清理缓存" }
                            val options = app.vault.read()
                            val production = Production.read(app).forPlayback(options)
                            check(options.speechReady) { "请先配置语音服务" }
                            check(ch.scripted || production.solo || options.llmReady) { "请先配置台本分析服务" }
                            val settings = options.copy(
                                allowance = app.plans.allowance(owner),
                                singleVoice = production.voice,
                                streaming = true,
                            )
                            studio.bufferChapter(db, target, settings) { progress ->
                                app.active.value = progress.copy(
                                    automatic = true, step = "第 ${ch.no} 章 · " + progress.step
                                )
                            }
                        }
                    } finally {
                        app.active.value = null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive) {
                    app.buffering.value = "自动合成暂停 · " + e.userMessage()
                    app.notice.value = app.buffering.value
                }
            }
        }.also { task ->
            task.invokeOnCompletion { completions.update { it + 1 } }
        }
        job?.start()
    }
}
