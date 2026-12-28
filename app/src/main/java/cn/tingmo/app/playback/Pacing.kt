package cn.tingmo.app

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Milliseconds of existing near-silence on the two sides of one audio file. */
data class Edges(val head: Int, val tail: Int)

object Pacing {
    const val NORMAL = 2
    val labels = listOf("原音", "紧凑", "自然", "舒缓")
    private val closing = "”’」』＂\"'）)]】》〉"
    private val stop = "。！？!?．."
    private val breath = "，,、；;"

    // Quoted terms can occupy their own script row even in the middle of a sentence.
    // Only join proven neighbours. A saved, muted or unselected row must stay a boundary.
    internal fun continues(a: Cue, b: Cue): Boolean =
        a.start >= 0 &&
            b.start == a.start + a.text.length &&
            b.id == a.id + 1 &&
            a.role == b.role &&
            a.mood == b.mood &&
            (a.dub?.target ?: a.lang) == (b.dub?.target ?: b.lang) &&
            a.pause == 0 &&
            a.hints.pauses.none { it.first == a.text.length } &&
            a.clip != SILENT_CLIP &&
            b.clip != SILENT_CLIP &&
            target(a, b) == 0 &&
            (a.transcript == a.text || !hasBreak(a.transcript))

    private fun hasBreak(text: String): Boolean {
        val end = text.trimEnd { it in closing || it.isWhitespace() }.lastOrNull() ?: return true
        return end in stop || end in breath || end in "…—─:："
    }

    private fun target(a: Cue, b: Cue): Int {
        val left = a.text.trimEnd()
        val end = left.trimEnd { it in closing || it.isWhitespace() }.lastOrNull() ?: return 0
        val turn = a.role != b.role
        val newLine = a.start >= 0 && b.start > a.start + a.text.length
        val quoted = left.last() in closing
        return when {
            end in "…—─" -> 510
            end in ":：" -> 260
            end in breath -> if (turn) 225 else 160
            end in stop ->
                when {
                    newLine && turn -> 480
                    newLine -> 420
                    turn -> 365
                    else -> 325
                }
            quoted && turn && !newLine -> 160
            newLine -> if (turn) 420 else 360
            turn -> 150
            else -> 0
        }
    }

    fun padding(a: Cue, b: Cue, prev: Edges?, next: Edges?, mode: Int): Long {
        // A manual or model-authored final pause is already rendered by the speech provider.
        if (mode == 0 || a.pause > 0) return 0
        val percent =
            when (mode) {
                1 -> 70
                3 -> 145
                else -> 100
            }
        val desired = target(a, b) * percent / 100
        val present = (prev?.tail ?: 50) + (next?.head ?: 50)
        return (desired - present).coerceAtLeast(0).toLong()
    }

    const val MAX_GAP = 1000
    const val LONG_SILENCE_MS = 1100L

    // Media3 trims long rests before its speed processor. Protect the requested real-time gap.
    fun canShorten(minimum: Int, speed: Float, expression: Boolean): Boolean {
        val fastest = if (expression) (0..9).maxOf(::moodSpeed) else 1f
        return minimum * (speed * fastest).coerceIn(.5f, 2.2f) < LONG_SILENCE_MS - 1
    }

    fun legacyGap(mode: Int) = when (mode) {
        0 -> 0
        1 -> 225
        3 -> 475
        else -> 325
    }

    // The silence media source plays at the following cue's speed. Count both recorded
    // edges in real time, then convert just the missing rest back to the media clock.
    internal fun minimumPadding(
        a: Cue, b: Cue, prev: Edges?, next: Edges?, minimum: Int, speed: Float, expression: Boolean,
    ): Long {
        val pause = target(a, b)
        if (minimum <= 0 || pause == 0 || a.pause > 0 || a.clip == SILENT_CLIP || b.clip == SILENT_CLIP) return 0
        fun rate(c: Cue) = (speed * if (expression) moodSpeed(c.mood) else 1f).coerceIn(.5f, 2.2f)
        val rest = minimum * minOf(325, pause) / 325f - (prev?.tail ?: 0) / rate(a)
        return kotlin.math.ceil(rest * rate(b) - (next?.head ?: 0)).toLong().coerceAtLeast(0)
    }

    fun times(
        lines: List<Cue>, edges: List<Edges?>, mode: Int,
        minimum: Int = -1, speed: Float = 1f, expression: Boolean = false,
    ): List<Long> {
        require(lines.size == edges.size)
        val result = ArrayList<Long>(lines.size + 1)
        var time = 0L
        lines.forEachIndexed { i, c ->
            if (i > 0) {
                time += if (minimum < 0 && speed == 1f) padding(lines[i - 1], c, edges[i - 1], edges[i], mode)
                else minimumPadding(
                    lines[i - 1], c, edges[i - 1], edges[i],
                    if (minimum < 0) legacyGap(mode) else minimum, speed, expression,
                )
            }
            result.add(time)
            time += c.duration
        }
        result.add(time)
        return result
    }
}

/** Running RMS in 5 ms windows. No copies of decoded chapters are kept. */
class EdgeMeter(rate: Int, private val channels: Int) {
    private val window = (rate / 200).coerceAtLeast(1) * channels
    private var count = 0
    private var sum = 0L
    private var first = -1
    private var last = 0
    private var windows = 0

    fun accept(data: ByteBuffer) {
        data.order(ByteOrder.LITTLE_ENDIAN)
        while (data.remaining() >= 2) {
            val sample = data.short.toInt()
            sum += sample * sample
            if (++count == window) {
                if (sum > 120L * 120 * window) {
                    if (first < 0) first = windows
                    last = windows + 1
                }
                windows++
                count = 0
                sum = 0
            }
        }
    }

    fun result(): Edges {
        if (first < 0) return Edges(windows * 5, windows * 5)
        return Edges(first * 5, (windows - last) * 5)
    }
}
