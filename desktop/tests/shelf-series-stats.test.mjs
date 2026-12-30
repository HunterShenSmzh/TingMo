import assert from 'node:assert/strict'
import test from 'node:test'
import { seriesProgress, seriesCharges, showSeriesStats } from '../ui/shelf-series-stats.mjs'
import { displayCost } from '../ui/stats-charges.mjs'

const books = [
  { id: 7, chapter: 2, offset: 20, progress: 0.6 },
  { id: 3, chapter: 1, offset: 99, hidden: true },
  { id: 2, chapter: 1, offset: -5 },
]
const chapters = {
  7: [100, 100, 300],
  3: [60],
  2: [40],
}
function summary(method, { book }) {
  assert.equal(method, 'bookOverview')
  return {
    ready: book === 7 ? 2 : book === 3 ? 1 : 0,
    chapters: chapters[book].map((chars, i) => ({ number: i + 1, chars })),
  }
}

test('系列以全卷字数加权，计入隐藏卷，夹紧章节位置，统计整章录音', async () => {
  assert.deepEqual(await seriesProgress(books, summary), {
    chars: 600,
    read: 180,
    ready: 3,
    chapters: 5,
    fraction: 0.3,
  })
  assert.equal((await seriesProgress([], summary)).fraction, 0)
})

test('用户关闭系列面板时停止获取后续卷册，加载异常不把局部数据当整套进度', async () => {
  let open = true
  const requested = []
  const result = await seriesProgress(
    books,
    async (method, payload) => {
      requested.push(payload.book)
      open = false
      return summary(method, payload)
    },
    () => open,
  )
  assert.deepEqual(requested, [7])
  assert.equal(result, null)
  await assert.rejects(
    seriesProgress(books, async () => {
      throw Error('无法读取')
    }),
    /无法读取/,
  )
})

const ledger = [
  { book: 3, spend: 0.135001, minimum: 0.085, calls: 1, unknown: 0 },
  { book: 7, spend: 0.2, calls: 2, unknown: 1, pending: 0.1 },
  { book: 2, spend: 1, calls: 2, unknown: 1, pending: null },
  { book: 1, spend: 3, calls: 5, unknown: 0 },
  { book: 0, spend: 4, calls: 4, unknown: 0 },
]
test('系列沿用历史计价区间，排除其他书和未指派的用量，未结算金额单列', () => {
  const total = seriesCharges(books, ledger)
  assert.deepEqual(total, {
    calls: 5,
    unknown: 2,
    cost: 235001,
    difference: 50001,
    mixed: 1,
    pending: 1100000,
  })
  assert.equal(displayCost(total), '0.185 元 至 0.235001 元')
  assert.equal(displayCost(seriesCharges([{ id: 2 }], ledger)), '待核对')
})

test('系列详情只读一次全库费用，读进度和账单可以独立加载', async () => {
  const fields = Array.from({ length: 3 }, () => ({ previousElementSibling: { textContent: '' } }))
  const panel = { el: { open: true }, get: () => ({ querySelectorAll: () => fields }) }
  let charges = 0
  showSeriesStats(panel, books, async (method, params) => {
    if (method === 'services') {
      assert.deepEqual(params, { op: 'usage' })
      charges++
      return { rows: ledger }
    }
    return summary(method, params)
  })
  await new Promise((done) => setImmediate(done))
  assert.equal(charges, 1)
  assert.deepEqual(
    fields.map((el) => el.textContent),
    ['30%', '3 / 5', '0.185 元 至 0.235001 元'],
  )
  assert.match(fields[2].previousElementSibling.textContent, /2 笔待核对/)
  showSeriesStats(panel, books, async (method, params) => {
    if (method === 'services') throw Error('费用不可用')
    return summary(method, params)
  })
  await new Promise((done) => setImmediate(done))
  assert.equal(fields[2].textContent, '暂不可用')
  assert.equal(fields[0].textContent, '30%')
})
