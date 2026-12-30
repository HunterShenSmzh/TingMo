import { maxSamples, sampleCount } from './pcm.mjs'

function checkSize(n, count) {
  if (n <= 0 || n * count > maxSamples) throw new Error('处理后音频为空或过长，请缩短选区。')
}

// The same analysis hop and overlap envelope are used on every channel.
// Search around the nominal input position for the closest waveform match.
function stretchSegment(input, length, rate, ratio) {
  const size = input[0].length
  const hop = Math.min(Math.round(rate * 0.018), Math.floor(Math.min(length, size) / 3))
  if (hop < 16) throw new Error('选区太短，无法保调变速。')
  const radius = Math.floor(rate * 0.008)
  const output = input.map((a) => {
    const b = new Float32Array(length)
    b.set(a.subarray(0, hop * 2))
    return b
  })
  const stride = Math.max(1, Math.floor(rate / 6000))
  for (let dest = hop; dest + hop < length; dest += hop) {
    const count = Math.min(2 * hop, length - dest)
    const target = Math.min(size - count, Math.round(dest * ratio))
    let best = target,
      score = -Infinity
    const start = Math.max(0, target - radius),
      end = Math.min(size - count, target + radius)
    const evaluate = (at) => {
      let cross = 0,
        energy = 1e-10
      for (let j = 0; j < hop; j += stride) {
        const a = output[0][dest + j],
          b = input[0][at + j]
        cross += a * b
        energy += a * a + b * b
      }
      const similarity = cross / energy - Math.abs(at - target) * 1e-6
      if (similarity > score) {
        score = similarity
        best = at
      }
    }
    evaluate(target)
    for (let at = start; at <= end; at += stride) evaluate(at)
    const center = best
    for (let at = Math.max(start, center - stride); at <= Math.min(end, center + stride); at++)
      evaluate(at)
    for (const [k, b] of output.entries()) {
      const a = input[k]
      for (let j = 0; j < hop; j++) {
        const mix = (j + 1) / hop
        b[dest + j] = b[dest + j] * (1 - mix) + a[best + j] * mix
      }
      b.set(a.subarray(best + hop, best + count), dest + hop)
    }
  }
  // Match the source at the right cut so an untouched suffix starts at its original boundary.
  const fade = Math.min(hop, Math.round(0.006 * rate))
  for (const [k, b] of output.entries())
    for (let j = 0; j < fade; j++) {
      const i = length - fade + j
      b[i] += ((input[k][size - fade + j] - b[i]) * (j + 1)) / fade
    }
  return output
}
export function stretch(pcm, start, end, ratio) {
  if (
    !Number.isInteger(start) ||
    !Number.isInteger(end) ||
    start < 0 ||
    end > sampleCount(pcm) ||
    start >= end ||
    !Number.isFinite(ratio) ||
    ratio < 0.5 ||
    ratio > 2
  )
    throw new Error('请先选择需要变速的片段。')
  if (ratio === 1) return pcm
  const length = Math.round((end - start) / ratio)
  const n = sampleCount(pcm) + length - (end - start)
  checkSize(n, pcm.channels.length)
  const segment = stretchSegment(
    pcm.channels.map((a) => a.subarray(start, end)),
    length,
    pcm.sampleRate,
    ratio,
  )
  return {
    sampleRate: pcm.sampleRate,
    channels: pcm.channels.map((a, i) => {
      const b = new Float32Array(n)
      b.set(a.subarray(0, start))
      b.set(segment[i], start)
      b.set(a.subarray(end), start + length)
      return b
    }),
  }
}
export function spliceSound(pcm, fx, start, mix = false, level = 1) {
  const total = sampleCount(pcm),
    extra = sampleCount(fx)
  if (
    pcm.sampleRate !== fx.sampleRate ||
    !Number.isInteger(start) ||
    start < 0 ||
    start > total ||
    !extra ||
    !Number.isFinite(level)
  )
    throw new Error('音效采样率或插入位置无效。')
  const n = mix ? Math.max(total, start + extra) : total + extra
  checkSize(n, pcm.channels.length)
  let clipped = false
  const channels = pcm.channels.map((a, i) => {
    const b = new Float32Array(n)
    if (mix) b.set(a)
    else {
      b.set(a.subarray(0, start))
      b.set(a.subarray(start), start + extra)
    }
    const sound = fx.channels[i] || fx.channels[0]
    for (let j = 0; j < extra; j++) {
      const sample =
        pcm.channels.length === 1 && fx.channels.length === 2
          ? (sound[j] + fx.channels[1][j]) * 0.5
          : sound[j]
      const value = b[start + j] + sample * level
      if (Math.abs(value) > 1) clipped = true
      b[start + j] = Math.max(-1, Math.min(1, value))
    }
    return b
  })
  return { sampleRate: pcm.sampleRate, channels, clipped }
}
