import { test } from 'node:test'
import assert from 'node:assert/strict'
import { serviceFixture } from './services-fixture.mjs'
import { encodeWave } from '../ui/pcm.mjs'

const wav = Buffer.from(
  encodeWave({
    sampleRate: 24000,
    channels: [Float32Array.from({ length: 48000 }, (_, i) => Math.sin(i * 0.07) * 0.18)],
  }),
)
const moss = {
  protocol: 'moss',
  url: 'https://api.moss.cn/v1/audio/speech',
  auth: 'Bearer',
  model: 'moss-tts-2.0-pro-preview',
  voices: ['voice'],
  price: 0.2,
  designPrice: 0.7,
}
const reader = {
  protocol: 'mimo',
  url: 'https://api.xiaomimimo.com/v1/chat/completions',
  auth: 'Bearer',
  model: 'mimo-v2.5-tts-voiceclone',
  voices: ['合成样音'],
  price: 0,
  autoCast: true,
}
const save = (api, config, revision, key = 'example-key') =>
  api.call({ op: 'save', kind: 'speech', config, revision, key })
const identity = (r, index = 0) => ({
  profileId: r.id,
  routeScope: r.scope,
  voice: r.voices[index],
})
const args = { language: 'Chinese', narrator: true, book: 23, batchId: 'sample_batch', pin: true }
const privateMarker = '虚构的书内原文和角色资料'
const helper = (state, config = {}) => {
  const selected = state.routes[0]
  return {
    op: 'sampleHelperSave',
    protocol: selected.protocol,
    profileId: selected.id,
    routeScope: selected.scope,
    revision: state.revision,
    confirmed: true,
    name: '制样档案',
    price: 0,
    ...config,
  }
}
test('Hub sample discovery is explicit and limited to ready helpers at the configured site', async (t) => {
  const { api, requests } = await serviceFixture(t, () =>
    Response.json([
      { id: 'm1', modelId: 'irodori_tts', status: 'READY' },
      { id: 'm2', modelId: 'qwen3_tts_voicedesign', status: 'READY' },
      { id: 'm3', modelId: 'index_tts2', status: 'READY' },
      { id: 'm4', modelId: 'breeze-tts', status: 'PENDING' },
      { id: 'm5', modelId: 'unknown', status: 'READY' },
    ]),
  )
  const hub = {
    url: 'http://127.0.0.1:8787',
    auth: 'Bearer',
    protocol: 'hub',
    model: 'index_tts2',
    price: 0,
    voices: ['已授权'],
  }
  const active = await save(api, hub, 0, '')
  const query = helper(active, { op: 'sampleCatalogue', url: 'https://unsafe.example.invalid' })
  await assert.rejects(api.call({ ...query, confirmed: false }), /确认/)
  await assert.rejects(api.call({ ...query, routeScope: 'bad' }), /改变/)
  assert.equal(requests.length, 0)
  assert.deepEqual(await api.call(query), ['qwen3_tts_voicedesign', 'irodori_tts'])
  assert.equal(requests[0].path, '/api/instances')
  assert.equal(requests[0].host, '127.0.0.1')
  await assert.rejects(api.call(helper(active, { model: 'index_tts2' })), /模型/)
  const next = await api.call(helper(active, { model: 'irodori_tts' }))
  assert.deepEqual(next.speech, active.speech)
  const model = next.routes.at(-1)
  const plan = await api.call({
    ...identity(model),
    op: 'samplePlan',
    language: 'Chinese',
    revision: 2,
  })
  assert.equal(plan.language, 'Japanese')
  assert.match(plan.text, /[\u3040-\u309f]/)
  assert.equal(requests.length, 1)
})
test('Fish free catalogue excludes private voices and a preset uses the same fixed origin and only chosen IDs', async (t) => {
  const id = 'a'.repeat(32)
  const record = {
    _id: id,
    title: '晨风',
    type: 'tts',
    state: 'trained',
    visibility: 'public',
    tags: ['male', 'young'],
  }
  const { api, requests } = await serviceFixture(t, () =>
    Response.json({
      items: [
        record,
        { ...record, _id: 'b'.repeat(32), visibility: 'private' },
        { ...record, _id: 'c'.repeat(32), dmca_taken_down: true },
      ],
    }),
  )
  const fish = {
    url: 'https://api.fish.audio/v1/tts',
    auth: 'Bearer',
    protocol: 'fish',
    model: 'drama-3',
    voices: [id],
    price: 0.5,
  }
  const active = await save(api, fish, 0, 'mock-fish')
  const query = helper(active, { op: 'sampleCatalogue', language: 'ja', query: privateMarker })
  await assert.rejects(api.call({ ...query, confirmed: false }), /确认/)
  await assert.rejects(api.call({ ...query, language: privateMarker }), /语言/)
  assert.equal(requests.length, 0)
  const page = await api.call(query)
  assert.deepEqual(page.voices, [{ id, name: '晨风', gender: 'male', age: 'adult' }])
  assert.equal(requests[0].path, '/model')
  assert.equal(requests[0].query.get('language'), 'ja')
  assert.ok(!requests[0].query.has('title'))
  const config = helper(active, {
    model: 's3-pro-free',
    voices: [id],
    url: 'https://unsafe.example.invalid',
    key: 'mock-injected',
  })
  await assert.rejects(api.call({ ...config, price: 1 }), /免费/)
  await assert.rejects(api.call({ ...config, model: 'drama-3' }), /免费/)
  await assert.rejects(api.call({ ...config, voices: ['invalid'] }), /32/)
  const result = await api.call(config)
  assert.deepEqual(result.speech, active.speech)
  assert.equal(result.routes.at(-1).host, 'api.fish.audio')
  assert.equal(result.routes.at(-1).price, 0)
  assert.equal(result.profiles.at(-1).hasKey, true)
  assert.equal(requests.length, 1)
})
test('MiMo design helper reuses the protected account without copying voice-clone references or directing text', async (t) => {
  const { api, requests } = await serviceFixture(t, () =>
    Response.json({ choices: [{ message: { audio: { data: wav.toString('base64') } } }] }),
  )
  const active = await save(api, { ...reader, direction: privateMarker }, 0, 'sample-mimo')
  const config = helper(active, { model: 'mimo-v2.5-tts-voicedesign', price: 0.4 })
  await assert.rejects(api.call({ ...config, model: reader.model }), /设计/)
  await assert.rejects(api.call({ ...config, confirmed: false }), /确认/)
  const next = await api.call(config)
  const selected = next.routes.at(-1)
  assert.equal(selected.requiresReference, false)
  assert.equal(selected.price, 0.4)
  assert.equal(requests.length, 0)
  const sample = await api.call({
    ...identity(selected),
    op: 'sampleMake',
    confirmed: true,
    language: 'Chinese',
    revision: 2,
  })
  assert.ok(wav.equals(sample.bytes))
  assert.ok(!JSON.stringify(requests[0].body).includes(privateMarker))
  assert.ok(requests[0].headers.Authorization === 'Bearer sample-mimo')
  await api.call({ op: 'sampleDiscard', ticket: sample.ticket })
})
const previewUrl = 'https://media.example.invalid/preview'
const request = ({ method }) =>
  method === 'POST' ? Response.json({ status: 'SUCCESS', url: previewUrl }) : new Response(wav)
test('MOSS design is a separate preview-only sample source with its own rate and no book metadata', async (t) => {
  const { api, requests } = await serviceFixture(t, request)
  api.mp3Decoder = async () => {
    throw new Error()
  }
  const state = await save(api, moss, 0)
  const [route] = state.sampleDesigns
  assert.equal(route.model, 'moss-voice-design-2.0')
  assert.equal(route.price, moss.designPrice)
  assert.equal(state.routes.length, 1)
  const p = {
    ...args,
    ...identity(route),
    revision: 1,
    text: privateMarker,
    role: privateMarker,
    brief: privateMarker,
  }
  const preview = await api.call({ ...p, op: 'samplePlan' })
  assert.ok(preview.sampleDesign)
  assert.equal(
    preview.cost,
    Math.ceil(Array.from(preview.text).length * moss.designPrice * 100) / 1e6,
  )
  await assert.rejects(api.call({ ...p, op: 'sampleMake' }), /确认/)
  await assert.rejects(
    api.call({ ...p, op: 'sampleMake', confirmed: true, voice: '在线 · ' + privateMarker }),
    /音色/,
  )
  await assert.rejects(api.render({ ...p, serviceRevision: 1 }), /配置/)
  assert.equal(requests.length, 0)
  const result = await api.call({
    ...p,
    op: 'sampleMake',
    confirmed: true,
    price: 0,
    mode: 'create',
    create_voice: true,
  })
  assert.ok(wav.equals(result.bytes))
  assert.equal(requests.length, 2)
  assert.equal(requests[0].path, '/v1/audio/voice/generations')
  assert.equal(requests[0].body.create_voice, false)
  assert.equal(requests[0].body.input, preview.text)
  assert.equal(requests[0].body.instruction, p.voice.slice(5))
  assert.ok(
    ![privateMarker, args.batchId].some((v) => JSON.stringify(requests[0].body).includes(v)),
  )
  assert.deepEqual(requests[1].headers, {})
  const usage = await api.call({ op: 'usage' })
  assert.equal(usage.totals.spend, preview.cost)
  assert.equal(usage.rows[0].kind, 'sample')
  assert.equal(usage.rows[0].model, route.model)
  assert.equal(usage.rows[0].book, args.book)
  assert.equal(usage.rows[0].batchId, args.batchId)
  await api.call({ op: 'sampleDiscard', ticket: result.ticket })
})

test('Archived MOSS design remains isolated from a MiMo reader, validates MP3 and does not silently replace a missing route', async (t) => {
  const frame = Buffer.alloc(417)
  frame.set([255, 251, 144, 192])
  const mp3 = Buffer.concat(Array(100).fill(frame))
  const { api, requests } = await serviceFixture(t, (req) =>
    req.method === 'POST' ? request(req) : new Response(mp3),
  )
  api.mp3Decoder = async (audio, limit) => {
    assert.ok(mp3.equals(audio))
    assert.ok(limit >= wav.length - 44)
    return wav.subarray(44)
  }
  await save(api, moss, 0, 'archived-demo')
  const archived = await api.call({
    op: 'profileSave',
    kind: 'speech',
    name: '设计',
    confirmed: true,
    revision: 1,
  })
  const state = await save(api, reader, 2, 'reader-demo')
  const [design] = state.sampleDesigns
  const primary = identity(design)
  await assert.rejects(
    api.call({ op: 'sampleSources', revision: 3, primary, suggest: true, batch: true }),
    /逐批补齐/,
  )
  const preference = await api.call({ op: 'sampleSources', revision: 3, primary, suggest: true })
  const p = {
    ...args,
    revision: preference.revision,
    targetId: '',
    targetVoice: '在线 · 合成样音',
    voiceGender: 2,
  }
  const proposal = await api.call({ ...p, op: 'sampleSuggest' })
  assert.ok(proposal.primary.sampleDesign)
  assert.match(proposal.primary.voice, /女声/)
  assert.equal(requests.length, 0)
  const plan = proposal.primary
  const result = await api.call({
    ...p,
    ...primary,
    voice: plan.voice,
    op: 'sampleMake',
    confirmed: true,
  })
  assert.ok(wav.equals(result.bytes))
  assert.ok(requests[0].headers.Authorization === 'Bearer archived-demo')
  assert.equal(requests.length, 2)
  await api.call({ op: 'sampleDiscard', ticket: result.ticket })
  const removed = await api.call({
    op: 'profileDelete',
    id: archived.profiles[0].id,
    kind: 'speech',
    confirmed: true,
    revision: 4,
  })
  assert.deepEqual(removed.sampleSources, { suggest: true, unavailable: true })
  await assert.rejects(
    api.call({ ...args, ...primary, revision: 5, op: 'sampleMake', confirmed: true }),
  )
  assert.equal(requests.length, 2)
})

test('Design quote uses the protected configured price and blocks above the daily cap before submission', async (t) => {
  const { api, requests } = await serviceFixture(t, request)
  api.mp3Decoder = async () => {}
  const state = await save(api, { ...moss, designPrice: 1e6 }, 0)
  const p = { ...args, ...identity(state.sampleDesigns[0]), revision: 1 }
  await assert.rejects(api.call({ ...p, op: 'sampleMake', price: 0, confirmed: true }), /上限/)
  assert.equal(requests.length, 0)
})
