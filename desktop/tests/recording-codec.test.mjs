import test from 'node:test'
import assert from 'node:assert/strict'
import { encodeMp3, decodeMp3 } from '../shell/recording-codec.cjs'
import { waveInfo } from '../shell/recordings.cjs'
import { encodeWave } from '../ui/pcm.mjs'

const impulse = (sampleRate, frames) => {
  const channel = new Float32Array(frames)
  channel[Math.floor(frames / 2)] = 0.8
  return Buffer.from(encodeWave({ sampleRate, channels: [channel] }))
}

test('rejects invalid, partial, non-PCM and stereo sources before opening a converter', async () => {
  const original = impulse(24000, 4096)
  for (const input of [null, 'file:///voice.wav', Buffer.alloc(0), original.subarray(0, -1)]) {
    await assert.rejects(encodeMp3(input), /PCM WAV/)
  }
  for (const [index, value] of [
    [20, 3],
    [22, 2],
    [24, 0],
    [32, 4],
    [34, 8],
    [40, 0],
  ]) {
    const bad = Buffer.from(original)
    bad.writeUInt16LE(value, index)
    await assert.rejects(encodeMp3(bad), /PCM WAV/)
  }
})

test('arbitrary containers, playlists and unknown tags never enter the decoder', async () => {
  for (const raw of [
    null,
    Buffer.alloc(0),
    impulse(24000, 800),
    Buffer.from('ID3' + 'x'.repeat(100)),
    Buffer.from('#EXTM3U\nhttps://audio.example/track.mp3'),
  ]) {
    await assert.rejects(decodeMp3(raw), /MP3 录音不完整/)
  }
})

test('missing FFmpeg gives an actionable error without a process or path dump', async () => {
  const original = process.env.PATH
  try {
    process.env.PATH = ''
    await assert.rejects(encodeMp3(impulse(24000, 100)), /MP3 录音需要本机 FFmpeg/)
  } finally {
    if (original === undefined) delete process.env.PATH
    else process.env.PATH = original
  }
})

if (process.env.TINGMO_TEST_FFMPEG === '1') {
  test('real MP3 round trips trim leading delay and tail padding, including very short cues', async () => {
    for (const [rate, frames] of [
      [16000, 1],
      [22050, 127],
      [24000, 24000 * 36 + 5],
      [32000, 2112],
      [44100, 44101],
      [48000, 911],
    ]) {
      const original = impulse(rate, frames)
      const mp3 = await encodeMp3(original)
      assert.equal(mp3.toString('ascii', 0, 3), 'ID3')
      if (frames > rate) assert.ok(mp3.length < original.length / 2)
      const restored = await decodeMp3(mp3)
      assert.deepEqual(waveInfo(restored), { sampleRate: rate, frames })
      let peak = 0,
        level = 0
      for (let i = 0; i < frames; i++) {
        const sample = Math.abs(restored.readInt16LE(44 + i * 2))
        if (sample > level) {
          peak = i
          level = sample
        }
      }
      assert.ok(level > 1000)
      assert.equal(peak, Math.floor(frames / 2))
    }
  })

  test('RIFF metadata is discarded and nonstandard rates retain duration after resampling', async () => {
    for (const [rate, output] of [
      [8000, 24000],
      [11025, 24000],
      [96000, 48000],
    ]) {
      const original = impulse(rate, rate)
      const extra = Buffer.from('JUNK\x08\x00\x00\x00metadata', 'latin1')
      const input = Buffer.concat([original.subarray(0, 36), extra, original.subarray(36)])
      input.writeUInt32LE(input.length - 8, 4)
      const mp3 = await encodeMp3(input)
      assert.equal(mp3.includes('metadata'), false)
      assert.deepEqual(waveInfo(await decodeMp3(mp3)), { sampleRate: output, frames: output })
    }
  })

  test('private MP3 recordings reject truncation, inconsistent lengths and damaged frame headers', async () => {
    const mp3 = await encodeMp3(impulse(24000, 5333))
    const offset = 10 + mp3[9]
    await assert.rejects(decodeMp3(mp3.subarray(0, -1)), /MP3 录音不完整/)
    for (const index of [0, offset - 8, offset, offset + 2, offset + 288]) {
      const broken = Buffer.from(mp3)
      broken[index] ^= 0xff
      await assert.rejects(decodeMp3(broken), /MP3 录音不完整/)
    }
  })
}
