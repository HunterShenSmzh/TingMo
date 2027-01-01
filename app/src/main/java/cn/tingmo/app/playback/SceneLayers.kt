package cn.tingmo.app

import android.content.Context
import android.net.Uri
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import kotlinx.coroutines.*

internal interface SceneLoop : AutoCloseable {
    val ready: Boolean get() = true
    val remaining: Long get() = Long.MAX_VALUE

    fun volume(level: Float)

    fun play()

    fun pause()
}

/** Only the narration owns focus, transport controls, speed, and the sleep clock. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun localSceneLoop(context: Context, file: File, failed: () -> Unit): SceneLoop {
    val player =
        ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.DEFAULT, false)
            .setUsePlatformDiagnostics(false)
            .build()
    try {
        player.volume = 0f
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.addListener(
            object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) = failed()

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) failed()
                }
            }
        )
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        player.prepare()
    } catch (e: Exception) {
        player.release()
        throw e
    }
    return object : SceneLoop {
        override val ready get() = player.isPlaying
        override val remaining: Long
            get() = if (player.duration > 3000L) player.duration - player.currentPosition else Long.MAX_VALUE

        override fun volume(level: Float) {
            player.volume = level
        }

        override fun play() = player.play()

        override fun pause() = player.pause()

        override fun close() = player.release()
    }
}

/** One decoder per layer. A new scene fades out the old loop before opening another file. */
internal class SceneLayer(
    private val scope: CoroutineScope,
    private val changed: () -> Unit = {},
    private val open: (File, () -> Unit) -> SceneLoop,
) {
    private var loop: SceneLoop? = null
    private var loaded: File? = null
    private var target: File? = null
    private var animation: Job? = null
    private var gain = 0f
    private var factor = 1f
    fun duck(value: Float) {
        if (value == factor) return
        factor = value
        adjust()
    }
    private var fade = 0f
    private var generation = 0L
    val playing: Boolean
        get() = loop != null && loaded == target && gain > 0f

    fun refresh(file: File?) {
        // Re-importing an asset can replace its file at the same path. The catalog holds the
        // same File instance for unaffected packs, which do not need to restart.
        if (loaded !== file || loop == null) clear()
    }

    fun select(file: File?, level: Float) {
        gain = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
        if (file == target) {
            if (file == null && animation?.isActive != true) release() else adjust()
            return
        }
        animation?.cancel()
        target = file
        animation = scope.launch {
            try {
                if (loaded != file && loop != null) {
                    ramp(0f)
                    release()
                }
                if (file != null) {
                    if (loop == null) {
                        loaded = file
                        val ticket = generation
                        val next = open(file) { if (generation == ticket) release() }
                        if (ticket != generation) {
                            next.close()
                            return@launch
                        }
                        loop = next
                    }
                    loop?.play()
                    changed()
                    ramp(1f)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A missing or corrupt optional asset must never stop narration. Keep the
                // failed target so later cues don't repeatedly open the same broken file.
                release()
            }
        }
    }

    private suspend fun ramp(end: Float) {
        val from = fade
        val steps = if (end == 0f) 10 else 20
        for (i in 1..steps) {
            if (loop == null || from == end) return
            delay(40)
            fade = from + (end - from) * i / steps
            adjust()
        }
    }

    private fun adjust() {
        try {
            loop?.volume(gain * fade * factor)
        } catch (_: Exception) {
            release()
        }
    }

    fun pause() {
        animation?.cancel()
        target = null
        fade = 0f
        try {
            loop?.volume(0f)
            loop?.pause()
        } catch (_: Exception) {
            release()
        }
    }

    private fun release() {
        generation++
        val old = loop
        loop = null
        loaded = null
        fade = 0f
        runCatching { old?.close() }
        if (old != null) changed()
    }

    fun clear() {
        animation?.cancel()
        target = null
        release()
    }
}
