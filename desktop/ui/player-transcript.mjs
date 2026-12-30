// Use the source text even when the voice script has been rewritten. Adjacent
// pieces in a single sentence remain independently seekable and repairable.
function continues(a, b) {
  if (
    a.start < 0 ||
    a.start + a.text.length !== b.start ||
    a.id + 1 !== b.id ||
    a.role !== b.role ||
    a.mood !== b.mood ||
    (a.pause !== 0 && a.pause !== 0.3) ||
    a.silent ||
    b.silent
  )
    return false
  const boundary = /[。！？!?．.，,、；;…—─:：][”’」』＂"'）)\]】》〉\s]*$/u
  return !boundary.test(a.text) && !boundary.test(a.speech || '')
}

export function transcriptBlocks(cues) {
  const blocks = []
  for (let first = 0; first < cues.length;) {
    let end = first + 1
    while (end < cues.length && continues(cues[end - 1], cues[end])) end++
    blocks.push({ first, end })
    first = end
  }
  return blocks
}

// Estimate a position in the current cue using the media clock. Speech providers
// do not necessarily supply word timestamps. Exclude measured leading/trailing
// quiet from the estimate, but keep the original clock for a fully silent clip.
export function speechFraction(audio, seconds) {
  if (!audio?.length || !Number.isFinite(seconds)) return 0
  const head = Math.max(0, audio.head || 0) / 1000
  const tail = Math.max(0, audio.tail || 0) / 1000
  const voiced = audio.length - head - tail
  const part = voiced > 0 ? (seconds - head) / voiced : seconds / audio.length
  return Math.min(1, Math.max(0, part))
}

export function textAt(text, fraction) {
  let start = Math.max(0, Math.min(text.length - 1, Math.floor(text.length * fraction)))
  if (start && /[\uDC00-\uDFFF]/.test(text[start])) start--
  return [start, Math.min(text.length, start + (text.codePointAt(start) > 0xffff ? 2 : 1))]
}
