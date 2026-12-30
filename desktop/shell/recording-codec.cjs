'use strict'

const { spawn } = require('node:child_process')
const { dirname } = require('node:path')
const { findEncoder } = require('./export-codecs.cjs')
const { mp3Frames, decodeResponseMp3 } = require('./services-mp3.cjs')

const maxFrames = 40_000_000
const maxMp3 = 31_000_000
const rates = [44100, 48000, 32000, 22050, 24000, 16000]
const delay = 576 + 529 // libmp3lame encoder plus the raw Layer III decoder
const invalidMp3 = '本句 MP3 录音不完整或格式不受支持，请恢复上一版或重配。'
const invalidWav = '压缩录音需要完整的单声道 16 位 PCM WAV。'

function check(ok, message = invalidMp3) {
  if (!ok) throw new Error(message)
}

// Never send a RIFF container or its optional chunks to the external decoder.
function pcm(wav) {
  check(
    Buffer.isBuffer(wav) &&
      wav.length >= 44 &&
      wav.length <= 44 + 2 * maxFrames &&
      wav.toString('latin1', 0, 4) === 'RIFF' &&
      wav.toString('latin1', 8, 12) === 'WAVE' &&
      wav.readUInt32LE(4) + 8 === wav.length,
    invalidWav,
  )
  let rate, samples
  let at = 12,
    chunks = 0
  while (at + 8 <= wav.length) {
    const kind = wav.toString('latin1', at, at + 4)
    const size = wav.readUInt32LE(at + 4)
    const begin = at + 8,
      end = begin + size
    check(end <= wav.length && ++chunks <= 256, invalidWav)
    if (kind === 'fmt ') {
      check(!rate && size >= 16, invalidWav)
      rate = wav.readUInt32LE(begin + 4)
      check(
        rate >= 8000 &&
          rate <= 192000 &&
          wav.readUInt16LE(begin) === 1 &&
          wav.readUInt16LE(begin + 2) === 1 &&
          wav.readUInt32LE(begin + 8) === rate * 2 &&
          wav.readUInt16LE(begin + 12) === 2 &&
          wav.readUInt16LE(begin + 14) === 16,
        invalidWav,
      )
    } else if (kind === 'data') {
      check(!samples && size > 0 && !(size % 2), invalidWav)
      samples = wav.subarray(begin, end)
    }
    at = end + (size % 2)
  }
  check(at === wav.length && rate && samples, invalidWav)
  return { rate, samples }
}

// A pipe cannot seek back to write a gapless Xing header. Store the unpadded sample
// count in one standard ID3v2.3 TXXX field. No title, text or other metadata travels.
function sampleCountTag(name) {
  const label = Buffer.from('\0' + name + '\0', 'latin1')
  const tag = Buffer.alloc(20 + label.length)
  tag.write('ID3')
  tag[3] = 3
  tag[9] = tag.length + 8 - 10 // sync-safe length, always below 128
  tag.write('TXXX', 10)
  tag.writeUInt32BE(tag.length + 8 - 20, 14)
  label.copy(tag, 20)
  return tag
}
const prefix = sampleCountTag('TingMoFrames')
// Provider frames can use another bitrate, padding, channel count or encoder.
// Their count is on the same 24 kHz decoded clock used by the first playback.
const sourcePrefix = sampleCountTag('TingMoSource')
// Android migration counts the MPEG samples before gapless decoding, without
// launching one FFmpeg process per sentence. Check the count again on read.
const mobilePrefix = sampleCountTag('TingMoMobile')
const sourceTag = (mp3) =>
  Buffer.isBuffer(mp3) &&
  [sourcePrefix, mobilePrefix].find((tag) => mp3.subarray(0, tag.length).equals(tag))

// Only the single-channel 96 kbps MPEG-1/2 Layer III frames emitted below are
// accepted. Reject unknown tags, mixed rates, playlists and partial frames up front.
function inspect(audio, frames, padding = delay) {
  check(audio.length >= 4 && audio.length <= maxMp3 && frames > 0 && frames <= maxFrames)
  const mpeg1 = audio[1] === 0xfb
  const index = (audio[2] >> 2) & 3
  check(index !== 3)
  const rate = rates[index + (mpeg1 ? 0 : 3)]
  const size = Math.floor(((mpeg1 ? 144 : 72) * 96000) / rate)
  const format = (mpeg1 ? 0x70 : 0xa0) | (index << 2)
  let decoded = 0,
    at = 0
  while (at < audio.length) {
    check(
      at + 4 <= audio.length &&
        audio[at] === 0xff &&
        audio[at + 1] === (mpeg1 ? 0xfb : 0xf3) &&
        (audio[at + 2] & 0xfd) === format &&
        (audio[at + 3] & 0xc0) === 0xc0,
    )
    at += size + ((audio[at + 2] >> 1) & 1)
    decoded += mpeg1 ? 1152 : 576
  }
  check(at === audio.length && decoded >= frames + padding && decoded <= frames + padding + 2304)
  return { rate, decoded }
}

async function convert(input, source, target, limit) {
  const exe = await findEncoder().catch(() => {
    throw new Error('MP3 录音需要本机 FFmpeg，请检查安装或改用 WAV 存储。')
  })
  const env = { PATH: dirname(exe) }
  for (const name of ['SYSTEMROOT', 'WINDIR']) if (process.env[name]) env[name] = process.env[name]
  const args = [
    '-hide_banner',
    '-nostdin',
    '-loglevel',
    'error',
    '-xerror',
    '-max_alloc',
    '16777216',
    '-filter_threads',
    '1',
    '-threads',
    '1',
    '-protocol_whitelist',
    'pipe',
    ...source,
    '-i',
    'pipe:0',
    '-map',
    '0:a:0',
    '-map_metadata',
    '-1',
    '-map_chapters',
    '-1',
    '-threads',
    '1',
    '-ac',
    '1',
    ...target,
    'pipe:1',
  ]
  const failed = 'MP3 录音转换失败，请检查录音是否完整以及 FFmpeg 是否支持 libmp3lame。'
  // Size comes from the validated PCM duration or the sum of validated MP3 frames.
  // Stream into a single bounded allocation even if stdout is fragmented.
  const result = Buffer.alloc(limit)
  let child
  try {
    child = spawn(exe, args, {
      shell: false,
      env,
      cwd: dirname(exe),
      windowsHide: true,
      stdio: ['pipe', 'pipe', 'ignore'],
    })
  } catch {
    throw new Error(failed)
  }
  return new Promise((resolve, reject) => {
    let length = 0,
      problem
    const stop = (message) => {
      if (problem) return
      problem = message
      if (child.pid && child.exitCode === null && child.signalCode === null) child.kill('SIGKILL')
    }
    const timer = setTimeout(() => stop('MP3 录音转换超时，请缩短录音后重试。'), 30000)
    child.once('close', (code) => {
      clearTimeout(timer)
      if (problem || code !== 0 || !length) reject(new Error(problem || failed))
      else resolve(result.subarray(0, length))
    })
    for (const stream of [child, child.stdin, child.stdout]) stream?.on('error', () => stop(failed))
    if (!child.stdin || !child.stdout) return stop(failed)
    child.stdout.on('data', (block) => {
      if (problem) return
      if (length + block.length > limit) return stop('MP3 录音转换结果过大，请缩短录音。')
      length += block.copy(result, length)
    })
    child.stdin.end(input)
  })
}

async function encodeMp3(wav) {
  const { rate, samples } = pcm(wav)
  const outputRate = rates.includes(rate) ? rate : rate <= 24000 ? 24000 : 48000
  const frames = Math.max(1, Math.round(((samples.length / 2) * outputRate) / rate))
  check(frames <= maxFrames, '本句重采样后过长，请缩短录音或使用 WAV 存储。')
  // Very short snippets may be shorter than the resampling filter's initial delay.
  const input =
    rate !== outputRate && samples.length < 512
      ? Buffer.concat([samples, Buffer.alloc(512 - samples.length)])
      : samples
  const audio = await convert(
    input,
    ['-f', 's16le', '-ar', String(rate), '-ac', '1'],
    [
      '-c:a',
      'libmp3lame',
      '-b:a',
      '96k',
      '-ar',
      String(outputRate),
      '-write_xing',
      '0',
      '-id3v2_version',
      '0',
      '-f',
      'mp3',
    ],
    Math.min(maxMp3, Math.ceil((frames * 12000) / outputRate) + 4096),
  )
  check(inspect(audio, frames).rate === outputRate)
  return Buffer.concat([prefix, Buffer.from(String(frames).padStart(8, '0')), audio])
}

function storedBlock(mp3, tag) {
  const offset = tag.length + 8
  check(
    Buffer.isBuffer(mp3) &&
      mp3.length > offset &&
      mp3.length <= maxMp3 + offset &&
      mp3.subarray(0, tag.length).equals(tag),
  )
  const amount = mp3.toString('latin1', tag.length, offset)
  check(/^\d{8}$/.test(amount))
  return { frames: Number(amount), audio: mp3.subarray(offset) }
}

function verifySource(audio, frames, mobile = false) {
  const checked = mp3Frames(audio)
  check(
    checked.audio.length === audio.length &&
      Number.isSafeInteger(frames) &&
      frames >= 240 &&
      (mobile ? frames === checked.samples : frames * 2 <= checked.limit),
  )
  return checked
}

function packServiceMp3(audio, frames) {
  verifySource(audio, frames)
  return Buffer.concat([sourcePrefix, Buffer.from(String(frames).padStart(8, '0')), audio])
}

function validateStoredMp3(mp3) {
  const tag = sourceTag(mp3)
  if (!tag) return encodedFrames(mp3)
  const block = storedBlock(mp3, tag)
  const mobile = tag === mobilePrefix
  const { samples, rate } = verifySource(block.audio, block.frames, mobile)
  return { ...block, mobile, samples, rate }
}

function encodedFrames(mp3) {
  if (sourceTag(mp3)) {
    const { audio, frames, samples, rate, mobile } = validateStoredMp3(mp3)
    // The export fast path may only concatenate untrimmed 96 kbps mono
    // frames on a uniform clock. Other responses take the usual PCM path.
    check(mobile || frames * rate === samples * 24000)
    check(!/Xing|Info|VBRI/.test(audio.toString('latin1', 0, 64)))
    check(inspect(audio, samples, 0).decoded === samples)
    return { audio, rate, decoded: samples, frames: samples, delay: 0 }
  }
  const { audio, frames } = storedBlock(mp3, prefix)
  const { rate, decoded } = inspect(audio, frames)
  return { audio, rate, decoded, frames, delay }
}
async function decodeMp3(mp3) {
  if (sourceTag(mp3)) {
    const { audio, frames, mobile, rate } = validateStoredMp3(mp3)
    const raw = await decodeResponseMp3(audio, decodeServiceMp3)
    if (mobile) {
      // Allow one Xing header, the encoder's leading/trailing 12-bit
      // padding fields and decoder delay. Reject partial decoded streams.
      const available = frames - 1152 - 2 * 4095 - 529
      check(raw.length / 2 >= Math.floor((available * 24000) / rate) - 128)
    } else check(raw.length === frames * 2)
    return wavePcm(raw, raw.length / 2, 24000, 0)
  }
  const { audio, rate, decoded, frames } = encodedFrames(mp3)
  const raw = await convert(
    audio,
    ['-f', 'mp3'],
    ['-c:a', 'pcm_s16le', '-ar', String(rate), '-f', 's16le'],
    decoded * 2,
  )
  check(raw.length === decoded * 2)
  return wavePcm(raw, frames, rate, delay)
}

function wavePcm(raw, frames, rate, offset) {
  const wave = Buffer.alloc(44 + 2 * frames)
  wave.write('RIFF')
  wave.writeUInt32LE(wave.length - 8, 4)
  wave.write('WAVEfmt ', 8)
  wave.writeUInt32LE(16, 16)
  wave.writeUInt16LE(1, 20)
  wave.writeUInt16LE(1, 22)
  wave.writeUInt32LE(rate, 24)
  wave.writeUInt32LE(rate * 2, 28)
  wave.writeUInt16LE(2, 32)
  wave.writeUInt16LE(16, 34)
  wave.write('data', 36)
  wave.writeUInt32LE(frames * 2, 40)
  raw.copy(wave, 44, offset * 2, (offset + frames) * 2)
  return wave
}

// Service MP3 frames have already been inspected and stripped of tags. They
// don't carry the private delay/padding metadata used by stored recordings.
async function decodeServiceMp3(audio, limit, rate = 24000) {
  check(
    Buffer.isBuffer(audio) &&
      audio.length > 0 &&
      audio.length <= 24 * 1024 * 1024 &&
      Number.isSafeInteger(limit) &&
      limit > 0 &&
      [24000, 44100, 48000].includes(rate) &&
      limit <= Math.ceil((16 * 1024 * 1024 * rate) / 24000),
  )
  return convert(
    audio,
    ['-f', 'mp3'],
    ['-c:a', 'pcm_s16le', '-ar', String(rate), '-f', 's16le'],
    limit,
  )
}

module.exports = {
  encodeMp3,
  decodeMp3,
  decodeServiceMp3,
  encodedFrames,
  packServiceMp3,
  validateStoredMp3,
}
