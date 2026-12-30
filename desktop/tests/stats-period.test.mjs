import assert from 'node:assert/strict'
import test from 'node:test'
import { journal } from '../ui/stats-period.mjs'

const today = '2024-02-29'
const read = (date) => ({ date, read: 1000, listen: 2000 })
const fee = (day, protocol, spend) => ({
  day,
  protocol,
  spend,
  calls: 2,
  characters: 60,
  input: 12,
  output: 34,
  unknown: 1,
})

test('local calendar periods include leap days, weeks start on Mondays and do not slip at DST', () => {
  const history = [read('2024-02-01'), read(today), read('2024-03-01')]
  const month = journal({ today, history, period: 'month' })
  assert.equal(month.bars.length, 29)
  assert.equal(month.bars.at(-1).label, today)
  assert.equal(month.summary.active, 2)
  const week = journal({ today, history, period: 'week' })
  assert.equal(week.summary.label, '2024-02-26 至 2024-03-03')
  assert.equal(week.bars[0].axis, '一')
  assert.equal(week.bars[3].label, today)
  assert.equal(week.summary.listen, 4000)
  const rolling = journal({ today, date: '2024-03-12', period: 'rolling' })
  assert.equal(rolling.bars.length, 7)
  assert.equal(rolling.summary.label, '2024-03-06 至 2024-03-12')
  const day = journal({ today, history, date: '2025-02-29', period: 'day' })
  assert.equal(day.bars.length, 1)
  assert.equal(day.summary.read, 1000)
})

test('annual view groups by month and sum uses integral millionths from the local ledger', () => {
  const history = [read('2023-12-31'), read(today), read('2024-12-31'), read('2025-01-01')]
  const fees = [
    fee(today, 'A', 0.000001),
    fee(today, 'B', 0.000002),
    fee('2024-01-01', 'A', 1.223456),
  ]
  const { summary, bars } = journal({ today, history, fees, period: 'year' })
  assert.equal(bars.length, 12)
  assert.equal(bars[1].label, '2024-02-01 至 2024-02-29')
  assert.equal(bars[1].cost, 3)
  assert.equal(bars[11].read, 1000)
  assert.equal(summary.active, 2)
  assert.equal(summary.cost, 1223459)
  assert.equal(summary.tokens, 138)
  assert.equal(summary.characters, 180)
  assert.equal(summary.calls, 6)
  assert.equal(summary.unknown, 3)
})

test('service filtering preserves all dates and reading, including before the first activity', () => {
  const history = [read(today), read('2023-02-16')]
  const fees = [fee('2019-01-23', 'A', 3), fee(today, 'B', 0.5), fee('2024-03-20', 'A', 2)]
  const options = { today, history, fees, period: 'all' }
  const all = journal(options)
  const filtered = journal({ ...options, service: 'B' })
  assert.ok(filtered.bars.length <= 12)
  assert.equal(all.summary.label, '2019-01-23 至 2024-03-20')
  assert.deepEqual(
    all.bars.map((bar) => bar.label),
    filtered.bars.map((bar) => bar.label),
  )
  assert.equal(all.summary.listen, 4000)
  assert.equal(all.summary.cost, 5500000)
  assert.equal(filtered.summary.listen, 4000)
  assert.equal(filtered.summary.cost, 500000)
  assert.equal(journal({ today, period: 'all' }).bars.length, 1)
  assert.equal(journal({ today, period: 'all', history: [read('2024-01-30')] }).bars.length, 31)
  assert.equal(journal({ today, period: 'all', history: [read('2024-01-29')] }).bars.length, 2)
})
