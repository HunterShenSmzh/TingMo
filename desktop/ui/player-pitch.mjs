import { copyMono16 } from './audio-level.mjs'
import { stretch } from './effects.mjs'

export function temporaryPitch(prefs) {
  const value = prefs.temporaryPitch
  return Number.isFinite(value) && value >= 0.5 && value <= 2 ? Math.round(value * 10) / 10 : 1
}

// Stretch with the editor's phase-matched overlap, then resample to the exact
// original frame count. The media clock, sentence anchors and speed stay intact.
function shift(input, rate, pitch) {
  const pcm = { sampleRate: rate, channels: [Float32Array.from(input)] }
  const data = stretch(pcm, 0, input.length, 1 / pitch).channels[0]
  const ratio = data.length / input.length
  if (ratio > 1) {
    // Attenuate high frequencies before downsampling. Smooth progressively
    // so small upward adjustments retain the consonants of the original.
    const mix = (ratio - 1) * 0.25
    let previous = data[0]
    for (let i = 0; i < data.length - 1; i++) {
      const current = data[i]
      data[i] += (previous + data[i + 1] - 2 * current) * mix
      previous = current
    }
  }
  for (let i = 0; i < input.length; i++) {
    const at = i * ratio
    const index = Math.floor(at)
    const a = data[index],
      b = data[index + 1] ?? a
    input[i] = Math.round(a + (b - a) * (at - index))
  }
}

// Bound scratch memory and yield between overlapping windows, even for a
// long paragraph at the slowest installed voice rate. Never mutate a cached WAV.
export async function pitchWave(bytes, pitch, stopped = () => false) {
  if (pitch === 1 || !Number.isFinite(pitch) || pitch < 0.5 || pitch > 2) return bytes
  const wave = copyMono16(bytes)
  if (!wave || wave.samples.length < 96) return bytes
  const { copy, samples, rate } = wave
  const window = rate * 2,
    overlap = Math.round(rate * 0.025)
  let previous
  for (let start = 0; start < samples.length; start += window) {
    if (start) await new Promise((done) => setTimeout(done, 0))
    if (stopped()) return null
    const end = Math.min(samples.length, start + window + overlap)
    const part = samples.slice(start, end)
    shift(part, rate, pitch)
    if (previous) {
      for (let i = 0; i < overlap; i++)
        part[i] = Math.round(previous[i] + (part[i] - previous[i]) * (i / overlap))
    }
    if (end === samples.length) {
      samples.set(part, start)
      break
    }
    samples.set(part.subarray(0, window), start)
    previous = part.subarray(window)
  }
  return copy
}
