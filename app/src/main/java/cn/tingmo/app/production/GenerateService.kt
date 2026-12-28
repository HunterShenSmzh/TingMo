package cn.tingmo.app

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*

class GenerateService : Service() {
    private val app
        get() = application as TingMo

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nm by lazy { getSystemService(NotificationManager::class.java) }
    private var work: Job? = null
    private var runtime: ProductionRuntime? = null
    private var seen = 0L
    private var last = Progress(0, "听墨", "正在准备")
    private var waiting: String? = null

    private fun publish(force: Boolean = false) {
        val shown = waiting?.let { last.copy(step = it) } ?: last
        app.active.value = shown
        val now = SystemClock.elapsedRealtime()
        if (force || now - seen > 900 || "秒后重试" in shown.label) {
            seen = now
            nm.notify(38, notification(shown))
        }
    }

    override fun onBind(intent: Intent?) = null

    private fun notification(p: Progress): Notification {
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
        val pause =
            PendingIntent.getService(
                this,
                1,
                Intent(this, GenerateService::class.java).setAction("pause"),
                PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat.Builder(this, "studio")
            .setSmallIcon(R.drawable.ic_wave)
            .setContentTitle(p.name)
            .setContentText(p.label)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(p.total, p.done, p.total == 0)
            .addAction(android.R.drawable.ic_media_pause, "暂停全部", pause)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "pause") {
            app.productionLog.record("收到暂停操作")
            work?.cancel()
            if (work == null) stopSelf()
            return START_NOT_STICKY
        }
        nm.createNotificationChannel(
            NotificationChannel("studio", "有声书制作", NotificationManager.IMPORTANCE_LOW)
        )
        ServiceCompat.startForeground(
            this,
            38,
            notification(Progress(0, "听墨", "正在准备")),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        if (work?.isCompleted == false) return START_NOT_STICKY
        val owner = app
        last = Progress(0, "听墨", "正在准备")
        waiting = null
        val log = owner.productionLog
        val session = ProductionRuntime(this, log) { status ->
            synchronized(this) {
                waiting = status
                publish(force = true)
            }
        }
        runtime = session
        val selected = intent?.action == "retakes"
        val redub = selected || intent?.action == "revoice"
        val only = intent?.getIntExtra("only", 0) ?: 0
        val page = intent?.takeIf { it.action == "page" }?.getLongExtra("ch", 0) ?: 0L
        val first = if (page > 0) intent?.getIntExtra("line", 0) ?: 0 else 0
        val sampleEnd = if (page > 0) intent?.getIntExtra("sampleEnd", 0) ?: 0 else 0
        // Enter try before a rapid pause can cancel the job, then dispatch IO off main.
        work =
            scope.launch(session.network, start = CoroutineStart.UNDISPATCHED) {
                var current: Chapter? = null
                try {
                    session.start()
                    yield()
                    owner.startup.await()
                    val studio = Studio(owner.db, owner.api)
                    val settings =
                        owner.vault
                            .activeOptions()
                            .copy(
                                singleVoice = intent?.getStringExtra("voice").orEmpty(),
                                textOnly = intent?.getIntExtra("mode", 2) == DIRECT_TEXT,
                                allowance = Allowance(intent?.getDoubleExtra("cap", 0.0) ?: 0.0),
                            )
                    val cfg =
                        if (intent?.getBooleanExtra("stream", false) == true)
                            settings.copy(streaming = true)
                        else settings
                    intent?.getStringExtra("route")?.let { route ->
                        check(route == cfg.productionRoute()) { "制作服务或模型已更改，请重新确认" }
                    }
                    fun progress(p: Progress) {
                        synchronized(this@GenerateService) {
                            last =
                                if (page > 0) p.copy(pageFirst = first, sampleEnd = sampleEnd)
                                else p.copy(queueMode = current?.queue ?: 0, onlyCue = only)
                            publish()
                        }
                    }
                    if (selected) {
                        val plan = checkNotNull(owner.retakes.getAndSet(null)) { "重配选择已失效，请重新选择" }
                        studio.retake(plan, cfg, ::progress)
                        owner.notice.value = "已更新 ${plan.chosen.size} 句，可在台本中对比上版"
                        return@launch
                    }
                    if (redub) {
                        val request = checkNotNull(intent)
                        val role = request.getStringExtra("role").orEmpty()
                        studio.revoice(
                            request.getLongExtra("book", 0),
                            role,
                            request.getStringExtra("signature").orEmpty(),
                            cfg,
                            ::progress,
                        )
                        owner.notice.value = "已替换「$role」的旧音频"
                        return@launch
                    }
                    if (page > 0) {
                        val chapter = owner.db.chapter(page) ?: error("章节不存在")
                        check(chapter.queue == 2 && first > 0) { "本页制作已取消" }
                        studio.produce(
                            chapter,
                            cfg,
                            fromCue = first,
                            throughCue = sampleEnd,
                            report = ::progress,
                        )
                        owner.db.endPage(page)
                        owner.notice.value = if (sampleEnd > 0) "样片已就绪，正式制作会沿用录音" else "本页至章末的配音已就绪"
                        return@launch
                    }
                    val skipped =
                        owner.db.processQueue { ch ->
                            current = ch
                            log.record("开始第 ${ch.no} 章")
                            val edit =
                                intent?.getBundleExtra("edit")?.let { args ->
                                    CueRevision.read(
                                        owner.db.lines(ch.id).single { it.id == only },
                                        args,
                                    )
                                }
                            studio.produce(
                                ch,
                                cfg,
                                only,
                                revision = edit,
                                report = ::progress,
                            )
                            log.record("完成第 ${ch.no} 章")
                        }
                    current = null
                    log.record(if (skipped == 0) "队列制作完成" else "队列结束 · $skipped 章待重试")
                    if (isActive)
                        owner.notice.value =
                            if (skipped > 0) "有 $skipped 章分析失败，已保留进度，可在制作队列中重试"
                            else if (intent?.getIntExtra("mode", 2) == 1) "分析完成，可在「制作有声书」中校对，尚未启动配音"
                            else "制作完成，已保存到本机"
                } catch (e: CancellationException) {
                    log.record("任务暂停 · 保留进度")
                    when {
                        selected -> owner.notice.value = "重配已暂停，可在「制作有声书」中核对剩余录音"
                        redub -> owner.notice.value = "重配已暂停，可在角色卡片继续"
                        page > 0 ->
                            owner.db.endPage(
                                page,
                                if (sampleEnd > 0) "试配已暂停，可重新选择样片" else "制作已暂停，可从阅读页继续",
                            )
                        else -> owner.db.pauseAll()
                    }
                } catch (e: Exception) {
                    log.record("制作暂停 · " + e.productionReason())
                    owner.notice.value = if (redub) "重配中断 · " + e.userMessage() else e.userMessage()
                    if (page > 0) owner.db.endPage(page, e.userMessage())
                    else if (!redub) {
                        current?.let { owner.db.finish(it.id, e.userMessage()) }
                        owner.db.pauseAll("队列暂停，请处理上一个错误后继续")
                    }
                } finally {
                    if (selected) owner.retakes.set(null)
                    if (redub || only > 0) runCatching { owner.db.prune() }
                    withContext(NonCancellable + Dispatchers.Main) {
                        owner.active.value = null
                        session.close()
                        runtime = null
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        app.productionLog.record("系统限制前台服务时长")
        work?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        runtime?.close()
        super.onDestroy()
    }
}

// Only bad chapter data may be skipped. Connectivity, credentials, budget and storage
// failures affect the whole run and must reach the service's normal pause handler.
internal suspend fun Library.processQueue(produce: suspend (Chapter) -> Unit): Int {
    var skipped = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val chapter = pending() ?: return skipped
        val problem =
            try {
                produce(chapter)
                ""
            } catch (error: Exception) {
                if (
                    chapter.queue != 1 ||
                        (error !is MarkError &&
                            error !is org.json.JSONException &&
                            error !is ChapterInputError &&
                            !(error is ServiceError && error.code == 413))
                )
                    throw error
                currentCoroutineContext().ensureActive()
                skipped++
                error.userMessage().ifBlank { "本章分析未完成" }
            }
        finish(chapter.id, problem)
    }
}

fun Exception.userMessage() =
    when (this) {
        is org.json.JSONException -> "服务返回的数据格式不符"
        is android.database.sqlite.SQLiteFullException -> "存储已满，请清理空间"
        is java.security.GeneralSecurityException -> "无法读取设备安全密钥，请重新填写 API Key"
        is SecurityException -> "无法读取文件或启动服务，请检查授权"
        else -> message?.take(180) ?: "操作失败，请重试"
    }
