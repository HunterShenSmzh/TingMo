'use strict'

// Keep chapter markers and media time local to each volume. The series index
// separately holds the absolute clock, including everything in earlier books.
function audiobookParts(rate, write, release) {
  let active
  async function flush() {
    if (!active) return
    const { name, clips, book } = active
    await write(name, clips, book)
    for (const clip of clips) await release(clip)
  }
  async function add(clip, book, stem) {
    const frames = (clip.size - 44) / 2
    const next =
      !active ||
      active.stem !== stem ||
      active.clips.length >= 255 ||
      active.frames + frames > rate * 43200
    if (next) {
      const part = active?.stem === stem ? active.part + 1 : 1
      await flush()
      const suffix = part === 1 ? '' : ' · ' + String(part).padStart(3, '0')
      active = {
        stem,
        book: { ...book, title: book.title + suffix },
        name: stem + suffix + '.m4b',
        part,
        clips: [],
        frames: 0,
      }
    }
    const start = active.frames
    active.clips.push(clip)
    active.frames += frames
    return { name: active.name, start, part: active.part }
  }
  return {
    add,
    finish: async () => {
      await flush()
      active = null
    },
  }
}
module.exports = { audiobookParts }
