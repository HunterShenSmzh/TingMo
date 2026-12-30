// Speech drafts omit references and may skip entire inline endnotes. Never use the display
// text or a hand-edited translation as an offset map into the book.
export function excerpt(section, start, end, mapped = false) {
  if (
    !Number.isInteger(start) ||
    !Number.isInteger(end) ||
    start < 0 ||
    start >= end ||
    end > section.body.length
  )
    return null
  const text = section.body.slice(start, end)
  if (!text.trim()) return null
  const pieces = []
  const source = mapped ? new Uint32Array(end - start + 1) : null
  let length = 0
  function add(text, offset) {
    pieces.push(text)
    if (source) {
      for (let i = 0; i <= text.length; i++) source[length + i] = offset + i
      length += text.length
    }
  }
  let last = start
  for (const cue of section.cues) {
    if (cue.end <= start) continue
    if (cue.start >= end) break
    const from = Math.max(start, cue.start),
      until = Math.min(end, cue.end)
    const gap = section.body.slice(last, from)
    if (pieces.length && gap) add(gap.includes('\n') ? '\n' : gap.trim() ? '' : gap, last)
    add(cue.text.slice(from - cue.start, until - cue.start), from)
    last = until
  }
  const raw = pieces.join('')
  const spoken = raw.trim()
  const first = raw.length - raw.trimStart().length
  return {
    book: section.book.id,
    chapter: section.chapter,
    start,
    end,
    text,
    spoken,
    ...(source && { source: source.subarray(first, first + spoken.length + 1) }),
  }
}

// Compose voice filtering with the original, note-free selection. Older runtimes
// may omit the map. Never treat a replacement's length as a source offset.
export function filteredExcerpt(value, result) {
  const source =
    result.source?.length === result.text.length + 1
      ? Uint32Array.from(result.source, (i) => value.source[i])
      : value.spoken === result.text
        ? value.source
        : undefined
  return { ...value, spoken: result.text, source }
}

export function readerSelection({ doc, host, mapping, section, resolve, onSelection, notify }) {
  const toolbar = document.createElement('div')
  toolbar.className = 'readerActions lineup'
  toolbar.setAttribute('role', 'toolbar')
  toolbar.setAttribute('aria-label', '选文操作')
  toolbar.hidden = true
  let frame,
    selection,
    pressed = false,
    closed = false
  host.append(toolbar)
  const actions = [['copy', '复制']]
  if (onSelection)
    actions.push(['read', '朗读'], ['search', '搜索'], ['note', '书摘'], ['edit', '修订原句'])
  if (onSelection) actions.push(['purify', '净化'])
  for (const [action, label] of actions) {
    const button = document.createElement('button')
    button.type = 'button'
    button.dataset.selection = action
    button.textContent = label
    button.onpointerdown = (e) => e.preventDefault()
    button.onclick = async () => {
      if (!selection || closed || toolbar.inert) return
      const value = selection
      toolbar.inert = true
      try {
        if (action === 'copy') {
          try {
            await navigator.clipboard.writeText(value.text)
          } catch {
            if (!doc.execCommand('copy')) throw new Error('请按 Ctrl+C 复制选文。')
          }
          notify?.('已复制选文')
        } else {
          if (action === 'read' && value.filtered) {
            const result = await window.tingmo.call('textTools', {
              book: value.book,
              chapter: value.chapter,
              action: 'voice',
              text: value.spoken,
              map: true,
            })
            if (closed) return
            if (!result.text.trim()) throw Error('净化后没有可朗读的文字。')
            if ((await onSelection({ ...filteredExcerpt(value, result), action })) === false) return
          } else if ((await onSelection({ ...value, action })) === false) return
        }
        clear()
      } catch (e) {
        notify?.(e.message || '选文操作失败。')
      } finally {
        toolbar.inert = false
      }
    }
    toolbar.append(button)
  }
  function active() {
    if (doc.documentElement.style.userSelect === 'none') return null
    const sel = doc.getSelection()
    if (!sel?.rangeCount || sel.isCollapsed) return null
    const r = sel.getRangeAt(0)
    const owner = resolve ? resolve(r.startContainer) : { mapping, section }
    if (!owner || (resolve && owner !== resolve(r.endContainer))) return null
    const start = owner.mapping.source(r.startContainer, r.startOffset)
    const end = owner.mapping.source(r.endContainer, r.endOffset)
    const value = excerpt(owner.section, start, end, true)
    if (value) value.filtered = owner.section.cues.some((cue) => cue.voiceText !== undefined)
    return value ? { value, r } : null
  }
  function clear() {
    if (closed) return
    selection = null
    toolbar.hidden = true
    doc.getSelection()?.removeAllRanges()
  }
  function place() {
    if (closed || pressed) return
    const current = active()
    selection = current?.value
    if (!selection) {
      toolbar.hidden = true
      return
    }
    const origin = doc.defaultView.frameElement.getBoundingClientRect()
    const area = host.getBoundingClientRect()
    const rect = Array.from(current.r.getClientRects()).find(
      (r) =>
        r.width > 0 &&
        r.height > 0 &&
        origin.left + r.right > area.left &&
        origin.left + r.left < area.right &&
        origin.top + r.bottom > area.top &&
        origin.top + r.top < area.bottom,
    )
    if (!rect) {
      toolbar.hidden = true
      return
    }
    const read = toolbar.querySelector('[data-selection=read]')
    if (read) read.disabled = !selection.spoken
    toolbar.hidden = false
    const x = origin.left + rect.left - area.left + (rect.width - toolbar.offsetWidth) / 2
    const y = origin.top + rect.top - area.top
    toolbar.style.left = Math.max(4, Math.min(area.width - toolbar.offsetWidth - 4, x)) + 'px'
    toolbar.style.top =
      Math.max(
        0,
        Math.min(
          area.height - toolbar.offsetHeight,
          y > toolbar.offsetHeight + 12 ? y - toolbar.offsetHeight - 9 : y + rect.height + 9,
        ),
      ) + 'px'
  }
  function schedule() {
    if (closed) return
    cancelAnimationFrame(frame)
    frame = requestAnimationFrame(place)
  }
  function key(event) {
    if (toolbar.hidden) return false
    if (event.key === 'Escape') clear()
    else if (event.key === 'F10' && event.shiftKey)
      toolbar.firstChild.focus({ preventScroll: true })
    else return false
    event.preventDefault()
    return true
  }
  toolbar.onkeydown = (e) => {
    if (key(e)) doc.defaultView.focus()
  }
  doc.addEventListener('copy', (e) => {
    const picked = active()
    if (!picked || !e.clipboardData) return
    e.preventDefault()
    e.clipboardData.setData('text/plain', picked.value.text)
  })
  doc.addEventListener('selectionchange', schedule)
  doc.addEventListener('pointerdown', () => {
    pressed = true
    toolbar.hidden = true
  })
  doc.addEventListener('pointerup', () => {
    pressed = false
    schedule()
  })
  doc.addEventListener('pointercancel', () => {
    pressed = false
    schedule()
  })
  doc.defaultView.addEventListener('blur', () => {
    pressed = false
  })
  const observer = new ResizeObserver(schedule)
  observer.observe(host)
  function close() {
    closed = true
    observer.disconnect()
    cancelAnimationFrame(frame)
    toolbar.remove()
  }
  function selectable(enabled) {
    doc.documentElement.style.userSelect = enabled ? '' : 'none'
    if (!enabled) clear()
  }
  return { key, active, close, schedule, selectable }
}
