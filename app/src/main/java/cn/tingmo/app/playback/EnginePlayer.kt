package cn.tingmo.app

import android.net.Uri
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.*
import androidx.media3.common.*
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class EngineStatus(
    val title: String,
    val index: Int,
    val count: Int,
    val excerpt: String,
    val paused: Boolean = false,
    val loading: Boolean = true,
    val error: String = "",
    val finished: Boolean = false,
    val book: Long = 0,
    val http: Boolean = false,
    val spoken: SpokenSpan? = null,
    val fraction: Float = 0f,
    val step: Int = 0,
    val stepCount: Int = 1,
) {
    val progress: String
        get() = "${index+1} / $count"

    val hasPrevious
        get() = index > 0 || step > 0

    val hasNext
        get() = index + 1 < count || step + 1 < stepCount
}

private data class EnginePlan(
    val title: String,
    val parts: List<EngineChunk>,
    val config: EngineConfig,
    val book: Long,
)

/** Owned by Reader. ExoPlayer and the exposed state are accessed on the main thread only. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class EnginePlayer(private val app: TingMo, private val scope: CoroutineScope) {
    internal var status by mutableStateOf<EngineStatus?>(null)
        private set

    private var job: Job? = null
    private var current: EnginePlan? = null
    private var output: ExoPlayer? = null
    private var jump: ((SpeechCursor) -> Unit)? = null
    private val paused = MutableStateFlow(false)

    internal fun begin(
        title: String,
        parts: List<EngineChunk>,
        cfg: EngineConfig,
        book: Long = 0L,
    ) {
        if (parts.isNotEmpty()) start(EnginePlan(title, parts, cfg, book), 0)
    }

    internal fun retry(skip: Boolean = false) {
        val plan = current ?: return
        val state = status ?: return
        if (state.error.isEmpty()) return
        val index = state.index + if (skip) 1 else 0
        if (index < plan.parts.size) start(plan.copy(), index)
    }

    internal fun step(delta: Int) {
        val plan = current ?: return
        val old = status ?: return
        if (old.finished || old.error.isNotEmpty()) return
        val target = SpeechCursor(old.index, old.step).move(plan.parts, delta) ?: return
        val player = output
        if (
            target.index == old.index &&
                !old.loading &&
                player != null &&
                player.duration > 0 &&
                player.playbackState == Player.STATE_READY
        ) {
            val chunk = plan.parts[target.index]
            val ms = chunk.start(target.step, player.duration)
            player.seekTo(ms)
            status =
                old.copy(
                    step = target.step,
                    spoken = chunk.steps[target.step].span,
                    fraction = ms.toFloat() / player.duration,
                )
        } else jump?.invoke(target)
    }

    fun pause() {
        val state = status ?: return
        if (state.finished || state.error.isNotEmpty() || state.paused) return
        paused.value = true
        status = state.copy(paused = true)
        output?.pause()
    }

    fun toggle() {
        val state = status ?: return
        if (!state.paused) {
            pause()
            return
        }
        app.deck?.pause()
        status = state.copy(paused = false)
        paused.value = false
        if (!state.loading) output?.play()
    }

    fun stop() {
        current = null
        jump = null
        output?.pause()
        output = null
        job?.cancel()
        job = null
        status = null
    }

    private fun start(plan: EnginePlan, begin: Int) {
        stop()
        app.deck?.pause()
        current = plan
        paused.value = false
        fun at(cursor: SpeechCursor): EngineStatus {
            val chunk = plan.parts[cursor.index]
            return EngineStatus(
                plan.title,
                cursor.index,
                plan.parts.size,
                chunk.text.take(100),
                paused.value,
                book = plan.book,
                http = plan.config.http,
                spoken = chunk.steps[cursor.step].span,
                step = cursor.step,
                stepCount = chunk.steps.size,
                fraction = chunk.start(cursor.step, 10000) / 10000f,
            )
        }
        var requested: SpeechCursor? = SpeechCursor(begin)
        var playback: Job? = null
        status = at(SpeechCursor(begin))
        jump = { target ->
            requested = target
            status = at(target)
            playback?.cancel()
        }
        job = scope.launch {
            val monitor = launch {
                app.listening.collect { if (it?.playing == true && current === plan) pause() }
            }
            var player: ExoPlayer? = null
            var scenes: ScenePlayback? = null
            var system: TextToSpeech? = null
            val files = mutableListOf<File>()
            try {
                val cfg = plan.config
                val timeout = app.vault.ttsTimeoutSeconds
                val token =
                    withContext(Dispatchers.IO) {
                        val store = EngineStore(app)
                        check(!cfg.http || store.load() == cfg) { "接口配置已修改，请重新开始朗读" }
                        store.token(cfg).also { cfg.validate(credential = it) }
                    }
                if (!cfg.http) system = initSystem(app, cfg, timeout)
                val voiceActivity = VoiceActivity()
                val audio =
                    ExoPlayer.Builder(app, ReadAloudRenderers(app, voiceActivity))
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(C.USAGE_MEDIA)
                                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                                .build(),
                            true,
                        )
                        .setUsePlatformDiagnostics(false)
                        .setHandleAudioBecomingNoisy(true)
                        .build()
                player = audio
                output = audio
                if (plan.book > 0L) {
                    scenes = ScenePlayback(app, audio, scope, activity = voiceActivity)
                    scenes.open(SceneChapter(chunks = plan.parts))
                }
                // The renderer survives a seek. Reuse the previous file and the in-flight
                // prefetch instead of billing the same HTTP request again on every tap.
                coroutineScope {
                    val cache = mutableMapOf<Int, Deferred<Result<File>>>()
                    val serial = Mutex()
                    suspend fun synthesize(index: Int): Result<File> {
                        paused.first { !it }
                        return try {
                            val file = File.createTempFile("read-aloud-", ".clip", app.cacheDir)
                            files.add(file)
                            val text = plan.parts[index].text
                            if (cfg.http) {
                                val (bytes, at) = EngineHttp.synthesize(cfg, text, token, timeout)
                                withContext(Dispatchers.IO) {
                                    file.writeBytes(bytes)
                                    if (plan.book > 0L)
                                        cfg.metering
                                            .receipt(cfg, text, at) {
                                                runCatching { duration(file) }.getOrDefault(0L)
                                            }
                                            ?.let { app.db.spend(plan.book, it) }
                                }
                            } else systemSynthesis(checkNotNull(system), text, file, timeout)
                            Result.success(file)
                        } catch (e: CancellationException) {
                            system?.stop()
                            throw e
                        } catch (e: Exception) {
                            Result.failure<File>(e)
                        }
                    }
                    fun render(index: Int) =
                        cache.getOrPut(index) {
                            async { serial.withLock { synthesize(index) } }
                        }
                    while (isActive) {
                        val cursor = requested ?: break
                        requested = null
                        val index = cursor.index
                        status = at(cursor)
                        for (key in cache.keys.filter { it !in index - 1..index + 1 }) {
                            val old = cache.remove(key) ?: continue
                            if (old.isCompleted)
                                old.await().getOrNull()?.let { if (it.delete()) files.remove(it) }
                            else old.cancel()
                        }
                        val pending = render(index)
                        val active = launch {
                            val file = pending.await().getOrThrow()
                            paused.first { !it }
                            status = at(cursor).copy(loading = false)
                            if (index < plan.parts.lastIndex) render(index + 1)
                            playFile(audio, file, plan, cursor, scenes)
                            if (index < plan.parts.lastIndex) requested = SpeechCursor(index + 1)
                        }
                        playback = active
                        active.join()
                    }
                }
                if (current === plan) {
                    status =
                        status?.copy(loading = false, finished = true, spoken = null, fraction = 1f)
                    jump = null
                    current = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error =
                    when (e) {
                        is IOException -> "无法读写朗读临时文件，请检查存储空间"
                        is IllegalArgumentException,
                        is IllegalStateException -> e.message?.take(160)
                        else -> null
                    } ?: "朗读失败，请检查引擎和配置"
                if (current === plan)
                    status = status?.copy(paused = false, loading = false, error = error)
            } finally {
                monitor.cancel()
                if (current === plan) jump = null
                if (player === output) output = null
                scenes?.close()
                player?.release()
                system?.stop()
                system?.shutdown()
                files.forEach { it.delete() }
            }
        }
    }

    private suspend fun playFile(
        player: ExoPlayer,
        file: File,
        plan: EnginePlan,
        cursor: SpeechCursor,
        scenes: ScenePlayback?,
    ) {
        val chunk = plan.parts[cursor.index]
        val step = cursor.step
        scenes?.point(emptyList(), cursor.index, step)
        val ended = CompletableDeferred<Unit>()
        var positionPending = step > 0
        var clock: Job? = null
        val events =
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    clock?.cancel()
                    clock =
                        if (isPlaying && plan.book > 0L)
                            scope.launch { app.db.trackTime(plan.book, true) }
                        else null
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY && positionPending) {
                        positionPending = false
                        player.seekTo(chunk.start(step, player.duration))
                        player.playWhenReady = !paused.value
                    }
                    if (playbackState == Player.STATE_ENDED) ended.complete(Unit)
                }

                override fun onPlayerError(error: PlaybackException) {
                    ended.completeExceptionally(IllegalStateException("音频无法播放，请检查格式或更换音色"))
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!playWhenReady && current === plan) pause()
                }
            }
        if (positionPending) player.playWhenReady = false
        player.addListener(events)
        try {
            val item = MediaItem.fromUri(Uri.fromFile(file))
            if (app.getSharedPreferences("listen", 0).getBoolean("align", true)) {
                val factory = DataSource.Factory { LevelSource(file, app.cacheDir) }
                player.setMediaSource(
                    ProgressiveMediaSource.Factory(factory).createMediaSource(item)
                )
            } else player.setMediaItem(item)
            player.prepare()
            player.playWhenReady = !positionPending && !paused.value
            coroutineScope {
                val track = launch {
                    while (current === plan && !ended.isCompleted) {
                        paused.first { !it }
                        if (player.isPlaying && player.duration > 0) {
                            val ms = player.currentPosition
                            val stepNow = chunk.stepAt(ms, player.duration)
                            scenes?.point(emptyList(), cursor.index, stepNow)
                            val spoken = chunk.steps[stepNow].span
                            val fraction = (ms.toFloat() / player.duration).coerceIn(0f, 1f)
                            val old = status ?: return@launch
                            if (
                                old.step != stepNow ||
                                    old.spoken != spoken ||
                                    fraction - old.fraction >= .01f
                            )
                                status =
                                    old.copy(spoken = spoken, fraction = fraction, step = stepNow)
                        }
                        delay(120)
                    }
                }
                try {
                    ended.await()
                } finally {
                    track.cancel()
                }
            }
        } finally {
            clock?.cancel()
            player.removeListener(events)
            player.stop()
            player.clearMediaItems()
        }
    }
}
