import { confirmAudio } from './agreement.mjs'
import { duration, sampleCount, maxSamples, edit, peaks, stamp, encodeWave } from './pcm.mjs'
import { stretch, spliceSound } from './effects.mjs'
import { recordedGap } from './audio-level.mjs'
import { ruler, moveEdge, edgeKey } from './audio-selection.mjs'

export const audio = new AudioContext()
const q = (s) => document.querySelector('.audio-page ' + s)
const track = q('.track'),
  edges = { start: q('.edgeStart'), end: q('.edgeEnd') },
  canvas = q('canvas'),
  ctx = canvas.getContext('2d')
let context,
  current,
  original,
  name,
  source,
  from = 0,
  to = 0,
  head = 0,
  dirty = false,
  history = [],
  future = [],
  started,
  frame,
  amplitudes,
  audition,
  ticks = []
const button = q('.playAudio')
const setLabel = () => {
  button.lastChild.textContent = source ? '停止' : '播放'
  button.classList.toggle('active', !!source)
  q('.compare').setAttribute('aria-pressed', String(!!source && audition === 'original'))
  q('.contextAudio').setAttribute('aria-pressed', String(!!source && audition === 'context'))
}
const timeAt = (s) => Math.round(s * current.sampleRate)
const limit = (s) => Math.max(0, Math.min(s, duration(current)))
function marker() {
  q('.cursor').style.left = (current ? (100 * head) / duration(current) : 0) + '%'
  q('.at').textContent = stamp(head, true)
}
export function stopEditor() {
  cancelAnimationFrame(frame)
  if (source) {
    source.onended = null
    source.stop()
    source.disconnect()
    source = null
  }
  setLabel()
}
function draw() {
  if (!canvas.clientWidth || (current && !amplitudes)) return
  const w = canvas.width,
    h = canvas.height
  ctx.clearRect(0, 0, w, h)
  ctx.fillStyle = '#ffffff13'
  if (!current) return
  for (const tick of ticks) ctx.fillRect(tick.fraction * w, 0, 2, h)
  const n = duration(current),
    left = (from / n) * w,
    right = (to / n) * w
  ctx.fillStyle = '#9074ff3b'
  ctx.fillRect(left, 0, right - left, h)
  const ch = amplitudes.length
  const gradient = ctx.createLinearGradient(0, 0, w, 0)
  for (const [x, col] of [
    [0, '#61d6ff'],
    [0.45, '#9e89ff'],
    [1, '#ff8ec8'],
  ])
    gradient.addColorStop(x, col)
  ctx.fillStyle = gradient
  amplitudes.forEach((a, i) => {
    const center = ((i + 0.5) * h) / ch
    for (let x = 0; x < a.length; x++) {
      const v = Math.max(1, (a[x] * h * 0.435) / ch)
      ctx.fillRect(x * 3, center - v, 2.2, v * 2)
    }
  })
  ctx.fillStyle = '#dac7ff'
  for (const x of [left, right]) ctx.fillRect(x - 1, 0, 3, h)
}
function reshape() {
  if (!canvas.clientWidth) return
  canvas.width = canvas.clientWidth * 2
  canvas.height = canvas.clientHeight * 2
  ticks = current ? ruler(duration(current), canvas.clientWidth) : []
  q('.timelineScale').replaceChildren(
    ...ticks.map(({ label, fraction }) => {
      const el = document.createElement('span')
      el.textContent = label
      el.style.left = fraction * 100 + '%'
      el.style.transform = 'translateX(-' + (fraction === 0 ? 0 : fraction > 0.94 ? 100 : 50) + '%)'
      return el
    }),
  )
  if (current) amplitudes = current.channels.map((a) => peaks(a, Math.ceil(canvas.width / 3)))
  draw()
}
new ResizeObserver(reshape).observe(canvas)
function select(a, b) {
  stopEditor()
  from = limit(Math.min(a, b))
  to = limit(Math.max(a, b))
  head = from
  q('.start').value = from.toFixed(3)
  q('.end').value = to.toFixed(3)
  q('.selection').textContent = '选区 ' + (to - from).toFixed(3) + ' 秒'
  for (const [edge, el] of Object.entries(edges)) {
    const start = edge === 'start',
      value = start ? from : to
    el.style.left = 'clamp(11px, ' + (value / duration(current)) * 100 + '%, 100% - 11px)'
    el.setAttribute('aria-valuenow', value.toFixed(3))
    el.setAttribute('aria-valuetext', stamp(value, true))
    el.setAttribute('aria-valuemin', (start ? 0 : from).toFixed(3))
    el.setAttribute('aria-valuemax', (start ? to : duration(current)).toFixed(3))
  }
  const count = timeAt(to) - timeAt(from)
  for (const el of document.querySelectorAll('.audio-page :is([data-op],.speedEdit)'))
    el.disabled = count === 0 || (el.dataset.op === 'cut' && count === sampleCount(current))
  marker()
  draw()
}
function refresh() {
  for (const el of document.querySelectorAll(
    '.audio-page :is(input,button,select):not(.importAudio,.emptyAudio,.hubTools)',
  ))
    el.disabled = !current
  q('.applyToBook').hidden = q('.contextAudio').hidden = q('.backToCue').hidden = !context
  q('.undo').disabled = !history.length
  q('.redo').disabled = !future.length
  q('.resetAudio').disabled = original === current
  edges.start.hidden = edges.end.hidden = q('.cursor').hidden = !current
  q('.emptyAudio').hidden = !!current
  if (!current) {
    q('.trackinfo h3').textContent = '新建剪辑'
    q('.trackinfo span').textContent = ''
    q('.start').value = q('.end').value = '0.000'
    q('.at').textContent = stamp(0, true)
    q('.selection').textContent = '选区 0.000 秒'
    q('.timelineScale').replaceChildren()
    draw()
    return
  }
  q('.trackinfo h3').textContent = (dirty ? '●  ' : '') + name
  q('.trackinfo span').textContent =
    stamp(duration(current), true) +
    '　' +
    current.sampleRate +
    ' Hz　' +
    current.channels.length +
    ' 声道'
  reshape()
  select(0, duration(current))
}
export async function playEditor(volume, preview) {
  if (source) {
    stopEditor()
    return
  }
  if (!current) return
  const pcm = preview || current
  await audio.resume()
  if (source) return
  const buffer = audio.createBuffer(pcm.channels.length, sampleCount(pcm), pcm.sampleRate)
  pcm.channels.forEach((a, i) => buffer.copyToChannel(a, i))
  const gain = audio.createGain()
  gain.gain.value = volume / 100
  gain.connect(audio.destination)
  const node = audio.createBufferSource()
  node.buffer = buffer
  node.connect(gain)
  const end = preview ? duration(pcm) : to > from ? to : duration(current)
  const begin = preview || from >= duration(current) ? 0 : from
  node.onended = () => {
    if (source !== node) return
    stopEditor()
    head = from
    marker()
  }
  source = node
  audition = preview ? (preview === original ? 'original' : 'context') : null
  started = audio.currentTime
  node.start(0, begin, end - begin)
  setLabel()
  if (preview) return
  function next() {
    head = Math.min(end, begin + audio.currentTime - started)
    marker()
    frame = requestAnimationFrame(next)
  }
  next()
}
export async function decode(bytes, sampleRate) {
  const context = sampleRate ? new OfflineAudioContext(1, 1, sampleRate) : audio
  const b = await context.decodeAudioData(
    bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength),
  )
  if (b.numberOfChannels > 2 || b.length * b.numberOfChannels > maxSamples)
    throw new Error('编辑器支持不超过 4000 万个采样值的单声道或双声道音频。')
  return {
    sampleRate: b.sampleRate,
    channels: Array.from({ length: b.numberOfChannels }, (_, i) => b.getChannelData(i)),
  }
}
async function openFile(file, rate = audio.sampleRate) {
  const url = URL.createObjectURL(new Blob([file.bytes]))
  const probe = new Audio()
  try {
    await new Promise((resolve, reject) => {
      probe.onloadedmetadata = resolve
      probe.onerror = () => reject(new Error('文件无法解码，请检查音频格式。'))
      probe.preload = 'metadata'
      probe.src = url
    })
    if (!Number.isFinite(probe.duration) || probe.duration * rate > maxSamples)
      throw new Error('音频过长，请先分段处理。')
    return await decode(file.bytes, rate)
  } finally {
    probe.removeAttribute('src')
    URL.revokeObjectURL(url)
  }
}
export function editor({
  notify,
  ask,
  guard,
  prefs,
  returnToCue,
  currentScreen,
  authorizeExport = confirmAudio,
}) {
  let loadSerial = 0
  const pending = () =>
    !dirty ||
    (context
      ? ask('放弃书内编辑？', '继续会丢弃尚未应用到本书的编辑，原录音不受影响。', '放弃编辑')
      : ask('保留当前编辑？', '继续会丢弃尚未导出的编辑，源文件不受影响。', '放弃编辑'))
  const load = (pcm, title, link) => {
    loadSerial++
    stopEditor()
    context = link ? { ...link, screen: currentScreen() } : null
    current = original = pcm
    name = title
    dirty = false
    amplitudes = null
    history = []
    future = []
    refresh()
  }
  q('.emptyAudio').onclick = q('.importAudio').onclick = guard(async () => {
    stopEditor()
    const file = await window.tingmo.call('chooseAudio')
    if (!file || !(await pending())) return
    const pane = q('.editor')
    const page = document.querySelector('.audio-page')
    page.inert = true
    pane.setAttribute('aria-busy', 'true')
    try {
      load(await openFile(file), file.name)
    } finally {
      page.inert = false
      pane.removeAttribute('aria-busy')
    }
  })
  let exporting = false
  q('.exportAudio').onclick = guard(async () => {
    if (exporting) return
    exporting = true
    try {
      const version = current,
        title = name,
        serial = loadSerial,
        bookBound = !!context
      if (!(await authorizeExport('导出'))) return
      const result = await window.tingmo.call('export', {
        bytes: encodeWave(version),
        name: title.replace(/\.[^.]+$/, '') + '-剪辑',
      })
      if (result) {
        // Export creates an independent file. Only Apply advances a book's saved
        // version; a completion from an older load cannot clean the new editor.
        const sameLoad = serial === loadSerial
        if (sameLoad && version === current && !bookBound) dirty = false
        if (sameLoad) q('.trackinfo h3').textContent = (dirty ? '●  ' : '') + name
        notify('已导出 ' + result.name + (sameLoad && bookBound && dirty ? ' · 未应用到本书' : ''))
      }
    } finally {
      exporting = false
    }
  })
  let drag
  const position = (e) =>
    ((e.clientX - canvas.getBoundingClientRect().left) / canvas.clientWidth) * duration(current)
  track.onpointerdown = (e) => {
    if (!current || e.button !== 0 || drag) return
    const edge = Object.keys(edges).find((key) => edges[key] === e.target)
    track.setPointerCapture(e.pointerId)
    const anchor = position(e)
    drag = { id: e.pointerId, edge, anchor, initial: edge === 'start' ? from : to, pcm: current }
    if (!edge) select(anchor, anchor)
  }
  track.onpointermove = (e) => {
    if (drag?.id !== e.pointerId || drag.pcm !== current) return
    const { edge, anchor, initial } = drag
    if (edge) select(...moveEdge(from, to, edge, initial + position(e) - anchor, duration(current)))
    else select(anchor, position(e))
  }
  track.onlostpointercapture = (e) => {
    if (drag?.id === e.pointerId) drag = null
  }
  for (const [edge, handle] of Object.entries(edges)) {
    handle.title =
      (edge === 'start' ? '起点' : '终点') +
      ' · 拖动调整，方向键微调 1 毫秒，Shift 加方向键微调 10 毫秒'
    handle.onkeydown = (e) => {
      const value = edgeKey(edge === 'start' ? from : to, e.key, e.shiftKey, duration(current))
      if (value == null) return
      e.preventDefault()
      select(...moveEdge(from, to, edge, value, duration(current)))
    }
    q('.' + edge).onchange = (e) => {
      const value = e.target.valueAsNumber
      if (Number.isFinite(value)) select(...moveEdge(from, to, edge, value, duration(current)))
      else select(from, to)
    }
  }
  document.addEventListener('keydown', (e) => {
    if (
      !current ||
      currentScreen() !== 'audio' ||
      e.defaultPrevented ||
      e.isComposing ||
      e.target.closest?.('input,select,textarea,[contenteditable]') ||
      document.querySelector('dialog[open]') ||
      document.querySelector('.audio-page').inert
    )
      return
    if (!(e.ctrlKey || e.metaKey) || e.altKey) return
    const key = e.key.toLowerCase()
    if (key !== 'z' && key !== 'y') return
    e.preventDefault()
    q(key === 'y' || e.shiftKey ? '.redo' : '.undo').click()
  })
  q('.selectAll').onclick = () => select(0, duration(current))
  q('.gain').oninput = (e) =>
    (q('.gainRow output').textContent =
      (e.target.valueAsNumber > 0 ? '+' : '') + e.target.value + ' dB')
  function apply(next) {
    if (next === current) return
    history.push(current)
    let used = 0
    for (let i = history.length - 1; i >= 0; i--) {
      used += sampleCount(history[i]) * history[i].channels.length
      if (used > maxSamples * 2 || history.length - i > 24) {
        history.splice(0, i + 1)
        break
      }
    }
    future = []
    current = next
    dirty = context ? current !== original : true
    refresh()
  }
  for (const el of document.querySelectorAll('.audio-page [data-op]'))
    el.onclick = guard(() =>
      apply(edit(current, el.dataset.op, timeAt(from), timeAt(to), q('.gain').valueAsNumber)),
    )
  q('.undo').onclick = () => {
    if (history.length) {
      future.push(current)
      current = history.pop()
      dirty = context ? current !== original : true
      refresh()
    }
  }
  q('.redo').onclick = () => {
    if (future.length) {
      history.push(current)
      current = future.pop()
      dirty = context ? current !== original : true
      refresh()
    }
  }
  q('.resetAudio').onclick = () => apply(original)
  q('.speedEdit').onclick = guard(() => {
    const a = timeAt(from),
      b = timeAt(to),
      speed = Number(q('.stretch').value)
    if ((b - a) / current.sampleRate > 90) throw new Error('请将保调变速选区缩短至 90 秒以内。')
    apply(stretch(current, a, b, speed))
    select(a / current.sampleRate, (a + Math.round((b - a) / speed)) / current.sampleRate)
  })
  for (const mix of [false, true])
    q(mix ? '.mixFx' : '.insertFx').onclick = guard(async () => {
      stopEditor()
      const active = current,
        point = timeAt(from)
      const file = await window.tingmo.call('chooseAudio')
      if (!file) return
      const sound = await openFile(file, active.sampleRate)
      if (current !== active) return
      if (
        mix &&
        point + sampleCount(sound) > sampleCount(active) &&
        !(await ask('音效超出结尾', '叠加将延长当前录音，保留完整音效。', '延长并叠加'))
      )
        return
      const next = spliceSound(active, sound, point, mix, mix ? 0.5 : 1)
      apply(next)
      select(point / current.sampleRate, (point + sampleCount(sound)) / current.sampleRate)
      if (next.clipped) notify('混音存在削波，建议撤销并降低音量。')
    })
  q('.compare').onclick = guard(() => playEditor(prefs.volume, original))
  q('.contextAudio').onclick = guard(async () => {
    if (source) return stopEditor()
    const active = current,
      link = context
    const data = await window.tingmo.call('open', {
      book: link.book,
      chapter: link.chapter,
      mode: 'peek',
      compact: true,
    })
    const parts = []
    let size = 0,
      missing = false
    for (const cue of data.cues.slice(Math.max(0, link.index - 1), link.index + 2)) {
      let pcm = active
      if (cue.id !== link.id) {
        const recording = await window.tingmo.call('readCue', {
          book: link.book,
          chapter: link.chapter,
          id: cue.id,
        })
        if (!recording) {
          missing = true
          continue
        }
        pcm = await decode(recording.bytes, active.sampleRate)
      }
      parts.push([size, pcm.channels[0]])
      const gap = recordedGap(cue, data.cues[cue.id])
        ? 0
        : Math.round(cue.pause * active.sampleRate)
      size += sampleCount(pcm) + gap
      if (size > maxSamples) throw new Error('前后文过长，请只试听当前句。')
    }
    if (current !== active || context !== link || currentScreen() !== 'audio') return
    if (missing) notify('已略过尚未配音的相邻句。')
    const samples = new Float32Array(size)
    for (const [start, values] of parts) samples.set(values, start)
    await playEditor(prefs.volume, { channels: [samples], sampleRate: active.sampleRate })
  })
  q('.backToCue').onclick = guard(async () => {
    if (!(await pending())) return
    const link = context
    load(original, name, link)
    context = link
    await returnToCue(link, false)
  })
  q('.applyToBook').onclick = guard(async () => {
    stopEditor()
    const link = context,
      version = current
    if (!link || !version) return
    if (
      !(await ask(
        '应用到本书？',
        '只替换第 ' + link.id + ' 句，原来的录音将成为上一版。',
        '应用到本书',
      ))
    )
      return
    const pane = document.querySelector('.audio-page')
    pane.inert = true
    try {
      const result = await window.tingmo.call('applyCue', { ...link, bytes: encodeWave(version) })
      link.version = result.current
      dirty = false
      original = version
      history = []
      future = []
      refresh()
      await returnToCue(link, true)
    } finally {
      pane.inert = false
    }
  })
  button.onclick = guard(() => playEditor(prefs.volume))
  refresh()
  return {
    load,
    pending,
    forgetBooks(ids) {
      if (!ids.includes(context?.book)) return
      load(null, '', null)
    },
    get dirty() {
      return dirty
    },
  }
}
