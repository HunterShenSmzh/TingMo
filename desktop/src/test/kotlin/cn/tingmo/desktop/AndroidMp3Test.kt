package cn.tingmo.desktop

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidMp3Test {
    private fun frame(
        code: Int = 0xa4,
        length: Int = 288,
        version: Int = 0xf3,
        mono: Boolean = true,
    ) =
        ByteArray(length).apply {
            this[0] = -1
            this[1] = version.toByte()
            this[2] = code.toByte()
            this[3] = if (mono) 0xc0.toByte() else 0
        }

    @Test
    fun nativeFramesKeepTheOriginalClockWithoutEitherTag() {
        val first = frame()
        val body = first + frame(0x84, 192) + first
        val header = byteArrayOf(73, 68, 51, 4, 0, 0, 0, 0, 0, 7)
        val raw = header + "private".toByteArray() + body + "TAG".toByteArray() + ByteArray(125)
        val clip = requireNotNull(mobileMp3(raw))
        assertEquals(72L, clip.ms)
        assertTrue(clip.native)
        assertEquals("mp3", clip.extension)
        assertEquals("\u0000TingMoMobile\u000000001728", clip.data.decodeToString(20, 42))
        assertArrayEquals(body, clip.data.copyOfRange(42, clip.data.size))
        assertFalse(clip.data.decodeToString().contains("private"))
        val stereo = frame(0x90, 417, 0xfb, false)
        assertEquals(52L, requireNotNull(mobileMp3(stereo + stereo)).ms)
        val low = frame(0x44, 192, 0xe3)
        assertEquals(96L, requireNotNull(mobileMp3(low + low)).ms)
    }

    @Test
    fun malformedTagsMixedStreamsAndTruncationAreSkipped() {
        val one = frame()
        val valid = one + one
        val tag = byteArrayOf(73, 68, 51, 4, 0, 0, 0, 0, 0, 0)
        for (invalid in
            listOf(
                ByteArray(0),
                one,
                valid.copyOf(valid.size - 1),
                valid + byteArrayOf(0),
                "file:///sample".toByteArray() + valid,
                valid + "TAG".toByteArray() + ByteArray(124),
                tag + tag + valid,
                tag.clone().apply { this[7] = -1 } + valid,
                tag.clone().apply { this[5] = 16 } + valid,
                frame(version = 0xeb) + one,
                frame(0x04) + one,
                frame(0xac) + one,
                frame(0xf4) + one,
                frame().apply { this[4] = 1 } + one,
                one + frame(mono = false),
                one + frame(0xa0, 313),
                one + frame().apply { this[3] = 2 },
            )) assertNull(mobileMp3(invalid))
    }

    @Test
    fun xingRejectsMissingWholeFramesAndWrongByteCount() {
        val one = frame()
        val raw = one + one + one
        val buf = ByteBuffer.wrap(raw)
        buf.position(13)
        buf.put("Xing".toByteArray()).putInt(3).putInt(2).putInt(raw.size)
        assertEquals(48L, requireNotNull(mobileMp3(raw)).ms)
        assertNull(mobileMp3(raw.copyOf(576)))
        buf.putInt(21, 8)
        assertNull(mobileMp3(raw))
        buf.putInt(21, 2).putInt(25, 10)
        assertNull(mobileMp3(raw))
    }

    @Test
    fun lowBitrateStillCannotExceedTheDecodedAudioLimit() {
        val one = frame(0x14, 24)
        val long = ByteArray(15000 * one.size) { one[it % one.size] }
        assertNull(mobileMp3(long))
    }
}
