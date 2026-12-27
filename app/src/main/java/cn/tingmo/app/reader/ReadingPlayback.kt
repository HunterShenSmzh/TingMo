package cn.tingmo.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Decide which source owns the current underline and controls. */
internal data class ReadingPlayback(
    val deck: Listening?,
    val voice: EngineStatus?,
    val spoken: SpokenSpan?,
    val deckActive: Boolean,
    private val listening: State<Listening?>,
) {
    // A key event may arrive between a playback update and the next composition.
    val isPlaying: Boolean
        get() = listening.value?.playing == true
}

@Composable
internal fun rememberReadingPlayback(
    vm: Reader,
    book: Book,
    chapter: Chapter,
    session: ReadSession,
    raw: String?,
    lines: List<Cue>,
): ReadingPlayback {
    val listening = vm.app.listening.collectAsStateWithLifecycle()
    val live = listening.value
    LaunchedEffect(live?.book?.id, session.follow) {
        if (
            live != null &&
                session.follow &&
                session.deckShown &&
                live.sampleEnd == 0 &&
                vm.data.series?.neighbor(book.id, 1) == live.book.id &&
                chapter.no == book.count
        ) {
            vm.readAlong()
        }
    }
    val thisBook = listening.value?.takeIf { it.book.id == book.id }
    val starts =
        remember(raw, lines) { if (raw == null) intArrayOf() else cuePositions(raw, lines) }
    val engine = vm.speech.status
    val engineHere = engine?.takeIf { it.book == book.id && !it.finished && it.error.isEmpty() }
    val deckActive = thisBook != null && (thisBook.playing || thisBook.waiting)
    // A paused background book must never take over an unrelated reading position.
    LaunchedEffect(deckActive, engineHere?.paused, thisBook == null) {
        if (deckActive) session.deckShown = true
        else if (thisBook == null || engineHere?.paused == false) session.deckShown = false
    }
    val deck = thisBook?.takeIf { deckActive || session.deckShown && engineHere?.paused != false }
    val voice = engineHere?.takeIf { deck == null }
    val cue = deck?.current
    val spoken =
        remember(voice?.spoken, cue, deck?.ch?.id, chapter.id, raw, starts) {
            when {
                voice != null -> voice.spoken
                deck == null || cue == null -> null
                deck.ch.id == chapter.id && raw != null ->
                    cue.spokenSpan(chapter.id, raw, lines, starts)
                cue.start >= 0 -> SpokenSpan(deck.ch.id, cue.start, cue.start + cue.text.length)
                else -> null
            }
        }

    return ReadingPlayback(deck, voice, spoken, deckActive, listening)
}

@Composable
internal fun ReadingActions.FollowPlayback(table: PageText?) {
    val deck = playback.deck
    val spoken = playback.spoken
    val cursor =
        if (session.follow && deck != null && spoken != null) {
            spoken.start +
                ((spoken.end - spoken.start - 1).coerceAtLeast(0) * deck.speechFraction()).toInt()
        } else null
    LaunchedEffect(
        spoken,
        cursor,
        deck?.ch?.id,
        session.follow,
        session.menu,
        session.panel,
        surface,
        table,
        chapter.id,
    ) {
        if (!session.follow || session.menu || session.panel.isNotEmpty()) return@LaunchedEffect
        val target = spoken?.chapter ?: deck?.ch?.id ?: return@LaunchedEffect
        if (target != chapter.id) {
            if (data.chapters.any { it.id == target }) jump(target, cursor ?: spoken?.start ?: 0)
        } else if (spoken != null && table != null) surface?.reveal(spoken, cursor)
    }
    if (table != null) TrackReading(vm)
    LaunchedEffect(table, session.locates, surface) {
        if (table != null && surface != null && session.selected.isNotBlank())
            surface?.locate(session.anchor)
    }
}

@Composable
internal fun ReadingActions.PlaybackControls(style: Appearance, ink: Color, accent: Color) {
    val deck = playback.deck
    val voice = playback.voice
    val deckActive = playback.deckActive
    val paused = voice?.paused ?: !deckActive
    val title =
        when {
            voice != null -> if (voice.http) "自定义朗读" else "系统朗读"
            else -> deck!!.current.role
        }
    val detail =
        when {
            paused -> "已暂停"
            voice?.loading == true -> "准备朗读"
            voice != null -> "${voice.progress} 段"
            deck!!.waiting -> "等待配音"
            else -> "${deck.current.id} / ${deck.ch.total.coerceAtLeast(deck.current.id)} 句"
        }
    val progress =
        if (voice != null) (voice.index + voice.fraction) / voice.count.coerceAtLeast(1)
        else deck!!.time.toFloat() / deck.total.coerceAtLeast(1)
    ReadingAudioBar(
        title,
        detail,
        progress,
        paused,
        session.follow,
        Color(style.page),
        ink,
        accent,
        hasPrevious = voice?.hasPrevious ?: (deck!!.index > 0),
        hasNext = voice?.hasNext ?: (deck!!.index < deck.lines.lastIndex),
        step = { delta -> if (voice != null) vm.speech.step(delta) else vm.app.deck?.step(delta) },
        player = deck != null,
        options = { if (deck != null) vm.openPlayer() else session.panel = "listen" },
        toggle = { if (voice != null) vm.speech.toggle() else vm.app.deck?.toggle() },
        follow = {
            session.follow = !session.follow
            session.auto = false
        },
        close = {
            session.follow = false
            if (voice != null) vm.speech.stop()
            else {
                session.deckShown = false
                vm.app.deck?.close()
            }
        },
    )
}
