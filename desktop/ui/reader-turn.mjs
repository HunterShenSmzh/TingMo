export function installReadingOptions(prefs) {
  const flow = document.querySelector('[data-pref=flow]')
  flow.querySelector('[value=scrolled]').textContent = '上下滚动'
  const entries = [
    ['continuousReading', '滚动阅读时连续显示相邻章节'],
    ['pageDrag', '在页边拖动翻页'],
  ]
  let previous = flow.closest('label')
  for (const [key, title] of entries) {
    prefs[key] ??= true
    const label = document.createElement('label')
    const input = document.createElement('input')
    input.type = 'checkbox'
    input.dataset.pref = key
    label.append(title, input)
    previous.after(label)
    previous = label
  }
}

export function finishDrag(distance, maximum, width, velocity) {
  if (maximum < 5) return true
  if (distance < 12 || distance < maximum * 0.4) return false
  return distance >= width * 0.32 || (distance >= 34 && velocity > 0.55)
}

export function wheelDelta(event) {
  if (event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) return 0
  const factor = event.deltaMode === 2 ? 320 : event.deltaMode === 1 ? 18 : 1
  return factor * (Math.abs(event.deltaX) > Math.abs(event.deltaY) ? event.deltaX : event.deltaY)
}

export const seamStyles = String.raw`
  .chapterSeam{display:flex;align-items:center;justify-content:center;gap:1em;
    white-space:nowrap;user-select:none;max-width:100%;margin:1.5em 0;opacity:.65;
    font:13px/1.6 system-ui;letter-spacing:.04em}
  .chapterSeam span{overflow:hidden;text-overflow:ellipsis}
  .chapterSeam:before,.chapterSeam:after{content:"";min-width:1em;flex:1;opacity:.36;border-top:1px solid}
  .chapterSeam.stripTitle{white-space:normal;overflow-wrap:anywhere;opacity:.86;
    font-family:inherit;font-weight:600;font-size:1.08em;line-height:1.5;text-align:center;margin:2.4em 0 1.4em;letter-spacing:.06em}
`

export function readerTurns({
  prefs,
  controls,
  renderer,
  doc,
  host,
  section,
  strip,
  number = () => section.chapter,
  playing,
  turn,
  crossChapter,
  notify,
  volumes = {},
  turnStyle = 2,
}) {
  const paginated = prefs.flow === 'paginated'
  const pass = !paginated && prefs.continuousReading !== false && crossChapter
  const handles = []
  const abort = new AbortController()
  const { signal } = abort
  let busy = false,
    drag,
    shade,
    freeze = 0,
    delta = 0,
    previousWheel = 0
  const atEdge = (direction) =>
    direction > 0
      ? paginated
        ? renderer.atEnd
        : renderer.viewSize - renderer.end < 3
      : paginated
        ? renderer.atStart
        : renderer.start <= 1
  const available = (direction) =>
    (direction > 0 ? number() < section.chapters.length : number() > 1) || volumes[direction]
  const selected = () => doc.getSelection()?.type === 'Range'
  async function move(direction, scroll = false) {
    if (busy || signal.aborted || playing?.()) return
    busy = true
    try {
      if (scroll) {
        if (available(direction)) await crossChapter(number() + direction, direction > 0 ? 0 : -1)
      } else await turn(direction > 0)
    } catch (error) {
      notify?.(error.message || '翻页失败。')
    } finally {
      busy = false
    }
  }
  if (pass)
    for (const direction of [-1, 1]) {
      if (!available(direction)) continue
      const page = strip ? (direction > 0 ? strip.last : strip.first) : number()
      const adjacent = section.chapters[page - 1 + direction]
      if (strip && (adjacent || !volumes[direction])) continue
      const el = doc.createElement('div')
      el.className = 'chapterSeam'
      el.setAttribute('aria-hidden', 'true')
      const label = doc.createElement('span')
      const neighbor = section.chapters[page - 1 + direction]
      label.textContent = neighbor
        ? (direction > 0 ? '下一章' : '上一章') + ' · ' + neighbor.title
        : (direction > 0 ? '下一卷' : '上一卷') + ' · ' + volumes[direction].title
      el.append(label)
      if (direction > 0) doc.body.append(el)
      else doc.body.prepend(el)
    }
  if (pass || paginated) {
    // A newly opened chapter ignores the momentum from the preceding wheel gesture.
    freeze = performance.now() + 430
    const wheel = (e) => {
      if (busy || drag || selected() || playing?.() || e.defaultPrevented) return
      controls?.stop()
      if (!paginated && Math.abs(e.deltaX) > Math.abs(e.deltaY)) return
      const step = wheelDelta(e)
      if (!step) return
      const direction = Math.sign(step)
      if (!paginated && !atEdge(direction)) {
        delta = 0
        return
      }
      const now = performance.now()
      if (now - previousWheel > 230 || Math.sign(delta) !== direction) delta = 0
      previousWheel = now
      if (now < freeze) return
      delta += step
      if (Math.abs(delta) < 65) return
      e.preventDefault()
      freeze = now + 420
      delta = 0
      move(direction, !paginated)
    }
    doc.addEventListener('wheel', wheel, { passive: false })
    host.addEventListener('wheel', wheel, { passive: false, signal })
  }

  if (paginated && prefs.pageDrag !== false) {
    shade = document.createElement('div')
    shade.className = 'paperShade'
    shade.dataset.effect = turnStyle
    shade.hidden = true
    host.append(shade)
    for (const direction of [-1, 1]) {
      const handle = document.createElement('div')
      handle.className = 'turnEdge ' + (direction > 0 ? 'nextEdge' : 'prevEdge')
      handle.title =
        direction > 0 ? '向左拖动翻到下一页，拖回可取消' : '向右拖动翻到上一页，拖回可取消'
      handle.setAttribute('aria-hidden', 'true')
      handles.push(handle)
      host.append(handle)
      handle.onpointerdown = (e) => {
        if (!e.isPrimary || e.button !== 0 || drag || busy || playing?.() || selected()) return
        if (atEdge(direction) && !available(direction)) return
        controls?.stop()
        e.preventDefault()
        handle.setPointerCapture(e.pointerId)
        drag = {
          direction,
          id: e.pointerId,
          start: e.clientX,
          width: renderer.size,
          distance: 0,
          maximum: 0,
          at: e.timeStamp,
          velocity: 0,
          edge: atEdge(direction),
        }
      }
      handle.onpointermove = (e) => {
        if (drag?.id !== e.pointerId) return
        const d = drag
        const distance = Math.max(0, Math.min(d.width - 1, d.direction * (d.start - e.clientX)))
        const change = distance - d.distance
        if (!d.edge && turnStyle !== 4) renderer.scrollBy(change * d.direction, 0)
        d.velocity = change / Math.max(1, e.timeStamp - d.at)
        d.at = e.timeStamp
        d.maximum = Math.max(d.maximum, distance)
        d.distance = distance
        shade.hidden =
          prefs.reduced ||
          turnStyle === 1 ||
          turnStyle === 4 ||
          distance < 4 ||
          matchMedia('(prefers-reduced-motion:reduce)').matches
        shade.style.left = (direction > 0 ? d.width - distance : distance) + 'px'
        shade.classList.toggle('backward', direction < 0)
      }
      handle.onpointerup = (e) => {
        if (drag?.id !== e.pointerId) return
        const d = drag
        const velocity = e.timeStamp - d.at < 95 ? d.velocity : 0
        const commit = finishDrag(d.distance, d.maximum, d.width, velocity)
        drag = null
        shade.hidden = true
        if (d.maximum < 5 && controls?.tap(e)) {
          if (!d.edge && turnStyle !== 4) renderer.scrollBy(-d.distance * direction, 0)
          return
        }
        if (d.edge || turnStyle === 4) {
          if (commit) move(direction)
          return
        }
        if (d.maximum < 5) {
          renderer.scrollBy(-d.distance * direction, 0)
          move(direction)
          return
        }
        // Foliate clamps scrollBy and snap to the current page and its two neighbours.
        renderer.snap(direction * (commit ? 0.5 : -0.5), 0)
      }
      handle.onlostpointercapture = handle.onpointercancel = () => cancel()
    }
  }
  function cancel() {
    if (!drag) return false
    if (!drag.edge && turnStyle !== 4) renderer.scrollBy(-drag.distance * drag.direction, 0)
    shade.hidden = true
    drag = null
    return true
  }
  function key(e) {
    if (controls?.key(e)) return true
    if (e.key === 'Escape' && cancel()) {
      e.preventDefault()
      return true
    }
    if (
      e.defaultPrevented ||
      e.ctrlKey ||
      e.altKey ||
      e.shiftKey ||
      e.metaKey ||
      e.isComposing ||
      (e.key !== 'PageDown' && e.key !== 'PageUp') ||
      playing?.()
    )
      return false
    e.preventDefault()
    const direction = e.key === 'PageDown' ? 1 : -1
    move(direction, pass && atEdge(direction))
    return true
  }
  document.addEventListener(
    'keydown',
    (e) => {
      if (
        !document.querySelector('dialog[open]') &&
        !e.target.closest?.('input,select,textarea,[contenteditable]')
      )
        key(e)
    },
    { signal, capture: true },
  )
  function close() {
    abort.abort()
    for (const handle of handles) handle.remove()
    shade?.remove()
  }
  return { key, close }
}
