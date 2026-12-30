import { chapterNumbers, intervals, persistable } from './batch-plan.mjs'
import { panel, textButton } from './dialog.mjs'

// The completed prefix is immutable. Failed earlier chapters stay recorded
// separately for retry, even if the rest is reordered.
export function remaining(task) {
  const order = chapterNumbers(task)
  return order.slice(Math.max(0, order.indexOf(task.chapter)))
}

export function reviseOrder(task, numbers) {
  const order = chapterNumbers(task)
  const index = order.indexOf(task.chapter)
  const allowed = new Set(order.slice(index))
  if (
    index < 0 ||
    !numbers.length ||
    new Set(numbers).size !== numbers.length ||
    numbers.some((n) => !allowed.has(n))
  )
    throw Error('请保留至少一个有效的待制作章节。')
  const result = persistable(task)
  if (result.analyzedLines?.length) {
    result.chapterWork ??= {}
    result.chapterWork[task.chapter] = result.analyzedLines
    delete result.analyzedLines
  }
  const next = order.slice(0, index).concat(numbers)
  const kept = new Set(next)
  for (const map of [result.failed, result.chapterWork]) {
    for (const id of Object.keys(map || {})) if (!kept.has(Number(id))) delete map[id]
  }
  if (!kept.has(result.analyzed)) delete result.analyzed
  Object.assign(result, {
    first: Math.min(...next),
    last: Math.max(...next),
    ranges: intervals(next),
    skipped: [],
    chapter: numbers[0],
  })
  return result
}

export async function orderPanel(task, call, save) {
  const order = remaining(task)
  const { chapters } = await call('open', {
    book: task.book,
    chapter: order[0],
    mode: 'peek',
    readOnly: true,
  })
  const label = (n) =>
    chapters.find((c) => c.number === n)?.title || chapters[n - 1]?.title || '第 ' + n + ' 章'
  const names = new Map(order.map((n) => [n, chapters[n - 1]?.title || label(n)]))
  const p = panel(
    '调整待制作章节',
    `
    <p class="muted">只调整未完成部分。已保存的台本、录音和费用记录会保留。</p>
    <input class="orderFind" type="search" placeholder="搜索标题或章号" aria-label="搜索待制作章节">
    <section class="orderRows"></section>
    <div class="lineup"><button class="orderPrev" type="button">上一页</button><span class="orderPage muted"></span><button class="orderNext" type="button">下一页</button></div>
  `,
    '保存顺序',
  )
  let page = 0
  const size = 20
  const draw = () => {
    const keyword = p.get('.orderFind').value.trim().toLowerCase()
    const rows = order
      .map((n, i) => ({ n, i }))
      .filter(
        ({ n }) => String(n).includes(keyword) || names.get(n).toLowerCase().includes(keyword),
      )
    const pages = Math.max(1, Math.ceil(rows.length / size))
    page = Math.min(Math.max(0, page), pages - 1)
    p.get('.orderPage').textContent = page + 1 + ' / ' + pages + ' · 剩余 ' + order.length + ' 章'
    p.get('.orderPrev').disabled = !page
    p.get('.orderNext').disabled = page + 1 >= pages
    const list = p.get('.orderRows')
    list.replaceChildren()
    if (!rows.length) list.textContent = '未找到匹配章节。'
    for (const { n, i } of rows.slice(page * size, (page + 1) * size)) {
      const row = document.createElement('div'),
        title = document.createElement('span')
      title.textContent = i + 1 + ' · ' + names.get(n)
      row.append(title)
      const move = (to) => {
        order.splice(i, 1)
        if (to >= 0) order.splice(to, 0, n)
        if (!keyword && to >= 0) page = Math.floor(to / size)
        draw()
      }
      for (const [text, target, disabled] of [
        ['置顶', 0, !i],
        ['上移', i - 1, !i],
        ['下移', i + 1, i + 1 === order.length],
        ['移出', -1, order.length === 1],
      ]) {
        const b = textButton(text, () => move(target))
        b.disabled = disabled
        b.setAttribute('aria-label', text + ' · ' + names.get(n))
        row.append(b)
      }
      list.append(row)
    }
  }
  p.get('.orderFind').oninput = () => {
    page = 0
    draw()
  }
  p.get('.orderNext').onclick = () => {
    page++
    draw()
  }
  p.get('.orderPrev').onclick = () => {
    page--
    draw()
  }
  p.submit(() => save(reviseOrder(task, order)))
  draw()
}
