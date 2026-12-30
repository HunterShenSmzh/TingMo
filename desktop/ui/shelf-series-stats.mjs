import { chargesFor, displayCost } from './stats-charges.mjs'

// Read one summary at a time and drop it before requesting the next volume.
// This never opens a book, initializes its script or changes its reading cursor.
export async function seriesProgress(books, call, active = () => true) {
  const result = { chars: 0, read: 0, ready: 0, chapters: 0 }
  for (const book of books) {
    if (!active()) return null
    const { chapters, ready } = await call('bookOverview', { book: book.id })
    if (!active()) return null
    result.chapters += chapters.length
    result.ready += ready
    for (const chapter of chapters) {
      result.chars += chapter.chars
      if (chapter.number < book.chapter) result.read += chapter.chars
      else if (chapter.number === book.chapter)
        result.read += Math.min(chapter.chars, Math.max(0, book.offset || 0))
    }
  }
  return { ...result, fraction: result.chars ? result.read / result.chars : 0 }
}

// Sum historical prices in millionths of a yuan. Never reprice old requests
// or include an unassigned charge merely because its date matches this series.
export function seriesCharges(books, rows) {
  const ids = new Set(books.map((book) => book.id))
  const total = { calls: 0, unknown: 0, cost: 0, difference: 0, mixed: 0, pending: 0 }
  for (const row of rows) {
    if (!ids.has(row.book)) continue
    const charge = chargesFor(row)
    total.calls += row.calls
    total.unknown += row.unknown
    total.cost += charge.cost
    total.difference += charge.difference || 0
    total.mixed += charge.mixed
    total.pending += charge.pending
  }
  return total
}

export function showSeriesStats(panel, books, call) {
  const group = panel.get('.seriesStats')
  group.hidden = !books.length
  if (!books.length) return
  const [read, ready, cost] = group.querySelectorAll('strong')
  const active = () => panel.el.open
  const number = (n) => n.toLocaleString('zh-CN')
  seriesProgress(books, call, active)
    .then((data) => {
      if (!data || !active()) return
      const percent = data.fraction.toLocaleString('zh-CN', {
        style: 'percent',
        maximumFractionDigits: 1,
      })
      read.textContent = percent
      read.title = '全系列已读 ' + number(data.read) + ' / ' + number(data.chars) + ' 字'
      ready.textContent = number(data.ready) + ' / ' + number(data.chapters)
      ready.title = '按本章所有句子都已有有效录音计算'
    })
    .catch(() => {
      if (active()) read.textContent = ready.textContent = '暂不可用'
    })
  call('services', { op: 'usage' })
    .then(({ rows }) => {
      if (!active()) return
      const total = seriesCharges(books, rows)
      cost.textContent = displayCost(total)
      cost.title = '本机记录及已迁入的用量，实际收费以服务商账单为准。'
      if (total.unknown) {
        cost.previousElementSibling.textContent += ' · ' + number(total.unknown) + ' 笔待核对'
        if (total.pending)
          cost.title += ' 待核对的 ' + displayCost({ cost: total.pending }) + ' 未计入。'
      }
    })
    .catch(() => {
      if (active()) cost.textContent = '暂不可用'
    })
}
