import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { estimateRoutes } from '../ui/services-routes.mjs'
import { makeSample } from '../ui/services-samples.mjs'
import { encodeWave } from '../ui/pcm.mjs'
import { normalized } from '../shell/services-samples.cjs'
import { waveInfo } from '../shell/recordings.cjs'

const signal = Float32Array.from({ length: 96000 }, (_, i) => Math.sin(i * 0.09) * 0.2)
const wav = Buffer.from(encodeWave({ sampleRate: 48000, channels: [signal] }))
const voice = '在线 · mist'
const first = {
  url: 'https://first.example.org/speech',
  protocol: 'openai',
  format: 'wav',
  model: 'first',
  auth: 'Bearer',
  price: 1,
  voices: ['mist'],
}
const other = { ...first, url: 'https://second.example.org/reader', model: 'second', price: 4 }
const sampleTarget = {
  ...other,
  protocol: 'custom',
  voices: ['mist', 'fog'],
  template: JSON.stringify({
    input: '{{input}}',
    ref: '{{reference_audio}}',
    words: '{{reference_text}}',
    voice: '{{voice}}',
  }),
}
const scoped = {
  voice,
  text: '独立的正文。',
  rate: 0,
  book: 12,
  batchId: 'local-only',
  role: '角色甲',
}
async function pair(api, second = other) {
  const one = await api.call({
    op: 'save',
    kind: 'speech',
    config: first,
    key: 'first-test',
    revision: 0,
  })
  const saved = await api.call({
    op: 'profileSave',
    kind: 'speech',
    name: '制样服务',
    confirmed: true,
    revision: one.revision,
  })
  const current = await api.call({
    op: 'save',
    kind: 'speech',
    config: second,
    key: 'second-test',
    revision: saved.revision,
  })
  return { current, id: current.profiles[0].id, revision: current.revision }
}

test('role with a pending reader reserves its own cost before a sample or voice can be created', async (t) => {
  const { api, requests } = await serviceFixture(t)
  const { id, current, revision } = await pair(api)
  const row = current.routes.find((r) => r.id === id)
  Object.assign(row, { requiresReference: true, references: [] })
  const pending = {
    ...scoped,
    profileId: id,
    serviceRevision: revision,
    routeScope: row.scope,
    voice: '',
    pendingReader: true,
  }
  const summary = estimateRoutes(current, [pending])
  assert.ok(summary.cost > 0)
  assert.equal(summary.characters, scoped.text.length)
  assert.deepEqual(summary.referenceHosts, [row.host])
  assert.throws(() => estimateRoutes(current, [{ ...pending, routeScope: 'wrong' }]), /重新确认/)
  await assert.rejects(api.render(pending))
  assert.equal(requests.length, 0)
})

test('independent sample preferences survive restart but never authorize either source or a second paid attempt', async (t) => {
  const { api, open, requests } = await serviceFixture(t, ({ host }) =>
    host === 'first.example.org' ? new Response(null, { status: 503 }) : new Response(wav),
  )
  const { current, id, revision } = await pair(api)
  const option = (profileId) => ({
    profileId,
    voice,
    routeScope: current.routes.find((r) => r.id === profileId).scope,
  })
  const primary = option(id)
  const fallback = option('')
  const choice = { op: 'sampleSources', revision, primary, fallback }
  await assert.rejects(api.call({ ...choice, fallback: primary }), /备用/)
  const state = await api.call(choice)
  const newer = open()
  const call = (op, args) => newer.call({ ...args, op })
  assert.deepEqual((await call('state')).sampleSources, { primary, fallback })
  const p = { revision: state.revision, language: 'Chinese', narrator: false }
  await assert.rejects(
    call('sampleMake', { ...p, ...fallback, confirmed: true, fallbackOf: primary }),
    /单独确认/,
  )
  const run = (...answers) =>
    makeSample(
      { call, ask: async () => answers.shift(), status: () => {}, yuan: String },
      { ...primary, ...p },
      { ...fallback, ...p },
    )
  assert.equal(await run(false), null)
  assert.equal(requests.length, 0)
  assert.equal(await run(true, false), null)
  assert.equal(requests.length, 1)
  assert.equal(requests[0].host, 'first.example.org')
  const result = await run(true, true)
  assert.equal(requests.length, 3)
  assert.ok(
    requests[1].headers.Authorization === 'Bearer first-test' &&
      requests[2].headers.Authorization === 'Bearer second-test',
  )
  assert.equal(requests[2].body.input, requests[1].body.input)
  assert.equal((await call('usage')).totals.calls, 3)
  await call('sampleDiscard', { ticket: result.ticket })
  const removed = await call('profileDelete', {
    id,
    kind: 'speech',
    confirmed: true,
    revision: state.revision,
  })
  assert.deepEqual(removed.sampleSources, { unavailable: true })
  assert.equal(requests.length, 3)
  const cleared = await call('sampleSources', { clear: true, revision: removed.revision })
  assert.equal(cleared.sampleSources, null)
})

test('temporary HTTP setup can add an independent route without switching the production voice or reusing its key', async (t) => {
  const { api, requests, open } = await serviceFixture(t, () => new Response(wav))
  const active = await api.call({
    op: 'save',
    kind: 'speech',
    config: first,
    key: 'default-test',
    revision: 0,
  })
  const config = { ...first, protocol: 'custom', template: '{"input":"{{input}}"}' }
  const params = { op: 'save', kind: 'speech', config, revision: 1, profileName: '单独听书' }
  await assert.rejects(api.call(params), /确认/)
  await assert.rejects(api.call({ ...params, confirmed: true, config: first }), /自定义/)
  await assert.rejects(api.call({ ...params, confirmed: true, config: null }), /自定义/)
  const next = await api.call({ ...params, confirmed: true })
  assert.equal(requests.length, 0)
  assert.deepEqual(next.speech, active.speech)
  assert.equal(next.profiles.at(-1).hasKey, false)
  const profileId = next.profiles.at(-1).id
  assert.notEqual(next.routes.at(-1).scope, active.routes.at(0).scope)
  await assert.rejects(api.call({ ...params, confirmed: true, revision: 2 }), /同名/)
  const restored = open()
  await restored.render({ ...scoped, profileId, serviceRevision: 2 })
  await restored.render({ ...scoped, serviceRevision: 2 })
  assert.ok(!requests[0].headers.Authorization && !!requests[1].headers.Authorization)
})

test('identical voice IDs on two services stay scoped to their own prices, account and host', async (t) => {
  const { api, requests } = await serviceFixture(t, () => new Response(wav))
  const { current, id, revision } = await pair(api)
  const a = { ...scoped, serviceRevision: revision, profileId: id }
  const b = { ...scoped, serviceRevision: revision }
  assert.deepEqual(
    current.routes.map((r) => r.id),
    ['', id],
  )
  assert.deepEqual(
    current.routes.map((r) => r.voices),
    [[voice], [voice]],
  )
  const estimate = estimateRoutes(current, [a, b, b])
  assert.deepEqual(estimate.hosts, ['first.example.org', 'second.example.org'])
  assert.equal(estimate.characters, 3 * scoped.text.length)
  assert.equal(estimate.cost, (9 * scoped.text.length) / 10000)
  assert.equal(estimate.routes.length, 2)
  await api.render(a)
  await api.render(b)
  await api.render(b)
  assert.ok(
    requests.length === 3 &&
      requests[0].host === 'first.example.org' &&
      requests[0].headers.Authorization === 'Bearer first-test',
  )
  assert.ok(
    requests
      .slice(1)
      .every(
        (r) => r.host === 'second.example.org' && r.headers.Authorization === 'Bearer second-test',
      ),
  )
  assert.ok(requests.every((r) => !JSON.stringify(r.body).includes(id)))
  assert.equal((await api.call({ op: 'usage' })).totals.spend, estimate.cost)
  await assert.rejects(api.render({ ...a, voice: '本机' }), /在线/)
  assert.throws(() => estimateRoutes(current, [{ ...a, serviceRevision: revision - 1 }]), /确认/)
  const deleted = await api.call({
    op: 'profileDelete',
    kind: 'speech',
    confirmed: true,
    id,
    revision,
  })
  assert.throws(() => estimateRoutes(deleted, [a]), /配置/)
  await assert.rejects(api.render({ ...a, serviceRevision: deleted.revision }), /不存在/)
  await assert.rejects(api.render(b), /重新确认/)
  assert.equal(requests.length, 3)
})

test('custom HTTP only expands requested typed metadata and rejects paths, credential fields, and accounting fields', async (t) => {
  const { api, requests } = await serviceFixture(t, () => new Response(wav))
  const fields = {
    words: '{{text}}',
    speaker: '{{role}}',
    emotion: '{{emotion}}',
    short: '{{lang}}',
    language: '{{language}}',
    prompt: '{{prompt}}',
    speed: '{{speed}}',
    pitch: '{{pitch}}',
    marks: '{{pauses}}',
    sounds: '{{readings}}',
    narrator: '{{is_narrator}}',
    cue: '{{cue_id}}',
    pause: '{{pause_ms}}',
  }
  const config = {
    ...first,
    protocol: 'custom',
    template: JSON.stringify(fields),
    speed: 1.5,
    pitch: 0.8,
    prompt: '平稳',
  }
  const save = (template) =>
    api.call({ op: 'save', kind: 'speech', revision: 0, config: { ...config, template } })
  for (const extra of [
    { credential: '{{book}}' },
    { credential: '{{batch_id}}' },
    { profile_id: 3 },
    { leak: 'file:///private' },
    { bad: '{{reference_text}}' },
    { a: '{{reference_audio}}', b: '{{reference_audio}}' },
  ])
    await assert.rejects(save(JSON.stringify({ ...fields, ...extra })), /模板/)
  const { revision } = await save(config.template)
  const line = {
    ...scoped,
    serviceRevision: revision,
    language: 'Japanese',
    mood: '低语',
    cueId: 41,
    pauseMs: 650,
    pauses: [{ offset: 2, ms: 200, id: 'do-not-send' }],
    readings: [{ word: '正文', pinyin: 'zheng4 wen2', id: 'do-not-send' }],
    path: 'do-not-send',
    privateToken: 'do-not-send',
  }
  await assert.rejects(api.render({ ...line, role: 'file:///private' }), /路径/)
  await api.render(line)
  assert.equal(requests.length, 1)
  assert.deepEqual(requests[0].body, {
    words: line.text,
    speaker: line.role,
    emotion: '低语',
    short: 'ja',
    language: 'Japanese',
    prompt: '平稳',
    speed: 1.5,
    pitch: 0.8,
    marks: [{ offset: 2, ms: 200 }],
    sounds: [{ word: '正文', pinyin: 'zheng4 wen2' }],
    narrator: false,
    cue: 41,
    pause: 650,
  })
})

test('stock samples need explicit generation and attachment consent, stay separate from prose, and survive restart', async (t) => {
  const { api, requests, open, file } = await serviceFixture(t, () => new Response(wav))
  const { id, revision, current } = await pair(api, sampleTarget)
  const p = { revision, profileId: id, voice, language: 'Chinese', narrator: false, ...scoped }
  const quote = await api.call({ ...p, op: 'samplePlan' })
  assert.ok(quote.text !== scoped.text)
  await assert.rejects(api.call({ ...p, op: 'sampleMake' }), /确认/)
  await assert.rejects(api.call({ ...p, op: 'samplePlan', profileId: '' }), /参考音/)
  await assert.rejects(
    api.render({ ...scoped, serviceRevision: revision, reference_audio: 'bypass' }),
    /绑定/,
  )
  assert.throws(() => estimateRoutes(current, [scoped]), /绑定/)
  assert.equal(requests.length, 0)
  const sample = await api.call({ ...p, op: 'sampleMake', confirmed: true })
  assert.equal(requests[0].body.input, quote.text)
  assert.ok(!JSON.stringify(requests[0].body).includes(scoped.role))
  assert.ok(!JSON.stringify(requests[0].body).includes(scoped.batchId))
  assert.deepEqual(waveInfo(sample.bytes), { frames: 48000, sampleRate: 24000 })
  const target = { revision, targetId: '', targetVoice: voice, ticket: sample.ticket }
  await assert.rejects(api.call({ ...target, op: 'sampleAttach' }), /确认/)
  const attached = await api.call({ ...target, op: 'sampleAttach', confirmed: true })
  assert.deepEqual(estimateRoutes(attached, [scoped]).referenceHosts, ['second.example.org'])
  assert.equal(requests.length, 1)
  assert.ok(!(await readFile(file, 'utf8')).includes(quote.text))
  const resumed = open()
  const ready = { ...scoped, serviceRevision: attached.revision }
  await assert.rejects(resumed.render({ ...ready, voice: '在线 · fog' }), /绑定/)
  await resumed.render(ready)
  const submitted = requests[1]
  assert.ok(
    submitted.host === 'second.example.org' &&
      submitted.headers.Authorization === 'Bearer second-test',
  )
  assert.equal(submitted.body.input, scoped.text)
  assert.equal(submitted.body.words, quote.text)
  assert.ok(Buffer.from(submitted.body.ref, 'base64').equals(sample.bytes))
  const stats = await resumed.call({ op: 'usage' })
  assert.equal(stats.rows.find((r) => r.kind === 'sample').book, 0)
  assert.equal(stats.rows.find((r) => r.kind === 'speech').book, scoped.book)
  const removed = await resumed.call({
    ...target,
    revision: attached.revision,
    op: 'sampleDetach',
    confirmed: true,
  })
  await assert.rejects(resumed.render({ ...ready, serviceRevision: removed.revision }), /绑定/)
  assert.equal(requests.length, 2)
})

test('sample validation rejects empty, constant and excessively short signals before persistence', () => {
  for (const ch of [
    new Float32Array(48000),
    new Float32Array(48000).fill(0.4),
    signal.slice(0, 8000),
  ])
    assert.throws(() => normalized(encodeWave({ sampleRate: 24000, channels: [ch] })), /样音/)
})
