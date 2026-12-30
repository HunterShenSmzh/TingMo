import { test } from 'node:test'
import assert from 'node:assert/strict'
import { writeFile, readFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { mobileServiceDefaults } from '../shell/services.cjs'
import { encodeWave } from '../ui/pcm.mjs'
import { estimateRoutes, narratorVoice } from '../ui/services-routes.mjs'
import { matchVoices } from '../ui/services-casting.mjs'
import { mimoPreset, mimoDesign, mimoClone } from '../ui/services-reading.mjs'
import { speechRequest } from '../shell/services-audio.cjs'
import { takeRoute, matchTakes } from '../shell/recording-route.cjs'

const signal = Float32Array.from({ length: 48000 }, (_, i) => Math.sin(i * 0.081) * 0.12)
const wav = Buffer.from(encodeWave({ sampleRate: 24000, channels: [signal] }))
const stubKey = 'mock-only-test'
const voice = '在线 · 已授权样音'
const mimo = {
  url: 'https://api.xiaomimimo.com/v1/chat/completions',
  auth: 'Bearer',
  protocol: 'mimo',
  model: mimoClone,
  price: 0,
  voices: ['已授权样音'],
}
const fish = {
  url: 'https://api.fish.audio/v1/tts',
  auth: 'Bearer',
  protocol: 'fish',
  model: 's3-pro-free',
  price: 0,
  voices: ['已授权样音'],
  fishInline: true,
}
const hub = {
  url: 'http://127.0.0.1:8787',
  auth: 'Bearer',
  protocol: 'hub',
  model: 'breeze-tts',
  price: 0,
  voices: ['清朗温和的旁白'],
  autoCast: true,
  hubPin: true,
}
const save = (api, config, revision = 0) =>
  api.call({
    op: 'save',
    kind: 'speech',
    config,
    revision,
    key: config.protocol === 'hub' ? '' : stubKey,
  })
const source = '授权测试样音的逐字文本。'
const draft = (api, revision = 1) =>
  api.call({
    op: 'sampleImport',
    targetVoice: voice,
    bytes: wav,
    text: source,
    revision,
    confirmed: true,
  })
const attach = async (api, revision = 1) =>
  api.call({
    op: 'sampleAttach',
    ticket: (await draft(api, revision)).ticket,
    targetVoice: voice,
    revision,
    confirmed: true,
  })
const detach = (api, revision, selected = voice) =>
  api.call({ op: 'sampleDetach', targetVoice: selected, revision, confirmed: true })

function cast(api, config, cues) {
  const actors = []
  const data = { book: { id: 2 }, chapter: 1, cues }
  const call = (op, p = {}) => api.call({ op, ...p })
  const deps = { call, refresh: () => call('state'), ask: async () => true, yuan: String }
  const options = {
    data,
    task: { batchId: 'test_batch' },
    actors,
    resolve: (b, role) => actors.find((a) => a.role === role) || { ...config[role], role },
    bind: async (b, role, value) => actors.push({ role, ...value }),
    stopped: () => false,
    reserve: async () => {},
    checkpoint: async () => {},
  }
  return { actors, run: (changes = {}) => matchVoices({ ...deps, ...changes }, options) }
}

const customReader = {
  protocol: 'custom',
  model: 'example',
  url: 'https://speech.example.invalid/test',
  auth: 'Bearer',
  format: 'wav',
  price: 0,
  voices: ['a', 'b'],
  autoCast: true,
  template: '{"input":"{{text}}","voice":"{{voice_id}}"}',
}
const customCues = [
  { id: 1, role: '阿青', text: '我来。' },
  { id: 2, role: '阿澄', text: '好。' },
]
test('custom casting uses unique IDs, never spends on an exhausted pool, and pauses when declined', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  const state = await save(api, customReader)
  const first = cast(api, {}, customCues)
  assert.equal(await first.run({ ask: async () => false }), false)
  assert.equal(first.actors.length, 0)
  assert.equal(await first.run(), true)
  assert.deepEqual(
    first.actors.map((a) => a.voice),
    ['在线 · a', '在线 · b'],
  )
  const few = await save(api, { ...customReader, voices: ['a'] }, state.revision)
  await assert.rejects(cast(api, {}, customCues).run(), /独立音色不足/)
  await save(api, { ...customReader, template: '{"text":"{{input}}"}' }, few.revision)
  await assert.rejects(cast(api, {}, customCues).run(), /独立音色不足/)
  assert.equal(requests.length, 0)
})
test('custom descriptions feed only enabled template slots and preserve line overrides and legacy take signatures', async (t) => {
  const { api, requests } = await serviceFixture(t, () => new Response(wav))
  const config = {
    ...customReader,
    voices: ['base'],
    prompt: '通用指令',
    template: '{"input":"{{text}}","voice":"{{voice}}","hint":"{{prompt}}","tone":"{{style}}"}',
  }
  const state = await save(api, config)
  const test = cast(api, {}, customCues)
  assert.equal(await test.run(), true)
  assert.notEqual(test.actors[0].brief, test.actors[1].brief)
  assert.equal(requests.length, 0)
  assert.deepEqual(state.routes[0].briefFields, ['prompt', 'style'])
  const line = { voice: '在线 · base', text: '自写测试句。', serviceRevision: state.revision }
  const input = takeRoute(line).input
  const marked = { ...line, actorBrief: test.actors[0].brief }
  await assert.rejects(api.render({ ...marked, actorBrief: 'Bearer untrusted' }), /模板参数/)
  assert.equal(requests.length, 0)
  assert.deepEqual(
    matchTakes([
      { input, speech: marked },
      { input, speech: { ...line, actorBrief: '' } },
    ]),
    [false, true],
  )
  await api.render(marked)
  assert.equal(requests[0].body.hint, '通用指令。' + test.actors[0].brief)
  assert.equal(requests[0].body.tone, test.actors[0].brief)
  await api.render({ ...marked, prompt: '逐句覆盖', style: '手工' })
  assert.equal(requests[1].body.hint, '逐句覆盖')
  assert.equal(requests[1].body.tone, '手工')
  const off = await save(api, { ...config, autoCast: false }, state.revision)
  await api.render({ ...marked, serviceRevision: off.revision })
  assert.equal(requests[2].body.hint, '通用指令')
  assert.equal(requests[2].body.tone, '')
  assert.equal(off.routes[0].briefFields, undefined)
})
test('custom reference templates can fill missing voices from explicitly approved system samples', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  api.narrator = { voices: async () => ['测试声'], render: async () => wav }
  const cfg = {
    ...customReader,
    voices: ['样音'],
    template: '{"input":"{{text}}","audio":"{{reference_audio}}"}',
  }
  const state = await save(api, cfg)
  const local = await api.call({ op: 'sampleLocal', revision: state.revision })
  await api.call({
    op: 'sampleSources',
    revision: state.revision,
    suggest: true,
    primary: { profileId: local.id, routeScope: local.scope, voice: local.voices[0] },
  })
  const test = cast(api, {}, customCues.slice(0, 1))
  assert.equal(await test.run(), true)
  assert.deepEqual(
    test.actors.map((a) => a.voice),
    ['在线 · 样音'],
  )
  assert.equal(requests.length, 0)
  const current = await api.call({ op: 'state' })
  assert.deepEqual(current.routes[0].references, ['在线 · 样音'])
  await detach(api, current.revision, '在线 · 样音')
})
test('custom per-minute holds correct to decoded duration, with failed replies still reserved', async (t) => {
  const { api, requests, open } = await serviceFixture(
    t,
    () => new Response(requests.length === 1 ? wav : 'bad'),
  )
  const cfg = { ...customReader, metering: 'AUDIO', price: 3, reserveSeconds: 5 }
  for (const reserveSeconds of [undefined, 0, -1, 2.5, 3601])
    await assert.rejects(save(api, { ...cfg, reserveSeconds }), /预留/)
  const state = await save(api, cfg)
  const line = {
    text: '短。',
    voice: '在线 · a',
    serviceRevision: state.revision,
    book: 4,
    skipCache: true,
  }
  const estimate = estimateRoutes(state, [line, line])
  assert.equal(estimate.cost, 0.5)
  await api.render(line)
  assert.deepEqual(requests[0].body, { input: '短。', voice: 'a' })
  const first = (await api.call({ op: 'usage', book: 4 })).rows[0]
  assert.equal(first.unit, 'milliseconds')
  assert.equal(first.units, 2000)
  assert.equal(first.local, 1)
  assert.equal(first.spend, 0.1)
  await assert.rejects(api.render(line))
  const reopened = open()
  const last = (await reopened.call({ op: 'usage', book: 4 })).rows[0]
  assert.equal(last.units, 7000)
  assert.equal(last.spend, 0.35)
  assert.equal(last.pending, 0.25)
  assert.equal(last.unknown, 1)
  const limited = await reopened.call({
    op: 'save',
    kind: 'budget',
    config: { limit: 0.55 },
    revision: state.revision,
  })
  await assert.rejects(reopened.render({ ...line, serviceRevision: limited.revision }), /上限/)
  assert.equal(requests.length, 2)
})
test('custom profiles use independent per-request, per-character and disabled rates', async (t) => {
  const { api, requests } = await serviceFixture(t, () => new Response(wav))
  const cfg = { ...customReader, price: 0.2, metering: 'CALL' }
  await assert.rejects(save(api, { ...cfg, metering: 'other' }), /计费方式/)
  await assert.rejects(save(api, { ...cfg, metering: 'NONE' }), /单价/)
  const active = await save(api, { ...customReader, price: 1 })
  const next = await api.call({
    op: 'save',
    kind: 'speech',
    profileName: '按请求',
    confirmed: true,
    revision: active.revision,
    config: cfg,
  })
  const line = {
    text: '甲乙丙丁',
    voice: '在线 · a',
    serviceRevision: next.revision,
    skipCache: true,
  }
  const perCall = { ...line, profileId: next.profiles[0].id }
  assert.equal(estimateRoutes(next, [line, perCall]).cost, 0.2004)
  await api.render(line)
  await api.render(perCall)
  const { rows } = await api.call({ op: 'usage' })
  assert.equal(rows.find((r) => r.unit === 'requests').units, 1)
  assert.equal(rows.find((r) => r.unit === 'characters').spend, 0.0004)
  const off = await save(api, { ...cfg, price: 0, metering: 'NONE' }, next.revision)
  assert.equal(off.sampleBatchRoutes.includes(''), false)
  assert.equal(estimateRoutes(off, [{ ...line, serviceRevision: off.revision }]).cost, 0)
  assert.equal(requests.length, 2)
})

test('a narrator is bound only to an authorized sample and survives restart, but never replacement or release', async (t) => {
  const { api, open, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  const profile = { ...mimo, voices: [...mimo.voices, '其他音色'] }
  await save(api, profile)
  const bound = await attach(api)
  const op = {
    op: 'sampleNarrator',
    targetId: '',
    targetVoice: voice,
    revision: 2,
    confirmed: true,
    clear: false,
    routeScope: bound.routes[0].scope,
  }
  for (const change of [
    { revision: 1 },
    { confirmed: false },
    { routeScope: 'other' },
    { emotion: true },
    { targetVoice: '在线 · 其他音色' },
    { clear: true },
  ])
    await assert.rejects(api.call({ ...op, ...change }))
  const assigned = await api.call(op)
  assert.ok(!Object.hasOwn(assigned.speech, 'narratorRef'))
  assert.equal(assigned.routes[0].narratorVoice, voice)
  assert.equal(narratorVoice(assigned, '旁白', '系统'), voice)
  assert.equal(narratorVoice(assigned, '对白', '系统'), '系统')
  assert.equal(narratorVoice(assigned, '人物', '系统'), '系统')
  assert.equal(narratorVoice(assigned, '旁白', '系统', 'absent'), '系统')
  const fresh = open()
  const restored = await fresh.call({ op: 'state' })
  assert.equal(narratorVoice(restored, '旁白', '系统'), voice)
  const changed = await fresh.call({
    op: 'save',
    kind: 'speech',
    revision: 3,
    config: { ...profile, price: 0.7 },
  })
  assert.equal(changed.routes[0].narratorVoice, voice)
  const removed = await fresh.call({ ...op, revision: 4, clear: true })
  assert.equal(narratorVoice(removed, '旁白', '系统'), '系统')
  assert.deepEqual(removed.routes[0].references, [voice])
  await fresh.call({ ...op, revision: 5 })
  const replaced = await attach(fresh, 6)
  assert.equal(narratorVoice(replaced, '旁白', '系统'), '系统')
  await fresh.call({ ...op, revision: 7 })
  const detached = await detach(fresh, 8)
  assert.equal(narratorVoice(detached, '旁白', '系统'), '系统')
  assert.equal(requests.length, 0)
})

test('default narration follows its own archived profile without replacing the current service', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  await save(api, fish)
  await attach(api)
  const saved = await api.call({
    op: 'profileSave',
    kind: 'speech',
    revision: 2,
    name: '档案',
    confirmed: true,
  })
  const route = saved.routes[1]
  const result = await api.call({
    op: 'sampleNarrator',
    revision: 3,
    targetId: route.id,
    targetVoice: voice,
    routeScope: route.scope,
    confirmed: true,
    clear: false,
  })
  assert.equal(narratorVoice(result, '旁白', '系统'), '系统')
  assert.equal(narratorVoice(result, '旁白', '系统', route.id), voice)
  const chosen = await api.call({
    op: 'profileApply',
    kind: 'speech',
    id: route.id,
    revision: 4,
    confirmed: true,
  })
  assert.equal(narratorVoice(chosen, '旁白', '系统'), voice)
  const switched = await save(api, mimo, 5)
  assert.equal(narratorVoice(switched, '旁白', '系统'), '系统')
  assert.equal(narratorVoice(switched, '旁白', '系统', route.id), voice)
  await api.call({
    op: 'sampleDetach',
    targetId: route.id,
    targetVoice: voice,
    revision: 6,
    confirmed: true,
  })
  assert.equal(requests.length, 0)
})

test('automatic casting reserves the dedicated narrator, honors manual roles and never assigns it to a new actor', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  await save(api, { ...mimo, autoCast: true, voices: [...mimo.voices, '对白样音'] })
  const state = await attach(api)
  await api.call({
    op: 'sampleNarrator',
    revision: 2,
    targetId: '',
    targetVoice: voice,
    routeScope: state.routes[0].scope,
    confirmed: true,
    clear: false,
  })
  const second = '在线 · 对白样音'
  const sample = await api.call({
    op: 'sampleImport',
    targetVoice: second,
    revision: 3,
    confirmed: true,
    bytes: wav,
    text: source,
  })
  await api.call({
    op: 'sampleAttach',
    targetVoice: second,
    ticket: sample.ticket,
    revision: 3,
    confirmed: true,
  })
  try {
    const cues = [
      { role: '旁白', text: '清风拂过。' },
      { role: '访问者', text: '你好。' },
    ]
    const group = cast(api, {}, cues)
    assert.equal(await group.run(), true)
    assert.deepEqual(
      group.actors.map((a) => [a.role, a.voice]),
      [['访问者', second]],
    )
    const manual = cast(api, { 旁白: { voice: '本机手选' }, 访问者: { voice: '已选声音' } }, cues)
    assert.equal(
      await manual.run({
        ask: async () => {
          throw new Error()
        },
      }),
      true,
    )
    assert.equal(manual.actors.length, 0)
    assert.equal(requests.length, 0)
  } finally {
    await detach(api, 4)
    await detach(api, 5, second)
  }
})

const identity = (source, index = 0) => ({
  profileId: source.id,
  routeScope: source.scope,
  voice: source.voices[index],
})
function systemVoices(api) {
  const spoken = []
  api.narrator = {
    voices: async () => ['本机甲', '本机乙', '本机乙', 'unsafe/name'],
    render: async (input, force) => {
      spoken.push({ input, force })
      const audio = Buffer.from(wav)
      if (input.voice === '本机乙') audio.writeInt16LE(1024, 44)
      return audio
    },
  }
  return spoken
}
test('Windows sample voices stay outside production routes, require explicit approval and render only stock text', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  const spoken = systemVoices(api)
  const local = await api.call({ op: 'sampleLocal', revision: 0 })
  assert.deepEqual(local.voices, ['本机 · 本机甲', '本机 · 本机乙'])
  assert.deepEqual((await api.call({ op: 'state' })).routes, [])
  const p = {
    ...identity(local),
    language: 'Chinese',
    revision: 0,
    narrator: true,
    text: '不送出的书中文字',
  }
  const plan = await api.call({ ...p, op: 'samplePlan' })
  assert(plan.local && plan.cost === 0)
  await assert.rejects(api.call({ ...p, op: 'sampleMake' }), /确认/)
  await assert.rejects(
    api.call({ ...p, op: 'sampleMake', confirmed: true, voice: '本机 · 未安装' }),
    /不可用/,
  )
  await assert.rejects(api.call({ ...p, op: 'samplePlan', routeScope: 'invalid' }), /变化/)
  assert.equal(spoken.length, 0)
  const result = await api.call({ ...p, op: 'sampleMake', confirmed: true })
  assert.deepEqual(spoken, [
    {
      input: { text: plan.text, voice: '本机甲', rate: 0, volume: 100, skipCache: true },
      force: true,
    },
  ])
  assert(!plan.text.includes(p.text))
  await api.call({ op: 'sampleDiscard', ticket: result.ticket })
  assert.equal((await api.call({ op: 'usage' })).totals.calls, 0)
  assert.equal(requests.length, 0)
})

test('freshly generated samples open only the configured private studio and never submit a creation request', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  systemVoices(api)
  const local = await api.call({ op: 'sampleLocal', revision: 0 })
  const sample = identity(local)
  let rev = 0
  for (const config of [
    {
      url: 'https://api.moss.cn/v1/audio/speech',
      model: 'moss-tts-2.0-pro-preview',
      protocol: 'moss',
      voices: ['fixture'],
      auth: 'Bearer',
      price: 1,
    },
    { ...fish, fishInline: false, voices: ['f'.repeat(32)] },
  ]) {
    const state = await save(api, config, rev)
    rev = state.revision
    const draft = await api.call({
      ...sample,
      op: 'sampleMake',
      revision: rev,
      language: 'Chinese',
      confirmed: true,
    })
    const request = {
      op: 'sampleStudio',
      revision: rev,
      ticket: draft.ticket,
      protocol: config.protocol,
    }
    await assert.rejects(api.call({ ...request, protocol: 'mimo' }), /编号/)
    const preview = await api.call(request)
    assert(preview.equals(draft.bytes))
    await api.call({ op: 'sampleDiscard', ticket: draft.ticket })
    await assert.rejects(api.call(request), /候选/)
  }
  assert.equal(requests.length, 0)
  assert.equal((await api.call({ op: 'usage' })).totals.calls, 0)
})

test('automatic role samples respect reader-specific choices and assign distinct local voices after consent', async (t) => {
  const { api, requests, open } = await serviceFixture(t, () => {
    throw new Error()
  })
  const spoken = systemVoices(api)
  const cfg = { ...mimo, autoCast: true, voices: ['甲声'] }
  await save(api, cfg)
  const local = await api.call({ op: 'sampleLocal', revision: 1 })
  const primary = identity(local, 1)
  const saved = await api.call({ op: 'sampleSources', revision: 1, primary, suggest: true })
  assert.equal(saved.sampleSources.suggest, true)
  const different = await save(api, { ...fish, autoCast: true }, saved.revision)
  assert.equal(different.sampleSources, null)
  const restored = await save(api, cfg, different.revision)
  assert.deepEqual(restored.sampleSources, { primary, fallback: null, suggest: true })
  const run = cast(api, {}, [
    { role: '甲角', text: '测试句甲。' },
    { role: '乙角', text: '测试句乙。' },
  ])
  assert.equal(await run.run({ ask: async (title) => !title.includes('绑定样音') }), false)
  assert.equal(spoken.length, 0)
  try {
    assert.equal(await run.run(), true)
    assert.deepEqual(
      spoken.map((s) => s.input.voice),
      ['本机乙', '本机甲'],
    )
    assert.equal(run.actors.length, 2)
    assert.equal(new Set(run.actors.map((a) => a.voice)).size, 2)
    assert(!JSON.stringify(spoken).includes('测试句'))
    const current = await api.call({ op: 'state' })
    assert.deepEqual(current.speech.voices, ['甲声', '角色样音 01'])
    await api.call({
      op: 'save',
      kind: 'speech',
      config: { ...cfg, voices: [...current.speech.voices, '丙声'] },
      revision: current.revision,
    })
    const again = open()
    systemVoices(again)
    const state = await again.call({ op: 'state' })
    assert.equal(state.routes[0].references.length, 2)
    await assert.rejects(
      again.call({
        op: 'sampleSuggest',
        revision: state.revision,
        pin: true,
        targetId: '',
        targetVoice: '在线 · 丙声',
        language: 'Chinese',
      }),
      /独立的来源音色/,
    )
    assert.equal(requests.length, 0)
  } finally {
    let next = await api.call({ op: 'state' })
    for (const selected of next.routes[0].references)
      next = await detach(api, next.revision, selected)
  }
})

test('group sample review is opt-in, scoped to the displayed roles and consumes the exact choices once', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  const spoken = systemVoices(api)
  await save(api, { ...mimo, autoCast: true, voices: ['甲声', '乙声'] })
  const local = await api.call({ op: 'sampleLocal', revision: 1 })
  await api.call({
    op: 'sampleSources',
    revision: 1,
    primary: identity(local),
    suggest: true,
    batch: true,
  })
  const run = cast(api, {}, [
    { role: '甲角', text: '测试句甲。' },
    { role: '乙角', text: '测试句乙。' },
  ])
  assert.equal(await run.run({ hubReview: async () => false }), false)
  assert.equal(spoken.length, 0)
  assert.equal(run.actors.length, 0)
  let reviews = 0
  try {
    assert.equal(
      await run.run({
        ask: async (title) => !title.includes('绑定样音'),
        hubReview: async (review) => {
          assert.ok(review.group)
          assert.equal(review.host, 'api.xiaomimimo.com')
          assert.deepEqual(
            review.rows.map((r) => r.voice),
            ['本机 · 本机甲', '本机 · 本机乙'],
          )
          assert.equal(spoken.length, 0)
          reviews++
          return true
        },
      }),
      true,
    )
    assert.equal(reviews, 1)
    assert.equal(run.actors.length, 2)
    assert.equal(spoken.length, 2)
    assert.ok(!JSON.stringify(spoken).includes('测试句'))
    assert.equal(requests.length, 0)
  } finally {
    let state = await api.call({ op: 'state' })
    for (const selected of state.routes[0].references)
      state = await detach(api, state.revision, selected)
  }
})

test('batch quotes expire on failed synthesis and reject attempts outside book, batch, order and consent', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  systemVoices(api)
  let calls = 0
  api.narrator.render = async () => {
    calls++
    throw new Error('simulated interruption')
  }
  await save(api, { ...mimo, autoCast: true, voices: ['甲声', '乙声'] })
  const local = await api.call({ op: 'sampleLocal', revision: 1 })
  await api.call({
    op: 'sampleSources',
    revision: 1,
    primary: identity(local),
    suggest: true,
    batch: true,
  })
  const rows = ['在线 · 甲声', '在线 · 乙声'].map((targetVoice) => ({
    targetVoice,
    language: 'Chinese',
  }))
  const base = { revision: 2, book: 4, batchId: 'group_id' }
  await assert.rejects(
    api.call({ ...base, op: 'sampleBatchPlan', rows: [...rows, ...rows] }),
    /已绑定/,
  )
  await assert.rejects(
    api.call({ ...base, op: 'sampleBatchPlan', rows: Array(9).fill(rows[0]) }),
    /8/,
  )
  const { ticket } = await api.call({ ...base, op: 'sampleBatchPlan', rows })
  const consent = {
    ...base,
    op: 'sampleBatchMake',
    ticket,
    targetVoice: rows[0].targetVoice,
    confirmed: true,
    authorized: true,
  }
  for (const override of [
    { authorized: false },
    { confirmed: false },
    { batchId: 'other' },
    { book: 5 },
    { targetVoice: rows[1].targetVoice },
  ])
    await assert.rejects(api.call({ ...consent, ...override }), /授权/)
  assert.equal(calls, 0)
  await assert.rejects(api.call(consent), /interruption/)
  await assert.rejects(api.call(consent), /授权/)
  assert.equal(calls, 1)
  assert.equal(requests.length, 0)
})

async function searchableSample(api, source, publicOnly = false) {
  await save(api, source)
  await api.call({ op: 'profileSave', kind: 'speech', revision: 1, confirmed: true, name: '制样' })
  const state = await save(api, { ...mimo, autoCast: true }, 2)
  const primary = identity(publicOnly ? state.samplePublic[0] : state.routes[1])
  const prefs = { op: 'sampleSources', revision: 3, primary, suggest: true, discover: true }
  await assert.rejects(api.call({ ...prefs, batch: true }), /逐人/)
  const current = await api.call(prefs)
  assert(current.sampleSources.discover)
  const target = {
    targetId: '',
    targetVoice: voice,
    revision: current.revision,
    language: 'Chinese',
    pin: true,
  }
  const { query } = await api.call({ ...target, op: 'sampleSuggest' })
  return {
    target,
    search: {
      ...query,
      op: 'sampleDiscover',
      language: target.language,
      revision: target.revision,
      confirmed: true,
    },
  }
}
test('Fish sample search is opt-in, selects a public voice locally and asks again before synthesis', async (t) => {
  const voices = ['1', '2', '3'].map((s, i) => ({
    _id: s.repeat(32),
    title: '测试声' + s,
    type: 'tts',
    state: 'trained',
    visibility: i === 1 ? 'private' : 'public',
    tags: [i === 0 ? 'male' : 'female', 'young'],
  }))
  const { api, requests } = await serviceFixture(t, (req) =>
    req.method === 'GET'
      ? Response.json({ items: voices })
      : new Response(wav.subarray(44), { headers: { 'content-type': 'audio/pcm' } }),
  )
  const source = { ...fish, fishInline: false, voices: [voices[0]._id] }
  const { search } = await searchableSample(api, source)
  await assert.rejects(api.call({ ...search, confirmed: false }), /确认/)
  await assert.rejects(api.call({ ...search, language: 'xx' }), /语言/)
  await assert.rejects(api.call({ ...search, routeScope: 'other' }), /核对/)
  const test = cast(api, { 阿青: { gender: '女', age: '青年' } }, customCues.slice(0, 1))
  assert.equal(await test.run({ ask: async (title) => !title.includes('查询制样') }), false)
  assert.equal(requests.length, 0)
  assert.equal(await test.run({ ask: async (title) => !title.includes('生成并绑定') }), false)
  assert.equal(requests.length, 1)
  try {
    assert.equal(await test.run(), true)
    assert.equal(requests.length, 3)
    assert.equal(requests[0].query.get('language'), 'zh')
    assert.equal(requests[2].body.reference_id, voices[2]._id)
    assert(!JSON.stringify(requests.map((r) => [r.body, r.query.toString()])).includes('阿青'))
    assert(!JSON.stringify(requests[2].body).includes(customCues[0].text))
  } finally {
    const next = await api.call({ op: 'state' })
    if (next.routes[0].references.length) await detach(api, next.revision)
  }
})
test('an inline Fish account can match without a preset ID but cannot submit a placeholder or use a paid model', async (t) => {
  const id = 'f'.repeat(32)
  const { api, requests } = await serviceFixture(t, (r) =>
    r.method === 'GET'
      ? Response.json({
          items: [{ _id: id, type: 'tts', state: 'trained', visibility: 'public', title: '示例' }],
        })
      : new Response(wav.subarray(44), { headers: { 'content-type': 'audio/pcm' } }),
  )
  const { search, target } = await searchableSample(
    api,
    { ...fish, model: 'drama-3', price: 2 },
    true,
  )
  const state = await api.call({ op: 'state' })
  assert.equal(state.samplePublic.length, 2)
  const primary = identity(state.samplePublic[0])
  await assert.rejects(
    api.call({ op: 'samplePlan', ...primary, revision: state.revision, language: 'Chinese' }),
    /制样/,
  )
  await assert.rejects(
    api.call({ ...search, profileId: primary.profileId.replace('s3-pro-free', 'drama-3') }),
    /Fish/,
  )
  assert.equal(requests.length, 0)
  const { discovery } = await api.call(search)
  const { primary: plan } = await api.call({ ...target, discovery, op: 'sampleSuggest' })
  assert.equal(plan.voice, '在线 · ' + id)
  const draft = await api.call({
    ...target,
    ...primary,
    voice: plan.voice,
    discovery,
    confirmed: true,
    op: 'sampleMake',
  })
  assert.equal(requests[1].headers.model, 's3-pro-free')
  assert.equal(requests[1].body.reference_id, id)
  assert.equal(requests.length, 2)
  await api.call({ op: 'sampleDiscard', ticket: draft.ticket })
})
test('dynamic Hub selection chooses ready models on the approved host and permits no repeat after submission', async (t) => {
  const { api, requests } = await serviceFixture(t, () =>
    Response.json([
      { id: 'off', modelId: 'breeze-tts', status: 'PENDING' },
      { id: 'jp', modelId: 'irodori_tts', status: 'READY' },
      { id: 'ready', modelId: 'qwen3_tts_voicedesign', status: 'READY' },
    ]),
  )
  const { search, target } = await searchableSample(api, hub)
  assert.equal(requests.length, 0)
  const { discovery } = await api.call({ ...search, url: 'https://example.invalid/ignore' })
  assert.equal(requests[0].host, '127.0.0.1')
  const p = { ...target, discovery, op: 'sampleSuggest' }
  await assert.rejects(api.call({ ...p, language: 'Japanese' }), /候选/)
  const { primary } = await api.call(p)
  assert.equal(primary.model, 'qwen3_tts_voicedesign')
  const make = {
    ...p,
    op: 'sampleMake',
    profileId: primary.profileId,
    voice: primary.voice,
    routeScope: primary.routeScope,
    confirmed: true,
  }
  await assert.rejects(api.call({ ...make, confirmed: false }), /确认/)
  await assert.rejects(api.call({ ...make, voice: '在线 · 非候选' }), /变化/)
  let sent = 0
  api.performRender = async (profile) => {
    assert.equal(profile.model, primary.model)
    sent++
    throw new Error('fixture interruption')
  }
  await assert.rejects(api.call(make), /interruption/)
  await assert.rejects(api.call(make), /已提交/)
  assert.equal(sent, 1)
  assert.equal(requests.length, 1)
  assert.equal((await api.call({ op: 'state' })).routes[1].model, hub.model)
})
test('automatic Fish inline roles ask separately before local fallback and never submit book prose or private role data', async (t) => {
  const { api, requests } = await serviceFixture(t, () => new Response(null, { status: 503 }))
  const spoken = systemVoices(api)
  await save(api, {
    url: 'https://voice.example.invalid/fixture',
    auth: 'Bearer',
    model: 'fixture',
    voices: ['base'],
    price: 1,
    protocol: 'openai',
  })
  await api.call({ op: 'profileSave', kind: 'speech', revision: 1, confirmed: true, name: '来源' })
  const state = await save(api, { ...fish, autoCast: true }, 2)
  const local = await api.call({ op: 'sampleLocal', revision: 3 })
  const primary = identity(state.routes[1]),
    fallback = identity(local)
  const choice = await api.call({
    op: 'sampleSources',
    revision: 3,
    suggest: true,
    primary,
    fallback,
  })
  const target = {
    pin: true,
    targetId: '',
    targetVoice: voice,
    revision: choice.revision,
    language: 'Chinese',
  }
  const quote = await api.call({ op: 'sampleSuggest', ...target })
  assert(quote.fallback.local)
  await assert.rejects(
    api.call({ ...target, op: 'sampleMake', ...fallback, fallbackOf: primary, confirmed: true }),
    /单独确认/,
  )
  await assert.rejects(
    api.call({ ...target, op: 'sampleMake', ...identity(local, 1), confirmed: true }),
    /已变化/,
  )
  assert.equal(spoken.length, 0)
  assert.equal(requests.length, 0)
  const cue = { role: '书中外号', text: '不外传的私人台词。' }
  const run = cast(api, {}, [cue])
  assert.equal(await run.run({ ask: async (title) => !title.includes('备用') }), false)
  assert.equal(requests.length, 1)
  assert.equal(spoken.length, 0)
  try {
    assert.equal(await run.run(), true)
    assert.equal(spoken.length, 1)
    assert.equal(requests.length, 2)
    assert(requests.every((r) => r.path === '/fixture' && r.body.input === quote.primary.text))
    const payload = JSON.stringify(requests.map((r) => r.body))
    assert(!payload.includes(cue.role) && !payload.includes(cue.text))
    assert.equal(run.actors[0].voice, voice)
    assert.equal((await api.call({ op: 'usage', kind: 'sample' })).totals.calls, 2)
  } finally {
    const next = await api.call({ op: 'state' })
    if (next.routes[0].references.length) await detach(api, next.revision)
  }
})

const fishPrivate = {
  ...fish,
  fishInline: false,
  voices: ['d'.repeat(32)],
  autoCast: true,
  autoDesign: true,
  designRank: 1,
  designLimit: 1,
  designPrice: 0.25,
  registerPrice: 0.5,
}

test('Hub matches names and aliases locally, excludes used paths, requires review, and commits directory changes together', async (t) => {
  let changed = false
  const rows = [
    { vid: 'a', name: '阿橙 · 清亮女声', path: 'cache/a.wav', text: '参考样句。' },
    { vid: 'b', name: '青年男声', path: 'cache/b.wav', text: '另一句。' },
    { vid: 'c', name: '阿橙备用', path: 'cache/a.wav' },
  ]
  const { api, requests, open, file } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/voices') return Response.json(changed ? rows.slice(1) : rows)
    throw new Error()
  })
  const current = await save(api, {
    ...hub,
    hubPin: false,
    hubDirectory: true,
    model: 'qwen3_tts_base',
    voices: ['待选旁白'],
  })
  const run = () =>
    cast(api, { 小程: { aliases: ['阿橙'], gender: '女', style: '清亮' } }, [
      { role: '旁白', text: '来到湖边。' },
      { role: '小程', text: '我们出发。' },
    ])
  await assert.rejects(api.call({ op: 'hubMatchPlan', revision: current.revision }), /核对/)
  assert.equal(await run().run({ ask: async () => false }), false)
  assert.equal(requests.length, 0)
  assert.equal(await run().run({ hubReview: async () => false }), false)
  assert.equal((await api.call({ op: 'state' })).revision, current.revision)
  await assert.rejects(
    run().run({
      hubReview: async () => {
        changed = true
        return true
      },
    }),
    /核对/,
  )
  assert.equal((await api.call({ op: 'state' })).revision, current.revision)
  changed = false
  const session = run()
  assert.equal(
    await session.run({
      hubReview: async ({ rows }) => {
        assert.equal(rows[0].role, '旁白')
        assert.match(rows[0].voice, /青年男声/)
        assert.match(rows[1].voice, /阿橙/)
        return true
      },
    }),
    true,
  )
  assert.equal(session.actors.length, 2)
  const restored = open()
  const state = await restored.call({ op: 'state' })
  assert.equal(state.revision, current.revision + 1)
  assert.equal(state.routes[0].references.length, 2)
  const saved = await readFile(file, 'utf8')
  assert.ok(!saved.includes('cache/') && !saved.includes('小程') && !saved.includes('参考样句'))
  await assert.rejects(
    restored.call({
      op: 'hubMatchPlan',
      revision: state.revision,
      confirmed: true,
      people: [{ role: '新的角色' }],
      used: session.actors,
    }),
    /独立参考音/,
  )
  assert.ok(
    requests.every(
      (r) => r.path === '/api/voices' && r.method === 'GET' && r.query.size === 0 && !r.body,
    ),
  )
  let revision = state.revision
  for (const actor of session.actors)
    revision = (await detach(restored, revision, actor.voice)).revision
})

test('Fish confirms two charges separately and reconciles a lost private creation response across restarts', async (t) => {
  const privateId = 'b'.repeat(32)
  const role = '样书作者甲'
  const text = '原创台词只应留在选声页面。'
  const brief = '女中音，音色明亮，语气松弛。'
  let receipt
  const { api, open, requests, file } = await serviceFixture(t, ({ path, method, body }) => {
    if (path === '/apikey/self') return Response.json({ effective_scopes: ['*'] })
    if (path === '/v1/voice-design')
      return Response.json({
        candidates: [{ audio_base64: wav.toString('base64'), signature: 'test-only' }],
      })
    if (path === '/model' && method === 'POST') {
      receipt = body.get('description')
      return new Response(null, { status: 503 })
    }
    if (path === '/model' && method === 'GET')
      return Response.json({
        items: [
          {
            _id: 'a'.repeat(32),
            description: 'some other operation',
            type: 'tts',
            visibility: 'private',
            state: 'trained',
          },
          {
            _id: privateId,
            description: receipt,
            type: 'tts',
            visibility: 'private',
            state: 'trained',
          },
        ],
      })
    throw new Error()
  })
  await save(api, fishPrivate)
  const session = (instance) => cast(instance, { [role]: { priority: '主角' } }, [{ role, text }])
  assert.equal(await session(api).run({ fishReview: async () => false }), false)
  assert.equal(requests.length, 0)
  const reviews = []
  const fishReview = async ({ bytes, cost }) => {
    reviews.push(cost)
    if (!bytes) return brief
    assert.ok(Buffer.from(bytes).toString('ascii', 0, 4) === 'RIFF')
    return reviews.length === 3
  }
  assert.equal(await session(api).run({ fishReview }), false)
  assert.equal(requests.length, 2)
  assert.equal(requests[1].body.instruction, brief)
  assert.equal(requests[1].body.n, 1)
  assert.equal(requests[1].body.language, 'zh')
  assert.ok(!JSON.stringify(requests[1].body).includes(text))
  await assert.rejects(session(open()).run({ fishReview }), /待核对/)
  assert.equal(requests.length, 3)
  assert.equal(requests[2].body.get('voice_design_signatures'), 'test-only')
  assert.equal(requests[2].body.get('visibility'), 'private')
  assert.ok(!requests[2].body.get('title').includes(role))
  assert.deepEqual(reviews, [0.25, 0.5, 0.5])
  assert.equal(await session(open()).run({ ask: async () => false }), false)
  assert.equal(requests.length, 3)
  const recovered = session(open())
  assert.equal(await recovered.run(), true)
  assert.equal(requests.length, 4)
  assert.equal(requests[3].method, 'GET')
  assert.equal(requests[3].query.get('self'), 'true')
  assert.equal(recovered.actors[0].voice, '在线 · ' + privateId)
  const again = session(open())
  assert.equal(await again.run(), true)
  assert.equal(requests.length, 4)
  const persisted = await readFile(file, 'utf8')
  assert.ok(![role, text, brief, 'test-only'].some((v) => persisted.includes(v)))
  assert.equal(JSON.parse(persisted).usage.spend, 750000)
})

test('Fish automatic design blocks invalid pricing, unauthorized scopes, stale session and unconfirmed purchases', async (t) => {
  const { api, requests } = await serviceFixture(t, () =>
    Response.json({ effective_scopes: ['tts:write'] }),
  )
  await assert.rejects(save(api, { ...fishPrivate, designLimit: 0 }), /上限/)
  await assert.rejects(save(api, { ...fishPrivate, registerPrice: NaN }), /价格/)
  await save(api, fishPrivate)
  const scope = { revision: 1, book: 2, batchId: 'test_batch' }
  const roleKey = 'actor-1'
  const { session } = await api.call({ op: 'fishActorState', ...scope, roles: [roleKey] })
  const params = {
    op: 'fishActorDesign',
    ...scope,
    session,
    roleKey,
    brief: '女高音',
    language: 'zh',
    sample: '风停了。',
  }
  await assert.rejects(api.call(params), /确认/)
  await assert.rejects(api.call({ ...params, roleKey: 'actor-2', confirmed: true }), /变化/)
  assert.equal(requests.length, 0)
  await assert.rejects(api.call({ ...params, confirmed: true }), /权限/)
  assert.equal(requests.length, 1)
  assert.equal(requests[0].method, 'GET')
  assert.equal((await api.call({ op: 'state' })).usage.spend, 0)
})

test('MiMo preset, design and clone transmit only model-specific fields', async (t) => {
  const { api, requests } = await serviceFixture(t, () =>
    Response.json({ choices: [{ message: { audio: { data: wav.toString('base64') } } }] }),
  )
  await save(api, mimo)
  await assert.rejects(api.render({ voice, serviceRevision: 1, text: '读一句话' }), /绑定/)
  const current = await attach(api)
  const line = {
    voice,
    serviceRevision: current.revision,
    text: '待朗读片段。',
    mood: '平静',
    role: '不可外发角色名',
    book: 7,
    batchId: 'test_batch',
  }
  assert.equal(requests.length, 0)
  assert.equal(estimateRoutes(current, [line]).referenceHosts.length, 1)
  await api.render(line)
  const clone = requests[0].body
  assert.ok(clone.audio.voice.startsWith('data:audio/wav;base64,'))
  assert.ok(
    !JSON.stringify(clone).includes(source) &&
      !JSON.stringify(clone).includes(line.role) &&
      !JSON.stringify(clone).includes(line.batchId),
  )
  await detach(api, current.revision)
  const design = speechRequest(
    { ...mimo, model: mimoDesign, voices: ['沉稳自然'] },
    { ...line, voice: '在线 · 沉稳自然' },
  ).body
  assert.deepEqual(design.audio, { format: 'wav', optimize_text_preview: false })
  assert.equal(design.messages[0].content, '沉稳自然')
  const preset = speechRequest(
    { ...mimo, model: mimoPreset, voices: ['冰糖'] },
    { ...line, voice: '在线 · 冰糖' },
  ).body
  assert.equal(preset.audio.voice, '冰糖')
  assert.ok(preset.messages[0].content.includes(line.mood))
})

const presetSpeech = { ...mimo, model: mimoPreset, voices: ['冰糖'] }
const longLine = {
  voice: '在线 · 冰糖',
  serviceRevision: 1,
  text: '一盏小灯在河面上晃动。岸边的风突然停了，水面重归平静。',
  mood: '平静',
}
const mimoResult = (finish_reason, sample = wav) =>
  Response.json({
    choices: [
      {
        finish_reason,
        message: { audio: { data: 'data:audio/wav;base64,' + sample.toString('base64') } },
      },
    ],
  })

test('MiMo length stop discards the partial WAV, preserves the voice and joins the two sentences in order', async (t) => {
  let count = 0
  const second = Buffer.from(wav)
  second.fill(0, 44)
  const { api, requests } = await serviceFixture(t, () =>
    ++count === 1 ? mimoResult('length') : mimoResult('stop', count === 2 ? wav : second),
  )
  await save(api, presetSpeech)
  const audio = await api.render(longLine)
  const [original, left, right] = requests.map((r) => r.body)
  assert.equal(requests.length, 3)
  assert.equal(left.messages[1].content, '一盏小灯在河面上晃动。')
  assert.equal(left.messages[1].content + right.messages[1].content, longLine.text)
  for (const part of [left, right]) {
    assert.deepEqual(part.messages[0], original.messages[0])
    assert.deepEqual(part.audio, original.audio)
  }
  assert.equal(audio.readUInt32LE(40), 2 * (wav.length - 44))
  assert.deepEqual(audio.subarray(44), Buffer.concat([wav.subarray(44), second.subarray(44)]))
  const { totals } = await api.call({ op: 'usage' })
  assert.equal(totals.calls, 3)
  assert.equal(totals.characters, 2 * longLine.text.length)
})

test('MiMo never splits on refusal, unknown finish, server error, invalid audio or network failure', async (t) => {
  const cases = [
    [() => mimoResult('content_filter'), /审核/],
    [() => mimoResult('aborted'), /提前结束/],
    [
      () =>
        Response.json({
          error: { code: 'invalid_api_key', message: 'private-text' },
          choices: [{ finish_reason: 'length' }],
        }),
      /鉴权/,
    ],
    [
      () =>
        Response.json({
          choices: [{ finish_reason: 'length', message: { refusal: 'private-text' } }],
        }),
      /审核/,
    ],
    [() => mimoResult('stop', Buffer.from('private-text')), /格式/],
    [() => new Response('private-text'), /格式/],
    [
      () => {
        throw Error('private-text')
      },
      /无法连接/,
    ],
  ]
  let respond
  const { api, requests } = await serviceFixture(t, () => respond())
  await save(api, presetSpeech)
  for (const [handler, pattern] of cases) {
    respond = handler
    const n = requests.length
    await assert.rejects(
      api.render(longLine),
      (e) => pattern.test(e.message) && !e.message.includes('private-text'),
    )
    assert.equal(requests.length, n + 1)
  }
})

test('MiMo bounds the split depth, respects short Unicode sentences and enforces the cap before another send', async (t) => {
  const { api, requests } = await serviceFixture(t, () => mimoResult('length'))
  await save(api, presetSpeech)
  await assert.rejects(api.render({ ...longLine, text: '风停了。' }), /长度上限/)
  assert.equal(requests.length, 1)
  await assert.rejects(api.render({ ...longLine, text: '灯🌙'.repeat(160) }), /长度上限/)
  assert.equal(requests.length, 5)
  assert.ok(requests.every((r) => r.body.messages[1].content.isWellFormed()))
  await save(api, { ...presetSpeech, price: 10 }, 1)
  const { revision } = await api.call({
    op: 'save',
    kind: 'budget',
    revision: 2,
    config: { limit: longLine.text.length / 1000 },
  })
  await assert.rejects(api.render({ ...longLine, serviceRevision: revision }), /费用上限/)
  assert.equal(requests.length, 6)
})

test('Fish reference narration uses MessagePack binary WAV and exact transcript, never a private registration', async (t) => {
  const { api, requests } = await serviceFixture(
    t,
    () => new Response(wav.subarray(44), { headers: { 'content-type': 'audio/pcm' } }),
  )
  await save(api, fish)
  await assert.rejects(
    api.call({ op: 'sampleImport', targetVoice: voice, bytes: wav, revision: 1, confirmed: true }),
    /原文/,
  )
  const current = await attach(api)
  const line = { voice, serviceRevision: current.revision, text: '正文。' }
  await api.render(line)
  assert.equal(requests.length, 1)
  const sent = requests[0]
  assert.equal(sent.path, '/v1/tts')
  assert.equal(sent.headers['Content-Type'], 'application/msgpack')
  assert.equal(sent.headers.model, fish.model)
  assert.ok(Buffer.isBuffer(sent.body) && sent.body[0] === 0x84)
  assert.ok(
    sent.body.includes(Buffer.from('references')) && sent.body.includes(Buffer.from(source)),
  )
  assert.ok(
    !sent.body.includes(Buffer.from('reference_id')) &&
      !sent.body.includes(Buffer.from('已授权样音')),
  )
  assert.ok(sent.body.subarray(-wav.length).equals(wav))
  assert.equal((await api.call({ op: 'usage' })).totals.units, Buffer.byteLength(line.text))
  await detach(api, current.revision)
})

test('linked account rotation blocks previously authorized sample transmission before any request', async (t) => {
  const { api, requests, source } = await serviceFixture(t, () => {
    throw new Error()
  })
  const fixture = (key) =>
    writeFile(source, JSON.stringify({ skey_list: [{ name: 'mimo', skey: key }] }))
  await fixture(stubKey)
  const ticket = await api.link(source, { protocol: 'mimo', revision: 0 })
  await api.call({ op: 'save', kind: 'speech', config: mimo, ticket, revision: 0 })
  const current = await attach(api)
  await fixture('mock-next-account')
  await assert.rejects(
    api.render({ voice, serviceRevision: current.revision, text: '一段话' }),
    /重新绑定/,
  )
  assert.equal(requests.length, 0)
  await detach(api, current.revision)
})

test('profile and default route scopes survive key changes, separate endpoints and reject mismatched consent', async (t) => {
  const { api, requests } = await serviceFixture(t, () => new Response(wav))
  const config = { ...mimo, model: mimoPreset, voices: ['冰糖'] }
  const first = await save(api, config)
  const previous = first.routes[0].scope
  assert.match(previous, /^[a-f0-9]{64}$/)
  const changed = await api.call({
    op: 'save',
    kind: 'speech',
    config,
    key: 'mock-changed',
    revision: 1,
  })
  assert.equal(changed.routes[0].scope, previous)
  const archived = await api.call({
    op: 'profileSave',
    kind: 'speech',
    name: '一份配置',
    revision: 2,
    confirmed: true,
  })
  assert.notEqual(archived.routes[1].scope, previous)
  const bad = {
    profileId: archived.routes[1].id,
    voice: '在线 · 冰糖',
    text: '一段话',
    serviceRevision: 3,
    routeScope: previous,
  }
  assert.throws(() => estimateRoutes(archived, [bad]), /重新确认/)
  await assert.rejects(api.render(bad), /档案/)
  const updated = await save(api, { ...config, model: mimoDesign }, 3)
  assert.notEqual(updated.routes[0].scope, previous)
  assert.equal(requests.length, 0)
})

test('MiMo and Fish automatic selection considers language, gender and public availability', async (t) => {
  const one = await serviceFixture(t, () => {
    throw new Error()
  })
  const cues = [
    { role: '旁白', text: '第一句' },
    { role: '小林', text: 'One', language: 'English' },
    { role: '小雨', text: 'Two', language: 'English' },
  ]
  const profiles = { 小林: { gender: '男' }, 小雨: { gender: '女' } }
  await save(one.api, {
    ...mimo,
    model: mimoPreset,
    voices: ['冰糖', '白桦', 'Mia', 'Dean'],
    autoCast: true,
  })
  const test = cast(one.api, profiles, cues)
  assert.equal(await test.run(), true)
  assert.deepEqual(
    test.actors.map((a) => a.voice),
    ['在线 · 冰糖', '在线 · Dean', '在线 · Mia'],
  )
  assert.equal(one.requests.length, 0)
  const two = await serviceFixture(t, () =>
    Response.json({
      items: [
        ['a', 'female'],
        ['b', 'male'],
        ['c', 'male'],
      ].map(([letter, tag]) => ({
        _id: letter.repeat(32),
        visibility: letter === 'c' ? 'private' : 'public',
        type: 'tts',
        state: 'trained',
        tags: [tag],
      })),
    }),
  )
  await save(two.api, { ...fish, voices: ['d'.repeat(32)], autoCast: true, fishInline: false })
  const run = cast(two.api, profiles, cues)
  assert.equal(await run.run(), true)
  assert.equal(run.actors[1].voice, '在线 · ' + 'b'.repeat(32))
  assert.equal(run.actors[2].voice, '在线 · ' + 'a'.repeat(32))
  assert.equal(two.requests.length, 1)
  assert.equal(two.requests[0].query.get('language'), 'en')
  assert.equal(two.requests[0].method, 'GET')
})

test('Breeze fixed samples are separate from speech, reference upload is once per batch and skipCache stays transient', async (t) => {
  const job = { id: 'job', status: 'DONE', instanceId: 'engine1', modelId: 'breeze-tts' }
  const { api, requests, file } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/instances')
      return Response.json([
        { id: 'engine1', instanceName: '本地就绪', status: 'READY', modelId: 'breeze-tts' },
      ])
    if (path === '/api/tasks' || path === '/api/tasks/job') return Response.json(job)
    if (path === '/api/audio/upload') return Response.json({ path: 'tmp/uploaded-only.wav' })
    if (path === '/api/history/breeze-tts/job/audio') return new Response(wav)
    throw new Error()
  })
  await save(api, { ...hub, hubInstance: '本地就绪' })
  const role = '配角甲'
  const test = cast(api, { [role]: { priority: '主角', style: '明亮' } }, [
    { role, text: '这是一条短句' },
  ])
  assert.equal(await test.run(), true)
  const voice = test.actors[0].voice
  const state = await api.call({ op: 'state' })
  assert.ok(state.routes[0].references.includes(voice))
  const line = {
    voice,
    serviceRevision: state.revision,
    text: '重庆的春天。',
    mood: '欣喜',
    readings: [{ word: '重庆', pinyin: 'chong2 qing4' }],
    batchId: 'first',
    book: 2,
  }
  await api.render(line)
  await api.render({ ...line, text: '新句。' })
  assert.equal(requests.filter((r) => r.path.endsWith('/upload')).length, 1)
  await api.render({ ...line, batchId: 'second' })
  await api.render({ ...line, skipCache: true })
  assert.equal(requests.filter((r) => r.path.endsWith('/upload')).length, 3)
  const sends = requests.filter((r) => r.path === '/api/tasks')
  assert.ok(!JSON.stringify(sends[0].body).includes(role))
  assert.equal(sends[0].body.request.voice_ref, undefined)
  assert.ok(sends[1].body.request.options.instruction.includes('chong2 qing4'))
  assert.ok(sends[1].body.request.options.instruction.includes('欣喜'))
  assert.equal((await api.call({ op: 'usage', kind: 'sample' })).totals.calls, 1)
  assert.ok(!(await readFile(file, 'utf8')).includes('uploaded-only'))
  await detach(api, state.revision, voice)
})

test('failed actor sample can use a separately selected and confirmed route without leaking prose or reusing another character voice', async (t) => {
  const { api, requests, open } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/instances') return new Response(null, { status: 503 })
    if (path === '/backup') return new Response(wav)
    throw new Error()
  })
  await save(api, {
    protocol: 'openai',
    auth: 'Bearer',
    model: 'backup',
    voices: ['cloud'],
    price: 3,
    url: 'https://backup.invalid/backup',
  })
  const saved = await api.call({
    op: 'profileSave',
    kind: 'speech',
    name: '制样',
    confirmed: true,
    revision: 1,
  })
  const current = await api.call({
    op: 'save',
    kind: 'speech',
    config: hub,
    clear: true,
    revision: 2,
  })
  const fallback = {
    profileId: saved.profiles[0].id,
    routeScope: current.routes[1].scope,
    voice: '在线 · cloud',
  }
  const role = '不外发的角色'
  const text = '只有台本需要这段话。'
  const run = cast(api, { [role]: { priority: '主角', style: '清澈' } }, [{ role, text }])
  const backupReview = async () => fallback
  assert.equal(
    await run.run({ backupReview, ask: async (title) => !title.includes('备用') }),
    false,
  )
  assert.equal(requests.filter((r) => r.path === '/backup').length, 0)
  assert.equal(run.actors.length, 0)
  assert.equal(await run.run({ backupReview }), true)
  const sent = requests.filter((r) => r.path === '/backup')
  assert.equal(sent.length, 1)
  assert.ok(
    !JSON.stringify(sent[0].body).includes(role) && !JSON.stringify(sent[0].body).includes(text),
  )
  const restored = open()
  const { revision, routes } = await restored.call({ op: 'state' })
  assert.equal(routes[0].references.length, 1)
  const fallbackOf = { profileId: '', routeScope: routes[0].scope, voice: routes[0].voices[0] }
  await assert.rejects(
    restored.call({
      ...fallback,
      op: 'samplePlan',
      pin: true,
      revision,
      language: 'Chinese',
      fallbackOf,
    }),
    /已用于/,
  )
  await detach(restored, revision, run.actors[0].voice)
})

test('portable voice labels are anonymous until a matching authenticated private catalogue refresh', async (t) => {
  const labels = [
    { id: 'private-id', label: '本地名', hidden: true, privateState: 'ignore' },
    { id: 'invalid/url', label: '不保留' },
    { id: 'unsafe', label: 'https://example.invalid' },
  ]
  const data = mobileServiceDefaults(labels)
  assert.deepEqual(data.importedMossLabels, [{ id: 'private-id', label: '本地名', hidden: true }])
  const { api, file } = await serviceFixture(t, () =>
    Response.json({ data: [{ id: 'private-id', name: '线上名', status: 'ACTIVE' }] }),
  )
  await writeFile(file, JSON.stringify(data))
  const params = { revision: 0, protocol: 'moss', key: stubKey }
  assert.deepEqual((await api.call({ ...params, op: 'mossList' })).voices, [])
  const next = await api.call({ ...params, op: 'mossSync' })
  assert.ok(next.voices[0].hidden && next.voices[0].name === '本地名')
  assert.deepEqual(await api.portableLabels(), data.importedMossLabels)
})
