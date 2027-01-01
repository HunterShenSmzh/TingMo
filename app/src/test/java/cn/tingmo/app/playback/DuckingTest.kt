package cn.tingmo.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class DuckingTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun delayedPcmDoesNotTouchTheBufferOrDuckBeforePlaybackReachesIt() {
        val pcm = ByteBuffer.allocateDirect(3844).order(ByteOrder.LITTLE_ENDIAN)
        pcm.position(4)
        for (i in 0 until 960) pcm.putShort(4 + i * 4 + 2, 2500)
        val tap = VoiceActivity()
        tap.scan(pcm, 1500000, 48000, 2)
        assertEquals(4, pcm.position())
        assertEquals(3844, pcm.limit())
        assertEquals(2500, pcm.getShort(6).toInt())
        tap.position(1200000)
        assertFalse(tap.speaking)
        tap.position(1450000)
        assertTrue(tap.speaking)
        tap.position(1700000)
        assertFalse(tap.speaking)
        tap.position(1500000 + 5120000)
        assertFalse(tap.speaking)
        tap.clear()
        tap.position(1500000)
        assertFalse(tap.speaking)
    }

    @Test fun smoothAttackHoldReversalAndDisableNeverJump() {
        val envelope = DuckEnvelope()
        fun step(speech: Boolean, depth: Int): Float {
            val before = envelope.gain
            val next = envelope.step(speech, depth, 16)
            assertTrue(kotlin.math.abs(before - next) < .061f)
            return next
        }
        repeat(30) { assertEquals(1f, step(true, 0), 0f) }
        repeat(15) { step(true, 3) }
        assertEquals(.4f, envelope.gain, .0001f)
        repeat(25) { assertEquals(.4f, step(false, 3), .0001f) }
        repeat(40) { step(false, 3) }
        assertTrue(envelope.gain in 0.55f..0.90f)
        repeat(8) { step(true, 3) }
        repeat(90) { step(true, 0) }
        assertEquals(1f, envelope.gain, 0f)
        for (d in 1..3) {
            repeat(20) { step(true, d) }
            assertEquals(1f - d * .2f, envelope.gain, .0001f)
            repeat(110) { step(false, d) }
            assertEquals(1f, envelope.gain, 0f)
        }
    }

    @Test fun offlineMixOnlyDucksBedsAndSongsLeavingVoiceAndActionsUntouched() {
        val file = tmp.newFile("voice.wav")
        val bytes = ByteBuffer.allocate(96000 * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(48000) { bytes.putShort(2500) }
        file.writeBytes(Pcm(48000, bytes.array(), 0).wav())
        val tracks = SoundPack.entries.map { MixSpan(it.name, it, 0, 4000, 1f, 0, 0) }
        val data = TrackSamples(ShortArray(48000 * 4) { 1000 })
        mixTracks(file, tracks, {}, 2) { data }
        val result = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        fun sample(ms: Int) = result.getShort(44 + 96 * ms).toInt()
        assertEquals(5500, sample(0))
        assertEquals(4700, sample(750))
        assertEquals(2200, sample(1250))
        assertEquals(3000, sample(3200))
        assertEquals(44 + 96000 * 4, result.limit())
    }

    @Test fun scanCostOnTenMinutesOfPcm() {
        val silent = ByteBuffer.allocateDirect(1920)
        val tap = VoiceActivity()
        val start = System.nanoTime()
        repeat(30000) {
            tap.scan(silent, it * 20000L, 48000, 1)
            tap.position(it * 20000L)
        }
        println("PCM probe 600s, elapsed microseconds=" + (System.nanoTime() - start) / 1000)
        assertFalse(tap.speaking)
    }
}
