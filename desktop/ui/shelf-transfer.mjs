import { byVolume, placeInSeries } from './shelf-order.mjs'

// Keep the source tile in the DOM throughout a native drag. Opening a second modal would cancel
// the drag in Chromium. The tray offers the same target positions as the keyboard-accessible menu.
export function seriesDropTargets(parent, { books, guard, write, notify, finished }) {
  const tray = document.createElement('div')
  tray.className = 'seriesTransfer'
  tray.innerHTML =
    '<small></small><div class="transferSlots"></div><div class="transferNames"></div>'
  tray.hidden = true
  parent.append(tray)
  const [label, slots, names] = tray.children
  let source, hovered, timer, focus
  function leave() {
    clearTimeout(timer)
    if (hovered) delete hovered.dataset.drop
    hovered = null
  }
  function clear() {
    leave()
    tray.hidden = true
    names.replaceChildren()
    slots.replaceChildren()
    focus = null
    source = null
  }
  function target(caption, name, before, folder = false) {
    const entry = document.createElement('span')
    entry.textContent = caption
    entry.title = caption
    entry.ondragover = (e) => {
      if (!source) return
      e.preventDefault()
      if (entry === hovered) return
      leave()
      hovered = entry
      entry.dataset.drop = 'true'
      if (folder && name) timer = setTimeout(() => positions(name), 480)
    }
    entry.ondragleave = leave
    entry.ondrop = guard(async (e) => {
      if (!source) return
      e.preventDefault()
      e.stopPropagation()
      const book = source
      clear()
      await write(placeInSeries(book, books(), name, before))
      finished()
      notify(name ? '已移到《' + name + '》' : '已移回书架')
    })
    return entry
  }
  function positions(name) {
    if (!source || name === focus) return
    focus = name
    const visible = books()
      .filter((b) => b.series === name && !b.hidden)
      .sort(byVolume)
    label.textContent = '《' + name + '》 · 拖到下方卷号前插入，或放在末尾'
    slots.replaceChildren(
      ...visible.map((b) => target('卷 ' + b.volume + ' 前 · ' + b.title, name, b.id)),
      target('放在末尾', name),
    )
    slots.scrollLeft = 0
    tray.hidden = false
  }
  function begin(book, name) {
    clear()
    source = book
    if (name) return positions(name)
    label.textContent = '拖到系列上松手追加，悬停后可选插入位置'
    const available = new Set(
      books()
        .map((b) => b.series)
        .filter((s) => s && s !== book.series),
    )
    names.append(target('移回书架', ''))
    for (const series of available) names.append(target(series, series, null, true))
    tray.hidden = false
  }
  for (const strip of [slots, names])
    strip.addEventListener('dragover', (e) => {
      if (strip.scrollWidth <= strip.clientWidth) return
      const { left, right } = strip.getBoundingClientRect()
      if (e.clientX - left < 34) strip.scrollLeft -= 38
      if (right - e.clientX < 34) strip.scrollLeft += 38
    })
  return { begin, clear, positions }
}
