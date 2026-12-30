import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { palette, parseSound } from '../shell/services-sound.cjs'
import { soundSelection } from '../shell/services-sound-selection.cjs'
import { requestDirection, carrySoundMarks } from '../ui/services-sound.mjs'
import { reviewChanges } from '../ui/services-review.mjs'

const chat = {
  url: 'https://fixture.invalid/chat',
  model: 'studio',
  price: 1,
  outputPrice: 2,
  auth: 'Bearer',
  protocol: 'openai',
}

test('accepted scene changes cross batch boundaries, retain scene-only edits and ignore corrected dialogue', () => {
  const rows = [
    { id: 2, role: '旁白', mood: '自然' },
    { id: 4, role: '阿山', mood: '自然' },
  ]
  const original = new Map(rows.map((v) => [v.id, { ...v }]))
  const marks = new Map()
  const context = { soundHints: { scene: true, score: true, previousScore: 'calm' } }
  rows[0].soundMarks = [
    { id: 2, scene: 'rain', keepScene: true },
    { id: 4, score: 'tense' },
    { id: 7, scene: 'wind' },
  ]
  const next = carrySoundMarks(context, rows, marks)
  assert.equal(context.soundHints.previousScene, undefined)
  assert.equal(next.soundHints.previousScene, 'rain')
  assert.equal(next.soundHints.previousScore, 'calm')
  assert.deepEqual([...marks.keys()], [2])
  assert.deepEqual(
    reviewChanges(original, rows, false, marks).map((row) => row.id),
    [2],
  )
  const final = carrySoundMarks(
    next,
    [{ id: 9, role: '旁白', soundMarks: [{ id: 9, scene: 'none', score: 'tender' }] }],
    marks,
  )
  assert.equal(final.soundHints.previousScene, 'none')
  assert.equal(final.soundHints.previousScore, 'tender')
  assert.deepEqual([...marks.keys()], [2, 9])
})
const save = (api, config = chat, revision = 0, key) =>
  api.call({ op: 'save', kind: 'chat', config, revision, key })
const assets = [
  { kind: 'music', id: 'score_A', name: '晴川', seconds: 121, description: '平静' },
  { kind: 'music', id: 'score_B', name: '寒山' },
  { kind: 'beds', id: 'rain', name: '雨夜', tags: ['雨声'] },
  { kind: 'shots', id: 'hit_A', name: '敲门', family: '敲门', tags: ['叩门'] },
  { kind: 'shots', id: 'hit_B', name: '木门', family: '敲门', tags: ['敲门', '木门轻敲'] },
  { kind: 'stings', id: 'fear', name: '惊魂' },
]
const cues = [
  { text: '隐藏的原句', role: '仅作示例', analysisText: '', durationMs: 1100 },
  { text: '雨夜，他敲门。', role: '旁白', durationMs: 3600, voice: '不可上传音色' },
  { text: '第二次去敲门。', role: '阿山', durationMs: 1400 },
]
const memory = {
  scene: 'rain',
  score: 'score_B',
  themes: { 阿山: 'score_A', 前卷人物: 'score_A' },
  recent: ['hit_A', '不相关的编号'],
  lastTakes: { 敲门: 'hit_B' },
}
const params = { book: 1, batchId: 'book_1', cues, memory, revision: 1 }
const answer = {
  music: [{ id: 1, p: 2, a: '', dt: 0, z: 3 }],
  beds: [{ id: 3, p: 2, a: '雨夜', dt: 0.1, sec: 20, z: 4 }],
  shots: [
    { id: 4, p: 2, a: '敲门', dt: -0.1, z: 2 },
    { id: '4', p: 3, a: '敲门' },
  ],
  stings: [{ id: 5, p: 3, a: '第二次', z: 1 }],
  missing: [
    ['music', '远山笛声'],
    ['music', '远山笛声'],
    ['shots', '木门轻敲'],
    ['shots', '阿山跌倒'],
    ['beds', '第二次去敲门'],
    ['stings', '<X>'],
  ],
}
const json = (data = answer) =>
  Response.json({
    choices: [{ message: { content: JSON.stringify(data) }, finish_reason: 'stop' }],
    usage: { prompt_tokens: 100, completion_tokens: 120 },
  })

test('director quotes locally, confirms the filtered snapshot once and meters the independent script request', async (t) => {
  const { api, requests, file } = await serviceFixture(t, () => json())
  await save(api)
  await assert.rejects(api.call({ ...params, op: 'planDirection', assets }), /资源包/)
  api.soundAssets = () => assets
  const { quote, cost, count } = await api.call({ ...params, op: 'planDirection' })
  assert.equal(count, 2)
  assert.ok(cost > 0)
  const request = { ...params, op: 'directSound', quote }
  await assert.rejects(api.call(request), /确认/)
  await assert.rejects(api.call({ ...request, confirmed: true, cues: [cues[1]] }), /确认/)
  await assert.rejects(api.call({ ...request, confirmed: true, book: 10 }), /确认/)
  assert.equal(requests.length, 0)
  const { events, gaps } = await api.call({ ...request, confirmed: true })
  await assert.rejects(api.call({ ...request, confirmed: true }), /确认/)
  assert.equal(requests.length, 1)
  const { body } = requests[0]
  const data = JSON.parse(body.messages.at(-1).content)
  assert.equal(body.max_tokens, 27000)
  assert.equal(data.shots.split('|').length, 1)
  assert.match(data.music, /长配/)
  assert.deepEqual(data['前情参考'], {
    上章尾曲: 2,
    上章环境: 3,
    角色配乐参考: { 阿山: 1 },
    近期多次使用: [4],
  })
  assert.deepEqual(data['台本_段号p起秒预计秒数角色原文'], [
    [2, 1.1, 3.6, '旁白', '雨夜，他敲门。'],
    [3, 4.7, 1.4, '阿山', '第二次去敲门。'],
  ])
  assert.doesNotMatch(
    JSON.stringify(body),
    /隐藏的原句|仅作示例|前卷人物|不相关的编号|不可上传音色|score_A|hit_A|book_1/,
  )
  const shots = events.filter((e) => e.kind === 'shots')
  assert.deepEqual(
    shots.map((e) => e.id),
    ['hit_A', 'hit_B'],
  )
  assert.deepEqual(shots[0], {
    id: 'hit_A',
    kind: 'shots',
    line: 2,
    offset: -100,
    span: 0,
    fraction: 4 / 7,
    depth: 2,
  })
  assert.equal(events.find((e) => e.kind === 'beds').span, 15000)
  assert.deepEqual(gaps, [{ kind: 'music', name: '远山笛声', filtered: false }])
  const state = await api.call({ op: 'state' })
  assert.equal(state.usage.calls, 1)
  assert.equal(state.usage.spend, 0.00034)
  const ledger = JSON.parse(await readFile(file, 'utf8')).ledger
  assert.equal(ledger[0].kind, 'direction')
  assert.equal(ledger[0].batchId, 'book_1')
  assert.doesNotMatch(JSON.stringify(ledger), /阿山|敲门|远山笛声/)
})

test('director cannot invent files, move hits across tracks, select missing anchors or reuse filtered lines', () => {
  const snapshot = palette(cues, assets, memory)
  const invalid = [
    { p: 1, id: 4, a: '' },
    { p: 2, id: 2, a: '敲门' },
    { p: 2, id: 4, a: '敲门', dt: -2 },
    { p: 2, id: 4, a: '敲门', z: 5 },
    { p: 3, id: 4, a: '别处' },
    { p: 2, id: 'file:///x', a: '敲门' },
    { p: 2, id: 'hit_A', a: '敲门' },
  ]
  const blank = { music: [], beds: [], shots: [] }
  const parse = (raw) => parseSound(JSON.stringify(raw), snapshot)
  assert.throws(() => parse({ ...blank, shots: invalid }), /无效/)
  assert.throws(() => parse({ ...blank, shots: Array(513).fill({}) }), /无效/)
  assert.throws(() => parse({ shots: [] }), /无效/)
  assert.deepEqual(parse(blank), { events: [], gaps: [] })
  assert.equal(
    parse({ ...answer, shots: [...invalid, ...answer.shots, ...answer.shots] }).events.length,
    5,
  )
  assert.throws(() => palette([cues[0]], assets), /台本/)
  const gaps = parse({
    ...blank,
    missing: Array.from('甲乙丙丁戊己庚').map((v) => ['shots', v + '声']),
  }).gaps
  assert.equal(gaps.length, 6)
})

test('candidate limits, atmosphere, supported settings, family collapse and filtered demand use the local library', () => {
  const rooms = ['深夜冷清酒馆', '喧闹酒馆'].map((name, i) => ({
    id: 'room' + i,
    kind: 'beds',
    name,
    tags: ['酒馆'],
  }))
  const catalogue = [
    ...assets,
    ...rooms,
    ...Array.from({ length: 220 }, (_, i) => ({
      id: 'sh' + i,
      name: '敲门' + i,
      kind: 'shots',
      tags: ['敲门'],
    })),
    ...Array.from({ length: 90 }, (_, i) => ({
      id: 'bd' + i,
      name: '溪流' + i,
      kind: 'beds',
      tags: ['溪流'],
    })),
    ...Array.from({ length: 90 }, (_, i) => ({
      id: 'st' + i,
      name: '惊魂' + i,
      kind: 'stings',
      tags: ['惊魂'],
    })),
    { id: 'hypothetical', name: '按下警报', kind: 'shots' },
    { id: 'missing', name: '飞机起飞', kind: 'shots' },
  ]
  const text = '他敲门。深夜冷清的酒馆外有溪流声。惊魂未定。他没有按下警报。'
  const found = soundSelection([{ text }], catalogue)
  for (const [key, num] of Object.entries({ music: 2, beds: 30, shots: 150, stings: 50 }))
    assert.equal(found[key].length, num)
  assert.equal(found.shots.filter((v) => v.family === '敲门').length, 1)
  assert.ok(found.shots.every((v) => !['hypothetical', 'missing'].includes(v.id)))
  assert.equal(soundSelection([{ text: '深夜的酒馆冷冷清清。' }], rooms).beds[0].id, 'room0')
  assert.equal(soundSelection([{ text: '酒馆里挤满了欢呼的人群。' }], rooms).beds[0].id, 'room1')
  const snapshot = palette([{ text }], catalogue)
  assert.deepEqual(
    parseSound(
      JSON.stringify({ music: [], beds: [], shots: [], missing: [['shots', '飞机起飞']] }),
      snapshot,
    ).gaps,
    [{ kind: 'shots', name: '飞机起飞', filtered: true }],
  )
})

test('director uses the saved chat adapter, enables reasoning only on supported protocols and never exposes local routes', async (t) => {
  const valid = { music: [], shots: [], beds: [] }
  const { api, requests } = await serviceFixture(t, ({ body }) =>
    body.system
      ? Response.json({ content: [{ type: 'text', text: JSON.stringify(valid) }] })
      : json(valid),
  )
  api.soundAssets = async () => assets
  for (const [protocol, url] of [
    ['deepseek', 'https://api.deepseek.com/chat/completions'],
    ['mimo-chat', 'https://api.xiaomimimo.com/v1/chat/completions'],
    ['anthropic', chat.url],
    ['modern', chat.url],
  ]) {
    const { revision } = await save(
      api,
      { ...chat, protocol, url },
      requests.length,
      'fixture-credential',
    )
    const { quote } = await api.call({ ...params, revision, op: 'planDirection' })
    await api.call({ ...params, revision, quote, op: 'directSound', confirmed: true })
    const { body } = requests.at(-1)
    assert.equal(body.model, chat.model)
    assert.doesNotMatch(JSON.stringify(body), /fixture-credential/)
    assert.equal(
      body.thinking?.type,
      ['deepseek', 'mimo-chat'].includes(protocol) ? 'enabled' : undefined,
    )
    if (protocol === 'anthropic') {
      assert.match(body.system, /音乐/)
      assert.equal(body.messages[0].role, 'user')
    }
    if (protocol === 'modern') assert.equal(body.max_completion_tokens, 27000)
  }
})

test('a refused, over-budget or invalid direction does not submit a second request', async (t) => {
  const { api, requests } = await serviceFixture(t, () => json({ shots: [{ p: 30, id: 777 }] }))
  api.soundAssets = () => assets
  await save(api)
  const panel = {
    refresh: () => api.call({ op: 'state' }),
    call: (op, v) => api.call({ op, ...v }),
    yuan: String,
    ask: async (title, text) => {
      assert.match(text, /2 句/)
      return false
    },
  }
  assert.equal(await requestDirection(panel, params), null)
  assert.equal(requests.length, 0)
  await api.call({ op: 'save', kind: 'budget', revision: 1, config: { limit: 0.000001 } })
  await assert.rejects(requestDirection(panel, params, { approve: async () => true }), /上限/)
  assert.equal(requests.length, 0)
  await api.call({ op: 'save', kind: 'budget', revision: 2, config: { limit: 1 } })
  let sent = 0
  await assert.rejects(
    requestDirection(panel, params, {
      approve: async ({ cost }) => cost > 0,
      meteredCall: (method, p) => {
        assert.equal(method, 'services')
        sent++
        return api.call(p)
      },
    }),
    /无效/,
  )
  assert.equal(sent, 1)
  assert.equal(requests.length, 1)
  assert.equal((await panel.refresh()).usage.calls, 1)
})

test('scene hints are a typed optional addition to the script request, never an extra round trip', async (t) => {
  const rows = [
    { id: 13, text: '雨夜。', role: '旁白' },
    { id: 17, text: '“请进。”', role: '小王' },
    { id: 22, text: '雨停了。', role: '旁白' },
  ]
  const lines = rows.map(({ id, role }) => ({ id, role, mood: '自然' }))
  const scene = [
    [13, 'rain'],
    [13, 'wind'],
    [17, 'sea'],
    [19, 'forest'],
    [22, 'file:///x'],
    [22, 'none'],
  ]
  const { api, requests } = await serviceFixture(t, () => json({ lines, scene, score: [] }))
  const { revision } = await save(api)
  const soundHints = {
    scene: true,
    score: true,
    previousScene: 'night',
    previousScore: 'forbidden',
  }
  const spec = { revision, cues: rows }
  assert.equal((await api.call({ op: 'plan', ...spec, soundHints })).sizes.length, 1)
  assert.equal(requests.length, 0)
  const marked = await api.call({ op: 'analyze', ...spec, soundHints })
  assert.deepEqual(marked[0].soundMarks, [
    { id: 13, scene: 'rain', keepScene: true, keepScore: true },
    { id: 17, keepScene: true, keepScore: true },
    { id: 22, scene: 'none', keepScene: true, keepScore: true },
  ])
  assert.equal(requests.length, 1)
  const data = JSON.parse(requests[0].body.messages[1].content)
  assert.equal(data.previousScene, 'night')
  assert.equal(data.previousScore, 'none')
  for (const context of [undefined, { recheck: true, soundHints }]) {
    const result = await api.call({ op: 'analyze', ...spec, context })
    assert.deepEqual(result, lines)
    assert.doesNotMatch(JSON.stringify(requests.at(-1).body), /previousScene|previousScore/)
  }
})
