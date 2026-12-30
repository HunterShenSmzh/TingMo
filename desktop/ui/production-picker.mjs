import { panel } from './dialog.mjs'
import { intervals, chapterNumbers } from './batch-plan.mjs'
import { chapterRanges } from './casting.mjs'

export const formatChapters = (numbers) =>
  intervals(numbers)
    .map(([a, b]) => (a === b ? String(a) : a + '-' + b))
    .join('，')

export const chapterDone = (chapter) => chapter.total > 0 && chapter.recorded === chapter.total
export function scriptScope(task) {
  if (!task.scriptOnly || task.trial || Object.keys(task.failed || {}).length) return null
  const numbers = chapterNumbers(task).sort((a, b) => a - b)
  return numbers.length
    ? {
        book: task.book,
        range: formatChapters(numbers),
        count: numbers.length,
        last: numbers.at(-1),
      }
    : null
}
export function selectedSummary(numbers, status, compact = false) {
  const count = numbers.length
  if (!count) return '没有选中章节，请调整范围。'
  let split = 0,
    ready = 0
  for (const number of numbers) {
    const chapter = status?.[number - 1]
    if (chapter?.total) split++
    if (chapterDone(chapter || {})) ready++
  }
  if (compact) {
    const scope =
      count === 1
        ? '第 ' + numbers[0] + ' 章'
        : numbers.at(-1) - numbers[0] + 1 === count
          ? '第 ' + numbers[0] + '–' + numbers.at(-1) + ' 章'
          : '已选 ' + count + ' 章'
    return scope + (ready ? ' · 已配齐 ' + ready + ' 章' : '') + ' · 保留已有录音'
  }
  return (
    '已选 ' +
    count +
    ' 章' +
    (status
      ? ' · 已分句 ' + split + ' 章 · 已配齐 ' + ready + ' 章 · 待配 ' + (count - ready) + ' 章'
      : '')
  )
}

export function chooseChapters(chapters, numbers, done, status, current) {
  const selected = new Set(numbers)
  const p = panel(
    '选择章节',
    `
   <div class="lineup">
    <input class="chapterLookup" type="search" aria-label="查找章节" placeholder="章号或标题">
    <button class="remaining" type="button">从本章起</button>
    <button class="byRange" type="button" aria-expanded="false">输入范围</button>
   </div>
   <div class="lineup chooseByNumber" hidden>
    <input class="chapterIntervals" placeholder="输入章号，如 1，3-8，15" aria-label="按章号或范围选择" maxlength="180000">
    <button class="applyNumbers" type="button">选中这些章</button>
   </div>
   <div class="lineup chooseTools">
    <button class="selectFound" type="button">全选</button>
    <button class="omitFound" type="button">移出匹配</button>
    <button class="onlyMissing" type="button">只选未配齐</button>
    <button class="clearChosen" type="button">清空</button>
    <span class="muted chosenCount" role="status"></span>
   </div>
   <div class="chosenRows"></div>
   <div class="lineup"><button type="button" class="pageBack">上一页</button><span class="chosenPage"></span><button type="button" class="pageNext">下一页</button></div>
 `,
    '选好了',
  )
  const get = p.get
  const entry = get('.chapterIntervals')
  let page = 0,
    found = chapters
  const size = 48
  const count = () => {
    get('.chosenCount').textContent = '已选 ' + selected.size + ' / ' + chapters.length + ' 章'
    const pending = !!entry.value.trim()
    get('.submit').disabled = !selected.size && !pending
    get('.submit').textContent = pending ? '采用输入范围' : '选好了'
  }
  function draw() {
    const query = get('.chapterLookup').value.trim().toLowerCase()
    found = chapters.filter(
      (c) => String(c.number).includes(query) || c.title.toLowerCase().includes(query),
    )
    const pages = Math.max(1, Math.ceil(found.length / size))
    get('.pageBack').parentElement.hidden = pages < 2
    get('.selectFound').textContent = query ? '全选匹配' : '全选'
    get('.omitFound').hidden = !query
    page = Math.min(pages - 1, Math.max(0, page))
    get('.pageBack').disabled = page === 0
    get('.pageNext').disabled = page === pages - 1
    get('.chosenPage').textContent = page + 1 + ' / ' + pages
    const list = get('.chosenRows')
    list.replaceChildren()
    for (const c of found.slice(page * size, (page + 1) * size)) {
      const row = document.createElement('label')
      const box = document.createElement('input')
      box.type = 'checkbox'
      box.value = c.number
      box.checked = selected.has(c.number)
      box.onchange = () => {
        if (entry.value.trim()) showNumbers(false)
        if (box.checked) selected.add(c.number)
        else selected.delete(c.number)
        count()
      }
      const info = status?.[c.number - 1]
      const words = document.createElement('span')
      words.textContent = c.number + ' · ' + c.title + (c.extraReason ? ' · ' + c.extraReason : '')
      row.append(box, words)
      if (info) {
        const summary = document.createElement('small')
        summary.textContent = chapterDone(info)
          ? '已配齐'
          : info.total
            ? '已录 ' + info.recorded + ' / ' + info.total
            : '待分句'
        row.append(summary)
      }
      list.append(row)
    }
    if (!found.length) list.textContent = '没有匹配的章节。'
    count()
  }
  const showNumbers = (show) => {
    get('.chooseByNumber').hidden = !show
    get('.byRange').setAttribute('aria-expanded', String(show))
    if (show) entry.focus()
    else {
      entry.value = ''
      p.error('')
      count()
    }
  }
  get('.byRange').onclick = () => showNumbers(get('.chooseByNumber').hidden)
  entry.oninput = count
  const applyNumbers = (raw) => {
    const ranges = chapterRanges(raw, chapters.length)
    if (!ranges.length) throw Error('请填写章号或范围。')
    selected.clear()
    for (const [a, b] of ranges) for (let i = a; i <= b; i++) selected.add(i)
    showNumbers(false)
    get('.chapterLookup').value = ''
    page = 0
    p.error('')
    draw()
  }
  get('.remaining').onclick = () => applyNumbers(current + '-' + chapters.length)
  get('.applyNumbers').onclick = () => {
    try {
      applyNumbers(entry.value)
    } catch (e) {
      p.error(e.message)
      entry.focus()
    }
  }
  entry.onkeydown = (e) => {
    if (e.key === 'Enter' && !e.isComposing) {
      e.preventDefault()
      get('.applyNumbers').click()
    }
  }
  get('.chapterLookup').oninput = () => {
    page = 0
    draw()
  }
  get('.selectFound').onclick = () => {
    showNumbers(false)
    for (const c of found) selected.add(c.number)
    draw()
  }
  get('.omitFound').onclick = () => {
    showNumbers(false)
    for (const c of found) selected.delete(c.number)
    draw()
  }
  get('.onlyMissing').hidden = !status
  get('.onlyMissing').onclick = () => {
    showNumbers(false)
    for (const c of found) {
      if (chapterDone(status[c.number - 1])) selected.delete(c.number)
      else selected.add(c.number)
    }
    draw()
  }
  get('.clearChosen').onclick = () => {
    showNumbers(false)
    selected.clear()
    draw()
  }
  get('.pageBack').onclick = () => {
    page--
    draw()
  }
  get('.pageNext').onclick = () => {
    page++
    draw()
  }
  p.submit(() => {
    if (entry.value.trim()) applyNumbers(entry.value)
    if (!selected.size) return false
    done(formatChapters(chapters.map((c) => c.number).filter((n) => selected.has(n))))
  })
  draw()
}
