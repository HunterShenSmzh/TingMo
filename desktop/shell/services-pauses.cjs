'use strict'
const { waveInfo } = require('./recordings.cjs')
const { pcm16 } = require('./services-audio.cjs')

// Mirror Android's Pcm.split. Search around the proportional text boundary,
// favouring the centre of an existing quiet interval. Preserve every sample.
function boundaries(wav, length, marks, continuous = []) {
  const { sampleRate: rate, frames } = waveInfo(wav)
  const window = Math.floor(rate / 100)
  const windows = Math.floor(frames / window)
  if (
    !Number.isInteger(length) ||
    length < 2 ||
    windows < 8 * (marks.length + 1) ||
    wav.length !== frames * 2 + 44
  )
    throw new Error('合成录音过短，请减少停顿或关闭合句后再试。')
  const signal = wav.subarray(44)
  const rms = new Float64Array(windows)
  let peak = 0
  for (let i = 0; i < windows; i++) {
    let sum = 0
    for (let n = 0; n < window; n++) {
      const s = signal.readInt16LE((i * window + n) * 2)
      sum += s * s
    }
    rms[i] = Math.sqrt(sum / window)
    peak = Math.max(peak, rms[i])
  }
  const threshold = Math.max(55, peak * 0.018)
  const quiet = []
  let begin = 0
  for (let i = 0; i <= windows; i++) {
    if (i < windows && rms[i] < threshold) continue
    if (i - begin >= 6) quiet.push([Math.floor((i + begin) / 2), i - begin])
    begin = i + 1
  }
  const cuts = [0]
  let last = 0,
    approximate = false
  for (const [i, offset] of marks.entries()) {
    const low = last + 8,
      high = windows - 8 * (marks.length - i)
    const target = Math.max(low, Math.min(high, Math.round((windows * offset) / length)))
    const reach = continuous[i] ? 3 : Math.max(15, Math.floor(windows / 5))
    let best,
      score = Infinity
    for (const [at, size] of quiet) {
      if (at < low || at > high || Math.abs(at - target) > reach) continue
      const weight = Math.abs(at - target) - 2 * Math.min(40, size)
      if (weight < score) {
        best = at
        score = weight
      }
    }
    if (best === undefined) {
      approximate = true
      const radius = continuous[i] ? 3 : 10
      for (let at = Math.max(low, target - radius); at <= Math.min(high, target + radius); at++) {
        const weight = rms[at] + Math.abs(at - target) * 0.001
        if (weight < score) {
          best = at
          score = weight
        }
      }
    }
    cuts.push(best * window * 2)
    last = best
  }
  cuts.push(signal.length)
  return { cuts, signal, rate, approximate }
}

function withPauses(wav, length, pauses) {
  if (!pauses?.length) return wav
  const { cuts, signal, rate } = boundaries(
    wav,
    length,
    pauses.map(([offset]) => offset),
  )
  const gaps = pauses.map(([, ms]) => Math.round((ms * rate) / 1000) * 2)
  const bytes = signal.length + gaps.reduce((sum, g) => sum + g, 0)
  if (bytes > 16 * 1024 * 1024) throw new Error('加入停顿后录音过长，请缩短本句。')
  const result = Buffer.alloc(bytes)
  let dest = 0
  for (let i = 0; i < cuts.length - 1; i++)
    dest += signal.copy(result, dest, cuts[i], cuts[i + 1]) + (gaps[i] ?? 0)
  return pcm16(result, rate)
}

function splitGroup(wav, weights, continuous) {
  if (
    !Array.isArray(weights) ||
    weights.length < 2 ||
    weights.length > 3 ||
    weights.some((w) => !Number.isInteger(w) || w < 1)
  )
    throw new Error('合句分段参数无效。')
  let sum = 0
  const marks = weights.map((w) => (sum += w))
  marks.pop()
  const { cuts, signal, rate, approximate } = boundaries(wav, sum, marks, continuous)
  const waves = weights.map((_, i) => pcm16(signal.subarray(cuts[i], cuts[i + 1]), rate))
  return approximate
    ? { waves, warning: '句间缺少明显静音，已按语音能量分段，建议试听。' }
    : { waves }
}
module.exports = { withPauses, splitGroup }
