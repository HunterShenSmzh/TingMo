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
import kotlinx.coroutines.flow.combine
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
    val textOnly: Boolean = false,
    val minimumGap: Int = -1,
    val autoAdvanced: Boolean = false,
) {
    // A direct read is scoped to the confirmed range. An older multi-role plan must not run here.
    internal val canPrefetch get() = sampleEnd == 0 && !textOnly

    // The gap belongs to the next media window. starts[i] always points to speech, not its lead-in.
    fun window(i: Int) = if (i == 0) 0L else starts[i - 1] + lines[i - 1].duration

    fun lead(i: Int) = starts[i] - window(i)

    fun seekPoint(time: Long): Pair<Int, Long> {
        val t = time.coerceIn(0, (total - 1).coerceAtLeast(0))
        var i = starts.locate(t)
        if (i < lines.lastIndex && t >= window(i + 1)) i++
        return i to (t - window(i))
    }

    fun retime(mode: Int, minimum: Int = minimumGap, expression: Boolean = false): Listening {
        val times = Pacing.times(lines, edges, mode, minimum, speed, expression)
        val offset = (time - starts[index]).coerceIn(0, lines[index].duration)
        return copy(starts = times, pacing = mode, minimumGap = minimum, time = times[index] + offset)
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
    private lateinit var scenes: ScenePlayback
    private lateinit var session: MediaSession
    internal val transportPlayer: Player
        get() = session.player

    private val sources by lazy { DefaultMediaSourceFactory(this) }
    private val prefs by lazy { getSharedPreferences("listen", MODE_PRIVATE) }
    private var deadline = 0L
    private var loading: Job? = null
    private data class PendingStart(val cursor: AutoCursor, val offset: Long)
    private var starting: PendingStart? = null
    internal val startingChapter get() = starting?.cursor?.chapter
    private var restart: PendingStart? = null
    private var extending: Job? = null
    private var changing = false
    private var lastWrite = 0L
    private var baseSpeed = 1f

    private val buffer by lazy { ListeningBuffer(app, scope) }
    private var boundary: Job? = null
    private var pendingNext = false
    private var resumeBoundary = false
    private var chapterLimit = 0
    private val fade get() = prefs.getBoolean("sleepFade", true)

    private fun schedule(s: Listening) {
        if (!s.canPrefetch || !player.playWhenReady || changing) return
        val remaining = if (chapterLimit == 0) Int.MAX_VALUE else chapterLimit - 1
        buffer.follow(s.book.id, AutoCursor(s.ch.id, s.lines.first().id, remaining))
    }

    fun holdBuffer() {
        restart = null
        buffer.cancel(hold = true)
    }

    internal suspend fun stopForSettings() {
        stopWaiting()
        restart = starting
        if (restart != null) loading?.cancel()
        buffer.cancel(hold = true)
        buffer.joinStopped()
    }

    fun settingsChanged() {
        val now = app.listening.value
        buffer.cancel()
        val pending = restart
        restart = null
        if (pending != null && now == null) {
            load(pending.cursor.chapter, pending.cursor.first, offset = pending.offset, autoStart = true)
            return
        }
        if (now != null && !changing) {
            schedule(now)
            if (player.playbackState == Player.STATE_ENDED && player.playWhenReady)
                advance(now, 1, true)
        }
    }

    private fun stopWaiting() {
        boundary?.cancel()
        boundary = null
        pendingNext = false
    }

    private fun stopTimer() {
        chapterLimit = 0
        deadline = 0L
        player.volume = 1f
    }

    private fun settleEnd() {
        pendingNext = false
        player.pause()
        stopTimer()
        tick(true)
    }

    private suspend fun awaitBuffer(id: Long, first: Int): Boolean {
        // Observe both saved clips and completion. A failure can happen before a chapter
        // is claimed, and the final database write can race with the worker exiting.
        var playable = false
        combine(app.db.changes, buffer.completions) { _, _ -> Unit }.first {
            val running = buffer.running
            val (ready, making) = withContext(Dispatchers.IO) {
                app.db.playableCue(id, first) to (app.db.chapter(id)?.makingAudio == true)
            }
            playable = ready
            ready || !making && !running && !buffer.running
        }
        return playable
    }

    // Keep the last played item and its transport controls while waiting at a boundary.
    private fun advance(now: Listening, delta: Int, automatic: Boolean) {
        if (now.sampleEnd != 0) {
            if (automatic) settleEnd()
            return
        }
        stopWaiting()
        pendingNext = automatic
        resumeBoundary = automatic
        tick(true)
        boundary = scope.launch {
            try {
                val (plan, path) = withContext(Dispatchers.IO) {
                    val p = app.plans.read(now.book.id)
                    p to app.db.following(now.ch, p, delta)
                }
                val partial = automatic && now.lines.last().id < now.ch.total
                if (automatic && !partial && (!plan.advance || chapterLimit == 1)) {
                    resumeBoundary = chapterLimit == 1 && plan.advance && path.list.isNotEmpty()
                    settleEnd()
                    return@launch
                }
                val next = if (partial) now.ch else path.list.firstOrNull()
                if (next == null) {
                    resumeBoundary = false
                    if (automatic) settleEnd()
                    else app.notice.value = if (delta > 0) "已到末章" else "已到首章"
                    return@launch
                }
                val first = if (partial) now.lines.last().id + 1 else 1
                val allowed = now.canPrefetch && plan.enabled && !buffer.suspended &&
                    (partial || !path.nextVolume || plan.across)
                if (automatic && allowed) schedule(now)
                if (!next.done && !next.makingAudio && !withContext(Dispatchers.IO) {
                        app.db.playableCue(next.id, first)
                    }) {
                    if (!allowed) {
                        if (automatic) settleEnd()
                        app.notice.value = if (partial) "已播到缓存末尾" else "目标章节未缓存"
                        return@launch
                    }
                    if (!automatic) {
                        boundary = null
                        load(next.id, first, autoStart = true)
                        return@launch
                    }
                }
                if (!awaitBuffer(next.id, first)) {
                    val reason = app.buffering.value.ifBlank { "下一段尚未配音，已保留进度" }
                    if (automatic) settleEnd()
                    app.notice.value = reason
                    return@launch
                }
                if (app.listening.value?.ch?.id != now.ch.id ||
                    automatic && (!player.playWhenReady || player.playbackState != Player.STATE_ENDED)
                ) return@launch
                if (automatic && !partial && chapterLimit > 1) chapterLimit--
                boundary = null
                pendingNext = false
                load(
                    next.id,
                    first,
                    continued = true,
                    textOnly = now.textOnly,
                    carryScene = automatic,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.notice.value = e.userMessage()
                if (automatic) settleEnd()
            }
        }
    }

    private var endedAt = 0L

    private fun atEnd() {
        endedAt = SystemClock.elapsedRealtime()
        tick(true)
        val now = app.listening.value ?: return
        if (now.canGrow) {
            app.listening.value = now.copy(waiting = player.playWhenReady)
        } else if (player.playWhenReady) advance(now, 1, true)
    }

    private fun timerTick() {
        val s = app.listening.value ?: return
        val remaining = when {
            deadline > 0L -> deadline - SystemClock.elapsedRealtime()
            chapterLimit == 1 && s.lines.last().id == s.ch.total -> s.remaining
            else -> Long.MAX_VALUE
        }
        if (deadline > 0L && remaining <= 0) {
            stopTimer()
            pause()
        } else if (player.playWhenReady) player.volume = sleepGain(remaining, fade)
    }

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
        val voiceActivity = VoiceActivity()
        val renderers =
            object : DefaultRenderersFactory(this) {
                override fun buildAudioSink(
                    context: android.content.Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): androidx.media3.exoplayer.audio.AudioSink {
                    val silence =
                        SilenceSkippingAudioProcessor(Pacing.LONG_SILENCE_MS * 1000, .15f, 1_200_000L, 10, 140)
                    val chain =
                        DefaultAudioSink.DefaultAudioProcessorChain(
                            emptyArray(),
                            silence,
                            SonicAudioProcessor(),
                        )
                    return VoiceSink(DefaultAudioSink.Builder(context).setAudioProcessorChain(chain).build(), voiceActivity)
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
        baseSpeed = prefs.getFloat("speed", 1f)
        applyShortening()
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
                override fun getAvailableCommands(): Player.Commands {
                    val base = super.getAvailableCommands()
                    if (!prefs.chapterButtons()) return base
                    return base.buildUpon().addAll(
                        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    ).build()
                }

                override fun isCommandAvailable(command: Int) = availableCommands.contains(command)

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
        scenes = ScenePlayback(app, player, scope, activity = voiceActivity)
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    tick(true)
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (!changing) applySpeed()
                    tick(true)
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (changing) return
                    if (playWhenReady) app.listening.value?.let(::schedule)
                    else {
                        stopWaiting()
                        buffer.cancel(buffer.suspended)
                        loading?.cancel()
                    }
                    tick(true)
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED && !changing) atEnd()
                }

                override fun onPlayerError(error: PlaybackException) {
                    app.notice.value = "播放失败，可在台本里重做这一句"
                    player.pause()
                }
            }
        )
        scope.launch {
            while (isActive) {
                if (player.isPlaying || deadline != 0L || chapterLimit > 0) {
                    tick(false)
                    timerTick()
                }
                delay(if (scenes.hasEvents && player.isPlaying) 150 else 350)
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
                autoStart = intent.getBooleanExtra("autoStart", false),
                textOnly = intent.getBooleanExtra("textOnly", false),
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
        scenes.point(
            old.lines, highlight, mediaIndex = i,
            elapsed = if (highlight == i) ms else old.lines.getOrNull(highlight)?.duration ?: 0L,
        )
        val now = SystemClock.elapsedRealtime()
        val time =
            when (deadline) {
                0L -> -chapterLimit.toLong()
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
                        (old.canGrow || pendingNext),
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
        return lines.map { app.db.recording(it.clip).edges(deadline) }
    }

    private fun minimumGap() = prefs.getInt("minimumGap", -1).coerceIn(-1, Pacing.MAX_GAP)

    private fun timeline(lines: List<Cue>, edges: List<Edges?>, mode: Int) =
        Pacing.times(lines, edges, mode, minimumGap(), baseSpeed, prefs.getBoolean("expression", true))

    private fun pacing() = prefs.getInt("pacing", Pacing.NORMAL).coerceIn(Pacing.labels.indices)

    private fun media(s: Listening, index: Int): MediaSource {
        val c = s.lines[index]
        val meta =
            MediaMetadata.Builder()
                .setTitle(s.ch.title)
                .setArtist("${s.book.name} · ${c.role}")
                .build()
        val clip = app.db.recording(c.clip)
        val item =
            MediaItem.Builder()
                .setUri(Uri.fromFile(clip.file))
                .setMediaId("${s.ch.id}:${c.id}")
                .setMediaMetadata(meta)
                .build()
        val audio =
            if (prefs.getBoolean("align", true)) {
                val dir = cacheDir
                ProgressiveMediaSource.Factory(DataSource.Factory { LevelSource(clip, dir) })
                    .createMediaSource(item)
            } else if (clip.packed) {
                ProgressiveMediaSource.Factory(DataSource.Factory { RecordingSource(clip) })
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
                            starts = timeline(all, edges, now.pacing),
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
                            val lead = next.lead(now.lines.size)
                            val elapsed = (SystemClock.elapsedRealtime() - endedAt).coerceAtLeast(0)
                            val rate = if (prefs.getBoolean("expression", true)) moodSpeed(added.first().mood) else 1f
                            val skip = minOf(lead, (elapsed * (baseSpeed * rate).coerceIn(.5f, 2.2f)).toLong())
                            player.seekTo(now.lines.size, skip)
                            if (wake) player.play()
                        }
                    } else if (wake && (reachedEnd || !chapter.makingAudio)) {
                        atEnd()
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
        continued: Boolean = false,
        autoStart: Boolean = false,
        textOnly: Boolean = false,
        carryScene: Boolean = false,
    ) {
        check(!autoStart || !textOnly)
        stopWaiting()
        resumeBoundary = false
        if (!continued) buffer.cancel()
        extending?.cancel()
        loading?.cancel()
        tick(true)
        rememberPosition()
        restart = null
        val request = if (autoStart) PendingStart(AutoCursor(id, line.coerceAtLeast(1)), offset) else null
        starting = request
        loading = scope.launch {
            var lease: java.io.Closeable? = null
            try {
                if (waitForFirst || autoStart) {
                    changing = true
                    scenes.open(null)
                    player.stop()
                    player.clearMediaItems()
                    app.listening.value = null
                    app.db.autoMp3.wake()
                    changing = false
                    if (autoStart) {
                        val ch = withContext(Dispatchers.IO) { checkNotNull(app.db.chapter(id)) }
                        buffer.follow(ch.book, checkNotNull(request).cursor)
                        check(awaitBuffer(id, line.coerceAtLeast(1))) {
                            app.buffering.value.ifBlank { "本章未缓存，请先开启自动合成" }
                        }
                    } else withContext(Dispatchers.IO) { app.db.awaitPlayable(id, line) }
                }
                val (s, sceneChapter) =
                    withContext(Dispatchers.IO) {
                        val db = app.db
                        lease = db.autoMp3.loading(id)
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
                                ch.done &&
                                index - first == play.lastIndex &&
                                seek >= play.last().duration - 100
                        val edges = measure(play)
                        val mode = pacing()
                        val timeline = timeline(play, edges, mode)
                        val at = if (ended) 0 else index - first
                        val ms = if (ended) 0L else seek.coerceIn(0L, play[at].duration)
                        val listening =
                            Listening(
                                book,
                                ch,
                                play,
                                timeline,
                                at,
                                timeline[at] + ms,
                                edges = edges,
                                pacing = mode,
                                minimumGap = minimumGap(),
                                sampleEnd = sampleEnd,
                                textOnly = textOnly,
                                autoAdvanced = continued,
                            )
                        val scene =
                            if (sampleEnd == 0) SceneChapter(ch, carryScene, lines.take(first),
                                script = lines, allowModel = !textOnly)
                            else null
                        listening to scene
                    }
                check(app.active.value?.revoiceBook != s.book.id) { "请先暂停本书的重配" }
                if (!continued && app.listening.value?.book?.id != s.book.id) stopTimer()
                val items = s.lines.indices.map { media(s, it) }
                val resume = if (line == 0 && sampleEnd == 0)
                    (s.time - prefs.rewindSeconds() * 1000L).coerceAtLeast(0L) else s.time
                val (startIndex, startPos) = s.seekPoint(resume)
                changing = true
                player.setMediaSources(items, startIndex, startPos)
                scenes.open(sceneChapter)
                app.listening.value = s.copy(speed = baseSpeed)
                applySpeed()
                player.prepare()
                changing = false
                player.play()
                tick(true)
                if (s.canGrow) follow(id)
                schedule(s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                changing = false
                buffer.cancel()
                app.notice.value = e.userMessage()
                if (app.listening.value == null) stopSelf()
            } finally {
                lease?.close()
                if (starting === request) starting = null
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
        stopWaiting()
        resumeBoundary = false
        val now = app.listening.value ?: return
        rememberPosition()
        val (i, position) = now.seekPoint(time)
        scenes.beginSeek()
        player.seekTo(i, position)
        tick(true)
    }

    fun step(delta: Int, chapters: Boolean = prefs.chapterButtons()) {
        val state = app.listening.value ?: return
        if (chapters && state.sampleEnd == 0) advance(state, delta, false)
        else state.adjacent(delta)?.let(::seek)
    }

    fun toggle() {
        if (app.listening.value?.waiting == true) {
            pause()
            return
        }
        if (player.isPlaying) pause()
        else {
            if (player.playbackState == Player.STATE_ENDED) {
                val s = app.listening.value
                if (s?.canGrow == true) {
                    player.play()
                    tick(false)
                    return
                }
                if (s != null && s.sampleEnd == 0 && (resumeBoundary || s.lines.last().id < s.ch.total)) {
                    player.play()
                    advance(s, 1, true)
                    return
                }
                seek(0L)
            } else if (prefs.rewindSeconds() > 0) {
                app.listening.value?.let { seek(it.time - prefs.rewindSeconds() * 1000L) }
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
        val retimed = old.copy(speed = baseSpeed).retime(mode, minimumGap(), prefs.getBoolean("expression", true))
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

    private fun applyShortening() {
        player.skipSilenceEnabled = prefs.getBoolean("skipLongSilence", false) &&
            Pacing.canShorten(minimumGap(), baseSpeed, prefs.getBoolean("expression", true))
    }

    fun shorten(on: Boolean) {
        prefs.edit { putBoolean("skipLongSilence", on) }
        applyShortening()
    }

    fun minimumGap(ms: Int) {
        require(ms in 0..Pacing.MAX_GAP)
        if (minimumGap() == ms) return
        prefs.edit { putInt("minimumGap", ms) }
        applyShortening()
        pacing(pacing(), true)
    }

    fun speed(rate: Float) {
        baseSpeed = rate
        applySpeed()
        prefs.edit { putFloat("speed", rate) }
        applyShortening()
        if (minimumGap() != 0) pacing(pacing(), true) else tick(false)
    }

    fun expression(on: Boolean) {
        prefs.edit { putBoolean("expression", on) }
        applyShortening()
        if (minimumGap() != 0) pacing(pacing(), true) else applySpeed()
    }

    fun sleep(minutes: Int) {
        stopTimer()
        if (minutes > 0) deadline = SystemClock.elapsedRealtime() + minutes * 60000L
        else chapterLimit = -minutes
        if (chapterLimit > 0 && app.active.value?.ch != app.listening.value?.ch?.id)
            buffer.cancel(buffer.suspended)
        app.listening.value?.let(::schedule)
        tick(false)
    }

    fun pause() {
        restart = null
        starting = null
        stopWaiting()
        loading?.cancel()
        buffer.cancel(buffer.suspended)
        player.pause()
        tick(true)
    }

    fun close() {
        restart = null
        starting = null
        stopWaiting()
        buffer.cancel()
        extending?.cancel()
        loading?.cancel()
        tick(true)
        rememberPosition()
        changing = true
        scenes.open(null)
        player.stop()
        player.clearMediaItems()
        app.listening.value = null
        app.db.autoMp3.wake()
        stopSelf()
    }

    override fun onDestroy() {
        buffer.cancel()
        tick(true)
        changing = true
        scenes.close()
        scope.cancel()
        app.listening.value = null
        app.db.autoMp3.wake()
        app.deck = null
        removeSession(session)
        session.release()
        player.release()
        super.onDestroy()
    }
}
