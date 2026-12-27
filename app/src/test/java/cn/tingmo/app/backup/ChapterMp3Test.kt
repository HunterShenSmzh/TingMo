package cn.tingmo.app

import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun sine(rate: Int, ms: Int, hz: Int): ByteArray {
    val pcm = ByteBuffer.allocate(2 * (rate * ms / 1000)).order(ByteOrder.LITTLE_ENDIAN)
    repeat(pcm.capacity() / 2) { pcm.putShort((sin(it * 2.0 * Math.PI * hz / rate) * 13000).toInt().toShort()) }
    return Pcm(rate, pcm.array(), 0).wav()
}

class ChapterMp3Test {
    @get:Rule val dir = TemporaryFolder()

    @Test fun sampleRatesAndCorruption() {
        val pack = dir.newFile("all.mp3")
        val parts = mutableListOf<ChapterMp3.Slice>()
        pack.outputStream().use { out ->
            for (rate in listOf(24000, 48000, 44100, 16000, 22050, 32000)) {
                val wav = dir.newFile("$rate.wav")
                wav.writeBytes(sine(rate, 523, 601))
                parts += ChapterMp3.encode(wav, out, pack.length())
                assertTrue(parts.last().duration in 523..595)
            }
        }
        ChapterMp3.verify(pack, parts)
        RandomAccessFile(pack, "rw").use {
            it.seek(parts[1].start + 200)
            val byte = it.read()
            it.seek(it.filePointer - 1)
            it.write(byte xor 1)
        }
        assertTrue(runCatching { ChapterMp3.verify(pack, parts) }.isFailure)
    }
}
