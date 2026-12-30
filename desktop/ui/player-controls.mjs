import { icon } from './art.mjs'
import { stamp } from './pcm.mjs'
import { extraReason, skipExtras, unfilteredBooks } from './player-scope.mjs'
import { canShorten, gapPresets, gapSelection } from './player-timeline.mjs'
import { chunkSize, readerChoices, temporarySpeed } from './player-temporary.mjs'
import { temporaryPitch } from './player-pitch.mjs'
import { voiceSelect } from './voice-labels.mjs'

const seconds = (values) =>
  values.map((n) => '<option value="' + n + '">' + (n ? n + ' 秒' : '关闭') + '</option>').join('')

function skipButton(forward) {
  const button = document.createElement('button')
  button.className = forward ? 'forwardSec' : 'rewindSec'
  button.innerHTML = `<svg width="25" height="25" viewBox="0 0 26 26" aria-hidden="true">
    <path fill="none" stroke="currentColor" stroke-linecap="round" stroke-width="1.65" stroke-linejoin="round"
      d="M16 1 12 4l4 3M12 4a10 10 0 1 0 7.7 2.5"/>
    <text x="13" y="17.8" font-size="10" fill="currentColor" font-weight="650" text-anchor="middle"></text>
  </svg>`
  if (forward) button.querySelector('path').setAttribute('transform', 'translate(26 0) scale(-1 1)')
  return button
}

export function playerControls({
  prefs,
  book,
  change,
  skip,
  setTimer,
  voices,
  routes,
  chooseVoice,
  configureReader,
  readPage,
  listenPage,
  reading,
  stop,
  openQueue,
  openHistory,
  openJump,
  queueLength,
  plan,
  automatic,
  configure,
}) {
  const q = (s) => document.querySelector('.player ' + s)
  const rewind = skipButton(false)
  const forward = skipButton(true)
  q('.transport').prepend(rewind)
  q('.transport').append(forward)
  rewind.onclick = () => skip(-prefs.rewindSec)
  forward.onclick = () => skip(prefs.forwardSec)

  const button = q('.rate')
  button.type = 'button'
  const optionsTitle = '倍速、停顿、定时与连播设置'
  button.title = optionsTitle
  button.setAttribute('aria-label', '播放设置')
  button.setAttribute('aria-controls', 'listenOptions')
  button.setAttribute('aria-expanded', 'false')
  const panel = document.createElement('section')
  panel.id = 'listenOptions'
  panel.popover = 'auto'
  panel.setAttribute('role', 'dialog')
  panel.setAttribute('aria-label', '播放设置')
  panel.innerHTML = `
    <header><strong>${icon('eq', 16)}播放倍速</strong><output class="speedLabel"></output></header>
    <div class="speeds">${[0.75, 1, 1.25, 1.5, 1.75, 2]
      .map((v) => '<button data-speed="' + v + '">' + v + '×</button>')
      .join('')}</div>
    <nav class="listenTabs" aria-label="播放选项">
      <button type="button" data-listen="quick" aria-pressed="true">常用</button>
      <button type="button" data-listen="rhythm" aria-pressed="false">节奏</button>
      <button type="button" data-listen="next" aria-pressed="false">连播</button>
      <button type="button" data-listen="reader" aria-pressed="false">朗读</button>
    </nav>
    <div class="listenSection" data-options="quick">
    <div class="playerTools">
      <button type="button" class="openListenQueue">${icon('list', 15)}播放队列<span></span></button>
      <button type="button" class="openContinuity">${icon('eq', 15)}自动合成<span></span></button>
      <button type="button" class="openListeningHistory" title="收听记录 · Ctrl+H">${icon('history', 15)}收听记录</button>
      <button type="button" class="openJump" title="跳转收听 · Ctrl+G">${icon('next', 15)}跳转收听</button>
    </div>
    <label class="quietSwitch">全局日夜模式<select class="listenTheme"><option value="system">跟随系统</option><option value="light">日间</option><option value="dark">夜间</option></select></label>
    </div>
    <div class="listenSection" data-options="rhythm" hidden>
    <label class="quietSwitch">随情绪微调语速<input type="checkbox" role="switch" data-player="expression"/></label>
    <label class="quietSwitch" title="从下一句或下次播放开始生效">听书与朗读时统一响度<input type="checkbox" role="switch" data-player="levelVoice"/></label>
    <label class="gapLabel" for="cueGap">句间停顿<output></output></label>
    <div class="speeds gapPresets" role="group" aria-label="播放节奏">
      <button type="button" data-gap="script">按台本</button>
      <button type="button" data-gap="raw">原音</button>
      <button type="button" data-gap="compact">紧凑</button>
      <button type="button" data-gap="natural">自然</button>
      <button type="button" data-gap="relaxed">舒缓</button>
    </div>
    <input type="range" id="cueGap" min="0" max="1000" step="25" />
    <p class="muted">原音不额外留白。滑动可自定间隔，仅替换默认的 0.3 秒停顿，其他停顿按台本。</p>
    <label class="quietSwitch">缩短长静音<input type="checkbox" role="switch" data-player="skipLongSilence"/></label>
    <p class="quietHint muted" hidden></p>
    <div class="seekInterval">
      <label>快退<select data-player="rewindSec">${seconds([5, 10, 15, 30, 60])}</select></label>
      <label>快进<select data-player="forwardSec">${seconds([5, 10, 15, 30, 60])}</select></label>
    </div>
    </div>
    <div class="sleepTimer">
      <header><strong>${icon('moon', 16)}定时停止</strong><output class="timerLabel">未开启</output></header>
      <div class="sleepChoice">
        <select aria-label="定时方式" class="timerKind">
          <option value="minutes">分钟</option><option value="chapters">章节</option>
        </select>
        <input type="number" min="1" max="180" value="30" aria-label="定时分钟数" class="timerMinutes"/>
        <select class="timerChapters" aria-label="定时章数" hidden>
          <option value="1">本章</option><option value="2">2 章</option>
          <option value="3">3 章</option><option value="5">5 章</option>
        </select>
        <button class="setTimer">开启</button>
        <button class="clearTimer" hidden>关闭</button>
      </div>
      <p class="muted timerHint" hidden>包含当前章，按连播设置接续。到时停止收听与自动合成。</p>
      <div class="sleepExtra">
        <label><input type="checkbox" data-player="sleepFade"/>最后 10 秒渐弱</label>
        <label>恢复时回退<select data-player="sleepRewind">${seconds([0, 5, 10, 15])}</select></label>
      </div>
    </div>
    <div class="listenSection" data-options="next" hidden>
    <div class="listenScope">
      <header><strong>${icon('phones', 16)}连播设置</strong></header>
      <label>上一个 / 下一个按章切换<input type="checkbox" role="switch" data-player="chapterButtons"/></label>
      <p>长按切换按钮或按 Shift + 方向键可临时切换另一种方式。</p>
      <label>自动播放下一章<input type="checkbox" role="switch" data-player="continuous"/></label>
      <label class="acrossSeries">按卷序跨卷连播<input type="checkbox" role="switch" data-player="seriesContinuous"/></label>
      <p class="planScope"></p>
      <button type="button" class="resetPlan" hidden>跟随全局连播设置</button>
      <label>自动跳过非正文<input type="checkbox" role="switch" class="skipExtras" aria-describedby="skipScope"/></label>
      <p id="skipScope"></p>
      <details class="skipDetails">
        <summary></summary>
        <p>按本地章名与正文判断，原文与录音保留。手动选章和自选队列不受影响。</p>
        <ul aria-label="非正文章节及原因" tabindex="0"></ul>
      </details>
    </div>
    </div>
    <div class="listenSection" data-options="reader" hidden>
    <div class="temporaryReader">
    <header><strong>临时朗读</strong><button type="button" class="temporaryHttp">添加 HTTP 服务</button></header>
      <label>音色<select class="temporaryVoice" aria-label="临时朗读音色"></select></label>
      <div class="temporaryOptions">
        <label>语速<select class="temporarySpeed" aria-label="临时朗读倍速">
          <option value="0.5">0.5×</option><option value="0.75">0.75×</option><option value="1">1×</option>
          <option value="1.25">1.25×</option><option value="1.5">1.5×</option><option value="1.75">1.75×</option><option value="2">2×</option>
        </select></label>
        <label>本机音高<select class="temporaryPitch" aria-label="本机临时朗读音高">
          ${Array.from({ length: 16 }, (_, i) => (5 + i) / 10)
            .map((n) => '<option value="' + n + '">' + n + '×</option>')
            .join('')}
        </select></label>
        <label>每段最多<input type="number" class="temporaryChunk" min="40" max="1000" required aria-label="每段最多字数" />字</label>
      </div>
      <button type="button" class="readFromPage">从当前页朗读到章末</button>
      <p>整页和选文朗读时，点按前后键切句，长按切段。段内句首按字数估算。本机音高从下段起生效，在线音高由服务配置决定。</p>
      <p>普通播放缺录音且未开启自动合成时，也用这个临时音色。</p>
      <p>在线朗读逐章确认费用。最近几段可临时重听，停止后释放，不写入录音和台本。</p>
      <p>J 快退　K 播放或暂停　L 快进<br/>Ctrl+G 跳转　Ctrl+H 收听记录</p>
    </div></div>`
  const tabs = [...panel.querySelectorAll('[data-listen]')]
  const panes = [...panel.querySelectorAll('[data-options]')]
  const quick = panes[0]
  quick.querySelector('.playerTools').after(panel.querySelector('.sleepTimer'))
  const selectPane = (id) => {
    for (const tab of tabs) tab.setAttribute('aria-pressed', tab.dataset.listen === id)
    for (const pane of panes) pane.hidden = pane.dataset.options !== id
    panel.scrollTop = 0
  }
  for (const tab of tabs) tab.onclick = () => selectPane(tab.dataset.listen)
  button.after(panel)
  const direct = document.createElement('button')
  direct.className = 'directRead'
  direct.type = 'button'
  direct.innerHTML =
    '<svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-linecap="round" stroke-linejoin="round" stroke-width="1.8" aria-hidden="true"><path d="M3 8.5h4L12 4v16l-5-4.5H3zM16 8a6 6 0 0 1 0 8m3-11a10 10 0 0 1 0 14"/></svg><span>朗读</span>'
  document.querySelector('.chapterbar .cueAudio').after(direct)
  direct.onclick = () => (reading() ? stop() : listenPage())
  panel.addEventListener('keydown', (event) => event.stopPropagation())
  button.popoverTargetElement = panel
  function align() {
    const rect = button.getBoundingClientRect()
    panel.style.right = Math.max(12, innerWidth - rect.right) + 'px'
    panel.style.bottom = innerHeight - rect.top + 12 + 'px'
    panel.style.maxHeight = Math.max(120, rect.top - 28) + 'px'
  }
  panel.onbeforetoggle = (event) => {
    const show = event.newState === 'open'
    button.setAttribute('aria-expanded', show)
    if (show) {
      selectPane('quick')
      refresh(true)
      align()
    }
  }
  window.addEventListener('resize', () => {
    if (panel.matches(':popover-open')) align()
  })
  document.addEventListener(
    'keydown',
    (event) => {
      if (event.key === 'Escape' && panel.matches(':popover-open')) {
        event.preventDefault()
        panel.hidePopover()
        button.focus()
      }
    },
    true,
  )

  const gap = q('#cueGap')
  const appearance = q('.listenTheme')
  appearance.onchange = () => {
    const global = document.querySelector('[data-pref=theme]')
    global.value = appearance.value
    global.dispatchEvent(new Event('change', { bubbles: true }))
  }
  q('.openListenQueue').onclick = () => {
    panel.hidePopover()
    return openQueue()
  }
  q('.openListeningHistory').onclick = () => {
    panel.hidePopover()
    return openHistory()
  }
  q('.openJump').onclick = () => {
    panel.hidePopover()
    return openJump()
  }
  q('.openContinuity').onclick = () => {
    panel.hidePopover()
    return configure()
  }
  q('.resetPlan').onclick = () => change('defaults')
  const voice = q('.temporaryVoice')
  const speed = q('.temporarySpeed')
  const pitch = q('.temporaryPitch')
  const chunk = q('.temporaryChunk')
  let choices = []
  function readingControls() {
    const active = reading()
    const title = active ? '停止临时朗读' : '从当前页朗读到章末'
    direct.title = (active ? title : '从本页开始听或临时朗读') + ' · Ctrl+Shift+L 临时朗读'
    direct.setAttribute('aria-label', active ? title : '朗读与听书')
    direct.setAttribute('aria-pressed', active)
    direct.querySelector('span').textContent = active ? '停止' : '朗读'
    q('.readFromPage').textContent = title
    button.textContent = (active ? temporarySpeed(prefs) : prefs.speed) + '×'
    const rate = active ? temporarySpeed(prefs) : prefs.speed
    q('.speedLabel').textContent = (active ? '临时朗读 · ' : '') + rate + '×'
    for (const el of panel.querySelectorAll('[data-speed]'))
      el.setAttribute('aria-pressed', Number(el.dataset.speed) === rate)
  }
  function openReading() {
    if (!panel.matches(':popover-open')) panel.showPopover()
    selectPane('reader')
    voice.focus({ preventScroll: true })
  }
  function openContinuous() {
    if (!panel.matches(':popover-open')) panel.showPopover()
    selectPane('next')
    const control = q('[data-player=continuous]')
    control.scrollIntoView({ block: 'center' })
    control.focus({ preventScroll: true })
  }
  voice.onchange = () => chooseVoice(choices[voice.selectedIndex])
  speed.onchange = () => change('temporarySpeed', Number(speed.value))
  pitch.onchange = () => change('temporaryPitch', Number(pitch.value))
  chunk.onchange = () => {
    if (!chunk.reportValidity()) return
    return change('temporaryChunk', chunk.valueAsNumber)
  }
  q('.temporaryHttp').onclick = () => {
    panel.hidePopover()
    return configureReader()
  }
  q('.readFromPage').onclick = () => {
    if (!reading() && !chunk.reportValidity()) return
    panel.hidePopover()
    return reading() ? stop() : readPage()
  }
  const showGap = (mode) => {
    const label = gap.valueAsNumber ? gap.value + ' 毫秒' : mode === 'script' ? '按台本' : '原音'
    q('.gapLabel output').textContent = label
    gap.setAttribute('aria-valuetext', label)
    for (const el of panel.querySelectorAll('[data-gap]'))
      el.setAttribute('aria-pressed', el.dataset.gap === mode)
  }
  gap.oninput = () => showGap(gap.valueAsNumber ? 'custom' : 'raw')
  gap.onchange = () => {
    prefs.gapMode = gap.valueAsNumber ? 'custom' : 'raw'
    return change('gapMs', gap.valueAsNumber)
  }
  for (const el of panel.querySelectorAll('[data-gap]'))
    el.onclick = () => {
      prefs.gapMode = el.dataset.gap
      return change('gapMs', gapPresets[prefs.gapMode])
    }
  for (const el of panel.querySelectorAll('[data-speed]'))
    el.onclick = () => change(reading() ? 'temporarySpeed' : 'speed', Number(el.dataset.speed))
  for (const el of panel.querySelectorAll('[data-player]'))
    el.onchange = () =>
      change(el.dataset.player, el.type === 'checkbox' ? el.checked : Number(el.value))

  const kind = q('.timerKind')
  const minutes = q('.timerMinutes')
  const chapters = q('.timerChapters')
  kind.onchange = () => {
    minutes.hidden = kind.value !== 'minutes'
    chapters.hidden = q('.timerHint').hidden = !minutes.hidden
  }
  minutes.required = true
  q('.setTimer').onclick = () => {
    if (minutes.hidden) setTimer({ chapters: Number(chapters.value) })
    else if (minutes.reportValidity()) setTimer({ end: Date.now() + minutes.valueAsNumber * 60000 })
  }
  q('.clearTimer').onclick = () => setTimer(null)
  function updateTimer(timer) {
    button.classList.toggle('timed', !!timer)
    q('.timerLabel').textContent = !timer
      ? '未开启'
      : timer.end
        ? '剩余 ' + stamp(Math.max(0, Math.ceil((timer.end - Date.now()) / 1000)))
        : '还剩 ' + timer.chapters + ' 章'
    q('.clearTimer').hidden = !timer
    q('.setTimer').textContent = timer ? '重设' : '开启'
    button.title = timer ? '定时停止 · ' + q('.timerLabel').textContent : optionsTitle
  }
  const extrasSwitch = q('.skipExtras')
  const details = q('.skipDetails')
  const list = q('.skipDetails ul')
  let catalog,
    extras = []
  extrasSwitch.onchange = () => {
    const data = book()
    if (data) change('unfilteredBooks', unfilteredBooks(data.book, prefs, extrasSwitch.checked))
  }
  function showReasons() {
    if (!details.open || list.childElementCount) return
    const items = document.createDocumentFragment()
    for (const chapter of extras) {
      const row = document.createElement('li')
      const reason = document.createElement('span')
      reason.textContent = extraReason(chapter)
      row.append(chapter.number + ' · ' + chapter.title, reason)
      items.append(row)
    }
    list.replaceChildren(items)
  }
  details.ontoggle = showReasons
  function refreshScope() {
    const data = book()
    q('.listenScope').hidden = !data
    q('[data-listen=next]').disabled = !data
    if (!data) return
    if (catalog !== data.chapters) {
      catalog = data.chapters
      extras = catalog.filter(extraReason)
      list.replaceChildren()
      details.open = false
    }
    const series = !!data.book.series
    const count = queueLength()
    q('.openListenQueue span').textContent = count ? String(count) : ''
    q('.openContinuity span').textContent = automatic() ? '开' : '关'
    choices = readerChoices(voices(), routes())
    const selected = choices.findIndex(
      (c) =>
        c.voice === (prefs.temporaryVoice || '') && c.profileId === (prefs.temporaryProfile || ''),
    )
    if (selected < 0 && prefs.temporaryProfile)
      choices.push({
        label: '音色不可用，请重新选择',
        profileId: prefs.temporaryProfile,
        voice: prefs.temporaryVoice || '',
      })
    const rows = choices.map((c, i) => ({ ...c, value: c.profileId ? 'route-' + i : c.voice }))
    const index = selected >= 0 ? selected : prefs.temporaryProfile ? choices.length - 1 : 0
    voiceSelect(voice, rows, rows[index].value)
    voice.title = choices[voice.selectedIndex].label
    speed.value = String(temporarySpeed(prefs))
    pitch.value = String(temporaryPitch(prefs))
    pitch.disabled =
      !!prefs.temporaryProfile || choices[voice.selectedIndex].voice?.startsWith('在线 · ')
    chunk.value = String(chunkSize(prefs.temporaryChunk))
    const options = plan(data)
    q('[data-player=continuous]').checked = options.continuous
    q('[data-player=seriesContinuous]').checked = options.seriesContinuous
    q('.acrossSeries').hidden = !series || !options.continuous
    q('.planScope').textContent =
      (options.custom ? '已为本书单独设置。' : '本书跟随全局设置。') +
      (automatic() ? '关闭连播将同时关闭相应的自动合成授权。' : '自动接播已有或制作中的录音。')
    q('.resetPlan').hidden = !options.custom
    const enabled = skipExtras(data.book, prefs)
    extrasSwitch.checked = enabled
    q('#skipScope').textContent = (series ? '本系列' : '本书') + '记住跳过偏好，整书制作共用。'
    details.hidden = !extras.length
    q('.skipDetails summary').textContent =
      (series ? '本卷' : '本书') + (enabled ? '跳过 ' : '保留 ') + extras.length + ' 章 · 查看原因'
  }
  function refresh(opening = false) {
    appearance.value = prefs.theme
    for (const el of [rewind, forward]) {
      const interval = prefs[el.className]
      el.querySelector('text').textContent = interval
      el.title = (el === rewind ? '快退 ' : '快进 ') + interval + ' 秒'
      el.setAttribute('aria-label', el.title)
    }
    readingControls()
    for (const el of panel.querySelectorAll('[data-player]')) {
      const value = prefs[el.dataset.player]
      if (el.type === 'checkbox') el.checked = value
      else el.value = value
    }
    gap.value = prefs.gapMs
    showGap(gapSelection(prefs))
    q('.quietHint').hidden = !prefs.skipLongSilence
    q('.quietHint').textContent = canShorten(prefs)
      ? '收听时缩短超过 1.1 秒的静音，录音文件保持原样。'
      : '当前倍速与句间停顿较长，已暂停缩短以保留节奏。'
    if (opening || panel.matches(':popover-open')) refreshScope()
  }
  refresh()
  return { refresh, updateTimer, readingControls, openReading, openContinuous }
}
