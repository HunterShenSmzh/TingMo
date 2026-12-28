import { duration, sampleCount, maxSamples, edit, peaks, stamp, encodeWave } from './pcm.mjs'

export const audio = new AudioContext()
const q = (s) => document.querySelector('.audio-page ' + s)
const canvas = q('canvas'),
  ctx = canvas.getContext('2d')
let current,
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
  amplitudes
const button = q('.playAudio')
const setLabel = () => {
  button.lastChild.textContent = source ? '停止' : '播放'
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
  for (let j = 1; j < 10; j++) ctx.fillRect((j * w) / 10, 0, 1, h)
  if (!current) {
    ctx.fillStyle = '#b9b6d9'
    ctx.textAlign = 'center'
    ctx.font = '26px sans-serif'
    ctx.fillText('打开音频后，拖动波形选择要编辑的范围', w / 2, h / 2)
    return
  }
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
  q('.selection').textContent = '已选择 ' + (to - from).toFixed(3) + ' 秒'
  marker()
  draw()
}
function refresh() {
  for (const el of document.querySelectorAll('.audio-page :is(input,button):not(.importAudio)'))
    el.disabled = !current
  q('.undo').disabled = !history.length
  q('.redo').disabled = !future.length
  if (!current) return
  q('.trackinfo h3').textContent = (dirty ? '●  ' : '') + name
  q('.trackinfo span').textContent =
    stamp(duration(current), true) +
    '　' +
    current.sampleRate +
    ' Hz　' +
    current.channels.length +
    ' 声道'
  q('.timelineScale').replaceChildren(
    ...Array.from({ length: 6 }, (_, i) => {
      const label = document.createElement('span')
      label.textContent = stamp((duration(current) * i) / 5, duration(current) < 10)
      return label
    }),
  )
  reshape()
  select(0, duration(current))
}
export async function playEditor(volume) {
  if (source) {
    stopEditor()
    return
  }
  if (!current) return
  await audio.resume()
  if (source) return
  const buffer = audio.createBuffer(
    current.channels.length,
    sampleCount(current),
    current.sampleRate,
  )
  current.channels.forEach((a, i) => buffer.copyToChannel(a, i))
  const gain = audio.createGain()
  gain.gain.value = volume / 100
  gain.connect(audio.destination)
  const node = audio.createBufferSource()
  node.buffer = buffer
  node.connect(gain)
  const end = to > from ? to : duration(current)
  const begin = from >= duration(current) ? 0 : from
  node.onended = () => {
    if (source !== node) return
    stopEditor()
    head = from
    marker()
  }
  source = node
  started = audio.currentTime
  node.start(0, begin, end - begin)
  setLabel()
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
async function openFile(file) {
  const url = URL.createObjectURL(new Blob([file.bytes]))
  const probe = new Audio()
  try {
    await new Promise((resolve, reject) => {
      probe.onloadedmetadata = resolve
      probe.onerror = () => reject(new Error('文件无法解码，请检查音频格式。'))
      probe.preload = 'metadata'
      probe.src = url
    })
    if (!Number.isFinite(probe.duration) || probe.duration * audio.sampleRate > maxSamples)
      throw new Error('音频过长，请先分段处理。')
    return await decode(file.bytes)
  } finally {
    probe.removeAttribute('src')
    URL.revokeObjectURL(url)
  }
}
export function editor({ notify, ask, guard, prefs }) {
  const pending = () =>
    !dirty || ask('保留当前编辑？', '继续会丢弃尚未导出的编辑，源文件不受影响。', '放弃编辑')
  const load = (pcm, title) => {
    stopEditor()
    current = original = pcm
    name = title
    dirty = false
    amplitudes = null
    history = []
    future = []
    refresh()
  }
  q('.importAudio').onclick = guard(async () => {
    stopEditor()
    const file = await window.tingmo.call('chooseAudio')
    if (!file || !(await pending())) return
    load(await openFile(file), file.name)
  })
  let exporting = false
  q('.exportAudio').onclick = guard(async () => {
    if (exporting) return
    exporting = true
    try {
      const version = current
      const result = await window.tingmo.call('export', {
        bytes: encodeWave(version),
        name: name.replace(/\.[^.]+$/, '') + '-剪辑',
      })
      if (result) {
        if (version === current) dirty = false
        q('.trackinfo h3').textContent = (dirty ? '●  ' : '') + name
        notify('已导出 ' + result.name)
      }
    } finally {
      exporting = false
    }
  })
  let anchor
  const position = (e) => limit((e.offsetX / canvas.clientWidth) * duration(current))
  canvas.onpointerdown = (e) => {
    if (!current || e.button !== 0) return
    canvas.setPointerCapture(e.pointerId)
    anchor = position(e)
    select(anchor, anchor)
  }
  canvas.onpointermove = (e) => {
    if (anchor != null) select(anchor, position(e))
  }
  canvas.onlostpointercapture = () => {
    anchor = null
  }
  for (const selector of ['.start', '.end'])
    q(selector).onchange = () => {
      const a = q('.start').valueAsNumber,
        b = q('.end').valueAsNumber
      if (Number.isFinite(a) && Number.isFinite(b)) select(a, b)
      else select(from, to)
    }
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
    dirty = true
    refresh()
  }
  for (const el of document.querySelectorAll('[data-op]'))
    el.onclick = guard(() =>
      apply(edit(current, el.dataset.op, timeAt(from), timeAt(to), q('.gain').valueAsNumber)),
    )
  q('.undo').onclick = () => {
    if (history.length) {
      future.push(current)
      current = history.pop()
      dirty = true
      refresh()
    }
  }
  q('.redo').onclick = () => {
    if (future.length) {
      history.push(current)
      current = future.pop()
      dirty = true
      refresh()
    }
  }
  q('.resetAudio').onclick = () => apply(original)
  button.onclick = guard(() => playEditor(prefs.volume))
  refresh()
  return { load, pending }
}
