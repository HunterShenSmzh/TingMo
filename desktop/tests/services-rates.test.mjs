import { test } from 'node:test'
import assert from 'node:assert/strict'
import { serviceFixture } from './services-fixture.mjs'
import { deepSeekPreset, billingBand, reserveTokens } from '../ui/services-rates.mjs'
import { rateEditor } from '../ui/services-rate-editor.mjs'
import { journal } from '../ui/stats-period.mjs'
import { groupCharges, displayCost } from '../ui/stats-charges.mjs'
import { unpack } from '../shell/services-chat.cjs'
import { portable, readSettings } from '../shell/services-transfer.cjs'
import { mobileHints } from '../shell/services-mobile.cjs'
import { hold, settle, initLedger, report } from '../shell/services-usage.cjs'

const model = 'deepseek-v4-flash'
const prices = deepSeekPreset(model)
const chat = {
  protocol: 'deepseek',
  model,
  url: 'https://api.deepseek.com/chat/completions',
  auth: 'Bearer',
  ...prices,
}
const at = (v) => Date.parse(v + '+08:00')
const count = {
  prompt_tokens: 200,
  prompt_cache_hit_tokens: 100,
  prompt_cache_miss_tokens: 100,
  completion_tokens: 5,
}
const receipt = (usage = count) => ({
  choices: [
    { message: { content: JSON.stringify({ lines: [{ id: 1, role: '旁白', mood: '自然' }] }) } },
  ],
  usage,
})
const read = (usage, p = chat, band = 'peak') =>
  unpack(Buffer.from(JSON.stringify(receipt(usage))), p, band).usage

test('mobile DeepSeek presets and Beijing time bands use inclusive starts, exclusive ends, weekends and holiday windows', () => {
  for (const [stamp, expected] of [
    ['2026-03-02T08:59', 'off'],
    ['2026-03-02T09:00', 'peak'],
    ['2026-03-02T11:59', 'peak'],
    ['2026-03-02T12:00', 'off'],
    ['2026-03-02T13:59', 'off'],
    ['2026-03-02T14:00', 'peak'],
    ['2026-03-02T17:59', 'peak'],
    ['2026-03-02T18:00', 'off'],
    ['2026-03-07T09:05', 'off'],
    ['2026-03-08T14:00', 'off'],
    ['2026-02-17T09:05', 'off'],
    ['2027-10-04T15:00', 'off'],
    ['2028-03-01T09:05', 'weekday'],
    ['2028-03-01T13:00', 'off'],
  ])
    assert.equal(billingBand(chat, at(stamp)), expected)
  assert.equal(billingBand({ ...chat, offPeak: null }, at('2026-03-02T14:00')), 'flat')
  assert.equal(billingBand({ ...chat, protocol: 'openai' }, at('2026-03-02T14:00')), 'flat')
  assert.equal(billingBand({ ...chat, model: 'unknown' }, at('2026-03-02T14:00')), 'flat')
  assert.deepEqual(deepSeekPreset('deepseek-v4-pro'), {
    price: 9,
    outputPrice: 27,
    cachedPrice: 0.3,
    offPeak: { price: 4.5, outputPrice: 13.5, cachedPrice: 0.15 },
  })
  assert.deepEqual(deepSeekPreset('deepseek-flash'), prices)
})
test('token reservation covers either complete submitted rate plan and contradictory cache receipts have no invented charge', () => {
  const custom = {
    ...chat,
    price: 1,
    outputPrice: 12,
    offPeak: { price: 4, cachedPrice: 6, outputPrice: 1 },
  }
  assert.equal(reserveTokens(custom, 20, 10), 140)
  assert.equal(reserveTokens(custom, 100, 10), 610)
  assert.equal(read(count).cost, 244)
  assert.equal(read(count, chat, 'off').cost, 122)
  assert.equal(read(count, chat, 'weekday').cost, 244)
  assert.equal(read(count, custom, 'off').cost, 1005)
  assert.equal(read({ ...count, prompt_cache_hit_tokens: undefined }).cost, 244)
  assert.equal(read({ ...count, prompt_tokens: undefined }).cost, 244)
  assert.equal(
    read({ ...count, prompt_cache_hit_tokens: undefined, prompt_cache_miss_tokens: undefined }),
    null,
  )
  assert.equal(read({ ...count, prompt_cache_hit_tokens: 202 }), null)
  assert.equal(read({ ...count, prompt_cache_miss_tokens: 1 }), null)
  assert.equal(read({ ...count, completion_tokens: undefined }), null)
})
test('the submitted band survives a boundary during a request, a custom rate change and re-opening the ledger', async (t) => {
  let time = at('2026-03-02T11:59')
  t.mock.method(Date, 'now', () => time)
  const { api, requests, open } = await serviceFixture(t, () => {
    time = at('2026-03-02T12:01')
    return Response.json(receipt())
  })
  const save = await api.call({
    op: 'save',
    kind: 'chat',
    revision: 0,
    key: 'synthetic-service',
    config: chat,
  })
  const p = {
    op: 'analyze',
    revision: save.revision,
    cues: [{ id: 1, text: '测试的虚构样句。', role: '旁白' }],
    book: 20,
    batchId: 'synthetic',
  }
  await api.call(p)
  await api.call(p)
  const { rows, totals } = await api.call({ op: 'usage' })
  assert.equal(rows.length, 2)
  assert.equal(rows.find((row) => row.band === 'peak').spend, 0.000244)
  assert.equal(rows.find((row) => row.band === 'off').spend, 0.000122)
  assert.equal(totals.pending, 0)
  assert.equal(totals.spend, 0.000366)
  const custom = await api.call({
    op: 'rates',
    revision: 1,
    kind: 'chat',
    price: 3,
    outputPrice: 2,
    cachedPrice: 1,
    offPeak: null,
  })
  assert.ok(!custom.chat.offPeak)
  await api.call({ ...p, revision: 2 })
  const reopened = await open().call({ op: 'usage' })
  assert.equal(reopened.rows.length, 3)
  assert.equal(reopened.rows.find((row) => row.band === 'flat').spend, 0.00041)
  assert.equal(reopened.totals.spend, 0.000776)
  assert.ok(
    requests.every((r) => !['offPeak', 'batchId', 'band', 'cachedPrice'].some((k) => k in r.body)),
  )
})
test('mobile draft and service transfer retain only typed supported rate fields; foreign schemes cannot select time pricing', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  const config = portable('chat', chat)
  assert.deepEqual(readSettings(JSON.stringify(config)).config.offPeak, prices.offPeak)
  config.config.offPeak.header = 'fake'
  assert.throws(() => readSettings(JSON.stringify(config)))
  const foreign = { active: true, model, ...prices, offPeak: { ...prices.offPeak, url: 'foreign' } }
  assert.deepEqual(mobileHints({ deepseek: foreign }).deepseek.offPeak, prices.offPeak)
  foreign.offPeak.price = -1
  assert.equal(mobileHints({ deepseek: foreign }).deepseek.offPeak, undefined)
  for (const override of [
    { protocol: 'openai' },
    { model: 'other' },
    { offPeak: { price: 0 } },
    { offPeak: { price: 2, outputPrice: -1 } },
  ])
    await assert.rejects(
      api.call({
        op: 'save',
        revision: 0,
        kind: 'chat',
        key: 'example',
        config: { ...chat, ...override },
      }),
    )
  assert.equal(requests.length, 0)
})
test('same visible journal interval groups model and units once and separates unknown spending from receipts', () => {
  const today = '2026-03-02'
  const data = {
    ledger: [],
    usage: { date: today, spend: 0, calls: 0, input: 0, output: 0, characters: 0 },
  }
  const meter = {
    book: 1,
    batchId: 'one',
    kind: 'chat',
    protocol: 'deepseek',
    model,
    unit: 'tokens',
    band: 'peak',
  }
  const first = hold(data, meter, 3000)
  hold(data, meter, 1500)
  settle(data, first, { ...read(count), units: 205, reported: true })
  const next = hold(data, { ...meter, band: 'off', batchId: 'two' }, 3000)
  settle(data, next, { ...read(count, chat, 'off'), units: 205, reported: true })
  const sample = hold(
    data,
    { ...meter, kind: 'design', band: 'flat', unit: 'requests', units: 1 },
    100,
  )
  settle(data, sample)
  initLedger(data)
  const { rows, totals } = report(data, {})
  assert.equal(totals.pending, 0.0015)
  assert.equal(totals.spend, 0.001966)
  const fees = [
    ...rows,
    { ...rows[0], day: '2026-03-03', protocol: 'other' },
    { ...rows[0], day: '2026-02-20' },
  ]
  const { summary, bars } = journal({ today, period: 'week', fees, service: 'deepseek' })
  assert.equal(summary.cost, 466)
  assert.equal(summary.pending, 1500)
  assert.equal(bars[0].fees.length, 3)
  assert.equal(bars[1].fees.length, 0)
  const groups = groupCharges(summary.fees)
  assert.equal(groups.length, 2)
  const tokens = groups.find((row) => row.unit === 'tokens')
  assert.equal(tokens.calls, 3)
  assert.equal(tokens.cached, 200)
  assert.equal(tokens.input, 400)
  assert.equal(tokens.output, 10)
  assert.equal(tokens.cost, 366)
  assert.equal(tokens.pending, 1500)
  assert.equal(tokens.parts.length, 2)
  assert.equal(tokens.parts.find((r) => r.band === 'peak').cost, 244)
  assert.equal(displayCost({ cost: 0, calls: 2, unknown: 2 }), '待核对')
  assert.equal(report(data, { band: 'off' }).rows.length, 1)
})
test('old mixed receipts do not swallow later settlements under the same billing key', () => {
  const data = {
    ledger: [],
    usage: { date: '2026-03-02', spend: 0, calls: 0, input: 0, output: 0, characters: 0 },
  }
  const meter = { kind: 'speech', protocol: 'hub', model: 'test', book: 3, characters: 12 }
  settle(data, hold(data, meter, 10000))
  const queued = hold(data, meter, 20000)
  delete data.ledger[0].pending
  initLedger(data)
  const fresh = hold(data, meter, 55000)
  const later = hold(data, meter, 5000)
  initLedger(data)
  settle(data, fresh, { cost: 40000 })
  const { rows } = report(data, {})
  assert.equal(rows.length, 2)
  assert.equal(rows[0].pending, null)
  assert.equal(rows[0].spend, 0.03)
  assert.equal(groupCharges(rows)[0].cost, 40000)
  assert.equal(groupCharges(rows)[0].pending, 35000)
  settle(data, queued, { cost: 16000 })
  initLedger(data)
  settle(data, later)
  assert.equal(data.usage.spend, 71000)
  const final = report(data, {})
  assert.equal(final.totals.pending, 0)
  assert.equal(groupCharges(final.rows)[0].cost, 71000)
  assert.equal(final.rows[0].spend, 0.026)
  assert.equal(final.rows[1].spend, 0.045)
})
test('rate editor preserves existing custom prices, uses mobile defaults only on demand and never applies bands to another protocol', () => {
  const fields = new Map()
  const field = (k) => {
    if (!fields.has(k))
      fields.set(k, {
        addEventListener() {},
        checkValidity() {
          return true
        },
        get valueAsNumber() {
          return Number(this.value)
        },
      })
    return fields.get(k)
  }
  const block = { querySelector: field }
  const editor = rateEditor(() => block, field)
  editor.load({ ...chat, ...prices, offPeak: { price: 5, outputPrice: 4, cachedPrice: 0 } })
  assert.deepEqual(editor.read(), { price: 5, outputPrice: 4, cachedPrice: 0 })
  editor.load({ ...chat, offPeak: null })
  assert.equal(editor.read(), null)
  field('button').onclick()
  assert.deepEqual(editor.read(), prices.offPeak)
  editor.load({ ...chat, protocol: 'openai' })
  assert.equal(editor.read(), null)
  assert.equal(block.hidden, true)
})
