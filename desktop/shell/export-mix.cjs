'use strict'

const { readPackTrack } = require('./sound-packs.cjs')
const { mp3Frames } = require('./services-mp3.cjs')
const { decodeServiceMp3 } = require('./recording-codec.cjs')

const layers = new Map([
  ['shots', 'effects'],
  ['stings', 'effects'],
  ['music', 'score'],
  ['beds', 'scene'],
])
const changed = '音效资源已变化，请重新选择。'
const defaults = { effects: 0.5, scene: 0.14, score: 0.08 }

function mixOptions({ assets = [], settings = {}, revision } = {}) {
  const gains = {}
  for (const { kind } of assets) {
    const name = layers.get(kind)
    if (!name || name in gains) continue
    const value = settings[name + 'Volume'] ?? defaults[name]
    gains[name] = Number.isFinite(value) ? Math.max(0, Math.min(value, 1)) : 0
  }
  return { mix: { revision, gains } }
}

async function decodeTrack(file, rate) {
  // Pack files are named by their trusted digest. Read only one bounded regular
  // file, recheck it at time of use, and pass stripped MPEG frames over stdin.
  const bytes = await readPackTrack(file)
  try {
    const { audio, samples, rate: input } = mp3Frames(bytes)
    const limit = (Math.ceil((samples * rate) / input) + 256) * 2
    const raw = await decodeServiceMp3(audio, limit, rate)
    if (!raw.length || raw.length % 2) throw Error('Invalid PCM')
    return new Int16Array(raw.buffer, raw.byteOffset, raw.length / 2)
  } catch {
    throw Error('音效解码失败，请检查本机 FFmpeg 和音效包。')
  }
}

// Mirror Android's attack/release and overlap rules on the actual export
// clock, independent of the rate, pause preset or pacing used in playback.
function spans(events, rate, frames) {
  const frame = (ms) => Math.min(frames, Math.round((ms * rate) / 1000))
  const active = new Map(),
    result = []
  for (const item of events) {
    const layer = layers.get(item.kind)
    if (
      !layer ||
      !item.id ||
      !Number.isFinite(item.gain) ||
      item.gain <= 0 ||
      !Number.isFinite(item.atMs) ||
      !Number.isFinite(item.endMs)
    )
      continue
    const start = Math.max(0, frame(item.atMs))
    const stop = frame(item.endMs)
    if (stop <= start) continue
    const once = layer === 'effects'
    const prev = active.get(layer)
    let attack = once ? 0 : frame(800)
    if (prev && prev.stop >= start) {
      if (!once && item.id === prev.id && item.gain === prev.gain) {
        prev.stop = Math.max(stop, prev.stop)
        continue
      }
      const overlap = once || prev.id === item.id ? 0 : frame(layer === 'score' ? 1200 : 400)
      prev.stop = Math.min(stop, start + overlap)
      if (!once) prev.release = attack = prev.stop - start
    }
    const span = { ...item, once, start, stop, attack, release: frame(once ? 5 : 350) }
    active.set(layer, span)
    result.push(span)
  }
  return result.filter((s) => s.stop > s.start)
}

function track(span, pcm, rate) {
  const { start, gain } = span
  const length = Math.min(span.stop - start, span.once ? pcm.length : Infinity)
  const attack = Math.min(span.attack, Math.floor(length / 3))
  const release = Math.min(span.release, Math.floor(length / 3))
  const overlap =
    span.kind === 'music' && pcm.length > rate * 3
      ? Math.min(Math.round(1.2 * rate), Math.floor(pcm.length / 3))
      : 0
  const repeat = pcm.length - overlap
  let cursor = 0
  return (block, at, count) => {
    const end = Math.min(count, start + length - at)
    for (let i = Math.max(0, start - at); i < end; i++) {
      const t = at + i - start
      let sample = pcm[cursor]
      if (cursor >= repeat) {
        const next = cursor - repeat
        sample += (pcm[next] - sample) * (next / overlap)
      }
      const scale = t < attack ? t / attack : length - t < release ? (length - t) / release : 1
      block[i] += sample * gain * scale
      if (++cursor === pcm.length) cursor = overlap
    }
    return at + count < start + length
  }
}

function peak(value) {
  const excess = Math.abs(value) - 29000
  return excess <= 0 ? value : Math.sign(value) * (29000 + (3767 * excess) / (3767 + excess))
}

// Only the private WAV output handle is writable. No temp stems or chapter-sized
// PCM allocations. Empty stretches can be skipped without touching the voice.
async function mixWave(file, frames, rate, events, load, check) {
  const tracks = spans(events, rate, frames)
  if (!tracks.length) return false
  const samples = new Float32Array(8192)
  const buffer = Buffer.allocUnsafe(samples.length * 2)
  let playing = [],
    next = 0,
    pos = 0
  while (pos < frames && (next < tracks.length || playing.length)) {
    check()
    if (!playing.length) pos = tracks[next].start
    const count = Math.min(samples.length, frames - pos)
    samples.fill(0, 0, count)
    playing = playing.filter((add) => add(samples, pos, count))
    while (next < tracks.length && tracks[next].start < pos + count) {
      const span = tracks[next++]
      const pcm = await load(span.file)
      check()
      const add = track(span, pcm, rate)
      if (add(samples, pos, count)) playing.push(add)
    }
    const address = 44 + pos * 2
    let at = 0
    while (at < count * 2) {
      const { bytesRead } = await file.read(buffer, at, count * 2 - at, address + at)
      if (!bytesRead) throw Error('导出录音已变化，无法混音。')
      at += bytesRead
    }
    for (let i = 0; i < count; i++) {
      if (samples[i]) buffer.writeInt16LE(peak(buffer.readInt16LE(i * 2) + samples[i]), i * 2)
    }
    check()
    at = 0
    while (at < count * 2) {
      const { bytesWritten } = await file.write(buffer, at, count * 2 - at, address + at)
      if (!bytesWritten) throw Error('混音写入失败，请检查可用空间。')
      at += bytesWritten
    }
    pos += count
  }
  return true
}

async function prepareMix(choice, rate, state, plan) {
  if (choice == null) return null
  if (
    !state ||
    !plan ||
    !Array.isArray(choice.layers) ||
    !choice.layers.length ||
    choice.layers.length > 3 ||
    choice.revision == null
  )
    throw Error(changed)
  const selected = new Set(choice.layers)
  const { revision, assets, settings = {} } = await state()
  if (choice.revision !== revision) throw Error(changed)
  const {
    mix: { gains },
  } = mixOptions({ assets, settings })
  const ids = new Map(assets.map(({ id, kind }) => [id, kind]))
  const options = { ...settings, effects: false, scene: '', score: '', pureVoice: false }
  for (const key of selected) {
    if (typeof key !== 'string' || !Object.hasOwn(gains, key)) throw Error(changed)
    if (!gains[key]) throw Error('所选音轨已静音，请先调整音量。')
    options[key + 'Volume'] = gains[key]
    options[key] = key === 'effects' ? true : settings[key] || 'auto'
    if (key !== 'effects' && options[key] !== 'auto' && layers.get(ids.get(options[key])) !== key)
      throw Error('固定音轨不可用，请先在播放器重新选曲。')
  }
  const cache = new Map()
  let bytes = 0
  const load = async (file) => {
    let pcm = cache.get(file)
    if (pcm) cache.delete(file)
    else {
      pcm = await decodeTrack(file, rate)
      bytes += pcm.buffer.byteLength
    }
    cache.set(file, pcm)
    while (bytes > 32 * 1024 * 1024) {
      const oldest = cache.keys().next().value
      bytes -= cache.get(oldest).buffer.byteLength
      cache.delete(oldest)
    }
    return pcm
  }
  const verify = async () => {
    if ((await state()).revision !== revision) throw Error(changed)
  }
  return {
    used: false,
    async render(book, chapter, rows, dst, check) {
      await verify()
      const frames = (dst.size - 44) / 2
      const cues = rows.map(({ cue, start, end }, i) => ({
        ...cue,
        durationMs: ((end - start) * 1000) / rate,
        pauseMs: (((rows[i + 1]?.start ?? frames) - end) * 1000) / rate,
      }))
      const events = await plan(book, chapter, cues, options)
      check()
      if (
        events.some(
          (event) =>
            !event.file ||
            ids.get(event.id) !== event.kind ||
            !selected.has(layers.get(event.kind)) ||
            !(event.gain > 0 && event.gain <= 1),
        )
      )
        throw Error(changed)
      if (await mixWave(dst.file, frames, rate, events, load, check)) this.used = true
      await verify()
      check()
    },
  }
}

module.exports = { mixOptions, prepareMix, mixWave }
