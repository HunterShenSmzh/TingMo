import test from 'node:test'
import assert from 'node:assert/strict'
import { serviceFixture } from './services-fixture.mjs'
import { refusal } from '../shell/services-limit.cjs'
import { measure } from '../shell/request-cost.cjs'

const fish = {
  protocol: 'fish',
  model: 's3-pro-free',
  voices: ['a'.repeat(32)],
  auth: 'Bearer',
  url: 'https://api.fish.audio/v1/tts',
  price: 1,
}
const custom = {
  protocol: 'custom',
  model: 'fixture',
  voices: ['云'],
  auth: 'Bearer',
  url: 'https://example.invalid/speech',
  price: 1,
  template: '{"text":"{{input}}"}',
  format: 'pcm',
}
const refused = (headers = {}) => new Response(null, { status: 429, headers })
const after = (n) => refused({ 'retry-after': String(n) })
const success = () => new Response(Buffer.alloc(4800), { headers: { 'content-type': 'audio/pcm' } })

async function fixture(t, config, reply) {
  const { api, open, requests } = await serviceFixture(t, reply)
  const save = (config, revision) =>
    api.call({ op: 'save', kind: 'speech', config, revision, key: 'offline-key' })
  const state = await save(config, 0)
  const line = {
    text: '云。',
    voice: state.routes[0].voices[0],
    routeScope: state.routes[0].scope,
    book: 1,
    batchId: 'retry-batch',
    serviceRevision: state.revision,
  }
  const waits = []
  api.waitForLimit = async (ms) => waits.push(ms)
  const invoke = (patch = {}) =>
    measure(async () => {
      try {
        const wav = await api.render({ ...line, ...patch })
        return { length: wav.length }
      } catch (e) {
        return { error: e.message, status: e.httpStatus }
      }
    })
  const usage = async (service = api) => (await service.call({ op: 'usage', book: 1 })).totals
  return { api, requests, save, invoke, waits, usage, state, open }
}

test('仅接受明确的秒数或有效 HTTP 日期，不把错误值当作立即重试', () => {
  const read = (v) => refusal(new Headers({ 'retry-after': v }), 1000).delay
  assert.equal(read('Thu, 01 Jan 1970 00:00:08 GMT'), 7000)
  assert.equal(read('Thu, 01 Jan 1970 00:00:00 GMT'), 0)
  assert.equal(read('0'), 0)
  assert.equal(read('120'), 120000)
  assert.equal(read('9'.repeat(120)), 121000)
  for (const raw of ['', '-1', '1.2', 'NaN', '0x7', 'invalid']) assert.equal(read(raw), null)
})

for (const profile of [fish, custom]) {
  test(profile.protocol + ' 临时 429 按 1、3 秒退避，重新预留但整句只记一次费用', async (t) => {
    let step = 0
    const { api, requests, invoke, usage, open } = await fixture(t, profile, () => {
      if (++step === 1 && profile === fish)
        return refused({ 'x-fish-error-code': 'concurrency_exceeded' })
      return step < 3 ? after(0) : success()
    })
    const waits = []
    api.waitForLimit = async (ms) => {
      waits.push(ms)
      const u = await usage()
      assert.equal(u.spend, 0)
      assert.equal(u.calls, 0)
    }
    const result = await invoke()
    assert.deepEqual(waits, [1000, 3000])
    assert.equal(requests.length, 3)
    for (const req of requests) {
      assert.deepEqual(req.body, requests[0].body)
      if (profile === fish) assert.equal(req.headers.model, fish.model)
    }
    const units = profile === fish ? 6 : 2
    assert.deepEqual(result, { length: 4844, costMicros: units * 100 })
    const u = await usage(open())
    assert.equal(u.calls, 1)
    assert.equal(u.units, units)
    assert.equal(u.unknown, 0)
    assert.equal(u.pending, 0)
    assert.equal(u.spend, units / 10000)
  })

  test(
    profile.protocol + ' 仅在明确允许且不超过两分钟时等待，持续限流后停止并释放额度',
    async (t) => {
      const { invoke, waits, requests, usage } = await fixture(t, profile, () => after(120))
      const result = await invoke()
      assert.equal(result.status, 429)
      assert.match(result.error, /已重试两次/)
      assert.equal(result.costMicros, 0)
      assert.deepEqual(waits, [120000, 120000])
      assert.equal(requests.length, 3)
      assert.equal((await usage()).calls, 0)
    },
  )

  test(
    profile.protocol + ' 未标记、额度不足及超时限流不重试，网关或传输失败则保留预留',
    async (t) => {
      const replies = [
        () => refused(),
        () => after('bad'),
        () => after(121),
        () => after(-1),
        ...(profile === fish
          ? [() => refused({ 'x-fish-error-code': 'insufficient_quota', 'retry-after': '0' })]
          : []),
        ...[502, 503, 504].map(
          (status) => () => new Response(null, { status, headers: { 'retry-after': '0' } }),
        ),
        () => {
          throw Error('mock connection dropped')
        },
      ]
      const count = replies.length
      const { invoke, waits, requests, usage } = await fixture(t, profile, () => replies.shift()())
      for (let i = 0; i < count; i++) {
        const result = await invoke()
        assert(result.error)
        assert.equal(requests.length, i + 1)
        if (i < count - 4) {
          assert.equal(result.costMicros, 0)
          assert.equal(result.status, 429)
        } else assert(result.costMicros > 0)
      }
      assert.deepEqual(waits, [])
      const u = await usage()
      assert.equal(u.calls, 4)
      assert.equal(u.unknown, 4)
      assert.equal(u.pending, u.spend)
    },
  )
}

test('退避时可以保存新服务，不把请求重发到旧服务或新账号', async (t) => {
  const { api, save, state, requests, invoke } = await fixture(t, fish, () => after(1))
  api.waitForLimit = async () => {
    await save(custom, state.revision)
  }
  const result = await invoke()
  assert.match(result.error, /设置已改变/)
  assert.equal(result.costMicros, 0)
  assert.equal(requests.length, 1)
  assert.equal((await api.call({ op: 'state' })).speech.protocol, 'custom')
})

test('退避时关联密钥已轮换，终止原请求', async (t) => {
  const { api, requests, invoke } = await fixture(t, fish, () => after(0))
  await api.transaction((d) => {
    d.speech.linked = true
  })
  let owner = 'mock-a'
  api.headers = async () => ({ Authorization: owner })
  api.waitForLimit = async () => {
    owner = 'mock-b'
  }
  const result = await invoke()
  assert.match(result.error, /账号已改变/)
  assert.equal(result.costMicros, 0)
  assert.equal(requests.length, 1)
})

test('同一批其他句可以使用释放的额度，重发前重新检查当日限额', async (t) => {
  const { api, requests, invoke, usage } = await fixture(t, custom, ({ body }) =>
    body.text === '雨。' ? success() : after(1),
  )
  await api.transaction((d) => {
    d.limit = 0.0002
  })
  api.waitForLimit = async () => {
    assert.equal((await invoke({ text: '雨。' })).costMicros, 200)
  }
  const result = await invoke()
  assert.match(result.error, /费用上限/)
  assert.equal(result.costMicros, 0)
  assert.equal(requests.length, 2)
  const u = await usage()
  assert.equal(u.calls, 1)
  assert.equal(u.spend, 0.0002)
})
