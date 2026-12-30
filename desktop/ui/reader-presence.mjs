import { textButton } from './dialog.mjs'

export const paperBrightness = (value) =>
  Number.isInteger(value) ? Math.max(10, Math.min(100, value)) : 100

export const awakeMinutes = (value) => (['1', '3', '5', '10'].includes(value) ? Number(value) : 0)

// null releases the screen, 0 keeps it awake for the whole reading session.
// Style refreshes must not revive an expired timer until the next interaction.
export function readingTimeout(send, schedule = setTimeout, cancel = clearTimeout) {
  let minutes = null,
    timer,
    sequence = 0
  function renew() {
    const token = ++sequence
    if (timer != null) cancel(timer)
    timer = undefined
    send(minutes !== null)
    if (minutes > 0)
      timer = schedule(() => {
        if (sequence !== token) return
        timer = undefined
        send(false)
      }, minutes * 60000)
  }
  return {
    configure(next) {
      if (next === minutes) return
      minutes = next
      renew()
    },
    interact() {
      if (minutes !== null) renew()
    },
  }
}

export function readerPresence({ prefs, notify, guard, host, setFollow }) {
  const pane = host.closest('.reader')
  const setup = document.createElement('div')
  setup.className = 'readerComfort'
  setup.innerHTML =
    '<label>阅读区亮度<span><input data-pref="readerBrightness" type="range" min="10" max="100" step="1"><output></output></span></label><label>阅读时屏幕常亮<input data-pref="readerAwake" type="checkbox"></label>' +
    '<label>无操作后恢复系统休眠设置<select data-pref="readerAwakeMinutes"><option value="0">阅读期间一直常亮</option>' +
    [1, 3, 5, 10].map((n) => '<option value="' + n + '">' + n + ' 分钟</option>').join('') +
    '</select></label>'
  const delay = setup.querySelector('select')
  document
    .querySelector('[data-pref=spread]')
    .closest('label')
    .after(...setup.children)
  const quick = document.createElement('label')
  quick.className = 'readerDimmer'
  quick.innerHTML =
    '亮度<input data-pref="readerBrightness" type="range" min="10" max="100"><output></output>'
  document.querySelector('.type').append(quick)
  const bar = document.createElement('div')
  bar.className = 'readingSound'
  bar.hidden = true
  const detail = document.createElement('span')
  const toggle = textButton(
    '跟随朗读',
    guard(() => setFollow(toggle.getAttribute('aria-pressed') !== 'true')),
  )
  const jump = textButton(
    '回到朗读处',
    guard(() => setFollow(true)),
  )
  toggle.className = 'readerFollow'
  jump.className = 'readerReturn'
  bar.append(detail, toggle, jump)
  pane.querySelector('.pages').before(bar)
  function audio(section, cue, detached) {
    bar.hidden = !section || !cue
    if (bar.hidden) return
    detail.textContent = '第 ' + section.chapter + ' 章 · 第 ' + cue.id + ' 句'
    toggle.setAttribute('aria-pressed', String(!detached))
    toggle.title = detached ? '开启后将自动回到当前朗读位置' : '关闭后可以自由翻页，播放继续'
    jump.hidden = !detached
  }
  let active = false,
    automatic = false,
    frame,
    last = false,
    queue = Promise.resolve()
  const clock = readingTimeout((enabled) => {
    if (last === enabled) return
    last = enabled
    queue = queue
      .then(() => window.tingmo.call('readerAwake', { enabled }))
      .catch(() => {
        if (last === enabled) last = !enabled
        if (enabled) notify('暂时无法保持屏幕常亮。')
      })
  })
  function keepAwake() {
    const enabled = active && !document.hidden && prefs.readerAwake === true
    clock.configure(enabled ? (automatic ? 0 : awakeMinutes(prefs.readerAwakeMinutes)) : null)
  }
  function watch(target, signal) {
    for (const event of ['pointerdown', 'wheel', 'keydown'])
      target.addEventListener(event, clock.interact, { capture: true, passive: true, signal })
  }
  watch(pane)
  document.addEventListener(
    'keydown',
    (e) => {
      if (active && !pane.contains(e.target) && !document.querySelector('dialog[open]'))
        clock.interact()
    },
    true,
  )
  function dim(value) {
    const level = paperBrightness(value)
    pane.style.filter = level < 100 ? 'brightness(' + level + '%)' : ''
  }
  quick.querySelector('input').addEventListener('input', (e) => dim(e.target.valueAsNumber))
  document.addEventListener('visibilitychange', keepAwake)
  return {
    audio,
    bind(doc) {
      frame?.abort()
      frame = new AbortController()
      watch(doc, frame.signal)
    },
    auto(running) {
      automatic = running
      keepAwake()
    },
    style(open) {
      active = open
      if (!open) frame?.abort()
      delay.disabled = !prefs.readerAwake
      delay.value = String(awakeMinutes(prefs.readerAwakeMinutes))
      dim(prefs.readerBrightness)
      keepAwake()
    },
  }
}
