package cn.tingmo.app

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** Fixed storage on the renderer thread. Audio can be queued well before it becomes audible. */
internal class VoiceActivity {
    private val bins = LongArray(512) { Long.MIN_VALUE }
    @Volatile var enabled = false
    @Volatile var speaking = false
        private set

    fun clear() {
        bins.fill(Long.MIN_VALUE)
        speaking = false
    }

    // Absolute reads only. No PCM copies, allocation, locks or dispatcher hops on the audio path.
    fun scan(buffer: ByteBuffer, timeUs: Long, hz: Int, channels: Int) {
        if (hz <= 0 || channels !in 1..2 || timeUs < 0) return
        val start = buffer.position()
        val frames = buffer.remaining() / (2 * channels)
        val stride = (hz / 4000).coerceAtLeast(1)
        val chunk = (hz / 100).coerceAtLeast(1)
        var frame = 0
        while (frame < frames) {
            val end = minOf(frames, frame + chunk)
            var count = 0
            var i = frame
            while (i < end) {
                val at = start + i * channels * 2
                if (buffer.get(at + 1).toInt() !in -2..1 ||
                    channels == 2 && buffer.get(at + 3).toInt() !in -2..1) {
                    if (++count == 2) {
                        val bin = (timeUs + frame * 1000000L / hz) / 10000L
                        bins[bin.toInt() and 511] = bin
                        break
                    }
                }
                i += stride
            }
            frame = end
        }
    }

    fun position(timeUs: Long) {
        if (timeUs < 0) return
        val bin = timeUs / 10000L
        // Small lookahead for attack. The hold below bridges short gaps between syllables.
        for (b in bin - 6..bin + 10) {
            if (bins[b.toInt() and 511] == b) {
                speaking = true
                return
            }
        }
        speaking = false
    }
}

/** Smoothstep ramps start at the current gain, including a strength change mid-fade. */
internal class DuckEnvelope {
    private var hold = 0
    private var target = 1f
    private var from = 1f
    private var elapsed = 0
    private var duration = 0
    var gain = 1f
        private set
    val moving get() = elapsed < duration

    fun step(voice: Boolean, strength: Int, ms: Int): Float {
        hold = when {
            strength == 0 -> 0
            voice -> 440
            else -> (hold - ms).coerceAtLeast(0)
        }
        val next = if (hold == 0) 1f else 1f - strength.coerceIn(0, 3) * .2f
        if (next != target) {
            target = next
            from = gain
            elapsed = 0
            duration = if (next < gain) 240 else 1200
        }
        if (moving) {
            elapsed = minOf(duration, elapsed + ms)
            val t = elapsed.toFloat() / duration
            gain = if (moving) from + (target - from) * t * t * (3f - 2f * t) else target
        }
        return gain
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class VoiceSink(sink: AudioSink, private val activity: VoiceActivity) : ForwardingAudioSink(sink) {
    private var rate = 0
    private var channels = 0
    private var retry = false

    override fun configure(format: Format, size: Int, outputChannels: IntArray?) {
        super.configure(format, size, outputChannels)
        rate = if (format.pcmEncoding == C.ENCODING_PCM_16BIT) format.sampleRate else 0
        channels = format.channelCount
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, count: Int): Boolean {
        if (!retry && activity.enabled) activity.scan(buffer, presentationTimeUs, rate, channels)
        val consumed = super.handleBuffer(buffer, presentationTimeUs, count)
        retry = !consumed
        return consumed
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val pos = super.getCurrentPositionUs(sourceEnded)
        if (activity.enabled) activity.position(pos)
        return pos
    }

    override fun flush() {
        retry = false
        activity.clear()
        super.flush()
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class ReadAloudRenderers(context: Context, private val activity: VoiceActivity) :
    DefaultRenderersFactory(context) {
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean): AudioSink =
        VoiceSink(DefaultAudioSink.Builder(context).build(), activity)
}
