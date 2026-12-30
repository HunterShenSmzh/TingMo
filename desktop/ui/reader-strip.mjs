import { bindFilteredArticle } from './reader-position.mjs'
import { attachArt } from './reader-art.mjs'

// Read adjacent chapters without writing progress or creating cue rows. The publication stays
// small even for serialized books with thousands of short sections.
export async function chapterStrip(center, enabled, load, alive = () => true) {
  if (!enabled) return [center]
  const neighbors = async (direction) => {
    const result = []
    let chars = 0
    for (let i = 1; i <= 12 && (i <= 2 || chars < 1500); i++) {
      const number = center.chapter + i * direction
      if (number < 1 || number > center.chapters.length || !alive()) break
      const section = await load(number)
      if (!alive() || !section || section.chapter !== number || section.book?.id !== center.book.id)
        break
      if (!section.body?.length || !section.cues?.length) break
      result.push({ ...section, chapters: center.chapters })
      chars += section.body.length
    }
    return result
  }
  const [before, after] = await Promise.all([neighbors(-1), neighbors(1)])
  return [...before.reverse(), center, ...after]
}

export function spokenPosition(body, cue, time, duration) {
  if (
    !Number.isFinite(time) ||
    !Number.isFinite(duration) ||
    duration <= 0 ||
    time < 0 ||
    !cue ||
    cue.start < 0 ||
    cue.end > body.length ||
    cue.end <= cue.start
  )
    return null
  const progress = Math.min(time / duration, 1)
  let anchor = cue.start + Math.floor((cue.end - cue.start - 1) * progress)
  if (anchor > cue.start && /[\uDC00-\uDFFF]/.test(body[anchor])) anchor--
  return anchor
}
export function visibleOffsets(number, length, first, last) {
  const boundary = (point, other) => {
    if (!point) return other
    if (point.chapter === number) return Math.max(0, Math.min(length, point.offset))
    return point.chapter < number ? 0 : length
  }
  return { start: boundary(first, 0), end: boundary(last, length) }
}

export function bindStrip({ doc, parts, options, pages, filtered, current }) {
  const records = new Map()
  const fragment = doc.createDocumentFragment()
  for (const part of parts) {
    const number = part.chapter
    if (records.size) {
      const title = doc.createElement('h2')
      title.className = 'chapterSeam stripTitle'
      title.dataset.stripChapter = number
      title.textContent = part.chapters[number - 1].title
      fragment.append(title)
    }
    const article = doc.createElement('article')
    article.dataset.stripChapter = number
    article.dataset.chapter = number
    article.setAttribute('aria-label', part.chapters[number - 1].title)
    const display = filtered.get(number)
    const mapping = bindFilteredArticle(
      article,
      part.body,
      part.art,
      { ...options, cues: part.cues },
      display,
    )
    if (article.textContent !== (display?.text ?? part.body))
      throw Error('正文无法排版，请尝试其他章节。')
    fragment.append(article)
    records.set(number, { section: part, article, mapping })
  }
  doc.body.replaceChildren(fragment)
  for (const item of records.values()) {
    item.art = attachArt(item.mapping, item.section, pages)
    item.art.active?.(item.section.chapter === current.chapter)
  }
  function locate(node) {
    const el = node?.nodeType === 1 ? node : node?.parentElement
    return records.get(Number(el?.closest('[data-strip-chapter]')?.dataset.stripChapter))
  }
  function point(node, offset) {
    const item = locate(node)
    if (!item) return null
    return { chapter: item.section.chapter, offset: item.mapping.source(node, offset) ?? 0 }
  }
  function activate(section) {
    const active = records.get(section.chapter)
    if (
      !active ||
      active.section.body !== section.body ||
      active.section.book.id !== section.book.id
    )
      return
    for (const item of records.values()) {
      item.art.active?.(item === active)
      item.article.toggleAttribute('data-active', item === active)
    }
    active.section = section
    return active
  }
  const close = () => {
    for (const item of records.values()) item.art.close()
    records.clear()
  }
  return {
    activate,
    close,
    locate,
    point,
    records,
    first: parts[0].chapter,
    last: parts.at(-1).chapter,
    art: (event) => locate(event.target)?.art.activate(event),
  }
}
