import test from 'node:test'
import assert from 'node:assert/strict'
import { safeContext, chatInput, outlineResult } from '../shell/scene-context.cjs'
import { castChapter } from '../ui/casting.mjs'
import {
  suspicious,
  markBatch,
  needsOutline,
  recheck,
  priorEvents,
  relevantActors,
  scriptContext,
} from '../ui/script-context.mjs'

test('renewed series context follows current volume order, keeps two completed summaries per volume, and prioritizes aliases', async () => {
  const volumes = [4, 1, 3, 5, 2].map((id) => ({
    id,
    series: '雨夜',
    volume: id,
    count: 10,
    hidden: id === 4,
  }))
  const current = volumes.find((b) => b.id === 5)
  const books = Object.fromEntries(
    volumes.map(({ id }) => [
      id,
      { scenes: [1, 3, 2].map((chapter) => ({ chapter, event: id + '-' + chapter })) },
    ]),
  )
  assert.deepEqual(priorEvents(current, volumes, books), ['2-2', '2-3', '3-2', '3-3'])
  volumes.find((b) => b.id === 3).volume = 7
  assert.deepEqual(priorEvents(current, volumes, books), ['1-2', '1-3', '2-2', '2-3'])
  const actors = Array.from({ length: 36 }, (_, i) => ({ role: '角色' + i }))
  actors[35].aliases = ['小云']
  const lines = [{ text: '小云登上了渡船。', role: '旁白' }]
  assert.equal(relevantActors(actors, lines, { history: [] })[0].role, '角色35')
  const saved = { books: {} }
  const context = scriptContext({
    call: async (method, p) => {
      if (method === 'library') return { books: volumes }
      if (p.data) Object.assign(saved, p.data)
      return saved
    },
    casting: { profileList: () => actors },
    prefs: {},
  })
  await context.load()
  for (const chapter of [3, 1, 2])
    await context.complete({ book: volumes.at(-1), chapter }, '夜航' + chapter)
  const payload = await context.prepare({ book: current, chapter: 1, cues: lines })
  assert.deepEqual(safeContext(payload).events, ['夜航2', '夜航3'])
  assert.equal(safeContext(payload).actors[0].role, '角色35')
  assert.equal(safeContext(payload).captureEvent, undefined)
})

test('model context contains only script data and never forwards routing, accounting or credentials', () => {
  const ctx = {
    actors: [
      {
        role: '柳七',
        aliases: ['阿七'],
        identity: '渡船人',
        voice: 'private-value',
        profileId: 'private-value',
      },
    ],
    terms: [{ from: '河', to: 'river' }],
    following: ['后文', { text: 'private-value' }, '第3句', '第4句', 'private-value'],
    book: 2,
    batchId: 'private-value',
    key: 'private-value',
    protect: true,
  }
  const payload = chatInput([{ id: 1, text: '“走吧。”', role: '对白' }], { context: ctx }, '台本')
  assert.equal(payload.content.includes('private-value'), false)
  const parsed = JSON.parse(payload.content)
  assert.equal(parsed.context.actors[0].aliases[0], '阿七')
  assert.match(payload.instructions, /旁白/)
  assert.deepEqual(parsed.context.following, ['后文', '第3句', '第4句'])
  assert.equal(safeContext({ voice: 'x' }), null)
  assert.throws(() => outlineResult('{"text":"bad"}'))
  assert.deepEqual(outlineResult('{"summary":"船离岸了。","extra":1}'), { summary: '船离岸了。' })
})
test('one review per batch targets questionable dialogue and preserves other lines', async () => {
  const lines = [
    { id: 1, text: '“到哪里？”', role: '对白' },
    { id: 2, text: '她抬头。', role: '旁白' },
    { id: 3, text: '“到前面。”', role: '对白' },
    { id: 4, text: '“小叶，过来。”', role: '对白' },
  ]
  const results = lines.map((c) => ({ id: c.id, role: c.role === '旁白' ? c.role : '小叶' }))
  let calls = 0
  const final = await recheck({
    lines,
    results,
    context: { protect: true },
    run: async (cues, ctx) => {
      calls++
      assert.equal(ctx.recheck, true)
      assert.deepEqual(
        cues.map((c) => c.id),
        [1, 3, 4],
      )
      return [{ id: 3, role: '阿莲' }]
    },
  })
  assert.equal(calls, 1)
  assert.equal(final[1].role, '旁白')
  assert.equal(final[2].role, '阿莲')
  assert.equal(suspicious(lines).size, 0)
})
test('empty marking replies shrink the batch once and commit only the paid and returned rows in order', async () => {
  const cues = Array.from({ length: 5 }, (_, i) => ({ id: i + 1, text: '提灯。', role: '旁白' }))
  const data = { book: { id: 3 }, chapter: 1, context: { protect: true }, cues }
  const run = async (errors) => {
    const sent = [],
      saved = [],
      held = []
    const options = {
      data,
      stopped: () => false,
      confirm: () => true,
      reserve: (n) => held.push(n),
      request: async (method, p) => {
        if (method === 'open') return data
        if (method === 'updateCues') {
          saved.push(...p.cues.map((c) => c.id))
          return p
        }
        if (p.op === 'state')
          return { chat: { url: 'https://fixture.example.invalid' }, revision: 2 }
        if (p.op === 'plan') return { cost: p.cues.length, sizes: [p.cues.length] }
        sent.push(p.cues.map((c) => c.id))
        if (errors.length) throw Error(errors.shift())
        return p.cues
      },
    }
    let failure
    try {
      await castChapter(options)
    } catch (error) {
      failure = error.message
    }
    return { sent, saved, held, failure }
  }
  const empty = '语言模型返回空标注。'
  assert.deepEqual(await run([empty]), {
    sent: [
      [1, 2, 3, 4, 5],
      [1, 2],
      [3, 4, 5],
    ],
    held: [5, 2, 3],
    saved: [1, 2, 3, 4, 5],
    failure: undefined,
  })
  assert.deepEqual(await run([empty, empty]), {
    sent: [
      [1, 2, 3, 4, 5],
      [1, 2],
    ],
    held: [5, 2],
    saved: [],
    failure: empty,
  })
  assert.deepEqual((await run(['网络超时'])).sent, [[1, 2, 3, 4, 5]])
  assert.deepEqual(await run(['台本无法解析，标注在中途截断。']), {
    sent: [[1, 2, 3, 4, 5], [1, 2], [3, 4], [5]],
    held: [5, 2, 2, 1],
    saved: [1, 2, 3, 4, 5],
    failure: undefined,
  })
})
test('repeated truncation stops at three retries or an eight-line batch without advancing context', async () => {
  const lines = Array.from({ length: 160 }, (_, id) => ({ id, text: String(id) }))
  for (const [size, expected] of [
    [144, [144, 72, 36, 18]],
    [32, [32, 16, 8]],
    [1, [1]],
  ]) {
    const sent = []
    await assert.rejects(
      markBatch({
        lines,
        start: 2,
        size,
        context: {},
        invoke: async (op, cues, ctx) => {
          assert.equal(cues[0].id, 2)
          assert.equal(ctx.following[0], String(2 + cues.length))
          sent.push(cues.length)
          throw Error('台本无法解析，标注在中途截断。')
        },
      }),
      /截断/,
    )
    assert.deepEqual(sent, expected)
  }
})
test('long chapters are outlined before batches, with per-call reservations, recent context and hand edits preserved', async () => {
  const cues = Array.from({ length: 109 }, (_, i) => ({
    id: i + 1,
    text: '“晚安。”',
    role: '对白',
  }))
  const data = { cues, book: { id: 9 }, chapter: 5, context: { protect: true } }
  const calls = [],
    held = []
  assert.equal(needsOutline(cues.slice(0, 108)), false)
  const request = async (method, p) => {
    if (method === 'open') return data
    if (method === 'updateCues') return p
    if (p.op === 'state') return { chat: { url: 'https://example.invalid' }, revision: 2 }
    if (p.op === 'planOutline') return { cost: 0.5, sizes: [109] }
    if (p.op === 'plan')
      return { cost: 0.1, sizes: p.cues.length === 109 ? [40, 40, 29] : [p.cues.length] }
    calls.push(p.op)
    if (p.op === 'outline') return { summary: '渡口的送别。' }
    assert.equal(p.context.summary, '渡口的送别。')
    if (p.cues[0].id !== 1) assert.equal(p.context.history.length, 8)
    if (p.cues.at(-1).id < 109) assert.equal(p.context.following.length, 4)
    return p.cues.map(({ id }) => ({ id, role: '阿莲' }))
  }
  const changes = await castChapter({
    data,
    request,
    confirm: () => true,
    stopped: () => false,
    reserve: (cost) => held.push(cost),
  })
  assert.equal(changes.length, 109)
  assert.deepEqual(calls, ['outline', 'analyze', 'analyze', 'analyze'])
  assert.deepEqual(held, [0.5, 0.1, 0.1, 0.1])
})
