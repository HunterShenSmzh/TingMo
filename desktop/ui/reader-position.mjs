// Split only at UTF-16 boundaries in the original text. Inserted illustrations have zero width.
function boundary(body, pos) {
  return (
    Number.isSafeInteger(pos) &&
    pos >= 0 &&
    pos <= body.length &&
    !(
      pos &&
      /[\uDC00-\uDFFF]/.test(body.charAt(pos)) &&
      /[\uD800-\uDBFF]/.test(body.charAt(pos - 1))
    )
  )
}

export function chapterRuns(body, marks = [], stops = []) {
  const images = new Map(),
    notes = []
  const cuts = new Set([0, body.length])
  for (const pos of stops) if (boundary(body, pos)) cuts.add(pos)
  for (const mark of marks) {
    if (!mark || !Number.isSafeInteger(mark.id) || mark.id <= 0 || !boundary(body, mark.anchor))
      continue
    if (
      mark.kind === 'image' &&
      [mark.w, mark.h].every((n) => Number.isInteger(n) && n > 0 && n <= 1920)
    ) {
      if (!images.has(mark.anchor)) images.set(mark.anchor, [])
      images.get(mark.anchor).push(mark)
      cuts.add(mark.anchor)
    } else if (
      mark.kind === 'note' &&
      Number.isInteger(mark.width) &&
      mark.width > 0 &&
      boundary(body, mark.anchor + mark.width)
    ) {
      notes.push(mark)
    }
  }
  notes.sort((a, b) => a.anchor - b.anchor || a.width - b.width)
  let end = 0
  const refs = new Map()
  for (const note of notes) {
    if (note.anchor < end) continue
    refs.set(note.anchor, note)
    cuts.add(note.anchor)
    end = note.anchor + note.width
    cuts.add(end)
  }
  const runs = []
  const positions = [...cuts].sort((a, b) => a - b)
  let note
  for (const [i, start] of positions.entries()) {
    const end = positions[i + 1]
    for (const image of images.get(start) || []) runs.push({ start, end: start, image })
    if (note && note.anchor + note.width <= start) note = undefined
    if (refs.has(start)) note = refs.get(start)
    if (end > start) runs.push({ start, end, note })
  }
  return runs
}

// Both offsets of a DOM range can fall on a nested note, an image or a text-node boundary.
// Maintain a per-document map instead of relying on innerText, layout or a synthetic placeholder.
export function bindArticle(
  article,
  body,
  marks,
  { cues = [], speaker = 'off', paragraphs = false } = {},
) {
  const doc = article.ownerDocument
  const anchors = new WeakMap(),
    firstImage = new Map()
  const texts = [],
    targets = new Map(),
    ordered = []
  const chunk = doc.createDocumentFragment()
  const labels = new Map(),
    starts = new Set(),
    blocks = new WeakMap()
  if (speaker === 'all' || speaker === 'roles')
    for (const cue of cues) {
      if (!cue.role || !boundary(body, cue.start) || (speaker === 'roles' && cue.role === '旁白'))
        continue
      labels.set(cue.start, cue.role)
    }
  if (paragraphs) {
    starts.add(0)
    for (const match of body.matchAll(/\n+/g)) {
      const pos = match.index + match[0].length
      if (pos < body.length) starts.add(pos)
    }
  }
  let parent = chunk
  function interactive(el, run, mark, label) {
    el.tabIndex = 0
    el.setAttribute('role', 'button')
    el.setAttribute('aria-label', label)
    el.setAttribute('aria-haspopup', 'dialog')
    el.title = label
    if (!targets.has(mark)) ordered.push(mark)
    targets.set(mark, el)
    anchors.set(el, run)
  }
  for (const run of chapterRuns(body, marks, [...starts, ...labels.keys()])) {
    const { start, end, image, note } = run
    if (starts.delete(start)) {
      const block = doc.createElement('div')
      block.className = 'readerParagraph'
      blocks.set(block, { start, end })
      anchors.set(block, blocks.get(block))
      chunk.append(block)
      parent = block
    }
    if (parent !== chunk) blocks.get(parent).end = end
    if (image) {
      const frame = doc.createElement('span')
      frame.className = image.plate ? 'bookPlate fullPlate' : 'bookPlate'
      const img = doc.createElement('img')
      img.alt = String(image.label || '书中插图')
      img.width = image.w
      img.height = image.h
      img.decoding = 'async'
      img.draggable = false
      frame.style.setProperty('--width', image.w + 'px')
      frame.style.setProperty('--ratio', image.w + ' / ' + image.h)
      interactive(frame, run, image, '放大查看 · ' + img.alt)
      anchors.set(img, run)
      if (!firstImage.has(start)) firstImage.set(start, frame)
      frame.append(img)
      parent.append(frame)
    } else {
      if (labels.has(start)) {
        const role = labels.get(start)
        const letters = Array.from(role)
        const badge = doc.createElement('span')
        badge.className = 'speakerBadge'
        badge.title = role
        badge.setAttribute(
          'data-label',
          letters.length > 5 ? letters.slice(0, 4).join('') + '…' : role,
        )
        badge.setAttribute('aria-hidden', 'true')
        badge.style.setProperty('--roleHue', String((role.codePointAt(0) * 29) % 360))
        anchors.set(badge, { start, end: start })
        parent.append(badge)
      }
      const text = doc.createTextNode(body.slice(start, end))
      anchors.set(text, run)
      texts.push({ start, end, text })
      if (note) {
        const ref = doc.createElement('span')
        ref.className = 'noteRef'
        interactive(
          ref,
          run,
          note,
          '查看脚注 ' + body.slice(note.anchor, note.anchor + note.width).slice(0, 32),
        )
        ref.append(text)
        parent.append(ref)
      } else parent.append(text)
    }
  }
  article.replaceChildren(chunk)
  // For an exact split use the next node for range starts, the previous one for ends.
  function point(pos, closing = false) {
    let left = 0,
      right = texts.length - 1
    while (left < right) {
      const mid = (left + right) >> 1
      if (pos < texts[mid].end || (closing && pos === texts[mid].end)) right = mid
      else left = mid + 1
    }
    const run = texts[left]
    return run ? [run.text, Math.max(0, Math.min(pos, run.end) - run.start)] : [article, 0]
  }
  function range(start, end = start) {
    const r = doc.createRange()
    r.setStart(...point(start))
    r.setEnd(...point(end, end > start))
    return r
  }
  function source(node, index) {
    if (node === article || blocks.has(node)) {
      const child = node.childNodes[index]
      return child ? anchors.get(child)?.start : (blocks.get(node)?.end ?? body.length)
    }
    const run = anchors.get(node)
    if (!run) return null
    if (node.nodeType !== 3) return index ? run.end : run.start
    const pos = Math.max(run.start, Math.min(run.end, run.start + index))
    return boundary(body, pos) ? pos : pos - 1
  }
  return {
    range,
    source,
    anchor: (pos) => firstImage.get(pos) || range(pos),
    targets,
    ordered,
    entry: (node) => {
      const run = anchors.get(node)
      return run?.image || run?.note
    },
  }
}

// Display rules can shorten, expand or remove text. Keep art and cue metadata in original
// coordinates; only the DOM adapter uses display offsets.
export function bindFilteredArticle(article, body, marks = [], options = {}, filtered) {
  if (!filtered) return bindArticle(article, body, marks, options)
  const { text, source } = filtered
  if (source.length !== text.length + 1 || source.at(-1) !== body.length)
    throw Error('排版位置映射已失效，请重新打开章节。')
  const project = (pos) => {
    let low = 0,
      high = source.length - 1
    while (low < high) {
      const mid = (low + high) >> 1
      if (source[mid] < pos) low = mid + 1
      else high = mid
    }
    return boundary(text, low) ? low : Math.min(text.length, low + 1)
  }
  const translated = marks.map((item) => {
    const anchor = project(item.anchor)
    return {
      ...item,
      original: item,
      anchor,
      width: item.kind === 'note' ? project(item.anchor + item.width) - anchor : item.width,
    }
  })
  const cues = (options.cues || []).flatMap((cue) => {
    const start = project(cue.start)
    return start === project(cue.end) ? [] : [{ ...cue, start }]
  })
  const rendered = bindArticle(article, text, translated, { ...options, cues })
  return {
    targets: new Map([...rendered.targets].map(([mark, el]) => [mark.original, el])),
    ordered: rendered.ordered.map((mark) => mark.original),
    entry: (node) => rendered.entry(node)?.original,
    range: (a, b = a) => rendered.range(project(a), project(b)),
    anchor: (pos) => rendered.anchor(project(pos)),
    source: (node, index) => source[rendered.source(node, index)] ?? null,
  }
}
