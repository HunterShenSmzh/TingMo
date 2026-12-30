import { panel } from './dialog.mjs'

// The publication iframe has its own stylesheet. Reserve space before requesting bytes to
// avoid a late-loading image moving the page, highlighted sentence, or the reading cursor.
export const artStyles = String.raw`
article .noteRef{
  color:light-dark(#5c46a5,#c4b6ff);font:600 .74em/1.2 system-ui;letter-spacing:normal;
  vertical-align:super;border-radius:.38em;cursor:pointer;padding:.08em .18em;margin:0 .07em;
  background:light-dark(#6d52c214,#ddd3ff24);box-decoration-break:clone;
}
article .noteRef:hover{background:light-dark(#6d52c230,#ddd3ff40)}
article [role=button]:focus-visible{outline:2px solid currentColor;outline-offset:2px}
article .bookPlate{
  position:relative;display:block;margin:1em auto;cursor:zoom-in;overflow:hidden;
  width:min(100%,max(44px,var(--width)));aspect-ratio:var(--ratio);
  max-height:min(360px,58vh);border-radius:7px;break-inside:avoid;
  background:light-dark(#26193109,#dee2ff11);user-select:none;
}
article .bookPlate.fullPlate{max-height:min(580px,78vh)}
article .bookPlate img{position:absolute;inset:0;width:100%;height:100%;object-fit:contain}
article .bookPlate img:not([src]){visibility:hidden}
article .bookPlate:after{
  position:absolute;bottom:9px;right:9px;padding:4px 8px;content:"放大";
  border-radius:20px;background:#1c193ac0;color:white;font:12px system-ui;
  opacity:0;transition:opacity .2s;
}
article .bookPlate:is(:hover,:focus-visible):after{opacity:1}
article .bookPlate[data-error]:after{opacity:1;content:"插图暂不可用 · 重试"}
`

export function inlineImageURL(result) {
  const jpeg = result?.image
  if (
    typeof jpeg !== 'string' ||
    jpeg.length > 5592408 ||
    !jpeg.startsWith('/9j/') ||
    !/^[\w+/]+={0,2}$/.test(jpeg)
  )
    throw new Error('本地插图不可用。')
  return 'data:image/jpeg;base64,' + jpeg
}

export function attachArt(mapping, section, pages) {
  const { targets, ordered } = mapping
  if (!ordered.length)
    return {
      close() {},
      activate() {
        return false
      },
    }
  const book = section.book.id
  let closed = false,
    dialog,
    loading = 0
  const visible = new Set(),
    queue = new Set(),
    inflight = new Map()
  function load(id) {
    if (!inflight.has(id)) {
      const promise = window.tingmo
        .call('inlineImage', { book, id })
        .then(inlineImageURL)
        .finally(() => inflight.delete(id))
      inflight.set(id, promise)
    }
    return inflight.get(id)
  }
  // Adjacent pages can contain whole galleries. Limit concurrent bridge messages, discard
  // stale requests and release image data when a plate is no longer visible.
  function pump() {
    while (!closed && queue.size && loading < 2) {
      const el = queue.values().next().value
      queue.delete(el)
      loading++
      load(mapping.entry(el).id)
        .then((url) => {
          if (!closed && visible.has(el)) {
            el.firstChild.src = url
            delete el.dataset.error
          }
        })
        .catch(() => {
          if (!closed) el.dataset.error = 'true'
        })
        .finally(() => {
          loading--
          pump()
        })
    }
  }
  const observer = new IntersectionObserver(
    (entries) => {
      for (const { target, isIntersecting } of entries) {
        if (isIntersecting) {
          visible.add(target)
          queue.add(target)
        } else {
          visible.delete(target)
          queue.delete(target)
          target.firstChild.removeAttribute('src')
        }
      }
      pump()
    },
    { rootMargin: '180px' },
  )
  let count = 0
  for (const [mark, el] of targets) {
    if (mark.kind !== 'image') continue
    count++
    el.firstChild.onerror = () => {
      if (el.firstChild.hasAttribute('src')) el.dataset.error = 'true'
    }
    observer.observe(el)
  }
  const notes = ordered.length - count
  const chip = document.createElement('button')
  chip.className = 'chapterArt'
  chip.textContent = [count ? '插图 ' + count : '', notes ? '脚注 ' + notes : '']
    .filter(Boolean)
    .join(' · ')
  chip.title = '查看本章插图和脚注'
  chip.setAttribute('aria-haspopup', 'dialog')
  chip.onclick = () => {
    const nearby = ordered.find((m) => m.anchor >= section.offset) || ordered.at(-1)
    show(nearby, chip)
  }
  pages.append(chip)
  function show(first, trigger) {
    if (dialog?.el.open || closed) return
    const p = panel(
      first.kind === 'note' ? '脚注' : '插图',
      '<div class="artControls lineup"><button type="button" class="before">上一项</button><span class="artIndex muted"></span><button type="button" class="after">下一项</button><button type="button" class="zoom" hidden>原始尺寸</button></div>' +
        '<div class="artPreview" aria-live="polite" tabindex="0"></div><p class="artLabel muted"></p>',
      '返回原文',
    )
    dialog = p
    p.el.classList.add('readerArt')
    p.get('.cancelPanel').hidden = true
    p.submit(() => true)
    const frame = p.get('.artPreview'),
      zoom = p.get('.zoom')
    const prev = p.get('.before'),
      next = p.get('.after')
    let index = ordered.indexOf(first),
      version = 0
    p.el.addEventListener('close', () => {
      if (dialog === p) dialog = null
      if (!closed && trigger?.isConnected) trigger.focus({ preventScroll: true })
    })
    async function render() {
      const ticket = ++version
      const current = ordered[index]
      const photo = current.kind === 'image'
      const marker = section.body.slice(
        current.anchor,
        current.anchor + Math.min(32, current.width),
      )
      p.get('h2').textContent = photo ? '书中插图' : '脚注 · ' + marker
      p.el.classList.toggle('illustrated', photo)
      p.get('.artIndex').textContent = index + 1 + ' / ' + ordered.length
      prev.disabled = index === 0
      next.disabled = index === ordered.length - 1
      prev.hidden = next.hidden = ordered.length === 1
      zoom.hidden = true
      frame.classList.remove('fullSize')
      frame.replaceChildren()
      frame.scrollTop = frame.scrollLeft = 0
      frame.textContent = '正在读取…'
      const caption = p.get('.artLabel')
      caption.textContent = photo
        ? current.label || ''
        : section.chapters[section.chapter - 1]?.title || ''
      caption.hidden = !caption.textContent
      try {
        const value = photo
          ? await load(current.id)
          : await window.tingmo.call('inlineNote', { book, id: current.id })
        if (closed || ticket !== version || !p.el.open) return
        if (!photo) {
          frame.textContent = value?.note || '本地脚注不可用。'
          return
        }
        const img = document.createElement('img')
        img.alt = current.label || '插图'
        img.src = value
        img.draggable = false
        zoom.hidden = false
        zoom.textContent = '原始尺寸'
        zoom.onclick = img.onclick = () => {
          const full = frame.classList.toggle('fullSize')
          zoom.textContent = full ? '适应窗口' : '原始尺寸'
          if (full) frame.scrollLeft = (frame.scrollWidth - frame.clientWidth) / 2
        }
        img.onerror = () => {
          if (ticket === version) {
            frame.textContent = '插图无法显示。'
            zoom.hidden = true
          }
        }
        frame.replaceChildren(img)
        const el = targets.get(current)
        if (visible.has(el)) {
          delete el.dataset.error
          el.firstChild.src = value
        }
      } catch {
        if (!closed && ticket === version && p.el.open)
          frame.textContent = '暂时无法读取，请重新打开。'
      }
    }
    prev.onclick = () => {
      if (index > 0) {
        index--
        render()
      }
    }
    next.onclick = () => {
      if (index < ordered.length - 1) {
        index++
        render()
      }
    }
    p.el.onkeydown = (e) => {
      e.stopPropagation()
      if (frame.classList.contains('fullSize')) return
      if (e.key === 'ArrowLeft') prev.click()
      else if (e.key === 'ArrowRight') next.click()
      else return
      e.preventDefault()
    }
    render()
  }
  function activate(e) {
    const el = e.target.closest?.('[role=button]')
    const item = mapping.entry(el)
    if (!item) return false
    if (e.type === 'keydown' && e.key !== 'Enter' && e.key !== ' ') return false
    e.preventDefault()
    e.stopPropagation()
    show(item, el)
    return true
  }
  function close() {
    closed = true
    observer.disconnect()
    queue.clear()
    visible.clear()
    chip.remove()
    if (dialog?.el.open) dialog.close()
  }
  function active(enabled) {
    if (enabled && !chip.isConnected) pages.append(chip)
    else if (!enabled) chip.remove()
  }
  return { activate, close, active }
}
