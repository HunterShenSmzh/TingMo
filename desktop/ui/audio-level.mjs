// Same K-weighting coefficients, blocks and two gates as Android SpeechLevel.
// Input samples are signed, little-endian mono PCM16. Meter at 48 kHz and
// apply a constant gain at the original sample rate to keep edit offsets exact.
function stage(b0, b1, b2, a1, a2) {
  let u = 0,
    v = 0
  return (x) => {
    const y = b0 * x + u
    u = b1 * x - a1 * y + v
    v = b2 * x - a2 * y
    return y
  }
}
export function levelGain(samples, rate) {
  const count = Math.round((samples.length * 48000) / rate)
  if (count < 1920) return 1
  const shelf = stage(
    1.53512485958697,
    -2.69169618940638,
    1.19839281085285,
    -1.69065929318241,
    0.73248077421585,
  )
  const pass = stage(1, -2, 1, -1.99004745483398, 0.99007225036621)
  const blocks = [],
    window = new Float64Array(4)
  let sum = 0
  for (let i = 0; i < count; i++) {
    const source = (i * rate) / 48000
    const n = Math.min(Math.floor(source), samples.length - 1)
    const sample = samples[n] + ((samples[n + 1] ?? samples[n]) - samples[n]) * (source - n)
    const v = pass(shelf(sample / 32768))
    sum += v * v
    if ((i + 1) % 4800 === 0) {
      window[((i + 1) / 4800) % 4] = sum
      sum = 0
      if (i + 1 >= 19200) blocks.push((window[0] + window[1] + window[2] + window[3]) / 19200)
    }
  }
  if (!blocks.length) blocks.push((window[0] + window[1] + window[2] + window[3] + sum) / count)
  const gated = blocks.filter((v) => v >= 10 ** ((-70 + 0.691) / 10))
  if (!gated.length) return 1
  const average = (values) => values.reduce((a, b) => a + b, 0) / values.length
  const floor = average(gated) * 0.1
  const loudness = -0.691 + 10 * Math.log10(average(gated.filter((v) => v >= floor)))
  if (loudness < -54) return 1
  return 10 ** (Math.min(12, Math.max(-20, -19 - loudness)) / 20)
}

export function applyLevel(samples, rate) {
  const gain = levelGain(samples, rate)
  if (gain === 1) return
  for (let i = 0; i < samples.length; i++) {
    const y = samples[i] * gain
    const over = Math.abs(y) - 25000
    samples[i] = Math.round(over <= 0 ? y : Math.sign(y) * (25000 + 4000 * Math.tanh(over / 4000)))
  }
}
export function copyMono16(input) {
  const raw = input instanceof ArrayBuffer ? new Uint8Array(input) : input
  if (!(raw instanceof Uint8Array) || raw.byteLength < 44) return
  const data = new DataView(raw.buffer, raw.byteOffset, raw.byteLength)
  if (data.getUint32(0) !== 0x52494646 || data.getUint32(8) !== 0x57415645) return
  let rate
  for (let i = 12; i + 8 <= raw.byteLength;) {
    const id = data.getUint32(i),
      size = data.getUint32(i + 4, true)
    if (i + 8 + size > raw.byteLength) return
    if (id === 0x666d7420 && size >= 16) {
      if (
        data.getUint16(i + 8, true) !== 1 ||
        data.getUint16(i + 10, true) !== 1 ||
        data.getUint16(i + 22, true) !== 16
      )
        return
      rate = data.getUint32(i + 12, true)
    }
    if (id === 0x64617461 && rate >= 8000 && rate <= 192000 && size % 2 === 0) {
      const copy = new Uint8Array(raw)
      return { copy, samples: new Int16Array(copy.buffer, i + 8, size / 2), rate }
    }
    i += 8 + size + (size % 2)
  }
}

export function leveledWave(input) {
  const wave = copyMono16(input)
  if (!wave) return input
  applyLevel(wave.samples, wave.rate)
  return wave.copy
}

export function measureEdges(samples, rate) {
  const step = Math.max(1, Math.round(rate / 200))
  function edge(reversed) {
    for (let base = 0; base < samples.length; base += step) {
      let sum = 0
      const end = Math.min(base + step, samples.length)
      for (let i = base; i < end; i++) {
        const s = samples[reversed ? samples.length - 1 - i : i]
        sum += s * s
      }
      if (sum > 120 * 120 * (end - base)) return Math.round((base * 1000) / rate)
    }
    return Math.round((samples.length * 1000) / rate)
  }
  return { head: edge(false), tail: edge(true) }
}

// Exact SHA-256 identities of the shared 150 ms filtered and 80 ms Fish
// placeholder WAVs. Short spoken words of the same length must not match.
export const silentClip = (version) =>
  version === '54e8152d56bfcc4445148f8cbb7bd267a22fe6cfc290f70f60f11877c2b62505' ||
  version === '056e096196265b3e34608224a2e81e7c607daf5cadb366f5cd84d00c302b3350'

export function recordedGap(a, b) {
  // A subsequent script edit takes precedence until the next retake.
  return (
    (a.route?.renderedPauseMs > 0 && a.route.renderedPauseMs === Math.round(a.pause * 1000)) ||
    silentClip(a.current) ||
    (a.pause === 0.3 && silentClip(b?.current))
  )
}

export function exportGap(a, b, tail, head, mode) {
  const pause = Number(a.pause ?? 0)
  if (!Number.isFinite(pause) || pause < 0 || pause > 10) throw Error('无效句后停顿。')
  if (recordedGap(a, b)) return 0
  if (mode === 'script' || pause !== 0.3) return Math.round(pause * 1000)
  if (mode === 'raw' || !b) return 0
  const text = a.text.trimEnd()
  const end = text.replace(/[”’」』＂"'）)\]】》〉\s]+$/u, '').at(-1)
  if (!end) return 0
  const turn = a.role !== b.role,
    paragraph = b.start > a.end
  let ms
  if (/[—…─]/u.test(end)) ms = 510
  else if (/[:：]/u.test(end)) ms = 260
  else if (/[，,、；;]/u.test(end)) ms = turn ? 225 : 160
  else if (/[。！？!?．.]/u.test(end)) ms = paragraph ? (turn ? 480 : 420) : turn ? 365 : 325
  else if (text.at(-1) !== end && turn && !paragraph) ms = 160
  else if (paragraph) ms = turn ? 420 : 360
  else ms = turn ? 150 : 0
  const factor = { compact: 0.7, natural: 1, relaxed: 1.45 }[mode]
  return Math.max(0, Math.round(ms * factor) - tail - head)
}
