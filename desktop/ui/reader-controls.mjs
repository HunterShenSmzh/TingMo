import { panel, textButton } from './dialog.mjs'

// Keep mobile ordinals for the eleven reading actions, including the fixed centre menu.
const actions = [
  '上一页',
  '菜单',
  '下一页',
  '上一章',
  '下一章',
  '书签',
  '目录',
  '昼夜',
  '自动翻页',
  '朗读',
  '无操作',
]
const defaults = [0, 2, 2, 0, 1, 2, 0, 2, 2]
const positions = ['左上', '上方', '右上', '左侧', '中央', '右侧', '左下', '下方', '右下']
const standard = [
  ['ArrowLeft', '方向左'],
  ['ArrowRight', '方向右'],
  ['ArrowUp', '方向上'],
  ['ArrowDown', '方向下'],
  ['PageUp', '上一页键'],
  ['PageDown', '下一页键'],
  ['Space', '空格键'],
  ['AudioVolumeUp', '音量加'],
  ['AudioVolumeDown', '音量减'],
]
const recognized = new Set(standard.map(([code]) => code))
const custom =
  /^(?:Key[A-Z]|Digit[0-9]|Numpad[0-9]|F(?:[2-9]|10)|MediaTrackNext|MediaTrackPrevious|Comma|Period|Minus|Equal|BracketLeft|BracketRight)$/
function accepted(code) {
  return recognized.has(code) || custom.test(code)
}
function valid(value) {
  return Number.isInteger(value) && value >= 0 && value < actions.length
}
function clamped(value, min, max, defaultValue) {
  return Number.isInteger(value) && value >= min && value <= max ? value : defaultValue
}
export function controlPrefs(input) {
  const bindings = {}
  for (const [code, id] of Object.entries(input?.bindings || {})) {
    if (accepted(code) && valid(id)) bindings[code] = id
    if (Object.keys(bindings).length >= 25) break
  }
  return {
    enabled: input?.enabled === true,
    ...(input?.select === false && { select: false }),
    interval: clamped(input?.interval, 3, 90, 14),
    edge: clamped(input?.edge, 12, 64, 22),
    zones: defaults.map((id, i) => (i !== 4 && valid(input?.zones?.[i]) ? input.zones[i] : id)),
    bindings,
  }
}
export function tapZone(point, bounds) {
  const x = point.x - bounds.left,
    y = point.y - bounds.top
  if (!(x >= 0 && y >= 0 && x < bounds.width && y < bounds.height)) return null
  return Math.floor((y * 3) / bounds.height) * 3 + Math.floor((x * 3) / bounds.width)
}
export function boundAction(event, controls) {
  if (
    event.defaultPrevented ||
    event.isComposing ||
    event.ctrlKey ||
    event.altKey ||
    event.shiftKey ||
    event.metaKey ||
    event.target?.closest?.('input,textarea,select,[contenteditable]') ||
    (event.code === 'Space' && event.target?.closest?.('button'))
  )
    return null
  if (!accepted(event.code)) return null
  return controls.bindings[event.code] ?? null
}

function settings(prefs, savePrefs, apply) {
  let state = controlPrefs(prefs.readerControls)
  const d = panel(
    '翻页与按键',
    '<label>点按正文分区操作<input type="checkbox" name="enabled"></label>' +
      '<p class="muted">关闭时点按正文可选句。开启后中央固定为菜单，按住 Ctrl 点按可直接选句。</p>' +
      '<label>拖选文字、复制与摘录<input type="checkbox" name="select"></label>' +
      '<div class="turnGrid"></div><label class="zonePicker"><span></span><select aria-label="区域动作"></select></label>' +
      '<label>每屏用时<input name="interval" type="number" min="3" max="90" required><small>秒</small></label>' +
      '<label>页边拖动区域<input name="edge" type="number" min="12" max="64" required><small>像素</small></label>' +
      '<details class="keyOptions"><summary>键盘与翻页器</summary><p class="muted">默认保留桌面快捷键。仅在阅读界面使用单键，播放中和输入时暂停接管。音量和媒体键取决于系统是否传给应用。</p>' +
      '<div class="turnKeys"></div><button type="button" class="turnCapture">录入翻页器按键</button></details>' +
      '<button type="button" class="turnReset">恢复翻页默认值</button>',
    '保存',
  )
  d.el.classList.add('turnSettings')
  const q = d.get
  let target = 5,
    recording = false
  const picker = q('.zonePicker select')
  function options(select, useDefault) {
    if (useDefault) select.add(new Option('使用默认', ''))
    for (const [id, label] of actions.entries()) select.add(new Option(label, id))
  }
  options(picker, false)
  function select(i) {
    target = i
    for (const [index, button] of [...q('.turnGrid').children].entries()) {
      button.textContent = actions[state.zones[index]]
      button.setAttribute('aria-label', positions[index] + ' · ' + button.textContent)
      button.setAttribute('aria-pressed', String(index === target))
    }
    q('.zonePicker span').textContent = positions[i] + '区域'
    picker.value = state.zones[i]
  }
  for (let i = 0; i < 9; i++) {
    const button = textButton('', () => select(i))
    button.dataset.zone = i
    button.disabled = i === 4
    q('.turnGrid').append(button)
  }
  picker.onchange = () => {
    state.zones[target] = Number(picker.value)
    select(target)
  }
  function addKey(code, name) {
    const row = document.createElement('label')
    const input = document.createElement('select')
    input.dataset.code = code
    options(input, true)
    input.value = state.bindings[code] ?? ''
    input.onchange = () => {
      if (input.value === '') delete state.bindings[code]
      else state.bindings[code] = Number(input.value)
    }
    row.append(name, input)
    q('.turnKeys').append(row)
    return input
  }
  function redraw() {
    for (const field of ['interval', 'edge']) q('[name=' + field + ']').value = state[field]
    q('[name=enabled]').checked = state.enabled
    q('[name=select]').checked = state.select !== false
    select(target)
    q('.turnKeys').replaceChildren()
    for (const [code, name] of standard) addKey(code, name)
    for (const code of Object.keys(state.bindings)) if (!recognized.has(code)) addKey(code, code)
  }
  const capture = q('.turnCapture')
  function listen(on) {
    recording = on
    capture.textContent = on ? '请按单键 · Esc 取消' : '录入翻页器按键'
  }
  capture.onclick = () => listen(!recording)
  d.el.addEventListener('keydown', (e) => {
    if (!recording) return
    e.preventDefault()
    e.stopPropagation()
    if (e.key === 'Escape') {
      listen(false)
      return
    }
    if (!accepted(e.code) || e.ctrlKey || e.altKey || e.shiftKey || e.metaKey || e.isComposing)
      return d.error('未识别该按键，请尝试字母、数字、翻页键或方向键。')
    const found = q('[data-code="' + e.code + '"]')
    if (!found && q('.turnKeys').children.length >= 25) return d.error('最多保留 16 个额外按键。')
    listen(false)
    d.error('')
    if (!found) state.bindings[e.code] = 2
    const field = found || addKey(e.code, e.code)
    field.focus()
    field.scrollIntoView({ block: 'nearest' })
  })
  q('.turnReset').onclick = () => {
    listen(false)
    state = controlPrefs()
    redraw()
  }
  redraw()
  d.submit(async (values) => {
    const previous = prefs.readerControls
    prefs.readerControls = controlPrefs({
      ...state,
      enabled: !!values.enabled,
      select: !!values.select,
      interval: Number(values.interval),
      edge: Number(values.edge),
    })
    try {
      await savePrefs()
    } catch (e) {
      prefs.readerControls = previous
      throw e
    }
    apply()
  })
}

// Auto turning is session-only. Persist timing and key choices, never a running timer.
export function readerControls({
  prefs,
  savePrefs,
  guard,
  notify,
  playing,
  host,
  renderer,
  turn,
  onAuto,
  onSelectionEnabled,
  toggleNight,
}) {
  const q = (s) => document.querySelector(s)
  let config = controlPrefs(prefs.readerControls)
  let timer,
    running = false,
    advancing = false,
    last = 0,
    carry = 0,
    paused = false
  const auto = textButton('自动翻页', () => {
    hideMenu()
    toggle()
  })
  auto.className = 'autoRead'
  const stopButton = textButton('停止自动翻页', () => stop())
  stopButton.className = 'stopAutoRead'
  stopButton.hidden = true
  q('.reader .pages').append(stopButton)
  function apply() {
    config = controlPrefs(prefs.readerControls)
    host.style.setProperty('--edge-size', config.edge + 'px')
    onSelectionEnabled?.(config.select !== false)
  }
  function hideMenu() {
    q('.type').hidden = true
    q('.font').setAttribute('aria-expanded', 'false')
  }
  function open() {
    hideMenu()
    stop()
    settings(prefs, savePrefs, apply)
  }
  const button = textButton('翻页区域与按键', guard(open))
  button.className = 'turnOptions'
  q('.readerStyleOpen').after(button)
  const quick = textButton('翻页设置', guard(open))
  quick.className = 'turnQuick'
  q('.type').append(quick, auto)
  function stop() {
    const previous = running
    running = false
    if (previous) onAuto?.(false)
    clearTimeout(timer)
    stopButton.hidden = true
    auto.textContent = '自动翻页'
    return previous
  }
  async function step() {
    const r = renderer()
    if (!running || !r || playing?.()) return stop()
    const now = performance.now()
    if (
      document.hidden ||
      !document.hasFocus() ||
      q('dialog[open]') ||
      !q('.nav').hidden ||
      !q('.type').hidden
    ) {
      paused = true
      timer = setTimeout(step, 180)
      return
    }
    if (paused) {
      last = now
      paused = false
    }
    const scrolling = prefs.flow === 'scrolled'
    const end = scrolling ? r.viewSize - r.end <= 2 : r.atEnd
    const seconds = config.interval
    const elapsed = now - last
    try {
      if (scrolling && !end) {
        // Use the publication's public anchor API. The fractional remainder keeps low
        // speeds moving without rounding each frame to a whole pixel.
        const move = carry + (Math.min(elapsed, 120) * r.size) / (seconds * 1000)
        const pixels = Math.floor(move)
        carry = move - pixels
        if (pixels) await r.scrollToAnchor(Math.min(1, (r.start + pixels) / r.viewSize))
        last = now
      } else if (elapsed >= seconds * 1000) {
        if (end && q('.reader .nextPage').disabled) {
          stop()
          notify('已读到末尾。')
          return
        }
        advancing = end
        await turn(true)
        advancing = false
        last = performance.now()
        carry = 0
      }
    } catch (e) {
      advancing = false
      stop()
      notify(e.message || '自动翻页已停止。')
      return
    }
    if (running) timer = setTimeout(step, scrolling && !end ? 40 : 180)
  }
  function toggle() {
    if (stop()) return
    if (playing?.()) return notify('请先停止朗读或听书。')
    if (!renderer()) return
    hideMenu()
    q('.nav').hidden = true
    stopButton.hidden = false
    auto.textContent = '停止自动翻页'
    running = true
    onAuto?.(true)
    paused = false
    last = performance.now()
    carry = 0
    timer = setTimeout(step, 40)
    notify('已开启自动翻页 · 每屏 ' + config.interval + ' 秒，点按正文可停止。')
  }
  function perform(action) {
    if (action !== 8) stop()
    if (action === 0 || action === 2) guard(() => turn(action === 2))()
    if (action === 1) q('.font').click()
    if (action === 3 || action === 4) q(action === 3 ? '.prevChapter' : '.nextChapter').click()
    if (action === 5) q('.mark').click()
    if (action === 6) {
      q('.nav').hidden = false
      q('.toc').click()
    }
    if (action === 7) guard(toggleNight)()
    if (action === 8) toggle()
    if (action === 9) q(playing?.() ? '.go' : '.directRead').click()
  }
  function tap(event, frame) {
    if (event.defaultPrevented || event.button !== 0) return false
    if (stop()) {
      event.preventDefault()
      return true
    }
    if (!config.enabled || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey)
      return false
    const offset = frame?.getBoundingClientRect()
    const zone = tapZone(
      { x: event.clientX + (offset?.left || 0), y: event.clientY + (offset?.top || 0) },
      host.getBoundingClientRect(),
    )
    if (zone === null || (playing?.() && config.zones[zone] !== 9)) return false
    event.preventDefault()
    perform(config.zones[zone])
    return true
  }
  function key(e) {
    if (e.key === 'Escape' && stop()) {
      e.preventDefault()
      return true
    }
    const action = boundAction(e, config)
    if (action === null || (playing?.() && action !== 9)) return false
    e.preventDefault()
    if (!e.repeat || [0, 2].includes(action)) perform(action)
    return true
  }
  function close() {
    if (!advancing) stop()
  }
  return {
    apply,
    close,
    stop,
    key,
    tap,
    get running() {
      return running
    },
  }
}
