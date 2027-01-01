package cn.tingmo.app

import java.io.File
import kotlinx.coroutines.*

/** Two decoders only during a transition. Never fade the outgoing song before the next is ready. */
internal class MusicLayer(
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
    private val open: (File, () -> Unit) -> SceneLoop,
) {
    private class Deck(val file: File, val audio: SceneLoop, var weight: Float = 0f)

    private var current: Deck? = null
    private var incoming: Deck? = null
    private var selected: File? = null
    private var transition: Job? = null
    private var repeat: Job? = null
    private var gain = 0f
    private var factor = 1f
    fun duck(value: Float) {
        if (value == factor) return
        factor = value
        runCatching { adjust() }.onFailure { clear() }
    }
    val playing get() = (current != null || incoming != null) && selected != null && gain > 0f

    fun refresh(file: File?) {
        if (file !== selected || current == null) clear()
    }

    private fun adjust() {
        current?.let { it.audio.volume(gain * it.weight * factor) }
        incoming?.let { it.audio.volume(gain * it.weight * factor) }
    }

    private fun discardIncoming() {
        val old = incoming
        incoming = null
        runCatching { old?.audio?.close() }
    }

    private fun cancel() {
        repeat?.cancel()
        transition?.cancel()
        discardIncoming()
    }

    fun select(file: File?, level: Float) {
        if (file == null) {
            if (selected != null || current != null) clear()
            return
        }
        gain = if (level.isFinite()) level.coerceIn(0f, 1f) else 0f
        if (file == selected) {
            runCatching { adjust() }.onFailure { clear() }
            return
        }
        start(file, false)
    }

    private fun start(file: File, looping: Boolean) {
        cancel()
        selected = file
        transition = scope.launch {
            try {
                val previous = current
                val from = previous?.weight ?: 0f
                if (previous?.file == file && !looping) {
                    previous.audio.play()
                    for (i in 1..15) {
                        previous.weight = from + (1f - from) * i / 15f
                        adjust()
                        delay(40)
                    }
                } else {
                    var opened: SceneLoop? = null
                    val audio = open(file) {
                        if (opened != null && (current?.audio === opened || incoming?.audio === opened))
                            clear()
                    }
                    opened = audio
                    incoming = Deck(file, audio)
                    audio.volume(0f)
                    audio.play()
                    changed()
                    if (previous != null) {
                        withTimeout(4000L) {
                            while (!audio.ready) delay(20L)
                        }
                    }
                    val steps = if (previous == null) 20 else 30
                    for (i in 1..steps) {
                        val fraction = i.toFloat() / steps
                        previous?.weight = from * (1f - fraction)
                        incoming?.weight = fraction
                        adjust()
                        delay(40)
                    }
                    current = incoming
                    incoming = null
                    runCatching { previous?.audio?.close() }
                }
                changed()
                // The encoded songs have a soft tail. Overlap it with the next downbeat.
                // The player's native repeat remains enabled as a fallback on a slow decoder.
                repeat = scope.launch {
                    while (isActive && selected == file) {
                        val remaining = current?.audio?.remaining ?: break
                        if (remaining in 1L..1550L) {
                            start(file, true)
                            break
                        }
                        delay((remaining - 1500L).coerceIn(80L, 1000L))
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                discardIncoming()
                current?.let {
                    it.weight = 1f
                    runCatching { adjust() }
                }
            }
        }
    }

    fun pause() {
        cancel()
        selected = null
        current?.let {
            it.weight = 0f
            runCatching { it.audio.volume(0f); it.audio.pause() }.onFailure { clear() }
        }
    }

    fun clear() {
        selected = null
        cancel()
        val previous = current
        current = null
        runCatching { previous?.audio?.close() }
        if (previous != null) changed()
    }
}
