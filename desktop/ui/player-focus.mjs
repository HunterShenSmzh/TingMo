import { icon } from './art.mjs'
import { stamp } from './pcm.mjs'
import { drawBackdrop, drawJacket, jacket, loadArt } from './visuals.mjs'
import { speechFraction, textAt, transcriptBlocks } from './player-transcript.mjs'
import { playbackOutlook } from './player-next.mjs'

export function playerFocus({
  state,
  guard,
  shortcut,
  seek,
  chapter,
  history,
  queue,
  jump,
  repair,
  readAlong,
  upcoming,
  openContinuous,
  onFlags,
  showReader,
  prefs,
}) {
  const root = document.querySelector('#tm-afterglow')
  const bar = root.querySelector('.player')
  const entry = bar.querySelector('.now')
  const toast = root.querySelector('.toast')
  const dialog = document.createElement('dialog')
  dialog.id = 'playerFocus'
  dialog.setAttribute('aria-label', '完整播放器')
  dialog.innerHTML = `
    <canvas class="focusScene" width="960" height="600" aria-hidden="true"></canvas>
    <header>
      <button type="button" class="focusClose" title="收起播放器 · Esc">${icon('down', 19)}收起</button>
      <div>
        <button type="button" class="focusRead" title="在原文中跟随当前句">${icon('book', 16)}读原文</button>
        <button type="button" class="focusHistory">${icon('history')}收听记录</button>
        <button type="button" class="focusQueue">${icon('list')}播放队列</button>
        <button type="button" class="focusJump" title="跳转收听 · Ctrl+G">${icon('next')}跳转</button>
      </div>
    </header>
    <div class="focusBody">
      <section class="focusBook">
        <div class="focusJacket"><canvas width="432" height="600" aria-hidden="true"></canvas></div>
        <div class="focusInfo">
          <small class="focusSeries"></small>
          <h2></h2>
          <label class="focusPicker">${icon('list', 15)}
            <select aria-label="选章并播放" title="选章并播放"></select>${icon('down', 15)}
          </label>
          <button type="button" class="focusUpcoming">
            <span>连播设置 ${icon('next', 13)}</span>
            <small></small><small hidden></small>
          </button>
        </div>
      </section>
      <section class="focusWords">
        <div class="focusDetails">
          <div><span class="focusLive" aria-hidden="true"><i></i><i></i><i></i><i></i></span><strong></strong></div>
          <small class="focusSounds" hidden></small>
          <small class="focusCounter"></small>
        </div>
        <div class="focusScroll" tabindex="0" aria-label="原文跟读">
          <div class="focusLine" hidden></div>
          <div class="focusParagraphs"></div>
        </div>
        <div class="focusActions">
          <button type="button" class="focusFlag">${icon('flag', 15)}<span>标错</span></button>
          <button type="button" class="focusRepair">${icon('eq', 16)}修订本句</button>
          <button type="button" class="focusFollow" hidden>${icon('undo', 15)}回到当前句</button>
        </div>
      </section>
    </div>`
  root.append(dialog)
  const get = (selector) => dialog.querySelector(selector)
  const area = get('.focusScroll')
  const text = get('.focusParagraphs')
  const line = get('.focusLine')
  const picker = get('select')
  const follow = get('.focusFollow')
  const flag = get('.focusFlag')
  const fix = get('.focusRepair')
  const upcomingButton = get('.focusUpcoming')
  const outlook = playbackOutlook(window.tingmo.call, ({ text, extra, detail }) => {
    const [status, more] = upcomingButton.querySelectorAll('small')
    status.textContent = text
    more.hidden = !extra
    more.textContent = extra || ''
    upcomingButton.title = detail
  })
  upcomingButton.onclick = openContinuous
  let data, active, lastOffset, lastTarget, lastPaint, artId, placeholder, toastMarker
  let cues = []
  let following = true
  let flagBusy = false
  const reduced = () => prefs.reduced || matchMedia('(prefers-reduced-motion: reduce)').matches
  const range = document.createRange()
  function resume() {
    following = true
    follow.hidden = true
    position(true)
  }
  function pauseFollow() {
    if (!following) return
    following = false
    follow.hidden = false
    area.scrollTo({ top: area.scrollTop, behavior: 'instant' })
  }
  area.addEventListener('wheel', pauseFollow, { passive: true })
  area.addEventListener('touchmove', pauseFollow, { passive: true })
  area.onpointerdown = (event) => {
    if (event.clientX - area.getBoundingClientRect().left >= area.clientWidth) pauseFollow()
  }
  area.onkeydown = (event) => {
    if (['PageDown', 'PageUp', 'Home', 'End', 'ArrowDown', 'ArrowUp'].includes(event.code))
      pauseFollow()
    if (event.code === 'Enter' && event.target.classList.contains('focusCue')) event.target.click()
  }
  follow.onclick = resume
  let quiet
  function wake() {
    clearTimeout(quiet)
    quiet = null
    dialog.classList.remove('quiet')
    if (dialog.open && state().running)
      quiet = setTimeout(() => {
        if (
          dialog.open &&
          state().running &&
          !dialog.querySelector('button:focus-visible,input:focus-visible,select:focus-visible')
        )
          dialog.classList.add('quiet')
      }, 5000)
  }
  dialog.addEventListener('pointermove', wake)
  dialog.addEventListener('pointerdown', wake)
  dialog.addEventListener('keydown', wake)
  dialog.addEventListener('focusin', wake)
  area.onclick = guard((event) => {
    const cue = event.target.closest('.focusCue')
    if (!cue || !data || state().data !== data) return
    if (cue !== active || !state().running) seek(Number(cue.dataset.index))
    area.focus({ preventScroll: true })
    resume()
  })
  // The range returns real layout coordinates, including CJK punctuation, zoom,
  // font fallback and wrapping. Read layout only when the projected offset changes.
  function position(force = false) {
    if (!dialog.open || !active) return
    const now = performance.now()
    if (!force && now - lastPaint < 100) return
    lastPaint = now
    const { audio, seconds, index, remaining } = state()
    if (active !== cues[index]) return
    const summary =
      '第 ' + (index + 1) + ' / ' + cues.length + ' 句 · 约剩 ' + stamp(Math.ceil(remaining))
    const counter = get('.focusCounter')
    if (counter.textContent !== summary) counter.textContent = summary
    const node = active.firstChild
    if (!node) return
    const [from, to] = textAt(node.data, speechFraction(audio, seconds))
    if (!force && from === lastOffset) return
    lastOffset = from
    const block = active.parentElement
    const lh = parseFloat(getComputedStyle(block).lineHeight)
    const long = block.offsetHeight > lh * 4.5
    let middle = block.offsetTop + block.offsetHeight / 2
    line.hidden = !long
    if (long) {
      range.setStart(node, from)
      range.setEnd(node, to)
      const rect = range.getBoundingClientRect()
      if (!rect.height) return
      middle = rect.top + rect.height / 2 - area.getBoundingClientRect().top + area.scrollTop
      line.style.transform = 'translateY(' + Math.round(middle - lh / 2) + 'px)'
      line.style.height = lh + 'px'
    }
    if (!following) return
    const height = area.clientHeight
    const target = Math.max(0, Math.round(middle - height * 0.43))
    if (!force && Math.abs(lastTarget - target) < 2) return
    lastTarget = target
    area.scrollTo({
      top: target,
      behavior: reduced() || Math.abs(target - area.scrollTop) > height ? 'instant' : 'smooth',
    })
  }
  new ResizeObserver(() => position(true)).observe(area)
  async function artwork(book) {
    const token = (artId = {})
    const [cover, banner] = await Promise.all([jacket(book), loadArt(book, 'banner')])
    if (!dialog.open || artId !== token) return
    drawJacket(get('.focusJacket canvas'), book, cover)
    drawBackdrop(get('.focusScene'), book, cover, banner, prefs.backdrop)
  }
  function populate(next) {
    const { book, chapter, chapters } = next
    if (data?.book.id !== book.id) {
      get('h2').textContent = get('h2').title = book.title
      get('.focusSeries').textContent = book.series
        ? book.series + ' · 第 ' + book.volume + ' 卷'
        : book.author || '听墨'
      const options = document.createDocumentFragment()
      for (const ch of chapters) options.append(new Option(ch.number + ' · ' + ch.title, ch.number))
      picker.replaceChildren(options)
      guard(() => artwork(book))()
    }
    data = next
    active = null
    following = follow.hidden = true
    picker.value = chapter
    cues = []
    const content = document.createDocumentFragment()
    for (const { first, end } of transcriptBlocks(data.cues)) {
      const p = document.createElement('p')
      for (let i = first; i < end; i++) {
        const span = document.createElement('span')
        span.className = 'focusCue'
        span.setAttribute('role', 'button')
        span.tabIndex = -1
        span.dataset.index = i
        span.textContent = data.cues[i].text
        span.title = '跳转至第 ' + (i + 1) + ' 句'
        p.append(span)
        cues.push(span)
      }
      content.append(p)
    }
    text.replaceChildren(content)
  }
  function refresh() {
    if (!dialog.open) return
    const next = state()
    if (!next.running || !quiet) wake()
    if (!next.data || next.rendering || next.selection || bar.hidden) return close()
    if (!next.data.cues[next.index]) return
    if (data !== next.data) populate(next.data)
    outlook.update(data, prefs, upcoming(data))
    const current = data.cues[next.index]
    const marked = data.flags?.some((f) => f.chapter === data.chapter && f.id === current.id)
    flag.setAttribute('aria-pressed', !!marked)
    flag.querySelector('span').textContent = marked ? '已标错' : '标错'
    get('.focusDetails strong').textContent = current.role + ' · ' + current.mood
    if (active === cues[next.index]) return
    if (active) {
      active.tabIndex = -1
      active.removeAttribute('aria-current')
      active.parentElement.classList.remove('current')
    }
    active = cues[next.index]
    active.tabIndex = 0
    active.setAttribute('aria-current', 'true')
    active.parentElement.classList.add('current')
    position(true)
  }
  flag.onclick = guard(async () => {
    if (flagBusy || !data) return
    flag.disabled = flagBusy = true
    const source = data
    const cue = source.cues[state().index]
    try {
      const result = await window.tingmo.call('flagCue', {
        book: source.book.id,
        chapter: source.chapter,
        id: cue.id,
        enabled: flag.getAttribute('aria-pressed') !== 'true',
        note: Array.from(cue.text).slice(0, 55).join(''),
      })
      if (source === state().data) {
        source.flags = result.flags
        onFlags?.()
        refresh()
      }
    } finally {
      flag.disabled = flagBusy = false
    }
  })
  fix.onclick = guard(async () => {
    if (!data) return
    const point = { book: data.book.id, chapter: data.chapter, id: data.cues[state().index].id }
    close()
    await repair(point)
  })
  picker.onchange = guard(async () => {
    const target = Number(picker.value)
    if (!data || target === data.chapter) return
    picker.disabled = true
    try {
      await chapter(target)
    } finally {
      picker.disabled = false
      if (data) picker.value = data.chapter
      area.focus({ preventScroll: true })
    }
  })
  get('.focusQueue').onclick = guard(queue)
  get('.focusRead').hidden = !readAlong
  get('.focusRead').onclick = guard(() => {
    if (!data || state().data !== data) return
    close()
    return readAlong()
  })
  get('.focusJump').onclick = guard(jump)
  get('.focusHistory').onclick = guard(history)
  dialog.onkeydown = (event) => {
    if (
      event.defaultPrevented ||
      event.isComposing ||
      event.target.closest('select,textarea,input')
    )
      return
    if (shortcut(event)) return
    if (event.ctrlKey || event.altKey || event.metaKey || event.shiftKey) return
    if (event.code === 'Space' && !event.target.closest('button')) {
      event.preventDefault()
      if (!event.repeat) bar.querySelector('.go').click()
    }
    if (event.code === 'ArrowRight' || event.code === 'ArrowLeft') {
      event.preventDefault()
      if (!event.repeat) bar.querySelector(event.code === 'ArrowRight' ? '.next' : '.back').click()
    }
  }
  // Keep one media clock and a single set of controls, including popovers and
  // keyboard handlers. Reserve the existing bar's height to avoid repaginating.
  function open() {
    const next = state()
    if (dialog.open || !next.data || next.rendering || bar.hidden) return
    if (next.selection) return showReader()
    const style = getComputedStyle(bar)
    placeholder = document.createElement('div')
    placeholder.style.flex =
      '0 0 ' +
      (bar.offsetHeight + parseFloat(style.marginTop) + parseFloat(style.marginBottom)) +
      'px'
    toastMarker = document.createComment('player toast')
    bar.before(placeholder)
    toast.before(toastMarker)
    dialog.append(bar, toast)
    dialog.showModal()
    wake()
    entry.setAttribute('aria-expanded', 'true')
    refresh()
    area.focus({ preventScroll: true })
  }
  function restore() {
    if (!placeholder || dialog.open) return
    clearTimeout(quiet)
    quiet = null
    dialog.classList.remove('quiet')
    placeholder.replaceWith(bar)
    toastMarker.replaceWith(toast)
    placeholder = toastMarker = data = active = artId = null
    outlook.clear()
    cues = []
    text.replaceChildren()
    range.selectNodeContents(text)
    picker.replaceChildren()
    entry.setAttribute('aria-expanded', 'false')
    entry.focus({ preventScroll: true })
  }
  function close() {
    if (dialog.open) dialog.close()
    restore()
  }
  dialog.onclose = restore
  dialog.oncancel = (event) => {
    event.preventDefault()
    close()
  }
  get('.focusClose').onclick = close
  entry.setAttribute('role', 'button')
  entry.setAttribute('aria-controls', dialog.id)
  entry.setAttribute('aria-expanded', 'false')
  entry.setAttribute('aria-haspopup', 'dialog')
  entry.tabIndex = 0
  entry.title = '展开完整播放器'
  entry.onclick = () => (dialog.open ? close() : open())
  entry.onkeydown = (event) => {
    if (event.code !== 'Enter' && event.code !== 'Space') return
    event.preventDefault()
    if (!event.repeat) entry.click()
  }
  return { close, refresh, position }
}
