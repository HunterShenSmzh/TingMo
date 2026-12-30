import { acceptsCharge, chargeKind, chargesFor } from './stats-charges.mjs'

// Keys are local calendar dates. Do arithmetic in UTC to avoid DST changing the day count.
const day = 86400000
const key = (n) => new Date(n * day).toISOString().slice(0, 10)
const number = (date) => {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) return NaN
  const n = Date.parse(date + 'T00:00:00Z') / day
  return Number.isInteger(n) && key(n) === date ? n : NaN
}
const month = (n) => {
  const date = new Date(n * day)
  return date.getUTCFullYear() * 12 + date.getUTCMonth()
}
const firstDay = (m) => {
  const date = new Date(0)
  date.setUTCFullYear(Math.floor(m / 12), m % 12, 1)
  return date.getTime() / day
}
const range = (first, last) => (first === last ? key(first) : key(first) + ' 至 ' + key(last))

// Step whole calendar periods. Always land inside the neighbouring period,
// including from month ends, leap days and a week that crosses New Year.
export function movePeriod(date, today, period, step) {
  if (period === 'all' || !Number.isFinite(number(today))) return null
  const current = Math.min(
    number(today),
    Number.isFinite(number(date)) ? number(date) : number(today),
  )
  const start = (n) => {
    if (period === 'year') return firstDay(Math.floor(month(n) / 12) * 12)
    if (period === 'month') return firstDay(month(n))
    if (period === 'week') return n - ((new Date(n * day).getUTCDay() + 6) % 7)
    return n
  }
  const here = start(current)
  const live = start(number(today))
  if (step >= 0 && here === live) return null
  if (step === 0) return today
  const next =
    period === 'month' || period === 'year'
      ? firstDay(month(here) + step * (period === 'year' ? 12 : 1))
      : here + step * (period === 'day' ? 1 : 7)
  if (next < number('0001-01-01')) return null
  return next >= live ? today : key(next)
}

const totals = () => ({
  read: 0,
  listen: 0,
  active: 0,
  cost: 0,
  language: 0,
  voice: 0,
  other: 0,
  difference: 0,
  pending: 0,
  mixed: 0,
  calls: 0,
  characters: 0,
  tokens: 0,
  unknown: 0,
})

export function journal({
  history = [],
  today,
  fees = [],
  date,
  period,
  service,
  undatedRead = 0,
}) {
  const anchor = Number.isFinite(number(date)) ? number(date) : number(today)
  let first = anchor,
    last = anchor
  if (period === 'week') {
    first -= (new Date(anchor * day).getUTCDay() + 6) % 7
    last = first + 6
  } else if (period === 'month' || period === 'year') {
    const width = period === 'year' ? 12 : 1
    const origin = Math.floor(month(first) / width) * width
    first = firstDay(origin)
    last = firstDay(origin + width) - 1
  } else if (period === 'all') {
    first = last = number(today)
    // Changing service filters must never move the time axis.
    const include = (n) => {
      if (!Number.isFinite(n)) return
      first = Math.min(first, n)
      last = Math.max(last, n)
    }
    for (const row of history) include(number(row.date))
    for (const row of fees) include(number(row.day))
  } else if (period === 'rolling') first -= 6

  const monthly = period === 'year' || (period === 'all' && last - first >= 31)
  const origin = monthly ? month(first) : first
  const count = (monthly ? month(last) : last) - origin + 1
  const width = monthly ? Math.ceil(count / 12) : 1
  const columns = Math.ceil(count / width)
  const bars = Array.from({ length: columns }, (_, i) => {
    const start = origin + i * width
    const from = monthly ? Math.max(first, firstDay(start)) : start
    const until = monthly ? Math.min(last, firstDay(start + width) - 1) : start
    const stamp = key(from)
    const nth = Number(stamp.slice(8))
    let axis = ''
    if (period === 'week') axis = '一二三四五六日'[i]
    else if (period === 'year') axis = String(i + 1)
    else if (period === 'all' && (monthly || month(first) !== month(last))) {
      if (!i || i === columns - 1)
        axis = monthly ? key(i ? until : from).slice(0, 7) : stamp.slice(5)
    } else if (columns <= 7) axis = stamp.slice(5).replace('-', '/')
    else if (columns <= 10 || !i || i === columns - 1 || (!(nth % 5) && i >= 3 && columns - i > 3))
      axis = String(nth)
    return { ...totals(), label: range(from, until), axis, fees: [] }
  })
  const bucket = (n) => {
    if (!Number.isFinite(n) || n < first || n > last) return null
    return bars[Math.floor(((monthly ? month(n) : n) - origin) / width)]
  }
  for (const row of history) {
    const bar = bucket(number(row.date))
    if (!bar) continue
    bar.read += row.read
    bar.listen += row.listen
    if (row.read || row.listen) bar.active++
  }
  for (const row of fees) {
    if (!acceptsCharge(row, service)) continue
    const bar = bucket(number(row.day))
    if (!bar) continue
    const charge = chargesFor(row)
    bar.cost += charge.cost
    bar[chargeKind(row)] += charge.cost
    bar.difference += charge.difference || 0
    bar.pending += charge.pending
    bar.mixed += charge.mixed
    bar.fees.push(row)
    bar.calls += row.calls
    bar.characters += row.characters
    bar.tokens += row.input + row.output
    bar.unknown += row.unknown
  }
  const summary = totals()
  for (const bar of bars) for (const field of Object.keys(summary)) summary[field] += bar[field]
  if (period === 'all' && undatedRead > 0) {
    summary.read += undatedRead
    summary.undatedRead = undatedRead
  }
  return {
    bars,
    summary: { ...summary, label: range(first, last), fees: bars.flatMap((bar) => bar.fees) },
  }
}
