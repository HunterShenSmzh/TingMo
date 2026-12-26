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
    private var wake: PowerManager.WakeLock? = null
    private var seen = 0L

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
        wake =
            getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tingmo:studio")
                .apply { acquire(60 * 60 * 1000L) }
        val owner = app
        val redub = intent?.action == "revoice"
        val only = intent?.getIntExtra("only", 0) ?: 0
        val page = intent?.takeIf { it.action == "page" }?.getLongExtra("ch", 0) ?: 0L
        val first = if (page > 0) intent?.getIntExtra("line", 0) ?: 0 else 0
        // Enter try before a rapid pause can cancel the job, then dispatch IO off main.
        work =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var current: Chapter? = null
                try {
                    yield()
                    owner.startup.await()
                    val studio = Studio(owner.db, owner.api)
                    val settings =
                        owner.vault
                            .read()
                            .copy(
                                singleVoice = intent?.getStringExtra("voice").orEmpty(),
                                allowance = Allowance(intent?.getDoubleExtra("cap", 0.0) ?: 0.0),
                            )
                    val cfg =
                        if (intent?.getBooleanExtra("stream", false) == true)
                            settings.copy(streaming = true)
                        else settings
                    fun progress(p: Progress) {
                        owner.active.value =
                            if (page > 0) p.copy(pageFirst = first)
                            else p.copy(queueMode = current?.queue ?: 0, onlyCue = only)
                        val now = SystemClock.elapsedRealtime()
                        if (now - seen > 900 || "秒后重试" in p.label) {
                            seen = now
                            nm.notify(38, notification(p))
                        }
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
                        studio.produce(chapter, cfg, fromCue = first, report = ::progress)
                        owner.db.endPage(page)
                        owner.notice.value = "本页至章末的配音已就绪"
                        return@launch
                    }
                    while (isActive) {
                        val ch = owner.db.pending() ?: break
                        current = ch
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
                        owner.db.finish(ch.id)
                        current = null
                    }
                    if (isActive) owner.notice.value = "制作完成，已保存到本机"
                } catch (e: CancellationException) {
                    when {
                        redub -> owner.notice.value = "重配已暂停，可在角色卡片继续"
                        page > 0 -> owner.db.endPage(page, "制作已暂停，可从阅读页继续")
                        else -> owner.db.pauseAll()
                    }
                } catch (e: Exception) {
                    owner.notice.value = if (redub) "重配中断 · " + e.userMessage() else e.userMessage()
                    if (page > 0) owner.db.endPage(page, e.userMessage())
                    else if (!redub) {
                        current?.let { owner.db.finish(it.id, e.userMessage()) }
                        owner.db.pauseAll("队列暂停，请处理上一个错误后继续")
                    }
                } finally {
                    if (redub || only > 0) runCatching { owner.db.prune() }
                    withContext(NonCancellable + Dispatchers.Main) {
                        owner.active.value = null
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        if (wake?.isHeld == true) wake?.release()
                        stopSelf()
                    }
                }
            }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        work?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        if (wake?.isHeld == true) wake?.release()
        super.onDestroy()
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
