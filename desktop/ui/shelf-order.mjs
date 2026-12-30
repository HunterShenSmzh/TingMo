// Match Android's Chinese, numbered and "Vol." captions without assuming the book is a volume.
const volumePattern =
  /^(.+?)[\s_·.\-[（(【]*(?:第\s*([零〇一二两三四五六七八九十百0-9]+)\s*[卷册部集]|(?:vol(?:ume)?\.?|卷)\s*([0-9]{1,3})(?![0-9])|([0-9]{1,3})\s*[卷册]|[\s_-]+([0-9]{1,3})(?=[\s_:.\-：\]）)]|$))/iu
export function volumeTitle(title) {
  const match = volumePattern.exec(title.trim().normalize('NFKC'))
  if (!match) return null
  const name = match[1].replace(/^[\s_\-·.[\]【】《》]+|[\s_\-·.[\]【】《》]+$/gu, '')
  if (!name || name.length > 120) return null
  let number = 0,
    units = 0
  for (const char of match.slice(2).find(Boolean).replaceAll('两', '二').replaceAll('〇', '零')) {
    if (char === '十' || char === '百') {
      number += Math.max(1, units) * (char === '百' ? 100 : 10)
      units = 0
    } else
      units =
        units * 10 + (/[0-9]/.test(char) ? Number(char) : '零一二三四五六七八九'.indexOf(char))
    if (number + units > 1000000) return null
  }
  return { name, number: number + units }
}
export const byVolume = (a, b) => a.volume - b.volume || a.id - b.id

export function discoverSeries(books) {
  const known = new Map(),
    groups = new Map()
  for (const book of books) {
    if (!book.series) continue
    const key = book.series.toLowerCase()
    if (!known.has(key)) known.set(key, { name: book.series, first: 1 })
    const prior = known.get(key)
    if (prior && prior.name !== book.series) known.set(key, null)
    else if (prior) prior.first = Math.max(prior.first, book.volume + 1)
  }
  for (const book of books) {
    if (book.hidden || book.series) continue
    const parsed = volumeTitle(book.title)
    if (!parsed) continue
    const key = parsed.name.toLowerCase()
    if (known.get(key) === null) continue
    if (!groups.has(key)) {
      const existing = known.get(key)
      groups.set(key, { name: existing?.name || parsed.name, first: existing?.first, rows: [] })
    }
    groups.get(key).rows.push({ book, number: parsed.number })
  }
  return [...groups.values()]
    .filter(
      (g) =>
        (g.first !== undefined || g.rows.length > 1) &&
        new Set(g.rows.map((r) => r.number)).size === g.rows.length,
    )
    .map(({ name, first, rows }) => {
      rows.sort((a, b) => a.number - b.number)
      return {
        name,
        first: first ?? rows[0].number,
        existing: first !== undefined,
        books: rows.map((r) => r.book),
      }
    })
}

// Editing a folder may change volume order. Merging a mixed selection must only append
// the independent books. Never implicitly move an existing volume to another series.
export function mergeVolumes(selected, library) {
  if (selected.length < 2) return
  const names = new Set(selected.map((b) => b.series).filter(Boolean))
  if (names.size > 1) return { error: '已选书籍分属不同系列，请先从原系列移出要合并的分卷。' }
  if (names.size) {
    const [name] = names
    const books = selected.filter((b) => !b.series)
    if (!books.length) return
    const existing = library.filter((b) => b.series === name)
    const first = existing.reduce((n, b) => Math.max(n, b.volume + 1), 1)
    if (first + books.length - 1 > 1000000) return { error: '卷序超出范围，请先整理原系列。' }
    return { name, first, books, append: existing.length }
  }
  const numbered = discoverSeries(selected).find((group) => group.books.length === selected.length)
  let common = selected[0].title
  for (const book of selected.slice(1)) {
    let i = 0
    while (i < common.length && common[i] === book.title[i]) i++
    common = common.slice(0, i)
    if (!common) break
  }
  common = common.replace(/^[\s_·.《【-]+|[\s_·.》】第\uD800-\uDBFF-]+$/gu, '')
  const base =
    numbered?.name || (common.length >= 2 ? common : selected[0].title.trim() || '新系列')
  const taken = new Set(library.map((b) => b.series).filter(Boolean))
  let suffix = '',
    name,
    number = 1
  do {
    name =
      base
        .slice(0, 120 - suffix.length)
        .replace(/[\uD800-\uDBFF]$/, '')
        .trimEnd() + suffix
    suffix = ' (' + ++number + ')'
  } while (taken.has(name))
  return { name, first: numbered?.first ?? 1, books: numbered?.books ?? selected }
}

export function foldShelf(items, fold) {
  const groups = new Map(),
    slots = []
  for (const book of items) {
    const name = (fold && book.series) || ''
    if (name && groups.has(name)) groups.get(name).push(book)
    else {
      const members = [book]
      slots.push({ name, members })
      if (name) groups.set(name, members)
    }
  }
  for (const members of groups.values()) members.sort(byVolume)
  return slots
}

// An explicit manual order takes precedence over pins and reverse order, including after restart.
export function sortShelf(items, sort, order = [], reverse = false) {
  const manual = sort === 'manual'
  const rank = manual
    ? new Map((Array.isArray(order) ? order : []).map((id, index) => [id, index]))
    : null
  const byName = new Intl.Collator('zh-CN', { numeric: true }).compare
  if (!manual && reverse) items.reverse()
  items.sort((a, b) => {
    if (manual)
      return (
        (rank.get(a.id) ?? Number.MAX_SAFE_INTEGER) - (rank.get(b.id) ?? Number.MAX_SAFE_INTEGER) ||
        a.id - b.id
      )
    if (Boolean(b.pinned) !== Boolean(a.pinned)) return a.pinned ? -1 : 1
    const direction = reverse ? -1 : 1
    if (sort === 'name') return direction * byName(a.title, b.title)
    if (sort === 'added') return direction * (b.id - a.id)
    if (sort === 'author') return direction * byName(a.author || '', b.author || '')
    if (sort === 'length') return direction * ((b.chars || 0) - (a.chars || 0))
    if (sort === 'ready') return direction * ((b.ready || 0) - (a.ready || 0))
    if (sort === 'series')
      return direction * (byName(a.series || a.title, b.series || b.title) || byVolume(a, b))
    if (sort === 'progress') return direction * (b.progress - a.progress)
    if (sort === 'listen')
      return direction * ((b.listening?.updated || 0) - (a.listening?.updated || 0))
    return 0
  })
  return items
}

export function moveSlot(slots, source, target, after) {
  if (source === target || !slots.includes(source) || !slots.includes(target)) return null
  const items = slots.filter((item) => item !== source)
  items.splice(items.indexOf(target) + Number(after), 0, source)
  if (items.every((entry, index) => entry === slots[index])) return null
  return items.flatMap((entry) => entry.members.map((b) => b.id))
}

export function checkedChanges(books, edits) {
  const map = new Map(books.map((book) => [book.id, book]))
  return edits.map((edit) => {
    const book = map.get(edit.book)
    return { ...edit, fromSeries: book.series || '', fromVolume: book.volume || 0 }
  })
}

// Reuse occupied slots. Hidden volumes, deliberate gaps and zero-based numbering are untouched.
export function moveVolume(members, book, target) {
  if (!members.includes(book) || !members.includes(target) || book === target) return []
  const ordered = [...members].sort(byVolume)
  if (new Set(ordered.map((b) => b.volume)).size !== members.length)
    throw new Error('已有重复卷号，请先通过「调整卷序」重新编号。')
  const list = ordered.filter((b) => b !== book)
  list.splice(ordered.indexOf(target), 0, book)
  return list.flatMap((b, i) =>
    b.volume === ordered[i].volume ? [] : [{ book: b.id, volume: ordered[i].volume }],
  )
}

export function appendToSeries(books, library, name) {
  if (!name) return books.map((b) => ({ book: b.id, series: '', volume: 0 }))
  let last = 0
  for (const book of library) if (book.series === name) last = Math.max(last, book.volume)
  if (last + books.length > 1000000) throw new Error('卷序超出范围，请先调整目标系列的卷序。')
  return books.map((b) => ({ book: b.id, series: name, volume: ++last }))
}

// When crossing folders preserve all occupied hidden slots and unfilled numbers. Only the
// visible suffix moves along its existing slots; the final volume takes a fresh slot at the end.
export function placeInSeries(book, library, name, before) {
  if (!before || !name) return appendToSeries([book], library, name)
  const members = library.filter((b) => b.series === name).sort(byVolume)
  if (book.series === name || new Set(members.map((b) => b.volume)).size !== members.length)
    throw Error('已有重复卷号，请先通过「调整卷序」核对目标系列。')
  const visible = members.filter((b) => !b.hidden)
  const start = visible.findIndex((b) => b.id === before)
  if (start < 0) throw Error('目标卷已变化，请重新选择。')
  const edits = [{ book: book.id, series: name, volume: visible[start].volume }]
  for (let i = start; i < visible.length - 1; i++)
    edits.push({ book: visible[i].id, volume: visible[i + 1].volume })
  return [...edits, ...appendToSeries([visible.at(-1)], library, name)]
}

export function latestVolume(members, mode) {
  const stamp = (b) => (mode === 'listen' ? b.listening?.updated || 0 : b.visited || 0)
  return members.reduce((a, b) => (stamp(b) > stamp(a) ? b : a))
}
