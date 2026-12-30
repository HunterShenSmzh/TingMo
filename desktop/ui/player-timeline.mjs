import { exportGap, recordedGap } from './audio-level.mjs'

// The seek bar and saved millisecond offsets use the original recording clock. Added rests,
// synthesis latency and listening speed never change the meaning of a saved position.
export function timeline(cues, measured) {
  const edges = [0]
  for (const [i, cue] of cues.entries()) {
    const seconds =
      measured[i]?.length || cue.durationMs / 1000 || 0.25 + (cue.speech || cue.text).length * 0.21
    edges.push(edges[i] + seconds)
  }
  return edges
}

export function locate(edges, time) {
  if (edges.length < 2) return null
  const target = Math.max(0, Math.min(edges.at(-1), time))
  let lo = 0,
    hi = edges.length - 1
  while (lo + 1 < hi) {
    const mid = Math.floor((lo + hi) / 2)
    if (edges[mid] <= target) lo = mid
    else hi = mid
  }
  return { index: lo, ms: Math.round((target - edges[lo]) * 1000) }
}

export function resumeSeconds(position, data, cue, seconds) {
  if (
    !position ||
    (position.book != null && position.book !== data.book.id) ||
    position.chapter !== data.chapter ||
    position.id !== cue.id ||
    (position.version && position.version !== cue.current) ||
    !Number.isFinite(position.ms)
  )
    return 0
  return Math.max(0, Math.min(seconds - 0.001, position.ms / 1000))
}

// A rewind is allowed to cross already recorded cues, never a gap which
// could trigger synthesis. Respect an explicit seek or an obsolete version.
export function resumeRewind(data, edges, index, position, seconds) {
  const cue = data?.cues[index]
  if (
    !cue?.current ||
    !position ||
    position.version !== cue.current ||
    position.chapter !== data.chapter ||
    (position.book != null && position.book !== data.book.id) ||
    position.id !== cue.id ||
    !Number.isFinite(position.ms) ||
    position.ms < 0 ||
    !Number.isFinite(seconds) ||
    seconds <= 0 ||
    edges.length !== data.cues.length + 1
  )
    return
  let time = Math.min(edges[index + 1], edges[index] + position.ms / 1000) - Math.min(seconds, 15)
  for (let i = index; i > 0 && time < edges[i]; i--) {
    if (!data.cues[i - 1].current) {
      time = edges[i]
      break
    }
  }
  return locate(edges, time)
}

// Android playback/Pacing.kt uses 5 ms RMS windows and a threshold of 120 in PCM16.
// Scan just the two edges. At most one second on each side can affect our gap control.
export function silenceEdges(samples, rate) {
  const step = Math.max(1, Math.floor(rate / 200))
  const threshold = (120 / 32768) ** 2 * step
  const count = Math.floor(samples.length / step)
  function measure(reverse) {
    let n = 0
    while (n < Math.min(count, 200)) {
      const start = (reverse ? count - n - 1 : n) * step
      let energy = 0
      for (let i = start; i < start + step; i++) energy += samples[i] ** 2
      if (energy > threshold) break
      n++
    }
    return n * 5
  }
  return { head: measure(false), tail: measure(true) }
}

// Android ListenService.moodSpeed, applied only to playback. Encoded files
// and all edit / progress offsets stay on the original recording clock.
const moodRates = new Map([
  ['喜悦', 1.03],
  ['惊讶', 1.03],
  ['愤怒', 1.05],
  ['紧张', 1.05],
  ['悲伤', 0.94],
  ['低语', 0.94],
  ['恐惧', 1.02],
  ['温柔', 0.97],
])
export function listenRate(prefs, cue) {
  const ratio = prefs.expression ? (moodRates.get(cue?.mood) ?? 1) : 1
  return Math.min(2.2, Math.max(0.5, (Number(prefs.speed) || 1) * ratio))
}

// As on Android, scripted presets switch to a real-time minimum away from normal speed.
export const gapPresets = { script: 0, raw: 0, compact: 225, natural: 325, relaxed: 475 }
export function gapSelection(prefs) {
  const mode = prefs.gapMode
  if (Object.hasOwn(gapPresets, mode) && gapPresets[mode] === prefs.gapMs) return mode
  // The initial desktop release used gapMs=0 to mean the script, not raw playback.
  return prefs.gapMs ? 'custom' : mode === 'custom' ? 'raw' : 'script'
}

// Mirror Android's punctuation weighting. The desktop script supplies a default 0.3 s pause;
// when the listener overrides that default, preserve custom values (including explicit zero).
export function gapDelay(a, b, prefs, tail, head, elapsed) {
  if (recordedGap(a, b)) return 0
  const mode = gapSelection(prefs)
  if (mode === 'script' || a.pause !== 0.3) return Math.max(0, a.pause * 1000 - elapsed)
  if (mode === 'raw') return 0
  if (mode !== 'custom' && (prefs.speed || 1) === 1)
    return Math.max(0, exportGap(a, b, tail, head, mode) - elapsed)
  const requested = (prefs.gapMs * Math.min(325, exportGap(a, b, 0, 0, 'natural'))) / 325
  return Math.max(
    0,
    requested - tail / listenRate(prefs, a) - head / listenRate(prefs, b) - elapsed,
  )
}

export function sleepGain(timer, now, chapterSeconds, fade) {
  if (!timer || !fade) return 1
  const seconds = timer.end ? (timer.end - now) / 1000 : timer.chapters === 1 ? chapterSeconds : 11
  return Math.min(1, Math.max(0.03, seconds / 10))
}

// Keep media positions on the unmodified WAV clock. A skip is a local seek inside a
// quiet passage; it never changes the file, the timeline or a history entry's units.
export function longSilences(samples, rate) {
  const minimum = Math.round(1.1 * rate)
  const quiet = 140 / 32768
  const ranges = []
  let from = 0
  for (let i = 0; i <= samples.length; i++) {
    if (i < samples.length && Math.abs(samples[i]) <= quiet) continue
    if (i - from >= minimum) {
      const keep = Math.min(1.2, ((i - from) / rate) * 0.15) / 2
      ranges.push([from / rate + keep, i / rate - keep])
    }
    from = i + 1
  }
  return ranges
}

export function canShorten(prefs) {
  return prefs.skipLongSilence && prefs.gapMs * listenRate(prefs, { mood: '紧张' }) < 1099
}

export function skipSilence(ranges, seconds) {
  let lo = 0,
    hi = ranges.length
  while (lo < hi) {
    const mid = (lo + hi) >> 1
    if (ranges[mid][1] <= seconds) lo = mid + 1
    else hi = mid
  }
  return ranges[lo]?.[0] <= seconds ? ranges[lo][1] : seconds
}
