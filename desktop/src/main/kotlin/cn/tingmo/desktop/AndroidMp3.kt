package cn.tingmo.desktop

import java.nio.ByteBuffer

// Mirror services-mp3.cjs in the isolated migration process. A book can contain
// thousands of independent clips. Never start a decoder for each one on import.
private val highRates = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
private val lowRates = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
private val clocks = intArrayOf(44100, 48000, 32000)

private fun ByteArray.octet(i: Int) = this[i].toInt() and 255

// An ID3 tag may include text, a picture or a private URL. Read only its size
// and optional footer. Never copy it into the desktop library.
private fun startOfAudio(raw: ByteArray): Int? {
    if (raw[0] != 73.toByte() || raw[1] != 68.toByte() || raw[2] != 51.toByte()) return 0
    val version = raw.octet(3)
    val flags = raw.octet(5)
    if (version !in 2..4 || raw.octet(4) == 255 || flags and (255 ushr version) != 0) return null
    var size = 0
    for (i in 6..9) {
        val digit = raw.octet(i)
        if (digit > 127) return null
        size = size * 128 + digit
    }
    var start = 10 + size
    if (version == 4 && flags and 16 != 0) {
        if (start + 10 >= raw.size || raw.decodeToString(start, start + 3) != "3DI") return null
        for (i in 3..9) if (raw[start + i] != raw[i]) return null
        start += 10
    }
    return start.takeIf { it <= MOBILE_MB && it < raw.size }
}

internal fun mobileMp3(raw: ByteArray): MobileSound? {
    if (raw.size !in 12..(24 * MOBILE_MB)) return null
    val input = ByteBuffer.wrap(raw)
    val start = startOfAudio(raw) ?: return null
    var end = raw.size
    var pos = start
    var rate = 0
    var samples = 0
    var count = 0
    var reservoir = 0
    var tagSamples = 0
    var declaredFrames: Int? = null
    var declaredBytes: Int? = null
    val mono = pos + 4 <= end && raw.octet(pos + 3) and 192 == 192
    while (pos < end) {
        if (end - pos == 128 && raw.decodeToString(pos, pos + 3) == "TAG") {
            end = pos
            break
        }
        if (pos + 4 > end) return null
        val header = input.getInt(pos)
        if (header ushr 21 != 2047 || (header ushr 17) and 3 != 1 || header and 3 == 2) return null
        val version = (header ushr 19) and 3
        if (version == 1 || (header and 192 == 192) != mono) return null
        val mpeg1 = version == 3
        val kbps =
            (if (mpeg1) highRates else lowRates).getOrNull((header ushr 12) and 15) ?: return null
        val base = clocks.getOrNull((header ushr 10) and 3) ?: return null
        val next = base / (if (mpeg1) 1 else if (version == 2) 2 else 4)
        if (kbps == 0 || rate != 0 && rate != next) return null
        rate = next
        val size = (if (mpeg1) 144000 else 72000) * kbps / rate + ((header ushr 9) and 1)
        val side = pos + (if (header and 65536 != 0) 4 else 6)
        val payload =
            side +
                (if (mono) {
                    if (mpeg1) 17 else 9
                } else if (mpeg1) 32 else 17)
        if (pos + size > end || payload > pos + size) return null
        // A standalone recording must not refer back into another clip.
        val back = if (mpeg1) (input.getShort(side).toInt() and 65535) ushr 7 else raw.octet(side)
        if (back > reservoir) return null
        reservoir = minOf(511, reservoir + pos + size - payload)
        val step = if (mpeg1) 1152 else 576
        if (count == 0 && payload + 4 <= pos + size) {
            if (size >= 40 && input.getInt(pos + 36) == 0x56425249) { // VBRI
                if (size < 54) return null
                declaredBytes = input.getInt(pos + 46)
                declaredFrames = input.getInt(pos + 50)
                tagSamples = step
            }
            when (input.getInt(payload)) {
                0x58696e67,
                0x496e666f -> { // Xing / Info
                    if (tagSamples > 0 || payload + 8 > pos + size) return null
                    val fields = input.getInt(payload + 4)
                    if (fields !in 0..15) return null
                    var at = payload + 8
                    fun number(): Int? {
                        if (at + 4 > pos + size) return null
                        at += 4
                        return input.getInt(at - 4)
                    }
                    if (fields and 1 != 0) declaredFrames = number() ?: return null
                    if (fields and 2 != 0) declaredBytes = number() ?: return null
                    if (fields and 4 != 0) at += 100
                    if (fields and 8 != 0) at += 4
                    if (at > pos + size) return null
                    tagSamples = step
                }
            }
        }
        pos += size
        samples += step
        count++
        if ((samples * 24000L + rate - 1) / rate + 128 > 8 * MOBILE_MB) return null
    }
    if (count < 2 || declaredBytes != null && declaredBytes != end - start) return null
    if (declaredFrames != null && declaredFrames !in (count - 1)..count) return null
    // The bounded desktop decoder will check the frame count again before
    // decoding. Its exact PCM duration can differ slightly due to gapless tags.
    val value = ("\u0000TingMoMobile\u0000" + samples.toString().padStart(8, '0')).toByteArray()
    val tagged = ByteBuffer.allocate(20 + value.size + end - start)
    tagged.put("ID3".toByteArray()).put(3)
    tagged.position(9)
    tagged.put((10 + value.size).toByte()).put("TXXX".toByteArray()).putInt(value.size).putShort(0)
    tagged.put(value).put(raw, start, end - start)
    val ms = ((samples - tagSamples) * 1000L + rate / 2) / rate
    return MobileSound(tagged.array(), "mp3", ms, native = true)
}
