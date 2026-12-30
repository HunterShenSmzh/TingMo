import test from 'node:test'
import assert from 'node:assert/strict'
import { createWorkshop } from '../shell/sound-workshop.cjs'

const library = [
  { id: 'rain', kind: 'beds', tags: ['大雨'] },
  { id: 'forest', kind: 'beds', tags: ['树林'] },
  { id: 'calm', kind: 'music' },
  { id: 'tense', kind: 'music' },
  { id: 'knockA', kind: 'shots', family: 'knock', tags: ['敲门'] },
  { id: 'knockB', kind: 'shots', family: 'knock', tags: ['敲门'] },
  { id: 'sting', kind: 'stings' },
]
const first = { book: 4, chapter: 1 }
const second = { book: 4, chapter: 2 }
const cues = [
  { id: 11, role: '旁白', text: '她在大雨里敲门。', durationMs: 1200, pauseMs: 300 },
  { id: 12, role: '顾先生', text: '是你吗？', durationMs: 2000, pauseMs: 0 },
  { id: 13, role: '林阿姨', text: '我回来取伞。', durationMs: 1000, pauseMs: 0 },
]
const edition = { directed: true, effects: true, scene: 'auto', score: 'auto' }
const event = (kind, id, line = 1, changes = {}) => ({
  kind,
  id,
  line,
  fraction: 0,
  span: 0,
  offset: 0,
  depth: 1,
  ...changes,
})
const music = event('music', 'tense')
const scene = event('beds', 'forest', 1, { span: 10000 })
const hit = event('shots', 'knockA', 2, { fraction: 0.5, offset: -100, depth: 3 })
const selection = [music, scene, hit]
const ids = (plan) => plan.events.map((e) => e.id)
const clone = (obj) => JSON.parse(JSON.stringify(obj))

// The stand-ins model just the data crossing IPC. In particular a read cannot
// mutate storage, and there is no model, synthesis or browser service to call.
function harness() {
  const records = new Map()
  const key = ({ book, chapter }) => book + '/' + chapter
  let settings = {}
  const catalog = { version: 'v1', assets: clone(library), packs: [] }
  const scripts = new Map([
    [key(first), clone(cues)],
    [key(second), [{ ...cues[0], text: '她再次敲门。' }, cues[1]]],
  ])
  const writes = []
  const packs = {
    file: (id) => (catalog.assets.some((item) => item.id === id) ? 'verified/' + id : ''),
    async call(p) {
      assert.equal(p.action, 'state')
      return clone(catalog)
    },
  }
  async function request(method, p) {
    if (method === 'workState') {
      assert.equal(p.name, 'immersion')
      if (p.data) settings = clone(p.data)
      return clone(settings)
    }
    if (method === 'open') {
      assert.equal(p.readOnly, true)
      assert.equal(p.mode, 'peek')
      return { cues: clone(scripts.get(key(p))) }
    }
    assert.equal(method, 'soundPlan')
    if (p.action === 'gaps')
      return { gaps: [...records.values()].flatMap((rec) => rec.summary.gaps) }
    if (p.action === 'put') {
      records.set(key(p), clone(p))
      writes.push(key(p))
      return { ok: true }
    }
    assert.equal(p.action, 'get')
    const history = [...records.values()]
      .filter((rec) => rec.book === p.book && rec.chapter < p.chapter)
      .sort((a, b) => b.chapter - a.chapter)
      .map((rec) => rec.summary)
    return clone({ data: records.get(key(p))?.data, history })
  }
  const start = () => createWorkshop({ packs, request })
  const api = start()
  const call = (action, params = {}) => api.call({ ...first, action, ...params })
  const save = async (action, params = {}) => {
    const { revision } = await call('plan', params)
    return call(action, { revision, ...params })
  }
  return { call, save, start, api, catalog, scripts, records, writes }
}

test('mixer defaults off, pure voice retains settings, only catalog changes invalidate export choices', async () => {
  const { call, start, catalog } = harness()
  const { settings, revision } = await call('state')
  assert.deepEqual(settings, {
    effects: false,
    scene: '',
    score: '',
    directed: false,
    pureVoice: false,
    effectsVolume: 0.5,
    sceneVolume: 0.14,
    scoreVolume: 0.08,
  })
  const fixed = await call('settings', {
    settings: {
      ...edition,
      pureVoice: true,
      score: 'tense',
      scoreVolume: 0.19,
      sceneVolume: 0,
      effectsVolume: 2,
      path: 'ignore',
    },
  })
  assert.deepEqual(fixed, {
    ...settings,
    ...edition,
    pureVoice: true,
    score: 'tense',
    scoreVolume: 0.19,
    sceneVolume: 0,
  })
  assert.deepEqual((await start().state()).settings, fixed)
  assert.equal((await call('state')).revision, revision)
  catalog.version = 'v2'
  assert.notEqual((await call('state')).revision, revision)
  const invalid = await call('settings', {
    settings: { score: '../outside', scene: 'http://invalid', directed: 'true' },
  })
  assert.deepEqual(invalid, settings)
  await assert.rejects(call('unknown'), /未知/)
})

test('local matching is read-only and stored scene hints attach by cue ID, not array position', async () => {
  const { call, writes } = harness()
  assert.deepEqual(ids(await call('plan')), ['rain', 'knockA'])
  assert.equal(writes.length, 0)
  const marked = await call('marks', {
    marks: [
      { id: 11, scene: 'forest', score: 'tense' },
      { id: 13, scene: 'none' },
      { id: 0, scene: 'rain' },
    ],
  })
  assert.equal(marked.marked, true)
  assert.deepEqual(ids(marked), ['forest', 'tense', 'knockA', ''])
  assert.equal(marked.events.at(-1).line, 3)
  assert.deepEqual(await call('plan'), marked)
  assert.equal(writes.length, 1)
})

test('manual edits, including an intentionally empty chapter, override AI and reset independently', async () => {
  const { call, save, start, writes } = harness()
  await call('settings', { settings: edition })
  const paid = await save('directed', { events: selection })
  assert.equal(paid.hasAI, true)
  assert.deepEqual(ids(paid), ['tense', 'forest', 'knockA'])
  const manual = await save('manual', {
    events: [event('shots', 'knockA', 2), event('shots', 'knockA')],
  })
  assert.equal(manual.manual, true)
  assert.ok(manual.events.every((x) => x.manual))
  assert.deepEqual(ids(manual), ['knockA', 'knockA'])
  assert.equal(manual.events[0].line, 1)
  await call('settings', { settings: { ...edition, directed: false } })
  assert.deepEqual(ids(await start().call({ ...first, action: 'plan' })), ids(manual))
  const empty = await save('manual', { events: [] })
  assert.equal(empty.manual, true)
  assert.deepEqual(empty.events, [])
  assert.deepEqual((await call('plan')).events, [])
  const fallback = await save('reset')
  assert.equal(fallback.manual, false)
  assert.deepEqual(ids(fallback), ['rain', 'knockA'])
  await call('settings', { settings: edition })
  assert.deepEqual(ids(await call('plan')), ids(paid))
  assert.deepEqual(writes, ['4/1', '4/1', '4/1', '4/1'])
})

test('a pack upgrade preserves paid IDs, removed tracks never leak into the plan and can return', async () => {
  const { call, save, catalog } = harness()
  await call('settings', { settings: edition })
  await save('directed', { events: selection })
  catalog.version = 'v2'
  catalog.assets.unshift({ kind: 'beds', id: 'env_clock' })
  assert.deepEqual(ids(await call('plan')), ['tense', 'forest', 'knockA'])
  await save('manual', { events: [scene, hit] })
  catalog.assets = catalog.assets.filter((a) => a.id !== 'forest')
  const partial = await call('plan')
  assert.equal(partial.missing, 1)
  assert.deepEqual(ids(partial), ['knockA'])
  catalog.assets = clone(library)
  assert.deepEqual(ids(await call('plan')), ['forest', 'knockA'])
  await save('reset')
  assert.deepEqual(ids(await call('plan')), ['tense', 'forest', 'knockA'])
})

test('scene carry, role themes and local variant rotation use only valid summaries and current roles', async () => {
  const { call, save, records } = harness()
  await call('settings', { settings: edition })
  await save('directed', { events: selection })
  const { data, summary } = records.get('4/1')
  assert.doesNotMatch(JSON.stringify({ data, summary }), /顾先生|林阿姨|取伞|敲门/)
  const next = await call('plan', second)
  assert.equal(next.memory.scene, 'forest')
  assert.equal(next.memory.score, 'tense')
  assert.deepEqual(next.memory.themes, { 顾先生: 'tense' })
  assert.deepEqual(next.memory.recent, ['knockA'])
  assert.deepEqual(next.memory.lastTakes, { knock: 'knockA' })
  assert.deepEqual(ids(next), ['forest', 'tense', 'knockB'])
  assert.deepEqual(await call('plan', second), next)
})

test('only saved valid requests contribute gap labels, reads and manual edits do not inflate counts', async () => {
  const { call, save, writes } = harness()
  const gap = { name: '木门  响声', kind: 'shots', filtered: true }
  await save('directed', {
    events: selection,
    gaps: [
      gap,
      gap,
      { kind: 'bad', name: 'x' },
      ...Array.from({ length: 9 }, (_, i) => ({ kind: 'beds', name: '候选' + i })),
    ],
  })
  await call('plan')
  const { gaps } = await call('gaps')
  assert.equal(gaps.length, 6)
  assert.deepEqual(gaps[0], { ...gap, name: '木门 响声' })
  assert.equal(writes.length, 1)
  await save('manual', { events: [music] })
  assert.deepEqual((await call('gaps')).gaps, gaps)
  await save('directed', { events: selection, gaps: [] })
  assert.deepEqual((await call('gaps')).gaps, [])
})

test('catalog validation and optimistic revision checks reject malformed and racing submissions', async () => {
  const { call, writes, scripts } = harness()
  const { revision } = await call('plan')
  for (const item of [
    event('shots', '..'),
    event('shots', 'forest'),
    event('shots', ''),
    event('music', 'tense', 4),
  ])
    await assert.rejects(call('manual', { events: [item], revision }), /音库|台词/)
  await assert.rejects(call('manual', { events: [music] }), /重新/)
  assert.equal(writes.length, 0)
  const results = await Promise.allSettled([
    call('manual', { revision, events: [music] }),
    call('directed', { revision, events: [scene] }),
  ])
  assert.deepEqual(
    results.map((r) => r.status),
    ['fulfilled', 'rejected'],
  )
  assert.deepEqual(ids(await call('plan')), ['tense'])
  const stale = results[0].value
  scripts.get('4/1')[0].text = '台本已修改。'
  await assert.rejects(call('reset', { revision: stale.revision }), /更新|重新/)
  assert.equal((await call('plan')).manual, false)
  assert.equal(writes.length, 1)
})

test('manual events reject invalid controls and conflicting triggers but allow closely spaced actions', async () => {
  const { save } = harness()
  const short = event('stings', 'sting', hit.line, { fraction: hit.fraction, offset: hit.offset })
  await assert.rejects(save('manual', { events: [hit, short] }), /重叠/)
  for (const invalid of [{ fraction: -1 }, { offset: 1501 }, { depth: 0 }, { span: -1 }]) {
    await assert.rejects(save('manual', { events: [{ ...hit, ...invalid }] }), /范围/)
  }
  const result = await save('manual', { events: [hit, { ...short, offset: hit.offset + 50 }] })
  assert.equal(result.events.length, 2)
})

test('export uses existing paid events even with AI off, honors manual priority and retimes from actual audio', async () => {
  const { api, save, call, writes } = harness()
  await call('settings', { settings: { ...edition, directed: false, pureVoice: true } })
  await save('directed', { events: selection })
  const render = (lines) => api.mix(4, 1, lines, edition)
  const tracks = await render(cues)
  assert.deepEqual(tracks.map((row) => row.id).sort(), ['forest', 'knockA', 'tense'])
  assert.equal(tracks.find((row) => row.id === 'knockA').atMs, 2400)
  assert.ok(tracks.every((row) => row.file === 'verified/' + row.id))
  const retake = clone(cues)
  retake[1].durationMs = 1000
  assert.equal((await render(retake)).find((row) => row.id === 'knockA').atMs, 1900)
  assert.equal(writes.length, 1)
  await save('manual', { events: [event('stings', 'sting')] })
  const manual = await api.mix(4, 1, cues, { effects: true })
  assert.deepEqual(
    manual.map((row) => row.id),
    ['sting'],
  )
  assert.equal(writes.length, 2)
})
