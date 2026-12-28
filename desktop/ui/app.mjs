import { icon } from './art.mjs'
import { shelf } from './shelf.mjs'
import { artwork, miniature, clearArt } from './visuals.mjs'
import { reader } from './reader.mjs'
import { editor, stopEditor } from './editor.mjs'
import { player } from './playback.mjs'

const root = document.querySelector('#tm-afterglow')
const q = (s) => root.querySelector(s),
  all = (s) => Array.from(root.querySelectorAll(s))
const call = window.tingmo.call
const defaults = {
  theme: 'system',
  backdrop: 'auto',
  layout: 'grid',
  reduced: false,
  resume: false,
  font: 'serif',
  size: 19,
  leading: 1.95,
  flow: 'scrolled',
  voice: '',
  rate: 0,
  volume: 85,
  speed: 1,
  continuous: false,
  sampleRate: '24000',
  bindings: [],
}
const prefs = structuredClone(defaults)
let data,
  cursor = 0,
  screen = 'shelf',
  voices = [],
  marks = false,
  pendingOnly = false,
  changing = false,
  ready = false,
  exiting = false
let saveTimer,
  toastTimer,
  write = Promise.resolve(),
  errorWriting
const cue = () => data.cues[cursor]
const currentChapter = () => data.chapters[data.chapter - 1]
const key = () => ({ book: data.book.id, chapter: data.chapter })
const roleColor = (role) =>
  role === '旁白' ? 0 : role === '对白' ? 1 : 1 + (role.codePointAt(0) % 2)
const voiceOf = (role) =>
  prefs.bindings.find((item) => item.book === data?.book.id && item.role === role)?.voice ||
  prefs.voice
const reduced = () => prefs.reduced || matchMedia('(prefers-reduced-motion: reduce)').matches
const isWork = () => screen === 'read' || screen === 'studio'
for (const el of all('[data-img]')) el.outerHTML = icon(el.dataset.img)

function notify(message) {
  clearTimeout(toastTimer)
  const toast = q('.toast')
  toast.textContent = message
  toast.hidden = false
  toastTimer = setTimeout(() => (toast.hidden = true), 3600)
}
function guard(fn) {
  return async (...args) => {
    try {
      return await fn(...args)
    } catch (e) {
      notify(e.message || '操作失败，请重试。')
    }
  }
}
function ask(title, description, yes) {
  const dialog = q('.confirm')
  if (dialog.open) return Promise.resolve(false)
  q('.confirm h3').textContent = title
  q('.confirm p').textContent = description
  q('.agree').textContent = yes
  dialog.returnValue = ''
  q('.agree').onclick = () => dialog.close('yes')
  q('.decline').onclick = () => dialog.close('no')
  dialog.showModal()
  return new Promise((resolve) =>
    dialog.addEventListener('close', () => resolve(dialog.returnValue === 'yes'), { once: true }),
  )
}

// A chapter switch must never race a pending cursor or script write.
function persist(method, params) {
  const payload = structuredClone(params)
  const saved = write.then(() => call(method, payload))
  write = saved.catch((e) => {
    errorWriting = e
    notify('未能保存 · ' + e.message)
  })
  return write
}
function savePosition() {
  if (!data) return
  clearTimeout(saveTimer)
  saveTimer = null
  return persist('saveReading', { ...key(), offset: data.offset })
}
async function flush() {
  if (saveTimer) savePosition()
  await write
  if (errorWriting) {
    const error = errorWriting
    if (
      !(await ask('有修改未成功保存', error.message + '。继续可能丢失未保存的修改。', '仍然继续'))
    )
      return false
    errorWriting = null
  }
  return true
}
const savePrefs = () => persist('saveSettings', { settings: prefs })
const audioEditor = editor({ notify, ask, guard, prefs })
const shelfPage = shelf({
  prefs,
  guard,
  notify,
  changed: (book) => {
    if (data?.book.id === book.id) {
      data.book = book
      miniature(book)
    }
  },
  setPref,
  open: (entry, listen) => navigate('read', entry, undefined, listen),
})
const pages = reader({
  prefs,
  offset: () => data.offset,
  shortcut,
  select: (pos, clicked) => {
    if (changing || screen !== 'read') return
    if (clicked) playback.stop()
    if (!playback.playing) selectOffset(pos, false)
  },
})
const playback = player({
  prefs,
  book: () => data,
  index: () => cursor,
  select,
  roleColor,
  voiceOf,
  notify,
  guard,
  editor: audioEditor,
  goAudio: () => navigate('audio'),
  savePrefs,
  flush,
  advance: () => navigate(screen, data.book, data.chapter + 1),
})

function options(el, items, value) {
  el.replaceChildren(...items.map((v) => new Option(v.label, v.value)))
  el.value = value
}
function voiceOptions() {
  const items = voices.map((v) => ({
    value: v,
    label: v.replace(/^Microsoft /, '').replace(/ Desktop$/, ''),
  }))
  options(
    q('[data-pref=voice]'),
    items.length ? items : [{ value: '', label: '无可用系统语音' }],
    prefs.voice,
  )
  options(q('.voice'), [{ value: '', label: '跟随默认音色' }, ...items], '')
  q('.tryVoice').disabled = !voices.length
}
const system = matchMedia('(prefers-color-scheme:dark)')
function restyle() {
  const dark = prefs.theme === 'system' ? system.matches : prefs.theme === 'dark'
  root.style.colorScheme = dark ? 'dark' : 'light'
  root.classList.toggle('reduced', prefs.reduced)
  q('.night').innerHTML = icon(dark ? 'sun' : 'moon')
  q('.type span').textContent = prefs.size + ' px'
  q('.less').disabled = prefs.size <= 14
  q('.more').disabled = prefs.size >= 34
  for (const el of all('[data-pref]')) {
    const v = prefs[el.dataset.pref]
    if (el.type === 'checkbox') el.checked = v
    else el.value = v
    if (el.type === 'range') el.nextElementSibling.textContent = v
  }
  q('.rate').textContent = prefs.speed + '×'
  pages.style()
}
function setPref(k, v) {
  prefs[k] = v
  if (k === 'backdrop') shelfPage.retheme()
  if (['voice', 'rate', 'sampleRate'].includes(k)) {
    playback.stop()
    playback.invalidate()
  }
  restyle()
  return savePrefs()
}
system.addEventListener('change', restyle)
for (const el of all('[data-pref]')) {
  if (el.type === 'range') el.oninput = () => (el.nextElementSibling.textContent = el.value)
  el.onchange = guard(() =>
    setPref(
      el.dataset.pref,
      el.type === 'range' ? el.valueAsNumber : el.type === 'checkbox' ? el.checked : el.value,
    ),
  )
}
q('.night').onclick = () => setPref('theme', root.style.colorScheme === 'dark' ? 'light' : 'dark')
q('.font').onclick = () => {
  q('.type').hidden = !q('.type').hidden
  q('.font').setAttribute('aria-expanded', !q('.type').hidden)
}
q('.less').onclick = () => setPref('size', Math.max(14, prefs.size - 1))
q('.more').onclick = () => setPref('size', Math.min(34, prefs.size + 1))
root.addEventListener('click', (e) => {
  if (!e.target.closest('.font,.type')) {
    q('.type').hidden = true
    q('.font').setAttribute('aria-expanded', 'false')
  }
})
q('.resetSettings').onclick = guard(async () => {
  if (
    !(await ask(
      '恢复默认设置？',
      '本机偏好和所有角色音色绑定将被重置。书库、台本和音频保留。',
      '恢复默认',
    ))
  )
    return
  Object.assign(prefs, structuredClone(defaults))
  shelfPage.retheme()
  prefs.voice = voices[0] || ''
  playback.stop()
  playback.invalidate()
  restyle()
  await savePrefs()
})

function nav() {
  if (!data || q('.nav').hidden) return
  const query = q('.findChapter').value.toLowerCase().trim()
  const fragment = document.createDocumentFragment()
  q('.marks').setAttribute('aria-pressed', marks)
  q('.toc').setAttribute('aria-pressed', !marks)
  let selected
  for (const item of marks ? data.bookmarks : data.chapters) {
    const chapter = marks ? item.chapter : item.number
    const title = marks ? '第 ' + chapter + ' 节　' + item.label : item.title
    if (query && !title.toLowerCase().includes(query)) continue
    const b = document.createElement('button')
    b.textContent = title
    const isActive = chapter === data.chapter && (!marks || item.offset === data.offset)
    b.setAttribute('aria-pressed', isActive)
    if (isActive) selected = b
    b.onclick = guard(async () => {
      if (chapter !== data.chapter && !(await navigate(screen, data.book, chapter))) return
      if (marks) selectOffset(item.offset, true)
      if (innerWidth <= 940) q('.nav').hidden = true
    })
    fragment.append(b)
  }
  if (!fragment.childNodes.length) fragment.append(query ? '没有匹配的内容' : '本书暂无书签')
  q('.entries').replaceChildren(fragment)
  selected?.scrollIntoView({ block: 'nearest' })
}
q('.navToggle').onclick = () => {
  q('.nav').hidden = !q('.nav').hidden
  nav()
}
q('.hideNav').onclick = () => (q('.nav').hidden = true)
q('.marks').onclick = () => {
  marks = true
  q('.findChapter').value = ''
  nav()
}
q('.toc').onclick = () => {
  marks = false
  q('.findChapter').value = ''
  nav()
}
q('.findChapter').oninput = nav
q('.prevChapter').onclick = guard(() => navigate(screen, data.book, data.chapter - 1))
q('.nextChapter').onclick = guard(() => navigate(screen, data.book, data.chapter + 1))
function markState() {
  const exists = data.bookmarks.some((m) => m.chapter === data.chapter && m.offset === data.offset)
  q('.mark').setAttribute('aria-pressed', exists)
  return exists
}
q('.mark').onclick = guard(async () => {
  const current = data
  const enabled = !markState()
  const label = Array.from(cue().text).slice(0, 55).join('')
  const result = await call('bookmark', { ...key(), offset: data.offset, enabled, label })
  if (current !== data) return
  data.bookmarks = result.bookmarks
  notify(enabled ? '已添加书签' : '已移除书签')
  nav()
  markState()
})

function paintRow(row, item) {
  row.dataset.r = roleColor(item.role)
  row.innerHTML = '<small></small><b></b><span></span>' + (item.checked ? icon('check', 15) : '')
  row.querySelector('small').textContent = String(item.id).padStart(2, '0')
  row.querySelector('b').textContent = item.role
  row.title = item.role
  row.querySelector('span').textContent = item.speech || item.text
  row.setAttribute(
    'aria-label',
    '第 ' + item.id + ' 句，' + item.role + '，' + (item.speech || item.text),
  )
}
function filter() {
  const needle = q('.findCue').value.toLowerCase().trim()
  for (const [i, item] of data.cues.entries()) {
    const row = q('.cliplist').children[i]
    row.hidden = !!(
      (pendingOnly && item.checked) ||
      (needle && ![item.text, item.speech, item.role].some((v) => v.toLowerCase().includes(needle)))
    )
  }
  q('.unchecked').setAttribute('aria-pressed', pendingOnly)
  q('.count').textContent =
    data.cues.filter((c) => c.checked).length + ' / ' + data.cues.length + ' 已核对'
}
function rows() {
  pendingOnly = false
  q('.findCue').value = ''
  const fragment = document.createDocumentFragment()
  data.cues.forEach((item, i) => {
    const row = document.createElement('button')
    paintRow(row, item)
    row.onclick = () => {
      playback.stop()
      select(i)
    }
    fragment.append(row)
  })
  q('.cliplist').replaceChildren(fragment)
  filter()
}
q('.findCue').oninput = filter
q('.unchecked').onclick = () => {
  pendingOnly = !pendingOnly
  filter()
}
function detail() {
  const item = cue()
  q('.now .muted').textContent = item.role + ' · 第 ' + item.id + ' 句'
  q('.details').dataset.r = roleColor(item.role)
  q('.details h3 span').textContent = '第 ' + item.id + ' 句'
  q('.speaker strong').textContent = item.role
  q('.speaker .muted').textContent = voiceOf(item.role) || '未配置音色'
  const roles = new Set(['旁白', '对白', ...data.cues.map((c) => c.role)])
  q('#roles').replaceChildren(...Array.from(roles, (x) => new Option(x, x)))
  q('.role').value = item.role
  q('.voice').value =
    prefs.bindings.find((b) => b.book === data.book.id && b.role === item.role)?.voice || ''
  q('.speech').value = item.speech
  q('.speech').placeholder = item.text
  q('.speech').title = '原文 · ' + item.text
  q('.emotion').value = item.mood
  q('.pause').value = item.pause
  q('.details output').textContent = item.pause.toFixed(1) + ' 秒'
  q('.ok').setAttribute('aria-pressed', item.checked)
  q('.ok').innerHTML = item.checked ? icon('undo') + '撤销核对' : icon('check') + '确认本句'
}
function locate(follow = true) {
  const item = cue()
  if (!item) return
  if (screen === 'read') pages.show(item, follow)
  if (screen === 'studio') {
    const row = q('.cliplist').children[cursor]
    const old = q('.cliplist .active')
    old?.classList.remove('active')
    old?.setAttribute('aria-pressed', 'false')
    row.classList.add('active')
    row.setAttribute('aria-pressed', 'true')
    if (follow) row.scrollIntoView({ block: 'nearest', behavior: reduced() ? 'instant' : 'smooth' })
    detail()
  }
  q('.now strong').textContent = data.book.title
  q('.now .muted').textContent = item.role + ' · 第 ' + item.id + ' 句'
  q('.back').disabled = !cursor
  q('.next').disabled = cursor === data.cues.length - 1
  markState()
  playback.draw()
}
function selectOffset(pos, follow = true, save = true) {
  if (!data) return
  let offset = Math.max(0, Math.min(pos, data.body.length))
  if (/[\uDC00-\uDFFF]/.test(data.body.charAt(offset))) offset--
  const i = data.cues.findIndex((c) => offset < c.end)
  cursor = i < 0 ? data.cues.length - 1 : i
  data.offset = offset
  locate(follow)
  if (save) {
    clearTimeout(saveTimer)
    saveTimer = setTimeout(savePosition, 250)
  }
}
function select(i) {
  if (data.cues[i]) selectOffset(data.cues[i].start)
}
q('.back').onclick = () => {
  playback.stop()
  select(cursor - 1)
}
q('.next').onclick = () => {
  playback.stop()
  select(cursor + 1)
}
function editCue(field, value) {
  playback.stop()
  const old = cue(),
    item = { ...old, [field]: value }
  if (field !== 'checked') item.checked = false
  data.cues[cursor] = item
  persist('updateCue', { ...key(), ...item })
  paintRow(q('.cliplist').children[cursor], item)
  filter()
  detail()
  if (field !== 'checked') playback.invalidate(cursor)
  if (pendingOnly && item.checked) {
    const i = data.cues.findIndex((c, j) => !c.checked && j > cursor)
    if (i >= 0) select(i)
  }
}
q('.ok').onclick = () => editCue('checked', !cue().checked)
q('.role').onchange = (e) => editCue('role', e.target.value.trim() || cue().role)
q('.speech').onchange = (e) => editCue('speech', e.target.value.trim())
q('.emotion').onchange = (e) => editCue('mood', e.target.value)
q('.pause').oninput = (e) =>
  (q('.details output').textContent = e.target.valueAsNumber.toFixed(1) + ' 秒')
q('.pause').onchange = (e) => editCue('pause', e.target.valueAsNumber)
q('.voice').onchange = (e) => {
  playback.stop()
  const role = cue().role,
    book = data.book.id
  prefs.bindings = prefs.bindings.filter((b) => b.book !== book || b.role !== role)
  if (e.target.value) prefs.bindings.push({ role, book, voice: e.target.value })
  savePrefs()
  detail()
  playback.invalidate()
}

async function navigate(next, entry, chapter, listen = false) {
  if (!ready || changing) return false
  changing = true
  root.dataset.busy = 'true'
  try {
    if (
      playback.rendering &&
      !(await ask('停止本章制作？', '已完成的句子会保留在本机。', '停止制作'))
    )
      return false
    playback.stop()
    stopEditor()
    if (!(await flush())) return false
    const work = next === 'read' || next === 'studio'
    let loaded = false
    if (work && (entry || !data)) {
      const b = entry || shelfPage.selected()
      const id = b.id ?? (await call('sample', { index: b.index })).id
      const opened = await call('open', { book: id, chapter })
      if (!opened.cues.length) throw new Error('本节没有正文。')
      data = opened
      loaded = true
    }
    shelfPage.leave()
    pages.close()
    screen = next
    root.dataset.page = screen
    q('.home').hidden = next !== 'shelf'
    q('.work').hidden = q('.chapterbar').hidden = q('.player').hidden = !work
    q('.reader').hidden = q('.font').hidden = next !== 'read'
    q('.desk').hidden = next !== 'studio'
    q('.audio-page').hidden = next !== 'audio'
    q('.prefs').hidden = next !== 'settings'
    for (const el of all('[data-screen]'))
      el.setAttribute('aria-pressed', el.dataset.screen === screen)
    if (next === 'shelf') {
      shelfPage.refresh(await call('library'))
      q('.home').scrollTop = 0
    }
    if (work) {
      artwork(data.book, prefs.backdrop)
      if (loaded) {
        miniature(data.book)
        q('.findChapter').value = ''
        marks = false
        playback.invalidate()
      }
      q('.chapterName').textContent = data.book.title
      q('.prevChapter').disabled = data.chapter === 1
      q('.nextChapter').disabled = data.chapter === data.chapters.length
      q('.scripttitle .muted').textContent = q('.chapterhead small').textContent =
        '第 ' + data.chapter + ' 节　/　共 ' + data.chapters.length + ' 节'
      q('.scripttitle h2').textContent = q('.chapterhead h2').textContent = currentChapter().title
      nav()
      if (screen === 'studio') rows()
      else await pages.open(data)
      selectOffset(data.offset, true, false)
    }
    const panel = work
      ? q('.workspace')
      : q(next === 'shelf' ? '.home' : next === 'audio' ? '.audio-page' : '.prefs')
    if (!reduced())
      panel.animate(
        [
          { opacity: 0.35, transform: 'translateY(6px)' },
          { opacity: 1, transform: 'none' },
        ],
        { duration: 300, easing: 'cubic-bezier(.2,.75,.25,1)' },
      )
    if (listen) guard(() => playback.listen())()
    return true
  } finally {
    changing = false
    root.dataset.busy = 'false'
  }
}
for (const el of all('[data-screen]')) el.onclick = guard(() => navigate(el.dataset.screen))
q('.brand').onclick = guard(() => navigate('shelf'))
q('.import').onclick = guard(async () => {
  const button = q('.import')
  button.disabled = true
  try {
    const file = await call('chooseBook')
    if (file) {
      clearArt(file)
      await navigate('read', file)
    }
  } finally {
    button.disabled = false
  }
})
function shortcut(e) {
  if (
    e.defaultPrevented ||
    q('dialog[open]') ||
    e.isComposing ||
    e.target.closest?.('input,select,textarea')
  )
    return
  if (e.key === 'Escape') {
    if (screen === 'shelf') shelfPage.restore()
    q('.nav').hidden = true
    q('.type').hidden = true
    playback.stop()
    stopEditor()
    return
  }
  if (!isWork()) return
  if (e.code === 'Space' && !e.target.closest?.('button')) {
    e.preventDefault()
    q('.go').click()
  }
  if (['ArrowLeft', 'ArrowRight'].includes(e.key)) {
    e.preventDefault()
    const forward = e.key === 'ArrowRight'
    if (e.ctrlKey) q(forward ? '.nextChapter' : '.prevChapter').click()
    else if (screen === 'read') pages.turn(forward)
    else q(forward ? '.next' : '.back').click()
  }
}
document.addEventListener('keydown', shortcut)
window.tingmo.onClose(
  guard(async () => {
    if (exiting) return
    exiting = true
    try {
      document.activeElement?.blur()
      if (
        playback.rendering &&
        !(await ask('停止制作并退出？', '已生成的句子会保留在本机。', '退出'))
      )
        return
      if (!(await audioEditor.pending()) || !(await flush())) return
      playback.stop()
      stopEditor()
      await call('closed')
    } finally {
      exiting = false
    }
  }),
)
async function start() {
  let initial
  try {
    initial = await call('initial')
  } catch (e) {
    notify(e.message)
  }
  const state = await call('library')
  Object.assign(prefs, state.settings)
  restyle()
  try {
    voices = await call('voices')
  } catch {
    notify('系统语音不可用，仍可阅读和编辑本地音频。')
  }
  if (!voices.includes(prefs.voice))
    prefs.voice = voices.find((v) => v.includes('Huihui')) || voices[0] || ''
  prefs.bindings = prefs.bindings.filter((b) => voices.includes(b.voice))
  voiceOptions()
  restyle()
  ready = true
  shelfPage.refresh(state)
  if (initial || (prefs.resume && state.books.length)) await navigate('read', initial)
  else
    for (const el of all('[data-screen]'))
      el.setAttribute('aria-pressed', el.dataset.screen === 'shelf')
  root.dataset.ready = 'true'
}
start().catch((e) => {
  q('.chapterline').textContent = e.message
  notify(e.message)
})
