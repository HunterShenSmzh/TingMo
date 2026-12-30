import { icon } from './art.mjs'
import { panel as dialog } from './dialog.mjs'
import { chooseCompression } from './stats-compression.mjs'
import { journal, movePeriod } from './stats-period.mjs'
import { displayCharges, displayCost, chargeScopes } from './stats-charges.mjs'
import { bookChoices, bookOptions, findStatsBook } from './stats-books.mjs'

const yuan = (value) => value / 1_000_000 + ' 元'

function duration(ms) {
  const seconds = Math.floor(ms / 1000)
  const minutes = Math.floor(seconds / 60)
  if (minutes >= 60) return Math.floor(minutes / 60) + ' 时 ' + (minutes % 60) + ' 分'
  return minutes ? minutes + ' 分 ' + (seconds % 60) + ' 秒' : seconds + ' 秒'
}
export function size(bytes) {
  if (bytes >= 1024 ** 3) return (bytes / 1024 ** 3).toFixed(2) + ' GiB'
  if (bytes >= 1024 ** 2) return (bytes / 1024 ** 2).toFixed(1) + ' MiB'
  return bytes ? Math.ceil(bytes / 1024) + ' KiB' : '0 B'
}

function maintenanceSummary(state) {
  if (!state.total && !state.changed && !state.cancelled) {
    return {
      clean: '没有可清理的无引用录音。',
      compress: '没有含 WAV 的已配齐章节。未配齐的章节、上一版和静音占位已保留。',
      clear: '本书没有录音。',
      range: state.older ? '所选章节没有上一版录音。' : '所选章节没有录音。',
    }[state.mode]
  }
  const pieces = [state.cancelled ? '已取消' : '处理完成']
  if (state.written) pieces.push('已生成 ' + state.written + ' 个副本')
  if (state.reused) pieces.push('已复核 ' + state.reused + ' 个副本')
  if (state.deferred) pieces.push(state.deferred + ' 章将在切章或停止后换用 MP3')
  if (state.changed)
    pieces.push(
      (state.mode === 'compress' ? '已压缩 ' : state.older ? '已移除上一版 ' : '已清空 ') +
        state.changed +
        ' 句',
    )
  if (state.removed) pieces.push('已移除 ' + state.removed + ' 个文件')
  if (state.skipped) pieces.push('已跳过 ' + state.skipped + ' 个文件')
  if (state.saved > 0) pieces.push('释放 ' + size(state.saved))
  if (state.saved < 0) pieces.push('增加 ' + size(-state.saved))
  return pieces.join(' · ')
}

export function statsPanel({
  book,
  chapter,
  prefs,
  ready,
  playback,
  guard,
  notify,
  canManage,
  onManaged,
}) {
  const root = document.querySelector('#tm-afterglow')
  const panel = root.querySelector('.stats-panel')
  const q = (s) => panel.querySelector(s)
  const query = (action, params = {}) => window.tingmo.call('usageStats', { action, ...params })
  panel.innerHTML = `
    <div class="statsHeading"><h3>${icon('eq')}使用统计</h3>
      <button class="statsRefresh">刷新</button>
    </div>
    <div class="statsFilters">
      <select class="statsBook" aria-label="按书统计"></select>
      <button class="statsFindBook" type="button" aria-label="搜索书名、作者或系列" title="搜索书名、作者或系列">${icon('search')}</button>
      <input type="date" class="statsDate" aria-label="统计所选日期"/>
    </div>
    <div class="statsPeriods" role="group" aria-label="统计周期">
      <button data-days="day">日</button>
      <button data-days="rolling">近七天</button>
      <button data-days="week" aria-pressed="true">周</button>
      <button data-days="month">月</button>
      <button data-days="year">年</button>
      <button data-days="all">累计</button>
    </div>
    <div class="statsRangeLabel">
      <button class="statsPrevious" data-step="-1" aria-label="上一期" title="上一期">‹</button>
      <span></span>
      <button class="statsCurrent" data-step="0" title="回到本期">本期</button>
      <button class="statsNext" data-step="1" aria-label="下一期" title="下一期">›</button>
      <button class="statsReset" hidden>取消选择</button>
    </div>
    <div class="statsTotals">
      <div class="readTime">阅读<b>0 秒</b></div>
      <div class="listenTime">听书<b>0 秒</b></div>
      <div class="feeTime">估算费用<b>—</b></div>
    </div>
    <div class="statsChart" role="group" aria-label="读听时长与估算费用，点选或拖动查看明细"></div>
    <p class="statsUndated" hidden></p>
    <div class="statsLegend" hidden><span class="voiceCost"></span><span class="languageCost"></span><span class="otherCost"></span><small>按上限绘制</small></div>
    <div class="statsBilling">
      <select class="statsService" aria-label="按服务类别、提供方或模型筛选费用"></select>
      <span></span>
    </div>
    <div class="statsCharges" hidden aria-label="本期按服务、模型及单位划分的用量"></div>
    <p class="statsFoot">点选或拖动查看区间，展开模型查看分时用量。仅汇总已知费用，以服务商账单为准。</p>
    <div class="statsStorage">
      <div>书库文件<b class="libraryBytes">—</b></div>
      <div>已配台词<b class="statsCues">—</b></div>
      <div>关联录音<b class="recordingBytes">—</b></div>
    </div>
    <div class="statsStorage statsCached" hidden>
      <div>已缓存时长<b class="statsRecorded">—</b></div>
      <div>进度之后<b class="statsRemaining">—</b></div>
      <div title="按内容去重，含上一版与额外 MP3 副本">全系列占用<b class="statsSeries">—</b></div>
    </div>
    <p class="statsFoot">窗口在前台时统计阅读时长。听书只计实际播放，不含试听。统计仅保留在本机。</p>
    <p class="statsDisk" role="status"></p>
    <div class="statsManage">
      <h4>录音管理</h4>
      <p class="statsGuide"></p>
      <div class="statsActions">
        <button type="button" class="statsCompress">压缩 WAV</button>
        <button type="button" class="statsClean">清理无引用文件</button>
        <button type="button" class="statsRange" hidden>按章清理</button>
        <button type="button" class="statsClear" hidden>清空本书音频</button>
      </div>
      <p class="statsResult" role="status" hidden></p>
    </div>`
  const selector = q('.statsBook')
  const date = q('.statsDate')
  const service = q('.statsService')
  const chart = q('.statsChart')
  let library = []
  let choices = []
  let labels = new Map()
  let ledger,
    bars,
    summary,
    period = 'week',
    focused = -1,
    historyJob = 0,
    diskJob = 0,
    booksJob = 0
  const selected = () => Number(selector.value) || null
  function highlight(index) {
    focused = index
    const active = bars[index] || summary
    chart.classList.toggle('hasSelection', !!bars[index])
    Array.from(chart.children).forEach((node, i) => node.setAttribute('aria-pressed', i === index))
    q('.statsRangeLabel span').textContent = active.label + ' · 阅读或收听 ' + active.active + ' 天'
    q('.statsReset').hidden = !bars[index]
    for (const step of panel.querySelectorAll('[data-step]')) {
      const delta = Number(step.dataset.step)
      step.disabled = !movePeriod(date.value, ledger.today, period, delta)
      step.hidden = !!bars[index] || period === 'all' || (!delta && step.disabled)
    }
    q('.readTime b').textContent = duration(active.read)
    q('.statsUndated').hidden = !active.undatedRead
    if (active.undatedRead)
      q('.statsUndated').textContent =
        '累计含早期阅读 ' +
        duration(active.undatedRead) +
        '。这部分没有日期，未计入图表和活跃天数。'
    q('.listenTime b').textContent = duration(active.listen)
    q('.feeTime b').textContent = ledger.unavailable ? '—' : displayCost(active)
    q('.statsLegend').hidden = !summary.cost
    q('.statsLegend small').hidden = !summary.difference
    for (const [field, label] of [
      ['voice', '语音服务'],
      ['language', '语言模型'],
      ['other', '其他'],
    ]) {
      const legend = q('.' + field + 'Cost')
      legend.hidden = !summary[field]
      legend.textContent = label + ' ' + yuan(active[field])
    }
    displayCharges(q('.statsCharges'), active.fees)
    const fields = [active.calls.toLocaleString() + ' 次请求']
    if (active.characters) fields.push(active.characters.toLocaleString() + ' 字')
    if (active.tokens) fields.push(active.tokens.toLocaleString() + ' tokens')
    if (active.unknown) fields.push(active.unknown + ' 次用量或单价待确认')
    if (active.pending)
      fields.push((active.mixed ? '待核对金额 ' : '另有预留 ') + yuan(active.pending))
    q('.statsBilling span').textContent = ledger.unavailable
      ? '本机用量暂不可用'
      : fields.join(' · ')
  }
  let drag = null
  chart.onpointerdown = (e) => {
    if (!e.isPrimary || e.button !== 0 || !bars) return
    drag = { x: e.clientX, moved: false }
  }
  chart.onpointermove = (e) => {
    if (!drag || !e.isPrimary || !(e.buttons & 1)) return
    if (!drag.moved && Math.abs(e.clientX - drag.x) < 4) return
    if (!drag.moved) chart.setPointerCapture(e.pointerId)
    drag.moved = true
    const box = chart.getBoundingClientRect()
    const i = Math.floor(((e.clientX - box.left) / box.width) * bars.length)
    const next = Math.max(0, Math.min(i, bars.length - 1))
    if (next !== focused) highlight(next)
  }
  chart.onpointercancel = () => {
    drag = null
  }
  chart.onpointerup = () => {
    drag = null
  }
  q('.statsReset').onclick = () => highlight(-1)
  function draw(retain = false) {
    if (!ledger) return
    date.disabled = period === 'all'
    const report = journal({ ...ledger, date: date.value, period, service: service.value })
    bars = report.bars
    summary = report.summary
    for (const button of panel.querySelectorAll('[data-days]'))
      button.setAttribute('aria-pressed', button.dataset.days === period)
    const max = Math.max(1, ...bars.map((day) => day.read + day.listen))
    const expense = Math.max(0, ...bars.map((day) => day.cost))
    chart.style.setProperty('--columns', bars.length)
    chart.classList.toggle('hasFees', expense > 0)
    const peak = bars.findIndex((bar) =>
      summary.read - (summary.undatedRead || 0) + summary.listen
        ? bar.read + bar.listen === max
        : expense && bar.cost === expense,
    )
    const columns = bars.map((day, index) => {
      const button = document.createElement('button')
      button.type = 'button'
      button.innerHTML =
        '<span><i class="readBar"></i><i class="listenBar"></i></span><span class="feeBar"><i class="voiceCost"></i><i class="languageCost"></i><i class="otherCost"></i></span><small></small>'
      button.querySelector('.readBar').style.height = (100 * day.read) / max + '%'
      button.querySelector('.listenBar').style.height = (100 * day.listen) / max + '%'
      if (expense)
        for (const field of ['voice', 'language', 'other'])
          button.querySelector('.feeBar .' + field + 'Cost').style.height =
            (100 * day[field]) / expense + '%'
      button.querySelector('small').textContent = day.axis
      button.title =
        day.label +
        '　阅读 ' +
        duration(day.read) +
        '　听书 ' +
        duration(day.listen) +
        (ledger.unavailable ? '' : '　估算费用 ' + displayCost(day))
      button.setAttribute('aria-label', button.title)
      button.classList.toggle('peak', index === peak)
      button.onclick = () => highlight(focused === index ? -1 : index)
      return button
    })
    chart.replaceChildren(...columns)
    highlight(retain ? focused : -1)
  }
  async function loadTimes() {
    const job = ++historyJob
    const book = selected()
    const [result, usage] = await Promise.all([
      query('summary', { book, history: true }),
      window.tingmo.call('services', { op: 'usage', book }).catch(() => null),
    ])
    if (job !== historyJob) return
    date.max = result.today
    if (!date.value || date.value === ledger?.today || date.value > result.today)
      date.value = result.today
    ledger = { ...result, fees: usage?.rows || [], unavailable: !usage }
    const current = service.value
    const options = chargeScopes(ledger.fees)
    const list = document.createDocumentFragment()
    for (const { label, value } of options) list.append(new Option(label, value))
    service.replaceChildren(list)
    service.disabled = !ledger.fees.length
    if (options.some((row) => row.value === current)) service.value = current
    draw()
  }
  async function loadStorage(refresh) {
    const job = ++diskJob
    q('.statsClear').hidden = !selected()
    q('.statsRange').hidden = !selected()
    q('.statsClean').hidden = !!selected()
    q('.statsCompress').textContent = selected() ? '按章压缩录音' : '选书转 MP3'
    q('.statsGuide').textContent = selected()
      ? '压缩默认保留原音，已有副本可以校验后换用。清空会移除本书的当前、上一版和独用的副本。'
      : '在本机生成 MP3 副本或换用 MP3。清理只移除全库均未引用的录音。选择一本书可按章管理。'
    q('.statsDisk').textContent = '正在统计音频占用…'
    q('.statsCached').hidden = true
    const stats = await query('storage', { book: selected(), refresh, capacity: true })
    if (job !== diskJob) return
    q('.libraryBytes').textContent = size(stats.database)
    q('.recordingBytes').textContent = size(stats.recordingBytes)
    q('.statsCues').textContent = stats.cues.toLocaleString() + ' 句'
    if (stats.remainingMs != null) {
      q('.statsCached').hidden = false
      q('.statsRecorded').textContent = duration(stats.durationMs)
      q('.statsRemaining').textContent = duration(stats.remainingMs)
      q('.statsSeries').parentElement.hidden = stats.seriesBytes == null
      if (stats.seriesBytes != null) q('.statsSeries').textContent = size(stats.seriesBytes)
    }
    q('.statsDisk').textContent =
      '全库录音目录 ' +
      size(stats.total) +
      (stats.available == null ? '' : ' · 所在磁盘可用 ' + size(stats.available)) +
      '。书库文件按全库统计，关联录音包含当前和上一版，同一文件只计一次。' +
      (stats.copyBytes ? ' 另有 MP3 副本 ' + size(stats.copyBytes) + '。' : '') +
      (stats.unmeasured ? ' 有 ' + stats.unmeasured + ' 句旧录音时长未知，未计入时长。' : '') +
      (stats.missing ? ' 缺少 ' + stats.missing + ' 个文件。' : '')
  }
  function displayBooks(id) {
    const rows = bookOptions(choices, id)
    selector.replaceChildren(
      new Option('全部书籍 · ' + choices.length + ' 本', ''),
      ...rows.map((item) => new Option(item.title, item.id)),
    )
    if (rows.length < choices.length) selector.add(new Option('搜索或浏览所有书籍…', 'more'))
    if (id && labels.has(id)) selector.value = String(id)
    selector.dataset.active = selector.value
    q('.statsFindBook').disabled = !choices.length
  }
  q('.statsFindBook').onclick = () =>
    findStatsBook(choices, selected(), (id) => {
      if (id && !labels.has(id)) return notify('书架已更新，请重新选择。')
      displayBooks(id)
      selector.onchange()
    })
  const refresh = guard(async (force = false) => {
    const job = ++booksJob
    const { books } = await window.tingmo.call('library')
    if (job !== booksJob) return
    library = books
    choices = bookChoices(books)
    labels = new Map(choices.map((row) => [row.id, row.title]))
    displayBooks(selected())
    await Promise.all([loadTimes(), loadStorage(force)])
  })
  q('.statsRefresh').onclick = () => refresh(true)
  selector.onchange = guard(() => {
    if (selector.value === 'more') {
      selector.value = selector.dataset.active
      q('.statsFindBook').click()
      return
    }
    selector.dataset.active = selector.value
    q('.statsResult').hidden = true
    return Promise.all([loadTimes(), loadStorage(false)])
  })
  date.onchange = () => {
    if (!date.value || !date.validity.valid) date.value = date.max
    draw()
  }
  service.onchange = () => draw(true)
  for (const button of panel.querySelectorAll('[data-step]'))
    button.onclick = () => {
      const next =
        ledger && movePeriod(date.value, ledger.today, period, Number(button.dataset.step))
      if (next) {
        date.value = next
        draw()
      }
    }
  for (const button of panel.querySelectorAll('[data-days]'))
    button.onclick = () => {
      period = button.dataset.days
      draw()
    }

  async function manage(mode, range = {}) {
    const id = selected()
    const converting = mode === 'compress'
    if (!selector.selectedOptions.length) return notify('请等书籍列表加载完成。')
    if ((!converting && playback.playing) || playback.rendering)
      return notify('请先结束收听或制作，再管理录音。')
    if (!(await canManage()) || id !== selected() || root.dataset.page !== 'settings') return
    if ((!converting && playback.playing) || playback.rendering)
      return notify('请先结束收听或制作。')
    q('.statsResult').hidden = true
    const p = dialog(
      '录音管理',
      `
      <p class="audioTarget"></p>
      <progress aria-label="录音管理进度"></progress>
      <p class="audioStage" role="status">正在核对录音和预计释放空间…</p>
      <button type="button" class="stopMaintenance">取消</button>`,
      '',
    )
    p.get('.audioTarget').textContent = selector.selectedOptions[0].text
    const stage = p.get('.audioStage')
    const bar = p.get('progress')
    const stop = p.get('.stopMaintenance')
    const dismiss = p.get('header .dismiss')
    dismiss.hidden = true
    p.el.oncancel = (e) => e.preventDefault()
    let running = true,
      polling = false
    const update = async (cancel) => {
      if (!cancel && polling) return
      if (!cancel) polling = true
      try {
        const job = await query(cancel ? 'cancelMaintenance' : 'maintenanceStatus')
        if (!running || !job) return
        if (job.total) {
          bar.max = job.total
          bar.value = job.done
        }
        stage.textContent = job.cancelled
          ? '正在停止，已完成的更改会保留…'
          : job.phase +
            (job.total ? ' ' + job.done + ' / ' + job.total : '') +
            (job.saved > 0 ? ' · 已释放 ' + size(job.saved) : '')
        stop.disabled = job.cancelled || !job.cancellable
      } finally {
        if (!cancel) polling = false
      }
    }
    stop.onclick = guard(() => update(true))
    stop.focus()
    const poll = setInterval(() => update(false).catch(() => {}), 300)
    let state
    try {
      state = await query(converting ? 'compressChapters' : 'maintain', {
        mode,
        book: id,
        ...range,
      })
      stage.textContent = maintenanceSummary(state)
    } catch (error) {
      stage.textContent = '操作未完成。已处理的文件保留更改，其余原音未替换。'
      p.error(error.message)
    } finally {
      running = false
      clearInterval(poll)
      bar.hidden = true
      stop.disabled = true
      try {
        if (converting) scheduleSync()
        else if (mode !== 'clean' && (!state || state.changed)) await onManaged(id)
        await loadStorage(true)
      } catch (error) {
        p.error('刷新录音状态失败，请重新打开书籍。' + error.message)
      }
      q('.statsResult').textContent = stage.textContent
      q('.statsResult').hidden = false
      p.el.oncancel = null
      dismiss.hidden = false
      stop.disabled = false
      stop.classList.add('primary')
      stop.textContent = '完成'
      stop.onclick = p.close
      stop.focus()
    }
  }
  q('.statsCompress').onclick = guard(async () => {
    const bookId = selected()
    const plan = await query('compressionPlan', { book: bookId })
    if (selected() !== bookId || root.dataset.page !== 'settings') return
    if (!plan.chapters.length) {
      q('.statsResult').textContent = maintenanceSummary({ mode: 'compress' })
      q('.statsResult').hidden = false
      return
    }
    chooseCompression(
      { ...plan, labels },
      bookId,
      size,
      guard((selection) => selected() === bookId && manage('compress', selection)),
    )
  })
  q('.statsClean').onclick = guard(() => manage('clean'))
  q('.statsClear').onclick = guard(() => manage('clear'))
  q('.statsRange').onclick = guard(() => {
    const current = library.find((b) => b.id === selected())
    if (!current) return
    const p = dialog(
      '按章清理',
      `
      <p class="rangeBook"></p>
      <label>起始章<input type="number" name="first" min="1" required/></label>
      <label>结束章<input type="number" name="last" min="1" required/></label>
      <label>仅清理上一版<input type="checkbox" name="older" checked/></label>
      <p class="rangeHint muted"></p>`,
      '检查占用',
    )
    p.get('.rangeBook').textContent = labels.get(current.id) + ' · 共 ' + current.count + ' 章'
    const first = p.get('[name=first]'),
      last = p.get('[name=last]'),
      older = p.get('[name=older]')
    first.max = last.max = current.count
    first.value = 1
    last.value = current.count
    older.onchange = () => {
      p.get('.rangeHint').textContent = older.checked
        ? '清理重配前的上一版，保留当前录音。下一步会先估算可释放空间。'
        : '清理所选章的当前和上一版录音。再次合成可能产生费用，下一步需确认。'
    }
    older.onchange()
    p.submit(async () => {
      if (first.valueAsNumber > last.valueAsNumber) throw new Error('起始章不能晚于结束章。')
      if (selected() !== current.id) throw new Error('书籍已切换，请重新选择。')
      p.close()
      await manage('range', {
        first: first.valueAsNumber,
        last: last.valueAsNumber,
        older: older.checked,
      })
    })
  })

  let scopeKey,
    scheduled,
    syncing = false,
    retry = false,
    lastAuto,
    reported = false
  async function syncCompression() {
    if (!ready?.() || playback.rendering || syncing || root.dataset.busy === 'true') {
      retry = true
      return
    }
    syncing = true
    retry = false
    const enabled = prefs?.compressAudio === true
    try {
      const state = await query('compressionSync', { enabled })
      if (!state) return
      retry = state.busy || !!state.deferred
      if (!state.busy) lastAuto = enabled
      if (state.failed && !reported)
        notify('部分 MP3 暂未通过校验，已保留原音。可在使用统计中重试。')
      reported = !!state.failed
      const current = state.changed.find(
        (item) => item.book === book() && item.chapter === chapter?.(),
      )
      if (current) await onManaged(current.book, current.chapter)
      if (state.changed.length && root.dataset.page === 'settings') await loadStorage(true)
    } catch {
      retry = true
    } finally {
      syncing = false
    }
  }
  function scheduleSync() {
    clearTimeout(scheduled)
    scheduled = setTimeout(syncCompression, 500)
  }
  function trackChapter(heartbeat) {
    if (!chapter || !ready?.()) return
    // A paused chapter holds the same WAV references as an actively playing one.
    const active =
      playback.playing && book() && chapter() ? { book: book(), chapter: chapter() } : {}
    const next = active.book ? active.book + '/' + active.chapter : ''
    if (next !== scopeKey) {
      scopeKey = next
      query('playbackChapter', active).catch(() => {
        scopeKey = undefined
      })
      scheduleSync()
    } else if (
      heartbeat &&
      (retry || lastAuto !== prefs.compressAudio || (prefs.compressAudio && !reported))
    )
      scheduleSync()
  }
  root.querySelector('[data-pref=compressAudio]')?.addEventListener('change', (event) => {
    if (!event.target.checked)
      query('cancelAutomaticCompression').catch(() => {
        retry = true
      })
    scheduleSync()
  })
  let previous,
    warned = false,
    open = false
  function track(heartbeat = false) {
    trackChapter(heartbeat)
    const settings = root.dataset.page === 'settings'
    if (settings && !open) refresh()
    open = settings
    const id = book()
    const reading =
      root.dataset.page === 'read' &&
      root.dataset.busy !== 'true' &&
      !playback.playing &&
      !playback.rendering &&
      !document.hidden &&
      document.hasFocus() &&
      !root.querySelector('dialog[open]')
    const kind = id && (playback.listening ? 'listen' : reading ? 'read' : null)
    const state = kind ? kind + id : null
    if (previous === state && !(heartbeat && state)) return
    previous = state
    query('activity', kind ? { book: id, kind } : {}).catch(() => {
      if (!warned) notify('使用统计暂时无法保存，阅读与收听可继续。')
      warned = true
    })
  }
  const sync = () => track()
  new MutationObserver(sync).observe(root, {
    attributes: true,
    attributeFilter: ['data-page', 'data-busy'],
  })
  new MutationObserver(sync).observe(root, {
    attributes: true,
    subtree: true,
    attributeFilter: ['open'],
  })
  window.addEventListener('focus', sync)
  window.addEventListener('blur', sync)
  window.addEventListener('tingmo-playback', sync)
  document.addEventListener('visibilitychange', sync)
  setInterval(() => track(true), 5000)
  async function selectBooks(entries) {
    const ids = new Set(entries.map((b) => b.id))
    if (!ids.size) return
    await refresh()
    if (root.dataset.page !== 'settings') return
    const targets = library.filter((b) => ids.has(b.id))
    if (targets.length !== ids.size) throw Error('书架已更新，请重新选择。')
    displayBooks(targets.length === 1 ? targets[0].id : null)
    await selector.onchange()
    panel.scrollIntoView({ block: 'center' })
    if (targets.length === 1) {
      selector.focus({ preventScroll: true })
      return
    }
    const picker = dialog(
      '管理所选 ' + targets.length + ' 本书的录音',
      '<p class="batchTargets"></p><label>处理范围<select name="mode"><option value="older">仅清理上一版</option><option value="clear">清空当前和上一版录音</option><option value="compress">转为 MP3</option></select></label><p class="muted">清理前会逐书核对并确认，取消后不再处理后面的书。重新合成可能产生费用。原文和台本保留。</p>',
      '继续',
    )
    picker.get('.batchTargets').textContent = targets.map((b) => labels.get(b.id)).join('、')
    picker.submit(async ({ mode }) => {
      if (!(await canManage())) return false
      if (mode === 'compress') {
        const plan = await query('compressionPlan')
        plan.chapters = plan.chapters.filter((c) => ids.has(c.book))
        if (!plan.chapters.length) throw Error('所选书籍暂无已配齐且含 WAV 的章节。')
        picker.close()
        chooseCompression(
          { ...plan, labels, preselected: true },
          null,
          size,
          guard((selection) => manage('compress', selection)),
        )
        return
      }
      if (playback.playing || playback.rendering) throw Error('请先结束收听和制作。')
      let changed = 0,
        saved = 0,
        done = 0
      for (const b of targets) {
        const older = mode === 'older'
        picker.get('.batchTargets').textContent =
          '第 ' + (done + 1) + ' / ' + targets.length + ' 本 · ' + labels.get(b.id)
        const result = await query('maintain', {
          book: b.id,
          mode: older ? 'range' : 'clear',
          ...(older ? { first: 1, last: b.count, older: true } : {}),
        })
        changed += result.changed || 0
        saved += result.saved || 0
        if (result.changed) await onManaged(b.id)
        if (result.cancelled) break
        done++
      }
      await loadStorage(true)
      q('.statsResult').textContent =
        '已核对 ' +
        done +
        ' / ' +
        targets.length +
        ' 本 · 清理 ' +
        changed +
        ' 句 · 释放 ' +
        size(saved)
      q('.statsResult').hidden = false
    })
  }
  return { selectBooks }
}
