package cn.tingmo.app

import android.content.Context
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Pending work survives process death. Only chapters completed while opted in enter this queue. */
internal class AutoMp3(private val db: Library) {
    private val context = db.sampleContext
    private val prefs = context.getSharedPreferences("options", Context.MODE_PRIVATE)
    val enabled get() = prefs.getBoolean("autoMp3", false)
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val exclusive = Mutex()
    private val foregroundCount = AtomicInteger()
    private val loadingChapters = ConcurrentHashMap<Any, Long>()
    private val editingChapters = ConcurrentHashMap<Any, Long>()
    // These sets track job IDs. A new take in the same chapter creates a fresh job.
    private val failed = mutableSetOf<Long>()
    private val retained = mutableSetOf<Long>()

    fun wake() {
        if (enabled) requests.trySend(Unit)
    }

    // Register before reading the playlist or retake snapshot. Encoding itself runs unlocked.
    private fun hold(map: ConcurrentHashMap<Any, Long>, ch: Long): Closeable {
        val token = Any()
        synchronized(db.recordingLock) { map[token] = ch }
        return Closeable {
            map.remove(token)
            wake()
        }
    }

    fun loading(ch: Long) = hold(loadingChapters, ch)
    fun editing(ch: Long) = hold(editingChapters, ch)
    private fun playing(ch: Long) = loadingChapters.containsValue(ch) ||
        (context as? TingMo)?.listening?.value?.ch?.id == ch

    // Exports, restores, manual conversions and settings changes take priority over the encoder.
    suspend fun <T> foreground(block: suspend () -> T): T {
        foregroundCount.incrementAndGet()
        try {
            return exclusive.withLock { block() }
        } finally {
            foregroundCount.decrementAndGet()
            wake()
        }
    }

    fun clearIfDisabled() {
        if (!enabled) db.writableDatabase.delete("auto_mp3", null, null)
    }

    suspend fun run() {
        try {
            context.cacheDir.listFiles()?.filter {
                it.name.startsWith("auto-mp3-") && it.extension == "part"
            }?.forEach { it.delete() }
            clearIfDisabled()
        } catch (_: Exception) {
            warn()
        }
        wake()
        for (signal in requests) {
            try {
                drain()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                warn()
            }
        }
    }

    private fun warn() {
        (context as? TingMo)?.notice?.value = "自动压缩未完成，已保留原录音，可在统计页重试"
    }

    suspend fun drain() = exclusive.withLock {
        if (!enabled || foregroundCount.get() > 0) return@withLock
        val jobs = db.query(
            """SELECT a.id,a.ch FROM auto_mp3 a JOIN chapters c ON c.id=a.ch
               WHERE c.queue=0 AND c.total>0 AND c.ready=c.total ORDER BY a.id"""
        ) { getLong(0) to getLong(1) }
        val active = jobs.mapTo(hashSetOf()) { it.first }
        failed.retainAll(active)
        retained.retainAll(active)
        for ((id, ch) in jobs) {
            if (foregroundCount.get() > 0 || !enabled) break
            if (id in failed || editingChapters.containsValue(ch)) continue
            if (id in retained && playing(ch)) continue
            val chapter = db.chapter(ch)?.takeIf { it.done && it.queue == 0 } ?: continue
            fun interrupted() = foregroundCount.get() > 0 || editingChapters.containsValue(ch) || !enabled
            try {
                val result = db.compressChapter(
                    chapter, true, context.cacheDir, ::interrupted, autoJob = id,
                    canSwitch = { !playing(ch) },
                )
                if (result.deferred) retained.add(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // New takes replace the job ID. Do not spin on a corrupt WAV or a full disk.
                if (!interrupted() && db.chapter(ch) == chapter &&
                    db.query("SELECT 1 FROM auto_mp3 WHERE id=?", id) { true }.isNotEmpty()) {
                    failed.add(id)
                    warn()
                }
            }
        }
    }
}
