// Immutable PCM buffers. Edits use half-open sample ranges on all channels.
export const sampleCount = (pcm) => pcm.channels[0].length
export const duration = (pcm) => sampleCount(pcm) / pcm.sampleRate
export const maxSamples = 40_000_000

export function edit(pcm, op, start, end, db = 0) {
  const n = sampleCount(pcm)
  if (!Number.isInteger(start) || !Number.isInteger(end) || start < 0 || start >= end || end > n)
    throw new Error('请先拖动选出要处理的片段。')
  if (op === 'cut' && end - start === n) throw new Error('无法删除整段音频。')
  let peak = 0
  if (op === 'normalize') {
    for (const channel of pcm.channels)
      for (let i = start; i < end; i++) peak = Math.max(peak, Math.abs(channel[i]))
    if (!peak) throw new Error('选区没有可标准化的声音。')
  }
  const factor = op === 'normalize' ? 0.98 / peak : 10 ** (db / 20)
  const channels = pcm.channels.map((a) => {
    if (op === 'trim') return a.slice(start, end)
    if (op === 'cut') {
      const b = new Float32Array(n - end + start)
      b.set(a.subarray(0, start))
      b.set(a.subarray(end), start)
      return b
    }
    const b = a.slice()
    if (op === 'silent') return b.fill(0, start, end)
    if (!['gain', 'normalize', 'in', 'out'].includes(op)) throw new Error('未知编辑操作')
    for (let i = start; i < end; i++) {
      const t = (i - start) / Math.max(1, end - start - 1)
      const gain = op === 'in' ? t : op === 'out' ? 1 - t : factor
      b[i] = Math.min(1, Math.max(-1, a[i] * gain))
    }
    return b
  })
  return { sampleRate: pcm.sampleRate, channels }
}

export function encodeWave(pcm) {
  const count = pcm.channels.length,
    frames = sampleCount(pcm),
    bytes = frames * count * 2
  if (!count || !frames || frames * count > maxSamples) throw new Error('音频为空或过长。')
  const out = new Uint8Array(bytes + 44),
    view = new DataView(out.buffer)
  const str = (at, s) => out.set(new TextEncoder().encode(s), at)
  const u16 = (i, v) => view.setUint16(i, v, true),
    u32 = (i, v) => view.setUint32(i, v, true)
  str(0, 'RIFF')
  u32(4, bytes + 36)
  str(8, 'WAVEfmt ')
  u32(16, 16)
  u16(20, 1)
  u16(22, count)
  u32(24, pcm.sampleRate)
  u32(28, pcm.sampleRate * count * 2)
  u16(32, count * 2)
  u16(34, 16)
  str(36, 'data')
  u32(40, bytes)
  let at = 44
  for (let i = 0; i < frames; i++)
    for (let j = 0; j < count; j++) {
      const sample = Math.max(-1, Math.min(1, pcm.channels[j][i]))
      view.setInt16(at, Math.round(sample * (sample < 0 ? 32768 : 32767)), true)
      at += 2
    }
  return out
}

export function peaks(data, width) {
  const out = new Float32Array(width)
  const step = data.length / width
  for (let j = 0; j < width; j++) {
    const end = Math.min(data.length, Math.ceil((j + 1) * step))
    let value = 0
    for (let i = Math.floor(j * step); i < end; i++) value = Math.max(value, Math.abs(data[i]))
    out[j] = value
  }
  return out
}

export function stamp(s, ms = false) {
  const n = Math.round(s * 1000)
  const duo = (x) => String(x).padStart(2, '0')
  return (
    duo(Math.floor(n / 60000)) +
    ':' +
    duo(Math.floor(n / 1000) % 60) +
    (ms ? '.' + String(n % 1000).padStart(3, '0') : '')
  )
}
