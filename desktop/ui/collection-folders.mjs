import { checkedChanges, volumeTitle } from './shelf-order.mjs'

const key = (value) => value.toLowerCase().replace(/[^\p{L}\p{N}]/gu, '')
const related = (a, b) =>
  a === b ||
  (Math.min(a.length, b.length) >= 3 &&
    (a.endsWith(b) || b.endsWith(a) || (a.length >= 9 && a.slice(-9) === b.slice(-9))))
const safeCut = (value, n) =>
  value
    .slice(0, n)
    .replace(/[\ud800-\udbff]$/u, '')
    .trimEnd()

function fromFile(file, title) {
  const stem = file
    .split(/[\\/]/)
    .at(-1)
    .replace(/\.[^.]*$/u, '')
    .trim()
    .normalize('NFKC')
  if (stem.length > 260) return null
  if (/^\d{1,6}$/.test(stem)) return { number: Number(stem), numeric: true, name: '' }
  const bare = volumeTitle('@ ' + stem)
  if (bare?.name === '@') return { number: bare.number, name: '' }
  const volume = volumeTitle(title) || volumeTitle(stem.replace(/[[\]【】]/gu, ' '))
  if (!volume) return null
  const name = key(volume.name)
  return name ? { number: volume.number, name } : null
}

function detect(files, folder) {
  const candidates = []
  for (const [book, name] of files) {
    const volume = fromFile(name, book.title)
    if (volume) candidates.push({ ...volume, book })
  }
  const labels = candidates.map((e) => e.name).filter(Boolean)
  const coherent = labels.every((v) => related(v, labels[0]))
  const slots = new Map()
  for (const entry of candidates) {
    if (entry.name && (!coherent || (labels.length < 2 && !related(entry.name, key(folder)))))
      continue
    if (!slots.has(entry.number)) slots.set(entry.number, [])
    slots.get(entry.number).push(entry)
  }
  const singleNumeric = (number) => {
    const list = slots.get(number)?.filter((e) => e.numeric) || []
    return list.length === 1 ? list[0] : null
  }
  const accepted = []
  for (const [number, rows] of slots) {
    if (rows.length === 1) accepted.push(rows[0])
    else if (singleNumeric(number) && (singleNumeric(number - 1) || singleNumeric(number + 1)))
      accepted.push(singleNumeric(number))
  }
  return accepted.sort((a, b) => a.number - b.number)
}

// Resolve directory identity before title. Competing folders never claim the same content.
// Existing and deliberately detached volumes remain untouched on incremental scans.
export function groupImported(scanned, books, state = {}) {
  const known = new Map(books.map((book) => [book.id, book]))
  const owned = new Map(),
    folders = new Map(),
    series = new Map(),
    changes = [],
    bindings = []
  const detached = new Set(state.detached || [])
  const bound = new Map((state.bindings || []).map(({ stamp, series }) => [stamp, series]))
  for (const b of books)
    if (b.series) {
      if (!series.has(b.series)) series.set(b.series, new Set())
      series.get(b.series).add(b.volume)
    }
  for (const row of scanned) {
    const book = known.get(row.id),
      title = safeCut((row.folder || '').trim(), 120)
    if (!book || !row.stamp || !title) continue
    if (!folders.has(row.stamp)) folders.set(row.stamp, { title, files: new Map() })
    const group = folders.get(row.stamp)
    group.files.set(book, row.name)
    owned.set(book, owned.has(book) && owned.get(book) !== row.stamp ? null : row.stamp)
  }
  const counters = new Map()
  for (const [stamp, { title, files }] of folders) {
    for (const book of files.keys()) if (owned.get(book) !== stamp) files.delete(book)
    const sorted = detect(files, title)
    const fresh = sorted.filter((e) => !e.book.series && !detached.has(e.book.id))
    if (!fresh.length) continue
    const matched = sorted.map((e) => e.book.series).filter(Boolean)
    const same = matched[0]
    let name = bound.get(stamp)
    if (!series.has(name)) {
      if (
        same &&
        matched.every((v) => v === same) &&
        (same.toLowerCase() === title.toLowerCase() ||
          (matched.length >= 2 && matched.length === series.get(same).size))
      )
        name = same
      else {
        if (fresh.length < 2) continue
        name = title
        let n = counters.get(title) || 1
        while (series.has(name)) {
          const suffix = ' (' + ++n + ')'
          name = safeCut(title, 120 - suffix.length) + suffix
        }
        counters.set(title, n)
        series.set(name, new Set())
      }
    }
    const occupied = series.get(name)
    let last = -1
    for (const n of occupied) last = Math.max(last, n)
    const existing = sorted.filter((e) => e.book.series === name)
    const append =
      occupied.size > 0 &&
      (existing.length !== occupied.size ||
        existing.some((e) => e.book.volume !== e.number) ||
        fresh.some((e) => occupied.has(e.number)))
    if (append && last + fresh.length > 1000000) continue
    for (const { book, number } of fresh) {
      const volume = append ? ++last : number
      changes.push({ book: book.id, series: name, volume })
      occupied.add(volume)
    }
    bindings.push({ stamp, series: name })
  }
  return { changes: checkedChanges(books, changes), bindings }
}
