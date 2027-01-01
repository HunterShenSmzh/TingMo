package cn.tingmo.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

internal enum class BackgroundTask(val label: String) {
    PREFETCH("自动合成"),
    SOUND("音效编排"),
}

// Media3 only owns playback. Before the first clip, at a chapter boundary, and after
// the manual queue finishes, an independent model call may still be in flight.
internal class BackgroundProduction(private val app: TingMo) {
    private val tasks = MutableStateFlow<Map<Job, BackgroundTask>>(emptyMap())

    suspend fun <T> run(
        kind: BackgroundTask,
        status: (String?) -> Unit,
        block: suspend () -> T,
    ): T = withContext(Dispatchers.Main.immediate) {
        val task = coroutineContext.job
        val log = app.productionLog
        val session = ProductionRuntime(app, log, kind.label, status)
        val first = tasks.value.isEmpty()
        tasks.value += task to kind
        try {
            if (first) {
                try {
                    ContextCompat.startForegroundService(
                        app, Intent(app, BackgroundProductionService::class.java)
                    )
                } catch (_: IllegalStateException) {
                    // A later prefetch can start while only the media service is in the foreground.
                    log.record("系统限制启动后台制作服务，保留当前任务的网络监测")
                }
            }
            session.start()
            withContext(Dispatchers.IO + session.network) { block() }
        } finally {
            session.close()
            tasks.value -= task
        }
    }

    suspend fun awaitIdle() {
        tasks.first { it.isEmpty() }
    }

    fun pause() {
        val running = tasks.value
        if (BackgroundTask.PREFETCH in running.values) app.deck?.holdBuffer()
        running.keys.forEach { it.cancel() }
    }
}

// Keep this notification separate from GenerateService: pausing a manual queue must
// never cancel a player request, and completing a mix must not stop a manual queue.
class BackgroundProductionService : Service() {
    private val app get() = application as TingMo
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "pause") {
            app.backgroundProduction.pause()
            stopWhenIdle(startId)
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("studio", "有声书制作", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val pause = PendingIntent.getService(
            this, 0, Intent(this, javaClass).setAction("pause"), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, "studio")
            .setSmallIcon(R.drawable.ic_wave)
            .setContentTitle("听墨 · 后台制作")
            .setContentText("正在自动合成或编排音效")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(android.R.drawable.ic_media_pause, "暂停后台制作", pause)
            .build()
        try {
            ServiceCompat.startForeground(
                this, 39, notification,
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            )
        } catch (_: IllegalStateException) {
            app.productionLog.record("系统限制后台制作，请检查后台活动权限")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        stopWhenIdle(startId)
        return START_NOT_STICKY
    }

    private fun stopWhenIdle(startId: Int) {
        watch?.cancel()
        watch = scope.launch {
            app.backgroundProduction.awaitIdle()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        app.productionLog.record("系统限制后台制作时长")
        app.backgroundProduction.pause()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
