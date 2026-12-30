import assert from 'node:assert/strict'
import test from 'node:test'
import { readFile, writeFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { encodeWave } from '../ui/pcm.mjs'
import { hold, settle, report } from '../shell/services-usage.cjs'

const wav = Buffer.from(encodeWave({ sampleRate: 24000, channels: [new Float32Array(2400)] }))
const line = {
  voice: '在线 · mist',
  text: '纯测试台词。',
  book: 522,
  batchId: 'work-300',
  rate: 0,
  volume: 100,
}
const speech = {
  url: 'https://demo.example.org/speech',
  protocol: 'openai',
  format: 'wav',
  model: 'test-speech',
  auth: 'Bearer',
  price: 1,
  voices: ['mist'],
}
const chat = {
  url: 'https://api.deepseek.com/chat/completions',
  protocol: 'deepseek',
  model: 'deepseek-flash',
  auth: 'Bearer',
  price: 2,
  cachedPrice: 0.1,
  outputPrice: 8,
}
const cues = [{ id: 1, text: '一朵白云。', role: '旁白' }]
const fake = 'sample-credential'
const save = (api, kind, config, revision = 0, key = fake) =>
  api.call({ op: 'save', kind, revision, config, key })
const receipt = (usage) =>
  Response.json({
    choices: [
      { message: { content: JSON.stringify({ lines: [{ id: 1, role: '旁白', mood: '自然' }] }) } },
    ],
    usage,
  })

test('speech charges remain grouped and request-scoped after concurrent calls, a rate change and restart', async (t) => {
  const { api, file, requests, open } = await serviceFixture(t, () => new Response(wav))
  const initial = await save(api, 'speech', speech)
  await Promise.all([
    api.render({ ...line, serviceRevision: initial.revision }),
    api.render({ ...line, serviceRevision: initial.revision }),
  ])
  const changed = await api.call({
    op: 'rates',
    kind: 'speech',
    revision: initial.revision,
    price: 5,
  })
  const second = { ...line, book: 13, batchId: 'work-301', serviceRevision: changed.revision }
  await api.render(second)
  await assert.rejects(api.render({ ...second, batchId: '不允许用书名' }), /批次/)
  const read = open()
  const all = await read.call({ op: 'usage' })
  const one = await read.call({ op: 'usage', book: line.book, batchId: line.batchId })
  assert.equal(all.rows.length, 2)
  assert.equal(one.rows.length, 1)
  assert.equal(one.totals.spend, (2 * line.text.length) / 10000)
  assert.equal(all.totals.spend, (7 * line.text.length) / 10000)
  assert.equal(one.rows[0].characters, 2 * line.text.length)
  assert.equal(one.rows[0].model, speech.model)
  assert.equal(one.rows[0].kind, 'speech')
  assert.equal(all.totals.local, 3)
  assert.equal(all.totals.unknown, 0)
  assert.equal(all.totals.spend, (await read.call({ op: 'state' })).usage.spend)
  assert.equal((await read.call({ op: 'usage', day: '2001-01-01' })).rows.length, 0)
  assert.ok(
    requests.length === 3 && requests.every((r) => !('book' in r.body) && !('batchId' in r.body)),
  )
  const stored = await readFile(file, 'utf8')
  assert.ok(!stored.includes(line.text) && !stored.includes(fake))
})

test('MOSS prefers input_characters in a complete SSE response over local Unicode count', async (t) => {
  const events = [
    { type: 'speech.created', sample_rate: 24000, bit_depth: 16, format: 'pcm', channels: 1 },
    { type: 'speech.audio.delta', audio: wav.subarray(44).toString('base64') },
    { type: 'speech.audio.done', usage: { input_characters: 24 } },
  ]
  const { api } = await serviceFixture(
    t,
    () => new Response(events.map((e) => 'data: ' + JSON.stringify(e) + '\n').join('')),
  )
  const { revision } = await save(api, 'speech', {
    ...speech,
    url: 'https://api.moss.cn/v1/audio/speech',
    protocol: 'moss',
    model: 'moss-tts-2.0-pro-preview',
  })
  await api.render({ ...line, serviceRevision: revision })
  const usage = await api.call({ op: 'usage' })
  assert.equal(usage.totals.spend, 0.0024)
  assert.equal(usage.totals.reported, 1)
  assert.equal(usage.totals.characters, 24)
  assert.equal((await api.call({ op: 'state' })).usage.characters, 24)
})

test('recognition and translation count cache hits, preserve unconfirmed estimates and never send bookkeeping fields', async (t) => {
  let mode = 'chat'
  const { api, requests, file } = await serviceFixture(t, () => {
    if (mode === 'chat')
      return receipt({
        prompt_tokens: 120,
        prompt_cache_hit_tokens: 100,
        prompt_cache_miss_tokens: 20,
        completion_tokens: 10,
      })
    if (mode === 'translate')
      return Response.json({
        choices: [{ message: { content: JSON.stringify({ lines: [[1, 'One cloud.']] }) } }],
        usage: {
          prompt_tokens: 120,
          prompt_tokens_details: { cached_tokens: 100 },
          completion_tokens: 10,
        },
      })
    return receipt({ prompt_tokens: 5, prompt_cache_hit_tokens: 99, completion_tokens: 3 })
  })
  const { revision } = await save(api, 'chat', chat)
  const params = { revision, cues, book: 22, batchId: 'demo-batch' }
  await api.call({ op: 'analyze', ...params })
  mode = 'translate'
  await api.call({ op: 'translate', ...params, targets: { narrator: 'English', dialogue: '' } })
  const totals = (await api.call({ op: 'usage', book: 22 })).totals
  assert.equal(totals.spend, 0.00026)
  assert.equal(totals.cached, 200)
  assert.equal(totals.input, 240)
  assert.equal(totals.output, 20)
  assert.equal(totals.units, 260)
  assert.equal(totals.reported, 2)
  assert.equal((await api.call({ op: 'usage', kind: 'translate' })).rows.length, 1)
  assert.ok(requests.every((r) => !JSON.stringify(r.body).includes(params.batchId)))
  const stored = await readFile(file, 'utf8')
  assert.ok(!stored.includes(cues[0].text) && !stored.includes('One cloud.'))
  mode = 'invalid'
  await api.call({ op: 'analyze', ...params })
  const after = await api.call({ op: 'usage' })
  assert.equal(after.totals.unknown, 1)
  assert.equal(after.totals.reported, 2)
  assert.ok(after.totals.spend > totals.spend)
})

test('Anthropic receipts count input, cache creation and cache reads once', async (t) => {
  const { api } = await serviceFixture(t, () =>
    Response.json({
      content: [{ type: 'text', text: JSON.stringify([{ id: 1, role: '旁白', mood: '自然' }]) }],
      usage: {
        input_tokens: 40,
        cache_read_input_tokens: 100,
        cache_creation_input_tokens: 25,
        output_tokens: 12,
      },
    }),
  )
  const { revision } = await save(api, 'chat', {
    ...chat,
    protocol: 'anthropic',
    url: 'https://example.org/messages',
    model: 'test',
    writePrice: 3,
  })
  await api.call({ op: 'analyze', cues, revision })
  const { totals } = await api.call({ op: 'usage' })
  assert.equal(totals.input, 165)
  assert.equal(totals.cached, 100)
  assert.equal(totals.written, 25)
  assert.equal(totals.output, 12)
  assert.equal(totals.spend, (40 * 2 + 100 * 0.1 + 25 * 3 + 12 * 8) / 1e6)
})

test('a reply across midnight settles only the day charged; pre-ledger summaries remain readable', async (t) => {
  const day = '2025-05-01'
  const data = {
    usage: { date: day, calls: 0, spend: 0, characters: 0, input: 0, output: 0 },
    ledger: [],
  }
  const pending = hold(
    data,
    { kind: 'chat', protocol: 'openai', model: 'mock', unit: 'tokens' },
    900,
  )
  data.usage = { date: '2025-05-02', calls: 0, spend: 0, characters: 0, input: 0, output: 0 }
  settle(data, pending, { reported: true, input: 20, output: 10, units: 30, cost: 120 })
  assert.equal(data.usage.spend, 0)
  assert.equal(report(data, { day }).totals.spend, 0.00012)
  const { file, open } = await serviceFixture(t, () => new Response())
  await writeFile(
    file,
    JSON.stringify({
      version: 1,
      revision: 3,
      limit: 5,
      usage: { date: day, calls: 3, spend: 1500, input: 125, output: 10, characters: 20 },
    }),
  )
  const migrated = await open().call({ op: 'usage', day })
  assert.equal(migrated.rows[0].kind, 'legacy')
  assert.equal(migrated.totals.spend, 0.0015)
})

test('DeepSeek balance uses only the saved account, bounded numeric fields and no billable request', async (t) => {
  let account = {
    is_available: true,
    balance_infos: [{ currency: 'CNY', total_balance: '12.05000', private: 'redacted' }],
  }
  const { api, requests } = await serviceFixture(t, () => Response.json(account))
  await assert.rejects(api.call({ op: 'balance', revision: 0 }), /DeepSeek/)
  const { revision } = await save(api, 'chat', chat)
  const result = await api.call({ op: 'balance', revision, url: 'https://other.invalid/' })
  assert.deepEqual(result, { available: true, currencies: [{ currency: 'CNY', total: 12.05 }] })
  assert.ok(
    requests.length === 1 &&
      requests[0].method === 'GET' &&
      requests[0].host === 'api.deepseek.com' &&
      requests[0].path === '/user/balance' &&
      requests[0].headers.Authorization === 'Bearer ' + fake,
  )
  assert.equal((await api.call({ op: 'usage' })).rows.length, 0)
  account = {
    is_available: false,
    balance_infos: [{ currency: 'CNY', total_balance: 'not money' }],
  }
  await assert.rejects(api.call({ op: 'balance', revision }), /读取/)
})

test('saved profiles restore the sealed destination and original rates, require confirmation and leave active settings intact on deletion', async (t) => {
  const { api, open, requests } = await serviceFixture(t, () => new Response(wav))
  const initial = await save(api, 'speech', speech)
  const p = { op: 'profileSave', name: '常用音色', kind: 'speech', revision: initial.revision }
  await assert.rejects(api.call(p), /确认/)
  const saved = await api.call({ ...p, confirmed: true })
  assert.equal(saved.profiles.length, 1)
  assert.ok(!JSON.stringify(saved).includes(fake) && !('secret' in saved.profiles[0]))
  const switched = await save(
    api,
    'speech',
    { ...speech, url: 'https://next.example.org/audio', price: 9 },
    saved.revision,
    'different-key',
  )
  const resumed = open()
  const change = {
    op: 'profileApply',
    id: saved.profiles[0].id,
    kind: 'speech',
    revision: switched.revision,
  }
  await assert.rejects(resumed.call(change), /确认/)
  const active = await resumed.call({ ...change, confirmed: true })
  assert.equal(active.speech.price, speech.price)
  assert.ok(active.speech.url === speech.url)
  const cleared = await resumed.call({
    ...change,
    op: 'profileDelete',
    revision: active.revision,
    confirmed: true,
  })
  assert.equal(cleared.profiles.length, 0)
  await resumed.render({ ...line, serviceRevision: cleared.revision })
  assert.ok(
    requests.length === 1 &&
      requests[0].host === 'demo.example.org' &&
      requests[0].headers.Authorization === 'Bearer ' + fake,
  )
})
