package cn.tingmo.app

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Fish accepts inline WAV data as MessagePack bin, not a JSON base64 string. */
internal fun fishReferenceBody(text: String, format: String, wav: ByteArray, transcript: String): ByteArray {
    require(format == "pcm" || format == "mp3")
    require(transcript.isNotBlank() && transcript.length <= 400 && wav.size in 96044..960044)
    val buffer = ByteArrayOutputStream()
    val data = DataOutputStream(buffer)
    fun string(s: String) {
        val bytes = s.toByteArray()
        data.writeByte(0xdb) // str32
        data.writeInt(bytes.size)
        data.write(bytes)
    }
    data.writeByte(if (format == "pcm") 0x84 else 0x83)
    string("text")
    string(text)
    string("format")
    string(format)
    if (format == "pcm") {
        string("sample_rate")
        data.writeByte(0xcd)
        data.writeShort(24000)
    }
    string("references")
    data.writeByte(0x91)
    data.writeByte(0x82)
    string("text")
    string(transcript)
    string("audio")
    data.writeByte(0xc6)
    data.writeInt(wav.size)
    data.write(wav)
    return buffer.toByteArray()
}

internal val CustomVoice.fishReference
    get() = id.isEmpty() && ref.isNotEmpty() && sourceId == "shelf:$ref" && transcript.isNotBlank()
