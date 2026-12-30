'use strict'

// Accept a single sequence of MPEG Layer III frames. Strip ID3 without parsing
// it. The decoder receives no container flags, paths or service metadata.
const high = [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320]
const low = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160]
const reject = () => {
  throw new Error('服务返回的 MP3 无效、不完整或过长。')
}

function mp3Frames(bytes) {
  if (!Buffer.isBuffer(bytes) || bytes.length > 24 * 1024 * 1024 || bytes.length < 12) reject()
  let start = 0,
    end = bytes.length
  if (bytes.toString('latin1', 0, 3) === 'ID3') {
    const tag = bytes.subarray(6, 10)
    if (![2, 3, 4].includes(bytes[3]) || tag.some((n) => n >= 128)) reject()
    start = tag.reduce((offset, n) => offset * 128 + n, 0) + 10
    if (bytes[3] === 4 && bytes[5] & 16) start += 10
    if (start > 1024 * 1024 || start >= end) reject()
  }
  let rate = 0,
    samples = 0,
    count = 0
  for (let pos = start; pos < end;) {
    if (pos + 128 === end && bytes.toString('latin1', pos, pos + 3) === 'TAG') {
      end = pos
      break
    }
    if (pos + 4 > end || bytes[pos] !== 255 || (bytes[pos + 1] & 0xe6) !== 0xe2) reject()
    const version = (bytes[pos + 1] >> 3) & 3
    const info = bytes[pos + 2]
    const mpeg1 = version === 3
    const next = [44100, 48000, 32000][(info >> 2) & 3] / (mpeg1 ? 1 : version === 2 ? 2 : 4)
    const kbps = (mpeg1 ? high : low)[info >> 4]
    if (version === 1 || !kbps || !next || (rate && next !== rate)) reject()
    rate = next
    const size = Math.floor(((mpeg1 ? 144000 : 72000) * kbps) / rate) + ((info >> 1) & 1)
    if (pos + size > end) reject()
    pos += size
    samples += mpeg1 ? 1152 : 576
    count++
  }
  const limit = (Math.ceil((samples * 24000) / rate) + 128) * 2
  if (count < 2 || limit > 16 * 1024 * 1024) reject()
  return { audio: bytes.subarray(start, end), limit, rate, samples }
}

async function decodeResponseMp3(
  bytes,
  decode = require('./recording-codec.cjs').decodeServiceMp3,
  take,
) {
  const { audio, limit } = mp3Frames(bytes)
  const pcm = await decode(audio, limit)
  if (!Buffer.isBuffer(pcm) || pcm.length > limit || pcm.length < 480 || pcm.length % 2) reject()
  // Keep only validated Layer III frames, never a provider's tags or envelope.
  // The owning recording job can save these after billing succeeds.
  if (take) take.mp3 = audio
  return pcm
}
module.exports = { mp3Frames, decodeResponseMp3 }
