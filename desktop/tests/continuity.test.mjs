import test from 'node:test'
import assert from 'node:assert/strict'
import {
  continuousSynthesis,
  chaptersAhead,
  charge,
  reserveSample,
  retainedSpend,
} from '../ui/continuity.mjs'

const entry = () => ({
  book: 1,
  spent: 0,
  limit: 0.2,
  hosts: ['speech.invalid'],
  enabled: true,
  ahead: 2,
  revision: 7,
})
const quote = { host: 'speech.invalid', revision: 7, cost: 0.1, used: 0, limit: 2 }
const turn = () => new Promise((resolve) => setImmediate(resolve))
function chapter(book = 1, number = 1) {
  return {
    book: { id: book, series: '归途', volume: book },
    chapter: number,
    chapters: [{ number: 1 }, { number: 2, extraReason: '封面' }, { number: 3 }],
    cues: [1, 2, 3].map((id) => ({ id, text: '归船。' })),
  }
}
function setup(options = {}) {
  const calls = [],
    records = new Map(),
    data = chapter()
  let saved = { entries: options.entries ?? [entry()] }
  const enabled = options.online !== false
  const call = async (method, p) => {
    if (method === 'workState') {
      if (p.data) saved = p.data
      return structuredClone(saved)
    }
    if (method === 'open') return chapter(p.book, p.chapter)
    const key = [p.book, p.chapter, p.id].join('-')
    if (method === 'readCue') return records.get(key)
    assert.equal(method, 'speakCue')
    calls.push(key)
    await options.barrier?.()
    const result = { current: 'v' + key, previous: null, durationMs: 250, bytes: [] }
    records.set(key, result)
    return result
  }
  const voice = enabled ? '在线 · A' : '本机'
  const engine = continuousSynthesis({
    call,
    services: { refresh: async () => {}, estimate: () => quote },
    getSpeech: (c) => ({ voice, text: c.text, ...options.speech }),
    notify() {},
    book: () => data,
    prefs: options.prefs ?? { continuous: true },
    voices: () => [voice],
    busy: () => false,
  })
  return { engine, calls, data, spent: () => saved.entries[0].spent }
}
test('book allowance persists, is scoped by endpoint and supports a separately confirmed unlimited mode', () => {
  const state = entry()
  state.spent = charge(state, quote)
  assert.throws(() => charge(state, { ...quote, revision: 8 }), /重新确认/)
  assert.throws(() => charge(state, { ...quote, host: 'other.invalid' }), /重新确认/)
  assert.throws(() => charge(state, { ...quote, used: 2 }), /今日/)
  assert.throws(() => charge(state, { ...quote, cost: 0.100001 }), /累计/)
  assert.equal(charge({ ...state, limit: 0 }, { ...quote, cost: 0.7 }), 800000)
})
test('one dispatch for concurrent foreground and prefetch, durable allowance survives a restart', async () => {
  const { engine, calls, data, spent } = setup()
  assert.equal(engine.enabled(data), false)
  await engine.load()
  assert.equal(engine.enabled(data), true)
  assert.equal(engine.enabled(chapter(2)), false)
  const [a, b, c] = data.cues
  engine.prefetch(data, a)
  const result = await engine.ensure(data, b)
  assert.equal(result.current, 'v1-1-2')
  await engine.ensure(data, c)
  await turn()
  await engine.settle()
  assert.deepEqual(calls, ['1-1-2', '1-1-3'])
  assert.equal(spent(), 200000)
  await engine.load()
  await assert.rejects(engine.ensure(data, a), /累计/)
  assert.equal(calls.length, 2)
})
test('pause waits for one in-flight request and prevents a second request', async () => {
  const first = Promise.withResolvers()
  const { engine, calls, data } = setup({ barrier: () => first.promise })
  await engine.load()
  engine.prefetch(data, data.cues[0])
  await turn()
  const settled = engine.settle()
  first.resolve()
  await settled
  await turn()
  assert.deepEqual(calls, ['1-1-2'])
  assert.equal(data.cues[1].current, 'v1-1-2')
})
test('an ambiguous paid failure is not retried by upcoming prefetch ticks', async () => {
  const { engine, calls, data, spent } = setup({
    barrier: async () => {
      throw Error('超时')
    },
  })
  await engine.load()
  engine.prefetch(data, data.cues[0])
  await turn()
  engine.prefetch(data, data.cues[1])
  await assert.rejects(engine.ensure(data, data.cues[1]), /超时/)
  assert.equal(spent(), 100000)
  assert.deepEqual(calls, ['1-1-2'])
})
test('lookahead counts story chapters across visible volumes only with series scope', async () => {
  const data = chapter()
  const read = async (method, p) =>
    method === 'library'
      ? { books: [{ ...chapter(2).book, hidden: true }, chapter(3).book] }
      : chapter(p.book, p.chapter)
  const collect = async (state, prefs) => {
    const list = []
    for await (const next of chaptersAhead(data, state, prefs, read, () => true))
      list.push([next.book.id, next.chapter])
    return list
  }
  const series = { ...entry(), book: undefined, series: data.book.series }
  assert.deepEqual(await collect(entry(), { seriesContinuous: true }), [[1, 3]])
  assert.deepEqual(await collect(series, { seriesContinuous: true }), [
    [1, 3],
    [3, 1],
  ])
  assert.deepEqual(await collect({ ...series, ahead: 0 }, { seriesContinuous: true }), [
    [1, 3],
    [3, 1],
    [3, 3],
  ])
  assert.deepEqual(await collect(series, {}), [[1, 3]])
})
test('local prefetch reuses existing lines and does not charge', async () => {
  const { engine, calls, data, spent } = setup({ online: false })
  await engine.load()
  data.cues[2].current = 'prior'
  engine.prefetch(data, data.cues[0])
  await turn()
  await engine.settle()
  assert.deepEqual(calls, ['1-1-2', '1-3-1', '1-3-2', '1-3-3'])
  assert.equal(spent(), 0)
})
test('关闭本书连播会暂停授权，切换书籍、重启、恢复默认值不重开付费', async () => {
  const { engine, data, calls } = setup({ prefs: {} })
  await engine.load()
  assert.deepEqual(engine.plan(data), { continuous: true, seriesContinuous: true, custom: false })
  await engine.setPlan(data, 'continuous', false)
  await engine.load()
  assert.equal(engine.plan(data).continuous, false)
  assert.equal(engine.plan(chapter(2)).continuous, true)
  assert.equal(engine.enabled(data), false)
  engine.prefetch(data, data.cues[0])
  await assert.rejects(engine.ensure(data, data.cues[1]), /暂停/)
  await engine.setPlan(data, 'defaults')
  assert.equal(engine.plan(data).continuous, true)
  assert.equal(engine.enabled(data), false)
  assert.deepEqual(calls, [])
})
test('跨卷必须共享同一个生效的授权，关闭跨卷不恢复原有自动合成', async () => {
  const series = { ...entry(), book: undefined, series: '归途' }
  const { engine, data } = setup({ entries: [series] })
  await engine.load()
  assert.equal(engine.shared(data, chapter(2)), true)
  await engine.setPlan(data, 'seriesContinuous', false)
  assert.equal(engine.shared(data, chapter(2)), false)
  await engine.setPlan(data, 'seriesContinuous', true)
  assert.equal(engine.shared(data, chapter(2)), false)
  const separate = setup({ entries: [entry(), { ...entry(), book: 2 }] })
  await separate.engine.load()
  assert.equal(separate.engine.enabled(chapter(2)), true)
  assert.equal(separate.engine.shared(data, chapter(2)), false)
})
test('定时章数限制提前合成，遇到本书或下卷自选队列停止，不越过已有录音', async () => {
  const data = chapter()
  const series = { ...entry(), book: undefined, series: '归途', ahead: 0 }
  async function take(options) {
    const calls = []
    async function read(op, p) {
      if (op === 'library') return { books: [chapter(2).book] }
      calls.push([p.book, p.chapter, !!p.readOnly])
      return chapter(p.book, p.chapter)
    }
    for await (const ignored of chaptersAhead(
      data,
      series,
      { seriesContinuous: true },
      read,
      () => true,
      options,
    )) {
      assert.ok(ignored.cues.length)
    }
    return calls
  }
  assert.deepEqual(await take({ chapters: 1 }), [])
  assert.deepEqual(await take({ chapters: 2 }), [[1, 3, false]])
  assert.deepEqual(await take({ queued: (_, n) => n === 3 }), [])
  assert.deepEqual(await take({ queued: (b, n) => b.id === 2 && n === 1 }), [
    [1, 3, false],
    [2, 1, true],
  ])
})
test('角色制样首选与备用来源须独立确认、核对版本及累计上限，不能扩展配音权限', () => {
  const state = entry()
  const source = { host: 'voice.invalid', revision: 7, confirmed: true }
  state.spent = reserveSample(state, quote, 0.11, source)
  assert.equal(state.spent, 110000)
  assert.throws(
    () => reserveSample(state, quote, 0.1, { ...source, host: 'backup.invalid' }),
    /累计/,
  )
  assert.throws(() => reserveSample(state, quote, 0.01, { ...source, revision: 8 }), /确认/)
  assert.throws(() => reserveSample(state, quote, 0.01, { ...source, confirmed: false }), /确认/)
  assert.throws(() => reserveSample(state, quote, 0.01, { ...source, local: true }), /费用/)
  assert.throws(() => charge(state, { ...quote, host: source.host }), /重新确认/)
  assert.equal(reserveSample(state, quote, 0, { ...source, local: true }), state.spent)
  assert.deepEqual(state.hosts, ['speech.invalid'])
  assert.equal(retainedSpend({ spent: 100 }, state, false), 110000)
  assert.equal(retainedSpend(state, { spent: 100 }, false), 110000)
  assert.equal(retainedSpend(state, undefined, true), 0)
})
test('待补齐的独立角色或错误路由不会在自动合成中回落至默认音色', async () => {
  for (const speech of [{ pendingReader: true }, { voice: '本机', profileId: 'reader' }]) {
    const { engine, calls, data } = setup({ speech })
    await engine.load()
    await assert.rejects(engine.ensure(data, data.cues[0]), /尚未就绪/)
    assert.deepEqual(calls, [])
  }
})
