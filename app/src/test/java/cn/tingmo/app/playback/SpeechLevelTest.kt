package cn.tingmo.app

import java.io.*
import java.nio.*
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class SpeechLevelTest {
    private fun meter(values: IntArray) = SpeechLevel().apply { values.forEach { add(it) } }

    @Test
    fun gatedLevelIgnoresTrailingPauseAndRespectsQuietFloor() {
        val rng = Random(62)
        val data = IntArray(96000) { rng.nextInt(-9000, 9000) }
        val live = meter(data)
        val quiet = meter(data.map { it / 4 }.toIntArray())
        assertEquals(12.04, live.loudness() - quiet.loudness(), .05)
        assertEquals(live.loudness(), meter(data + IntArray(144000)).loudness(), .5)
        for (m in listOf(live, quiet)) assertTrue(m.gain() in .099..3.982)
        assertEquals(1.0, meter(IntArray(56000)).gain(), 0.0)
        assertEquals(1.0, meter(IntArray(48000) { it % 7 - 3 }).gain(), 0.0)
        assertEquals(1.0, meter(data.copyOf(100)).gain(), 0.0)
        assertTrue(meter(data.copyOf(7000)).loudness().isFinite())
        for (x in listOf(-32768, 32767, 30000, -30000)) assertTrue(
            abs(SpeechLevel.scale(x, 4.0)) <= 29000
        )
    }

    @Test
    fun sourceIsUnmodifiedAndOutputTimeAndGainAreStable() {
        val dir = java.nio.file.Files.createTempDirectory("level").toFile()
        val source = File(dir, "in.wav")
        val dest = File(dir, "out.wav")
        val rng = Random(923)
        val samples = IntArray(72000) { rng.nextInt(-11000, 11000) }
        try {
            for (divisor in listOf(1, 4)) {
                val pcm = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                samples.forEach { pcm.putShort((it / divisor).toShort()) }
                val input = Pcm(48000, pcm.array(), 0).wav()
                source.writeBytes(input)
                ArchiveAudio.levelClip(source, dest)
                assertArrayEquals(input, source.readBytes())
                assertEquals(source.length(), dest.length())
                val read = ByteBuffer.wrap(dest.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                read.position(44)
                assertEquals(
                    SpeechLevel.TARGET,
                    meter(IntArray(samples.size) { read.short.toInt() }).loudness(),
                    .05,
                )
            }
        } finally {
            source.delete()
            dest.delete()
            dir.delete()
        }
    }
}
