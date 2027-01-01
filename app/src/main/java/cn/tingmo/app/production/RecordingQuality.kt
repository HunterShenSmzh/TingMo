package cn.tingmo.app

import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

internal enum class AudioConcern(val label: String) {
    GAP("异常静音"),
    LEVEL("音量突变"),
    END("疑似截断"),
}

internal data class AudioEvidence(val type: AudioConcern, val detail: String)

/** Content-only measurements. Changes in text or neighbours never require decoding again. */
internal data class TakeStats(
    val duration: Int,
    val head: Int,
    val tail: Int,
    val gapStart: Int,
    val gap: Int,
    val voiced: Int,
    val level: Double,
    val abrupt: Boolean,
    val stepAt: Int,
    val stepDb: Int,
)

/** Mono 48 kHz PCM16, as produced by ArchiveAudio.inspect. No samples are retained. */
internal class TakeMeter {
    private val meter = SpeechLevel()
    private var count = 0
    private var square = 0L
    private var recent = 0L
    private var previous = 0L
    private var first = -1
    private var last = 0
    private var active = 0
    private var gap = 0
    private var gapStart = 0
    private var lastSample = 0
    private var blockPower = 0L
    private var voicedFrames = 0
    private val blocks = LongArray(4)
    private var step = 0
    private var stepAt = 0

    fun accept(pcm: ByteBuffer) {
        while (pcm.hasRemaining()) {
            val value = pcm.short.toInt()
            meter.add(value)
            lastSample = value
            square += value * value
            count++
            if (count % 480 == 0) {
                frame(square, count / 48)
                previous = recent
                recent = square
                square = 0L
            }
        }
    }

    private fun frame(power: Long, end: Int) {
        // About -50 dBFS. Keep just the longest *interior* quiet interval.
        if (power > 480L * 104 * 104) {
            if (first < 0) first = end - 10
            else if (end - 10 - last > gap) {
                gap = end - 10 - last
                gapStart = last
            }
            last = end
            active += 10
            voicedFrames++
            blockPower += power
        }
        // Require two sustained 300 ms blocks on each side. A click or a breath is insufficient.
        if (end % 300 != 0) return
        val i = end / 300 - 1
        blocks[i % 4] = if (voicedFrames >= 22) blockPower / voicedFrames else 0L
        if (blocks.all { it > 0 }) {
            val a = blocks[(i + 1) % 4]
            val b = blocks[(i + 2) % 4]
            val c = blocks[(i + 3) % 4]
            val d = blocks[i % 4]
            fun delta(x: Long, y: Long) = 10 * log10(x.toDouble() / y)
            val change = delta(c + d, a + b).roundToInt()
            if (abs(change) > abs(step) && abs(delta(a, b)) <= 4 && abs(delta(c, d)) <= 4) {
                step = change
                stepAt = end - 600
            }
        }
        blockPower = 0L
        voicedFrames = 0
    }

    fun finish(): TakeStats {
        require(count > 0)
        val ms = count / 48
        val rest = count % 480
        if (rest >= 48) frameRemainder(ms, rest)
        val sustained = minOf(recent, previous) > 480L * 580 * 580
        val sudden = sustained && abs(lastSample) >= 800 && ms - last <= 10
        return TakeStats(ms, first.coerceAtLeast(0), ms - last, gapStart, gap, active,
            meter.loudness().coerceAtLeast(-100.0), sudden, stepAt, step)
    }

    private fun frameRemainder(ms: Int, rest: Int) {
        if (square > rest * 104L * 104) {
            if (first < 0) first = ms - rest / 48
            active += rest / 48
            last = ms
        }
    }
}

private fun secs(ms: Int) = String.format(Locale.ROOT, "%.1f 秒", ms / 1000.0)
private fun List<Double>.median(): Double {
    val sorted = sorted()
    return (sorted[(size - 1) / 2] + sorted[size / 2]) / 2
}

internal data class VoiceReference(val level: Double, val spread: Double, val msPerChar: Double?)
internal data class VoiceGroup(val role: String, val language: String)
internal data class MeasuredLine(val group: VoiceGroup, val units: Int, val stats: TakeStats, val rate: Int)

internal fun referenceVoices(lines: List<MeasuredLine>): Map<VoiceGroup, VoiceReference> = buildMap {
    val usable = lines.filter { it.stats.voiced >= 400 && it.stats.level > -50 && it.stats.gap < 1800 }
    for ((group, takes) in usable.groupBy { it.group }) {
        if (takes.size < 5) continue
        val level = takes.map { it.stats.level }.median()
        val spread = takes.map { abs(it.stats.level - level) }.median()
        val speeds = takes.filter { it.units >= 6 }.map {
            (it.stats.duration - it.stats.head - it.stats.tail) * (it.rate / 100.0) / it.units
        }
        put(group, VoiceReference(level, spread, if (speeds.size >= 5) speeds.median() else null))
    }
}

internal fun recordingConcerns(
    cue: Cue,
    next: Cue?,
    measured: MeasuredLine,
    reference: VoiceReference?,
): List<AudioEvidence> = buildList {
    val s = measured.stats
    val words = cue.transcript
    val dramatic = words.any { it in "…—" } || "..." in words ||
        cue.hints.pauses.isNotEmpty() || words.contains("[pause ", ignoreCase = true)
    val express = cue.mood != 0 || words.any { it in "！!" } ||
        listOf("低声", "轻声", "耳语", "小声", "大喊").any { it in words }
    val gapLimit = if (dramatic) 4500 else 2200
    val quiet = s.voiced < 30 && s.level < -56
    val silence = when {
        quiet -> "整句 ${secs(s.duration)} 几乎没有声音"
        s.gap >= gapLimit -> "句内 ${secs(s.gapStart)} 处静音 ${secs(s.gap)}"
        s.head >= maxOf(2500, gapLimit) -> "开头静音 ${secs(s.head)}"
        s.tail >= maxOf(2500, gapLimit) + cue.pause.coerceIn(0, 9) * 100 -> "结尾静音 ${secs(s.tail)}"
        else -> null
    }
    if (silence != null) add(AudioEvidence(AudioConcern.GAP, silence))
    if (quiet) return@buildList

    val extra = if (express) 5 else 0
    if (abs(s.stepDb) >= 15 + extra) {
        val direction = if (s.stepDb > 0) "升高" else "降低"
        add(AudioEvidence(AudioConcern.LEVEL, "句内 ${secs(s.stepAt)} 附近音量${direction}约 ${abs(s.stepDb)} dB"))
    } else if (reference != null && s.voiced >= 350) {
        val diff = s.level - reference.level
        if (abs(diff) >= maxOf(10.0 + extra, 4.5 * reference.spread)) {
            val direction = if (diff > 0) "高" else "低"
            add(AudioEvidence(AudioConcern.LEVEL,
                "比同角色、同语言的通常响度${direction} ${abs(diff).roundToInt()} LU"))
        }
    }

    // Cuts between two halves of one continuously spoken phrase can be fully voiced.
    if (next != null && Pacing.continues(cue, next)) return@buildList
    val actual = s.duration - s.head - s.tail
    val expected = reference?.msPerChar?.let { it * measured.units * 100 / measured.rate }
    val short = measured.units >= 7 && expected != null && actual < .52 * expected
    val veryShort = measured.units >= 12 && actual < measured.units * 35
    val cut = s.abrupt && measured.units >= 5 || s.tail <= 45 && short
    if (actual >= 40 && (veryShort || cut)) {
        val reason = when {
            veryShort -> "${measured.units} 个文字或数字仅有 ${secs(actual)}，请核对句尾"
            short -> "句尾仍有声音，时长明显短于同角色的相近台词"
            else -> "录音在较强的声音中结束，请试听句尾"
        }
        add(AudioEvidence(AudioConcern.END, reason))
    }
}
