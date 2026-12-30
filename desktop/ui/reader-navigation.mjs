import { panel, textButton } from './dialog.mjs'
import { extraReason } from './player-scope.mjs'

export function adjacentVolumes(book, books) {
  const result = {}
  if (!book.series) return result
  for (const b of books) {
    if (b.hidden || b.series !== book.series || book.id === b.id || book.volume === b.volume)
      continue
    const direction = b.volume < book.volume ? -1 : 1
    if (!result[direction] || direction * (b.volume - result[direction].volume) < 0)
      result[direction] = b
  }
  return result
}
// New catalogues carry UTF-16 lengths, matching original reading anchors.
// SQLite length(text) from older summary-only bridges counts code points.
export function progressPoint(body, offset, utf16 = false) {
  let end = Math.max(0, Math.min(offset, body.length))
  if (end && /[\uDC00-\uDFFF]/.test(body[end] || '')) end--
  if (utf16) return end
  let point = 0
  for (let i = 0; i < end; point++) i += body.codePointAt(i) > 0xffff ? 2 : 1
  return point
}
export function progressOffset(body, point, utf16 = false) {
  if (utf16) return progressPoint(body, point, true)
  let offset = 0
  for (let i = 0; i < point && offset < body.length; i++)
    offset += body.codePointAt(offset) > 0xffff ? 2 : 1
  return offset
}
export function readingIndex(chapters, count, utf16 = false) {
  if (!Array.isArray(chapters) || !count || chapters.length !== count) return
  const ends = [0]
  for (const row of chapters) {
    const number = row.number,
      chars = utf16 ? row.units : row.chars
    if (number !== ends.length || !Number.isSafeInteger(chars) || chars < 0) return
    ends.push(ends.at(-1) + chars)
  }
  const total = ends[count]
  if (!total || !Number.isSafeInteger(total)) return
  return {
    total,
    utf16,
    chars(chapter) {
      return ends[chapter] - ends[chapter - 1]
    },
    percent(chapter, point) {
      return (Math.min(ends[chapter], ends[chapter - 1] + Math.max(0, point)) * 100) / total
    },
    target(percent) {
      if (!Number.isFinite(percent) || percent < 0 || percent > 100) return
      const point = Math.round((total * percent) / 100)
      let lo = 1,
        hi = count
      while (lo < hi) {
        const mid = Math.floor((lo + hi) / 2)
        if (ends[mid] > point) hi = mid
        else lo = mid + 1
      }
      return { chapter: lo, point: point - ends[lo - 1] }
    },
  }
}
// Share one read-only summary between the page footer and position picker.
// An abandoned book must never replace the currently displayed totals.
export function readingMetrics(call) {
  let cache
  return (section) => {
    const id = section.book.id
    const count = section.chapters.length
    if (section.chapters[0]?.units != null) {
      if (cache?.chapters === section.chapters) return cache.result
      const index = readingIndex(section.chapters, count, true)
      if (index) {
        cache = { chapters: section.chapters, result: Promise.resolve(index) }
        return cache.result
      }
    }
    if (cache?.id === id && cache.count === count) return cache.result
    const item = { id, count }
    cache = item
    item.result = call('bookOverview', { book: id })
      .then((overview) => readingIndex(overview?.chapters, count))
      .catch(() => undefined)
      .then((value) => {
        if (!value && cache === item) cache = undefined
        return value
      })
    return item.result
  }
}
export function summary(chapters) {
  const groups = new Map()
  for (const chapter of chapters) {
    const reason = extraReason(chapter)
    if (!reason) continue
    if (!groups.has(reason)) groups.set(reason, [])
    groups.get(reason).push(chapter)
  }
  return groups
}

export function readHistory() {
  let book
  const positions = []
  function reset(id) {
    if (book === id) return
    positions.length = 0
    book = id
  }
  function remember({ book, chapter, offset }) {
    reset(book.id)
    const last = positions.at(-1)
    if (last?.chapter === chapter && last.offset === offset) return
    if (positions.length === 30) positions.shift()
    positions.push({ chapter, offset })
  }
  return {
    reset,
    remember,
    latest: () => positions.at(-1),
    done: (position) => {
      if (positions.at(-1) === position) positions.pop()
    },
  }
}
export function readingTime(stats) {
  const total = Number.isFinite(stats.readMs)
  const ms = total ? stats.readMs : (stats.days || []).reduce((sum, day) => sum + day.read, 0)
  const minutes = Math.floor(ms / 60000)
  return (
    (total ? '本书累计阅读 ' : '本书近七日阅读 ') +
    (minutes >= 60 ? Math.floor(minutes / 60) + ' 小时 ' : '') +
    (minutes >= 1 ? (minutes % 60) + ' 分钟' : Math.floor(ms / 1000) + ' 秒')
  )
}

export function navigationTools({
  prefs,
  savePrefs,
  guard,
  readAt,
  section,
  neighbors,
  notify,
  metrics,
}) {
  const q = (selector) => document.querySelector(selector)
  const bar = document.createElement('div')
  bar.className = 'tocExtras'
  bar.hidden = true
  q('.nav .entries').before(bar)
  const old = q('.pages span')
  const progress = textButton('', guard(jump))
  progress.title = '按章节或全书进度跳转'
  progress.className = 'readJump'
  progress.setAttribute('aria-label', '跳转阅读位置')
  old.replaceWith(progress)
  progress.append(old)
  const history = readHistory()
  const back = textButton(
    '↩',
    guard(async () => {
      const current = section(),
        position = history.latest()
      if (!current || !position) return
      if (await readAt(current.book, position.chapter, position.offset)) {
        history.done(position)
        repaint()
      }
    }),
  )
  back.className = 'readBack'
  back.setAttribute('aria-label', '返回跳转前的阅读位置')
  back.hidden = true
  q('.navToggle').after(back)
  function repaint() {
    const previous = history.latest()
    back.hidden = !previous
    if (previous)
      back.title = '返回第 ' + previous.chapter + ' 章 · 第 ' + (previous.offset + 1) + ' 字'
  }
  function recordJump() {
    if (!section()) return
    history.remember(section())
    repaint()
  }
  function begin(id) {
    history.reset(id)
    repaint()
  }
  let reversed = false
  function catalog(data, tab, query, list, redraw) {
    bar.hidden = true
    bar.replaceChildren()
    if (tab === 'marks' && list.length) {
      const save = textButton(
        '导出本书书签 · TXT',
        guard(async () => {
          const result = await window.tingmo.call('saveReaderNotes', { book: data.book.id })
          if (result) notify('已导出 ' + result.count + ' 条书签和笔记。')
        }),
      )
      save.className = 'saveReaderNotes'
      bar.append(save)
      bar.hidden = false
    }
    if (tab !== 'toc') return list
    const here = textButton('定位当前章', () => {
      q('.findChapter').value = ''
      redraw()
    })
    here.className = 'tocHere'
    here.title = '清除目录筛选并定位到正在阅读的章节'
    bar.append(here)
    const grouped = summary(list)
    const length = [...grouped.values()].reduce((n, entries) => n + entries.length, 0)
    if (length && !query) {
      const toggle = textButton(
        (prefs.collapseExtras ? '展开' : '收起') + '非正文 · ' + length,
        guard(async () => {
          prefs.collapseExtras = !prefs.collapseExtras
          await savePrefs()
          redraw()
        }),
      )
      toggle.className = 'collapseExtras'
      toggle.title = '仅影响目录显示。搜索、阅读与自动播放范围独立。'
      toggle.setAttribute('aria-expanded', !prefs.collapseExtras)
      const reasons = textButton('详情', () => showExtras(grouped))
      reasons.className = 'extraDetails'
      reasons.title = '查看被归为非正文的章节和原因'
      bar.append(toggle, reasons)
    }
    const reverse = textButton(reversed ? '正序' : '倒序', () => {
      reversed = !reversed
      redraw()
    })
    reverse.setAttribute('aria-label', reversed ? '目录切换正序' : '目录切换倒序')
    reverse.title = reversed ? '按章节顺序显示' : '从最后一章开始显示'
    bar.append(reverse)
    bar.hidden = false
    const filtered =
      prefs.collapseExtras && !query
        ? list.filter((ch) => !extraReason(ch) || ch.number === data.chapter)
        : list
    return reversed ? [...filtered].reverse() : filtered
  }
  function showExtras(grouped) {
    const p = panel(
      '非正文汇总',
      '<p class="muted">仅收起目录中的非正文。当前章节及搜索结果始终可见。制作和自动连播的跳过范围请在播放设置中调整。</p><div class="extraList"></div>',
      '完成',
    )
    for (const [reason, chapters] of grouped) {
      const info = document.createElement('details')
      const header = document.createElement('summary')
      header.textContent = reason + ' · ' + chapters.length + ' 章'
      info.append(header)
      let next = 0
      const more = textButton('显示更多', draw)
      function draw() {
        more.remove()
        for (const chapter of chapters.slice(next, next + 50)) {
          const label = document.createElement('p')
          label.textContent = '第 ' + chapter.number + ' 章 · ' + chapter.title
          info.append(label)
        }
        next += 50
        if (next < chapters.length) info.append(more)
      }
      draw()
      p.get('.extraList').append(info)
    }
    p.submit(() => true)
  }

  async function jump() {
    const s = section()
    if (!s || !readAt) return
    const volumes = s.book.series ? await neighbors(s.book) : {}
    if (s !== section()) return
    const p = panel(
      '跳转阅读位置',
      '<p class="muted jumpBook"></p><p class="muted jumpTime" role="status"></p><label>章节序号<input type="number" name="chapter" min="1" required></label>' +
        '<label>全书进度 (%)<input type="number" name="percent" min="0" max="100" step="any" disabled required></label>' +
        '<input type="range" name="progress" min="0" max="100" step="0.01" disabled aria-label="拖动全书进度">' +
        '<p class="jumpTarget"></p><div class="editionActions jumpVolumes"></div>',
      '跳转',
    )
    p.el.classList.add('readerJump')
    const chapter = p.get('[name=chapter]'),
      percent = p.get('[name=percent]'),
      slider = p.get('[name=progress]')
    const count = s.chapters.length
    p.get('.jumpBook').textContent = '《' + s.book.title + '》 · 共 ' + count + ' 章'
    window.tingmo.call('usageStats', { action: 'summary', book: s.book.id }).then(
      (stats) => {
        if (p.el.open) p.get('.jumpTime').textContent = readingTime(stats)
      },
      () => {
        if (p.el.open) p.get('.jumpTime').textContent = '暂时无法读取本书阅读时长。'
      },
    )
    chapter.max = count
    chapter.value = s.chapter
    let point = progressPoint(s.body, s.offset)
    let index
    function label(value) {
      const row = s.chapters[chapter.valueAsNumber - 1]
      if (!row) {
        p.get('.jumpTarget').textContent = '请输入 1 至 ' + count + ' 的章节序号。'
        return
      }
      if (index) {
        const pct = value ?? index.percent(chapter.valueAsNumber, point)
        slider.value = pct
        if (value === undefined) percent.value = pct.toFixed(2)
      }
      const anchor =
        index && point >= index.chars(chapter.valueAsNumber) ? '章末' : '第 ' + (point + 1) + ' 字'
      p.get('.jumpTarget').textContent =
        row.title + ' · ' + anchor + (extraReason(row) ? ' · ' + extraReason(row) : '')
    }
    chapter.oninput = () => {
      point = 0
      label()
    }
    percent.oninput = () => {
      const target = index?.target(percent.valueAsNumber)
      if (!target) {
        p.get('.jumpTarget').textContent = '请输入 0 至 100 之间的百分比。'
        return
      }
      chapter.value = target.chapter
      point = target.point
      label(percent.valueAsNumber)
    }
    slider.oninput = () => {
      percent.value = slider.value
      percent.oninput()
    }
    metrics(s).then((summary) => {
      if (!p.el.open || s !== section()) return
      index = summary
      if (index?.utf16 && point && chapter.valueAsNumber === s.chapter)
        point = progressPoint(s.body, s.offset, true)
      if (!index) {
        p.get('.jumpBook').textContent += ' · 暂无字数，可按章节跳转'
        return
      }
      p.get('.jumpBook').textContent += ' · ' + index.total.toLocaleString('zh-CN') + ' 字'
      percent.disabled = slider.disabled = false
      label()
    })
    for (const dir of [-1, 1]) {
      const book = volumes[dir]
      if (!book) continue
      const b = textButton(
        (dir < 0 ? '上一卷' : '下一卷') + ' · ' + book.title,
        guard(() => {
          p.close()
          return readAt(book, dir < 0 ? book.count : 1, dir < 0 ? -1 : 0)
        }),
      )
      b.className = dir < 0 ? 'prevVolume' : 'nextVolume'
      p.get('.jumpVolumes').append(b)
    }
    label()
    p.submit(async () => {
      const target = chapter.valueAsNumber
      if (!Number.isSafeInteger(target) || target < 1 || target > count)
        throw Error('请填写有效的章节序号。')
      const body =
        !point || target === s.chapter
          ? s.body
          : (
              await window.tingmo.call('open', {
                book: s.book.id,
                chapter: target,
                mode: 'peek',
                readOnly: true,
                compact: true,
              })
            ).body
      if (s !== section()) return false
      recordJump()
      return readAt(s.book, target, progressOffset(body, point, index?.utf16))
    })
  }
  return { catalog, recordJump, begin }
}
