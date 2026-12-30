import { membershipPatch } from './shelf-groups.mjs'

// Limit selection toggles to the filtered shelf, including books outside the viewport.
export function selectVisible(picked, items, checked) {
  const add = checked ?? !items.every((book) => !book.id || picked.has(book.id))
  for (const { id } of items) {
    if (!id) continue
    if (add) picked.add(id)
    else picked.delete(id)
  }
}

export function selectRange(picked, items, anchor, target) {
  const start = items.findIndex((b) => b.id === anchor)
  const end = items.findIndex((b) => b.id === target)
  if (start < 0 || end < 0) return false
  selectVisible(picked, items.slice(Math.min(start, end), Math.max(start, end) + 1), true)
  return true
}

export function shelfColumns(value) {
  return ['2', '3', '4', '5', '6', '7', '8', '9', '10'].includes(String(value))
    ? String(value)
    : 'auto'
}

export function orderVolumes(books, order) {
  if (order === 'name')
    return [...books].sort((a, b) => a.title.localeCompare(b.title, 'zh-CN', { numeric: true }))
  if (order === 'reverse') return [...books].reverse()
  return [...books]
}

// Validate the entire range before the first write. A hidden volume still occupies its number.
export function bookChanges(books, library, values) {
  const one = books.length === 1
  const common = {}
  for (const key of ['title', 'author', 'group', 'series', 'description']) {
    if (typeof values[key] !== 'string') continue
    const text = values[key].trim()
    if (key === 'title' && !text) throw new Error('请输入书名。')
    if (one || text || values.clear === key) common[key] = text
  }
  for (const key of ['pinned', 'hidden']) {
    if (values[key] === '1' || values[key] === '0') common[key] = values[key] === '1'
  }
  const numbered = Boolean(common.series) || (values.volume != null && values.volume !== '')
  const first = Number(values.volume || (one ? 0 : 1))
  if (numbered && !one && !common.series) throw new Error('请先填写系列名称，再设置起始卷号。')
  if (numbered && (!Number.isInteger(first) || first < 0 || first + books.length - 1 > 1000000))
    throw new Error('卷序超出范围，请调整起始卷号。')
  const selected = new Set(books.map((b) => b.id))
  const unchanged = one && books[0].series === common.series && books[0].volume === first
  if (numbered && common.series && !unchanged) {
    const conflict = library.find(
      (book) =>
        !selected.has(book.id) &&
        book.series === common.series &&
        book.volume >= first &&
        book.volume < first + books.length,
    )
    if (conflict)
      throw new Error(
        '第 ' + conflict.volume + ' 卷已分配给《' + conflict.title + '》，请调整卷号。',
      )
  }
  return books
    .map((book, i) => {
      const patch = { ...common }
      if (values.membership) Object.assign(patch, membershipPatch(book, values.membership))
      if (common.series === '') patch.volume = 0
      else if (numbered) patch.volume = first + i
      return { book: book.id, ...patch }
    })
    .filter((row, i) =>
      Object.keys(row).some((key) => key !== 'book' && row[key] !== books[i][key]),
    )
}
