import { spokenPosition } from './reader-strip.mjs'
import { automaticScope } from './player-scope.mjs'

// Only a return to a live session may reuse its media clock. A history entry,
// a chapter button and an explicit seek are new destinations, even in this book.
export function readingRoute({ screen, next, entry, chapter, listen, target, source, session }) {
  if (
    next !== 'read' ||
    !source ||
    (!entry && source.book.hidden) ||
    !session ||
    (entry && entry.id !== source.book.id) ||
    target.advance ||
    target.id != null ||
    target.peek
  )
    return null
  if (target.readAlong) return 'follow'
  if (screen === 'read' && !entry && chapter == null && !listen && !Object.keys(target).length)
    return 'stay'
  if (session === 'preview') return null
  if (target.fromListening && session === 'book') return 'follow'
  if (listen) return chapter == null && session === 'book' ? 'resume' : null
  if (screen !== 'read' && !target.fromListening) return 'browse'
  return null
}

// Edition changes invalidate audio milliseconds. The reader still has an
// original UTF-16 anchor even if the spoken line was rewritten or translated.
export function listeningAnchor(section, position) {
  if (position.chapter !== section.chapter || (position.book && position.book !== section.book.id))
    throw Error('收听位置已变化，请重新查看读听进度。')
  const cue = section.cues.find((line) => line.id === position.id)
  if (!cue) throw Error('台本已变化，请重新选择章节。')
  if (!cue.current || position.version !== cue.current) return cue.start
  return spokenPosition(section.body, cue, position.ms, cue.durationMs) ?? cue.start
}

// A manual queue always outranks the automatic catalogue. Only select a new
// chapter when the user presses the book-level "听书" for the very first time.
export function firstRecording(section, prefs, order, ready) {
  const complete = new Set(ready)
  const queued = order.find((number) => complete.has(number))
  if (queued) return queued
  const chapters = automaticScope(section, prefs)
  return chapters.find((chapter) => complete.has(chapter.number))?.number
}

// Following a running task is normal listening, but the task only authorizes
// its own range. Never upgrade it to synthesis or temporary reading on a turn.
export function continuationMode({ intent = 'ordinary', preview, continuous, chapters }) {
  if (preview || !continuous || chapters === 1 || intent === 'cache') return
  if (intent === 'ordinary') return 'ordinary'
  if (intent === 'recorded' || intent === 'follow') return 'recorded'
}

// Never fall back to a temporary reader or pick up another volume's unrelated
// paid authorization at a chapter boundary. Peek only while actually turning.
export async function nextRecording({
  source,
  book,
  chapter,
  call,
  mode,
  shared,
  making,
  queued,
  alive,
}) {
  if (!alive()) return
  const data = await call('open', {
    book: book.id,
    chapter,
    mode: 'peek',
    compact: true,
    readOnly: true,
  })
  const cue = data.cues[0]
  if (!alive() || data.book.id !== book.id || data.chapter !== chapter || !cue) return
  if (mode === 'ordinary' && !queued && shared?.(source, data)) return 'ordinary'
  if (mode === 'cache') return cue.current ? 'cache' : undefined
  if (cue.current || making?.(data, cue.id)) return 'recorded'
}
