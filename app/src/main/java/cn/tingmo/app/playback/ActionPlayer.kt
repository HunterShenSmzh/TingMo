package cn.tingmo.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import java.io.File

internal interface ActionClip : AutoCloseable {
    fun volume(level: Float)
}

/** All decoder work stays off the narration/UI thread. Only the next known hit is preloaded. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ActionOutput(private val context: Context) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("TingMo-effects")
    private val handler by lazy { thread.start(); Handler(thread.looper) }
    private var next: Prepared? = null
    private var requested: File? = null

    private inner class Prepared(val file: File) {
        var done: (() -> Unit)? = null
        val player = ExoPlayer.Builder(context)
            .setLooper(thread.looper)
            .setAudioAttributes(AudioAttributes.DEFAULT, false)
            .setUsePlatformDiagnostics(false)
            .build()

        fun release() {
            done = null
            runCatching { player.release() }
        }

        fun prepare(): Prepared {
            try {
                player.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) = finish()
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) finish()
                    }
                })
                player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                player.prepare()
                return this
            } catch (e: Exception) {
                release()
                throw e
            }
        }

        private fun finish() {
            if (next === this) {
                next = null
                release()
            } else done?.let { callback -> main.post { callback() } }
        }
    }

    fun warm(file: File?) {
        if (requested === file) return
        requested = file
        handler.post {
            next?.release()
            next = file?.let { runCatching { Prepared(it).prepare() }.getOrNull() }
        }
    }

    fun play(file: File, level: Float, finished: () -> Unit): ActionClip {
        if (requested === file) requested = null
        var active: Prepared? = null
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        handler.post {
            if (closed.get()) return@post
            try {
                val ready = next?.takeIf { it.file === file }?.also { next = null }
                    ?: Prepared(file).prepare()
                active = ready
                ready.done = finished
                ready.player.volume = level
                if (!closed.get()) ready.player.play()
            } catch (_: Exception) {
                main.post { finished() }
            }
        }
        return object : ActionClip {
            private var gain = level
            override fun volume(level: Float) {
                if (gain == level) return
                gain = level
                handler.post { runCatching { active?.player?.volume = level } }
            }
            override fun close() {
                closed.set(true)
                handler.post { active?.release(); active = null }
            }
        }
    }

    override fun close() {
        if (thread.isAlive) handler.post {
            next?.release()
            next = null
            thread.quitSafely()
        }
    }
}

/** Cached queues may grow or be rebuilt while the same line is playing. */
internal data class ActionPoint(val chapter: Long?, val line: Int, val step: Int)

/** A missed sound is discarded, never queued behind narration or retried on a volume event. */
internal class ActionPlayer(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val changed: () -> Unit = {},
    private val open: (File, Float, () -> Unit) -> ActionClip,
) {
    private var consumed: ActionPoint? = null
    private var lastStart: Long? = null
    private var active: ActionClip? = null
    private var ticket: Any? = null
    private var depth = 1f
    val playing: Boolean
        get() = active != null

    fun adjust(level: Float) {
        if (level <= 0f || !level.isFinite()) stop()
        else runCatching { active?.volume((level * depth).coerceIn(0f, 1f)) }.onFailure { stop() }
    }

    fun play(point: ActionPoint, file: File?, level: Float, scale: Float = 1f, manual: Boolean = false) {
        depth = scale
        val gain = if (level.isFinite()) (level * scale).coerceIn(0f, 1f) else 0f
        try {
            if (point == consumed) {
                if (file == null || gain == 0f) stop() else active?.volume(gain)
                return
            }
            stop()
            consumed = point
            if (file == null || gain == 0f) return
            val time = nowMs()
            // An editor can deliberately place two separate cues close together.
            lastStart?.let { if (!manual && time - it < 1_500L) return }
            lastStart = time
            val current = Any()
            ticket = current
            val next = open(file, gain) { if (ticket === current) stop() }
            if (ticket === current) active = next else next.close()
        } catch (_: Exception) {
            // Optional downloads may disappear or fail to decode during playback.
            stop()
        }
    }

    /** A deliberate seek starts a new pass, even if the last event is still the nearest one. */
    fun reset() {
        stop()
        consumed = null
        lastStart = null
    }

    /** Keep the consumed point through pauses, focus loss and volume changes. */
    fun stop() {
        ticket = null
        val old = active
        active = null
        runCatching { old?.close() }
        if (old != null) changed()
    }
}
