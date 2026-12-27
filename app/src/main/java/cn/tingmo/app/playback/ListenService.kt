package cn.tingmo.app

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.edit
import androidx.media3.common.*
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

data class Listening(
    val book: Book,
    val ch: Chapter,
    val lines: List<Cue>,
    val starts: List<Long>,
    val index: Int = 0,
    val time: Long = 0,
    val playing: Boolean = false,
    val speed: Float = 1f,
    val sleep: Long = 0,
    val waiting: Boolean = false,
    val edges: List<Edges?> = List(lines.size) { null },
    val pacing: Int = Pacing.NORMAL,
    val sampleEnd: Int = 0,
) {
    // The gap belongs to the next media window. starts[i] always points to speech, not its lead-in.
    fun window(i: Int) = if (i == 0) 0L else starts[i - 1] + lines[i - 1].duration

    fun lead(i: Int) = starts[i] - window(i)

    fun seekPoint(time: Long): Pair<Int, Long> {
        val t = time.coerceIn(0, (total - 1).coerceAtLeast(0))
        var i = starts.locate(t)
        if (i < lines.lastIndex && t >= window(i + 1)) i++
        return i to (t - window(i))
    }

    fun retime(mode: Int): Listening {
        val times = Pacing.times(lines, edges, mode)
        val offset = (time - starts[index]).coerceIn(0, lines[index].duration)
        return copy(starts = times, pacing = mode, time = times[index] + offset)
    }

    val total
        get() = starts.last()

    val current
        get() = lines[index]

    val canGrow
        get() = ch.makingAudio && lines.last().id < (sampleEnd.takeIf { it > 0 } ?: ch.total)

    val remaining: Long
        get() = ((total - time).coerceAtLeast(0) / speed.coerceAtLeast(.1f)).toLong()

    fun adjacent(delta: Int): Long? {
        val target = index + delta
        return if (target in lines.indices) starts[target] else null
    }
}

// Lightweight local delivery adjustment. MOSS speech has no emotion or speed fields.
fun moodSpeed(mood: Int) =
    when (mood) {
        1,
        5 -> 1.03f
        2,
        7 -> 1.05f
        3,
        6 -> .94f
        4 -> 1.02f
        8 -> .97f
        else -> 1f
    }

fun starts(lines: List<Cue>) = lines.runningFold(0L) { t, c -> t + c.duration }

fun List<Long>.locate(ms: Long): Int {
    val i = binarySearch(ms)
    return (if (i < 0) -i - 2 else i).coerceIn(0, size - 2)
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ListenService : MediaSessionService() {
    private val app
        get() = application as TingMo

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val disk = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    internal val transportPlayer: Player
        get() = session.player

    private val sources by lazy { DefaultMediaSourceFactory(this) }
    private val prefs by lazy { getSharedPreferences("listen", MODE_PRIVATE) }
    private var deadline = 0L
    private var loading: Job? = null
    private var extending: Job? = null
    private var changing = false
    private var lastWrite = 0L
    private var baseSpeed = 1f

    private fun applySpeed() {
        val now = app.listening.value
        val cue = now?.lines?.getOrNull(player.currentMediaItemIndex)
        val modulation = if (prefs.getBoolean("expression", true)) moodSpeed(cue?.mood ?: 0) else 1f
        val adjusted = (baseSpeed * modulation).coerceIn(.5f, 2.2f)
        if (player.playbackParameters.speed != adjusted) player.setPlaybackSpeed(adjusted)
    }

    override fun onCreate() {
        super.onCreate()
        scope.launch { trackListening(app.db, app.listening) }
        val renderers =
            object : DefaultRenderersFactory(this) {
                override fun buildAudioSink(
                    context: android.content.Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): DefaultAudioSink {
                    val silence =
                        SilenceSkippingAudioProcessor(1_100_000L, .15f, 1_200_000L, 10, 140)
                    val chain =
                        DefaultAudioSink.DefaultAudioProcessorChain(
                            emptyArray(),
                            silence,
                            SonicAudioProcessor(),
                        )
                    return DefaultAudioSink.Builder(context).setAudioProcessorChain(chain).build()
                }
            }
        player =
            ExoPlayer.Builder(this, renderers)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                        .build(),
                    true,
                )
                .setUsePlatformDiagnostics(false)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_LOCAL)
                .build()
        player.skipSilenceEnabled = prefs.getBoolean("skipLongSilence", false)
        baseSpeed = prefs.getFloat("speed", 1f)
        applySpeed()
        val open =
            PendingIntent.getActivity(
                this,
                91,
                Intent(this, MainActivity::class.java).setAction("player"),
                PendingIntent.FLAG_IMMUTABLE,
            )
        // Media3 sees each cue as a separate media item. Transport buttons should use
        // our chapter timeline, including the gaps, even when a jump crosses a cue.
        val transport =
            object : ForwardingPlayer(player) {
                override fun getSeekBackIncrement() = jumpMs(false)

                override fun getSeekForwardIncrement() = jumpMs(true)

                override fun seekBack() = jump(false)

                override fun seekForward() = jump(true)

                override fun seekToPrevious() = step(-1)

                override fun seekToNext() = step(1)

                override fun seekToPreviousMediaItem() = step(-1)

                override fun seekToNextMediaItem() = step(1)
            }
        session = MediaSession.Builder(this, transport).setSessionActivity(open).build()
        addSession(session)
        app.deck = this
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    tick(true)
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (!changing) applySpeed()
                    tick(true)
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED && !changing) {
                        tick(true)
                        val now = app.listening.value ?: return
                        if (now.canGrow) {
                            app.listening.value = now.copy(waiting = player.playWhenReady)
                            return
                        }
                        if (!now.ch.done || deadline == -1L || now.sampleEnd > 0) {
                            deadline = 0L
                            player.pause()
                            return
                        }
                        scope.launch {
                            val next =
                                withContext(Dispatchers.IO) {
                                    app.db.nextPlayable(now.ch)
                                }
                            if (
                                next != null &&
                                    app.listening.value?.ch?.id == now.ch.id &&
                                    player.playbackState == Player.STATE_ENDED
                            ) {
                                load(next.id, 1, !next.done)
                            }
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    app.notice.value = "播放失败，可在台本里重做这一句"
                    player.pause()
                }
            }
        )
        scope.launch {
            while (isActive) {
                if (deadline > 0L && SystemClock.elapsedRealtime() >= deadline) {
                    deadline = 0
                    player.pause()
                }
                if (player.isPlaying || deadline != 0L) tick(false)
                delay(350)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        if (controllerInfo.isTrusted || controllerInfo.packageName == packageName) session else null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        if (intent != null && intent.action in listOf("follow", "listen")) {
            val follow = intent.action == "follow"
            load(
                intent.getLongExtra("ch", 0),
                intent.getIntExtra("line", if (follow) 1 else 0),
                follow,
                intent.getLongExtra("offset", 0),
                intent.getIntExtra("sampleEnd", 0),
            )
        }
        return result
    }

    private fun tick(save: Boolean) {
        if (changing) return
        val old = app.listening.value ?: return
        val i = player.currentMediaItemIndex
        if (i !in old.lines.indices) return
        val local = player.currentPosition.coerceIn(0, old.lines[i].duration + old.lead(i))
        val ms = (local - old.lead(i)).coerceAtLeast(0)
        val highlight = if (local < old.lead(i)) i - 1 else i
        val now = SystemClock.elapsedRealtime()
        val time =
            when (deadline) {
                -1L -> -1L
                0L -> 0L
                else -> (deadline - now).coerceAtLeast(0)
            }
        app.listening.value =
            old.copy(
                index = highlight,
                time = old.window(i) + local,
                playing = player.isPlaying,
                speed = baseSpeed,
                sleep = time,
                waiting =
                    player.playWhenReady &&
                        player.playbackState == Player.STATE_ENDED &&
                        old.canGrow,
            )
        if (old.sampleEnd == 0 && (save || now - lastWrite > 4000)) {
            lastWrite = now
            val db = app.db
            val playerRunning = player.isPlaying
            disk.launch {
                db.position(old.book.id, old.ch.id, old.lines[i].id, ms)
                if (save && (!old.playing || !playerRunning)) db.changed()
            }
        }
    }

    private fun measure(lines: List<Cue>): List<Edges?> {
        val deadline = System.nanoTime() + 350_000_000L
        return lines.map { AudioEdges.read(app.db.file(it.clip), deadline) }
    }

    private fun pacing() = prefs.getInt("pacing", Pacing.NORMAL).coerceIn(Pacing.labels.indices)

    private fun media(s: Listening, index: Int): MediaSource {
        val c = s.lines[index]
        val meta =
            MediaMetadata.Builder()
                .setTitle(s.ch.title)
                .setArtist("${s.book.name} · ${c.role}")
                .build()
        val file = app.db.file(c.clip)
        val item =
            MediaItem.Builder()
                .setUri(Uri.fromFile(file))
                .setMediaId("${s.ch.id}:${c.id}")
                .setMediaMetadata(meta)
                .build()
        val audio =
            if (prefs.getBoolean("align", true)) {
                val dir = cacheDir
                ProgressiveMediaSource.Factory(DataSource.Factory { LevelSource(file, dir) })
                    .createMediaSource(item)
            } else sources.createMediaSource(item)
        val gap = s.lead(index)
        if (gap <= 0L) return audio
        val rest = SilenceMediaSource.Factory().setDurationUs(gap * 1000).createMediaSource()
        return ConcatenatingMediaSource2.Builder()
            .setMediaItem(item)
            .add(rest, gap)
            .add(audio, c.duration)
            .build()
    }

    private fun follow(id: Long) {
        extending = scope.launch {
            try {
                app.db.changes.first {
                    val old = app.listening.value ?: return@first true
                    if (old.ch.id != id) return@first true
                    val (chapter, added, measured) =
                        withContext(Dispatchers.IO) {
                            val db = app.db
                            val ch = db.chapter(id)
                            val extra =
                                if (
                                    ch == null ||
                                        ch.ready == old.ch.ready && !ch.done && ch.makingAudio
                                )
                                    emptyList()
                                else
                                    db.contiguous(db.lines(id), old.lines.last().id).takeWhile {
                                        old.sampleEnd == 0 || it.id <= old.sampleEnd
                                    }
                            Triple(ch, extra, measure(extra))
                        }
                    if (chapter == null) return@first true
                    val now = app.listening.value ?: return@first true
                    if (now.ch.id != id) return@first true
                    val all = now.lines + added
                    val ended = player.playbackState == Player.STATE_ENDED
                    val wake = ended && player.playWhenReady
                    val edges = now.edges + measured
                    val reachedEnd =
                        all.last().id == (now.sampleEnd.takeIf { it > 0 } ?: chapter.total)
                    val next =
                        now.copy(
                            ch = chapter,
                            lines = all,
                            edges = edges,
                            starts = Pacing.times(all, edges, now.pacing),
                            waiting = wake && added.isEmpty() && chapter.makingAudio && !reachedEnd,
                        )
                    app.listening.value = next
                    if (added.isNotEmpty()) {
                        player.addMediaSources(
                            (now.lines.size until all.size).map { media(next, it) }
                        )
                        // Appending to an ended ExoPlayer queue needs an explicit seek.
                        if (ended) {
                            // Real time spent waiting already separates these two utterances.
                            player.seekTo(now.lines.size, next.lead(now.lines.size))
                            if (wake) player.play()
                        }
                    } else if (wake && !chapter.makingAudio && !reachedEnd) {
                        player.pause()
                        if (chapter.error.isBlank()) app.notice.value = "已播到缓存末尾，继续合成后可接着听"
                    }
                    reachedEnd || chapter.done || !chapter.makingAudio
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.notice.value = e.userMessage()
            }
        }
    }

    private fun load(
        id: Long,
        line: Int,
        waitForFirst: Boolean = false,
        offset: Long = 0L,
        sampleEnd: Int = 0,
    ) {
        extending?.cancel()
        loading?.cancel()
        tick(true)
        rememberPosition()
        loading = scope.launch {
            try {
                if (waitForFirst) {
                    changing = true
                    player.stop()
                    player.clearMediaItems()
                    app.listening.value = null
                    changing = false
                    withContext(Dispatchers.IO) { app.db.awaitPlayable(id, line) }
                }
                val s =
                    withContext(Dispatchers.IO) {
                        val db = app.db
                        val ch = db.chapter(id) ?: error("章节不存在")
                        val book = db.books().first { it.id == ch.book }
                        val lines = db.lines(id)
                        val from = if (line > 0) line else if (book.chapter == id) book.line else 1
                        val index =
                            lines
                                .indexOfFirst { it.id == from }
                                .let { if (line == 0) it.coerceAtLeast(0) else it }
                        require(index in lines.indices && db.hasClip(lines[index])) {
                            "该句还没有音频，请先合成或补齐缺失的缓存"
                        }
                        var first = index
                        while (sampleEnd == 0 && first > 0 && db.hasClip(lines[first - 1])) first--
                        val play =
                            db.contiguous(lines, first).takeWhile {
                                sampleEnd == 0 || it.id <= sampleEnd
                            }
                        require(play.isNotEmpty()) { "试听范围已变化" }
                        val seek =
                            if (line == 0 && book.chapter == id && book.line == from) book.offset
                            else offset
                        val ended =
                            line == 0 &&
                                index - first == play.lastIndex &&
                                seek >= play.last().duration - 100
                        val edges = measure(play)
                        val mode = pacing()
                        val timeline = Pacing.times(play, edges, mode)
                        val at = if (ended) 0 else index - first
                        val ms = if (ended) 0L else seek.coerceIn(0L, play[at].duration)
                        Listening(
                            book,
                            ch,
                            play,
                            timeline,
                            at,
                            timeline[at] + ms,
                            edges = edges,
                            pacing = mode,
                            sampleEnd = sampleEnd,
                        )
                    }
                check(app.active.value?.revoiceBook != s.book.id) { "请先暂停本书的重配" }
                val items = s.lines.indices.map { media(s, it) }
                changing = true
                player.setMediaSources(items, s.index, s.time - s.window(s.index))
                app.listening.value = s.copy(speed = baseSpeed)
                applySpeed()
                player.prepare()
                changing = false
                player.play()
                tick(true)
                if (s.canGrow) follow(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                changing = false
                app.notice.value = e.userMessage()
                if (app.listening.value == null) stopSelf()
            }
        }
    }

    private fun rememberPosition() {
        val now = app.listening.value ?: return
        if (now.sampleEnd != 0) return
        val db = app.db
        disk.launch {
            runCatching { db.rememberJump(now) }.onFailure { app.notice.value = "未能保存播放历史" }
        }
    }

    private fun jumpMs(forward: Boolean) = prefs.jumpSeconds(forward) * 1000L

    fun jump(forward: Boolean) {
        val now = app.listening.value ?: return
        seek(now.time + if (forward) jumpMs(true) else -jumpMs(false))
    }

    fun seek(time: Long) {
        val now = app.listening.value ?: return
        rememberPosition()
        val (i, position) = now.seekPoint(time)
        player.seekTo(i, position)
        tick(true)
    }

    fun step(delta: Int) {
        app.listening.value?.adjacent(delta)?.let(::seek)
    }

    fun toggle() {
        if (app.listening.value?.waiting == true) {
            pause()
            return
        }
        if (player.isPlaying) player.pause()
        else {
            if (player.playbackState == Player.STATE_ENDED) {
                val s = app.listening.value
                if (s?.canGrow == true) {
                    player.play()
                    tick(false)
                    return
                }
                seek(0L)
            }
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            player.play()
        }
    }

    fun align(on: Boolean) {
        prefs.edit { putBoolean("align", on) }
        pacing(pacing(), true)
    }

    fun pacing(mode: Int, force: Boolean = false) {
        require(mode in Pacing.labels.indices)
        prefs.edit { putInt("pacing", mode) }
        tick(true)
        val old = app.listening.value ?: return
        if (!force && old.pacing == mode) return
        // Also rebuild ended windows. Replaying an old playlist with the new timestamps
        // would seek into the wrong position. Keep an unfinished live queue at its tail.
        val ended = player.playbackState == Player.STATE_ENDED
        val waiting = ended && old.canGrow
        val replay = ended && !waiting
        val retimed = old.retime(mode)
        val next =
            if (replay) retimed.copy(index = 0, time = 0, playing = false, waiting = false)
            else retimed
        val resume = player.playWhenReady && !replay
        val (index, offset) =
            if (waiting) next.lines.lastIndex to (next.total - next.window(next.lines.lastIndex))
            else next.seekPoint(next.time)
        changing = true
        try {
            val items = next.lines.indices.map { media(next, it) }
            player.setMediaSources(items, index, offset)
            app.listening.value = next
            player.prepare()
            player.playWhenReady = resume
        } finally {
            changing = false
        }
        applySpeed()
        tick(false)
    }

    fun shorten(on: Boolean) {
        prefs.edit { putBoolean("skipLongSilence", on) }
        player.skipSilenceEnabled = on
    }

    fun speed(rate: Float) {
        baseSpeed = rate
        applySpeed()
        prefs.edit { putFloat("speed", rate) }
        tick(false)
    }

    fun expression(on: Boolean) {
        prefs.edit { putBoolean("expression", on) }
        applySpeed()
    }

    fun sleep(minutes: Int) {
        deadline =
            if (minutes > 0) SystemClock.elapsedRealtime() + minutes * 60000L else minutes.toLong()
        tick(false)
    }

    fun pause() {
        player.pause()
        tick(true)
    }

    fun close() {
        extending?.cancel()
        loading?.cancel()
        tick(true)
        rememberPosition()
        changing = true
        player.stop()
        player.clearMediaItems()
        app.listening.value = null
        stopSelf()
    }

    override fun onDestroy() {
        tick(true)
        changing = true
        scope.cancel()
        app.listening.value = null
        app.deck = null
        removeSession(session)
        session.release()
        player.release()
        super.onDestroy()
    }
}
