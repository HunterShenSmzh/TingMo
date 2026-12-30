import { panel, textButton } from './dialog.mjs'

const call = (name, p) => window.tingmo.call(name, p)
export function listeningPoint(cues, offset) {
  const item = cues.find((c) => c.end > offset) || cues.at(-1)
  return item && { id: item.id, offset: item.start, ms: 0, version: item.current || null }
}
export function chapterAudio(chapter) {
  const duration = chapter.durationMs
  const totalSeconds = Math.round(duration / 1000)
  const h = Math.floor(totalSeconds / 3600)
  const m = String(Math.floor(totalSeconds / 60) % 60).padStart(2, '0')
  const s = String(totalSeconds % 60).padStart(2, '0')
  if (!duration) return chapter.unknown ? '时长待补' : ''
  return (chapter.unknown ? '已知 ' : '') + (h ? h + ':' : '') + m + ':' + s
}
export function overviewFilter(chapters, query, scope) {
  const word = query.trim().toLocaleLowerCase()
  return chapters.filter((c) => {
    if (scope === 'ready' && (!c.total || c.total !== c.recorded)) return false
    if (scope === 'pending' && c.total && c.total === c.recorded) return false
    if (scope === 'script' && !c.total) return false
    return !word || String(c.number) === word || c.title.toLocaleLowerCase().includes(word)
  })
}
const amount = (value) => value.toLocaleString('zh-CN')
function capacity(bytes) {
  return bytes < 1024
    ? bytes + ' B'
    : bytes < 1024 ** 2
      ? Math.ceil(bytes / 1024) + ' KiB'
      : (bytes / 1024 ** 2).toFixed(1) + ' MiB'
}

export function mountBookOverview(editor, book, actions, allowed) {
  const { guard, openAt, openExport, openStorage } = actions
  const container = document.createElement('section')
  container.className = 'shelfOverview'
  container.innerHTML =
    '<div class="overviewTotals"><strong></strong><small class="overviewBytes"></small><small class="overviewCost"></small></div><div class="editionActions overviewActions"></div>'
  const find = (selector) => container.querySelector(selector)
  const buttons = find('.overviewActions')
  const output = find('strong')
  output.textContent = book.format + '　' + book.count + ' 章'
  const navigate = (fn) =>
    guard(async () => {
      if (!allowed()) return
      editor.close()
      await fn()
    })
  let summary
  const browse = textButton(
    '目录与读听进度',
    guard(() => {
      if (!allowed() || !summary) return
      openOverview(book, summary, actions, editor.close)
    }),
  )
  browse.className = 'showBookOverview'
  browse.disabled = true
  if (openAt) buttons.append(browse)
  if (openExport)
    buttons.append(
      textButton(
        '按章导出',
        navigate(() => openExport(book)),
      ),
    )
  if (openStorage)
    buttons.append(
      textButton(
        '缓存管理',
        navigate(() => openStorage(book)),
      ),
    )
  editor.get('.panelBody').prepend(container)
  editor.el.classList.add('shelfDetails')
  const pinned = editor.get('[name=pinned]')
  pinned.addEventListener('change', () =>
    pinned.classList.toggle('activePin', pinned.value === '1'),
  )
  pinned.classList.toggle('activePin', pinned.value === '1')
  call('bookOverview', { book: book.id })
    .then((result) => {
      if (!editor.el.open) return
      summary = result
      const duration = chapterAudio(result)
      output.textContent = [
        book.format,
        amount(result.chars) + ' 字',
        book.count + ' 章',
        '已配齐 ' + result.ready + ' 章',
        duration,
        result.mobileSoloChapters &&
          result.mobileSoloChapters + ' 章含手机单音色录音，原引擎未核验',
      ]
        .filter(Boolean)
        .join(' · ')
      output.title = '时长按当前有效录音计算，不含额外停顿。'
      browse.disabled = false
    })
    .catch((e) => {
      if (editor.el.open) editor.error(e.message)
    })
  const storage = find('.overviewBytes'),
    cost = find('.overviewCost')
  storage.textContent = '正在读取录音占用…'
  cost.textContent = '核对本机用量…'
  call('usageStats', { action: 'storage', book: book.id })
    .then((stats) => {
      storage.textContent =
        '录音 ' +
        capacity(stats.recordingBytes) +
        (stats.copyBytes ? ' · MP3 副本 ' + capacity(stats.copyBytes) : '')
    })
    .catch(() => {
      storage.textContent = '录音占用暂不可用'
    })
  call('services', { op: 'usage', book: book.id })
    .then(({ totals }) => {
      cost.textContent =
        '本书预估 ¥' + totals.spend.toLocaleString('zh-CN', { maximumFractionDigits: 6 })
      cost.title = '来自本机用量记录，实际收费以服务商账单为准。'
    })
    .catch(() => {
      cost.textContent = '本书预估用量暂不可用'
    })
}

export function openOverview(
  book,
  data,
  { guard, openAt, openExport, openQueue },
  closeEditor = () => {},
) {
  const d = panel(
    book.title,
    '<div class="overviewPlaces"><section><small></small><div></div></section><section><small></small><div></div></section></div>' +
      '<div class="overviewSections" role="group" aria-label="读听进度"><button type="button" data-overview="chapters">目录</button><button type="button" data-overview="history">收听记录</button><button type="button" data-overview="flags">随听标错</button></div>' +
      '<div class="overviewQuery"><input type="search" aria-label="查找章名或序号" maxlength="120" placeholder="查找章名或序号"><select aria-label="制作状态"><option value="all">全部章节</option><option value="script">有台本</option><option value="pending">未配齐</option><option value="ready">已配齐</option></select><button type="button">定位当前章</button></div>' +
      '<div class="overviewRows"></div><div class="overviewPages"><button type="button">上一组</button><small role="status"></small><button type="button">下一组</button></div>',
    '',
  )
  d.el.classList.add('bookOverview')
  const q = d.get,
    results = q('.overviewRows'),
    query = q('.overviewQuery'),
    search = q('input'),
    filter = q('select'),
    pages = q('.overviewPages')
  const places = q('.overviewPlaces').children
  const pageSize = 50
  let generation = 0
  function leave(fn) {
    return guard(async () => {
      if (!d.el.open) return
      d.close()
      closeEditor()
      return fn()
    })
  }
  function visit(chapter, mode, point) {
    return leave(() => openAt(book, chapter, mode, point))
  }
  const heard = book.listening
  places[0].firstChild.textContent =
    '读至第 ' + book.chapter + ' 章 · ' + Math.round(book.progress * 100) + '%'
  places[1].firstChild.textContent = heard
    ? '听至第 ' + heard.chapter + ' 章 · 第 ' + heard.id + ' 句'
    : '暂无收听进度'
  const startHere = textButton(
    '从阅读处听',
    guard(async () => {
      const source = await call('open', {
        book: book.id,
        chapter: book.chapter,
        mode: 'peek',
        compact: true,
        readOnly: true,
      })
      const point = listeningPoint(source.cues, book.offset)
      if (!point) throw Error('当前章节暂无可听内容。')
      await visit(book.chapter, 'listen', point)()
    }),
  )
  places[0].lastChild.append(
    textButton('继续阅读', visit(book.chapter, 'read', { offset: book.offset })),
    startHere,
  )
  if (heard)
    places[1].lastChild.append(
      textButton('继续收听', visit(undefined, 'listen')),
      textButton('从收听处读', visit(heard.chapter, 'read', { fromListening: heard })),
    )
  else places[1].lastChild.append(textButton('开始听书', visit(undefined, 'listen')))
  function render(list, build, page = 0) {
    const max = Math.max(0, Math.ceil(list.length / pageSize) - 1)
    page = Math.max(0, Math.min(max, page))
    const start = page * pageSize
    const rows = list.slice(start, start + pageSize).map(build)
    results.replaceChildren(...rows)
    if (!rows.length) results.textContent = '暂时没有匹配的内容。'
    results.scrollTop = 0
    pages.hidden = max === 0
    pages.querySelector('small').textContent =
      '第 ' + (page + 1) + ' / ' + (max + 1) + ' 组 · 共 ' + list.length + ' 项'
    pages.firstChild.disabled = page === 0
    pages.lastChild.disabled = page === max
    pages.firstChild.onclick = () => render(list, build, page - 1)
    pages.lastChild.onclick = () => render(list, build, page + 1)
  }
  function chapterRow(c) {
    const row = document.createElement('article')
    const part = c.number,
      ready = c.recorded > 0 && c.recorded === c.total
    const open = textButton('', visit(part, 'read', { offset: 0 }))
    const label = document.createElement('strong'),
      summary = document.createElement('small')
    label.textContent = part + '　' + c.title
    summary.textContent = [
      amount(c.chars) + ' 字',
      c.total ? '录音 ' + c.recorded + ' / ' + c.total : '未建台本',
      chapterAudio(c),
      c.mobileSolo && '手机单音色 · 原引擎未核验',
    ]
      .filter(Boolean)
      .join(' · ')
    open.append(label, summary)
    open.title = '阅读本章原文'
    if (part === book.chapter) row.setAttribute('aria-current', 'location')
    row.append(open)
    row.append(textButton(c.total ? '修订' : '制作', visit(part, 'studio')))
    if (ready) {
      row.append(textButton('播放', visit(part, 'listen', { id: 1, ms: 0 })))
      if (openExport)
        row.append(
          textButton(
            '导出',
            leave(() => openExport(book, part)),
          ),
        )
    }
    return row
  }
  function chapters(current = false) {
    if (current) {
      search.value = ''
      filter.value = 'all'
    }
    const list = overviewFilter(data.chapters, search.value, filter.value)
    render(list, chapterRow, current ? Math.floor((book.chapter - 1) / pageSize) : 0)
    if (current) results.querySelector('[aria-current]')?.scrollIntoView({ block: 'nearest' })
  }
  search.oninput = filter.onchange = () => chapters()
  q('.overviewQuery button').onclick = () => chapters(true)
  const tabs = [...q('.overviewSections').children]
  if (openQueue) {
    const queue = textButton(
      '播放队列',
      guard(async () => {
        queue.disabled = true
        try {
          await openQueue(
            { book, chapters: data.chapters, chapter: heard?.chapter ?? book.chapter },
            (chapter) => visit(chapter, 'listen', { id: 1, ms: 0 })(),
            () => d.el.open,
          )
        } finally {
          queue.disabled = false
        }
      }),
    )
    queue.className = 'overviewQueue'
    q('.overviewSections').append(queue)
  }
  for (const button of tabs)
    button.onclick = guard(async () => {
      const ticket = ++generation,
        key = button.dataset.overview
      for (const item of tabs) item.setAttribute('aria-pressed', button === item)
      query.hidden = key !== 'chapters'
      if (key === 'chapters') return chapters(true)
      pages.hidden = true
      results.textContent = '正在读取…'
      const flags = key === 'flags'
      const { points } = await call('usageStats', {
        action: 'listeningPoints',
        book: book.id,
        flags,
      })
      if (ticket !== generation || !d.el.open) return
      render(points, (point) => {
        const line = textButton('', visit(point.chapter, flags ? 'studio' : 'listen', point))
        const detail = document.createElement('small'),
          text = document.createElement('span')
        detail.textContent =
          '第 ' +
          point.chapter +
          ' 章 · 第 ' +
          point.id +
          ' 句 · ' +
          (flags ? '前往修订' : '继续收听')
        text.textContent =
          point.text + (point.note && point.note !== point.text ? ' · ' + point.note : '')
        line.append(detail, text)
        line.title = new Date(point.updated).toLocaleString()
        return line
      })
    })
  tabs[0].click()
}
