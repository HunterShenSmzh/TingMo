import test from 'node:test'
import assert from 'node:assert/strict'
import { writeFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { encodeWave } from '../ui/pcm.mjs'
import { actorScope, changeBinding, setReader } from '../ui/actor-voices.mjs'
import { autoVoices, castLibrary, resolveActor, setProfile } from '../ui/cast-library.mjs'
import { matchVoices } from '../ui/services-casting.mjs'
import { checkReaderNow, archiveReader, readerChoice } from '../ui/services-casting-reader.mjs'
import { estimateRoutes } from '../ui/services-routes.mjs'
import { voiceIndex } from '../ui/services-moss.mjs'
import { mimoPreset, mimoClone, mimoDesign } from '../ui/services-reading.mjs'

const signal = Float32Array.from({ length: 48000 }, (_, i) => Math.sin(i * 0.081) * 0.12)
const wav = Buffer.from(encodeWave({ sampleRate: 24000, channels: [signal] }))
const mimo = {
  url: 'https://api.xiaomimimo.com/v1/chat/completions',
  protocol: 'mimo',
  auth: 'Bearer',
  price: 0,
  voices: ['冰糖', 'Mia'],
  model: mimoPreset,
}
const source = {
  url: 'https://source.example.invalid/speech',
  protocol: 'custom',
  auth: 'Bearer',
  price: 0,
  voices: ['a', 'b'],
  model: 'free',
  format: 'wav',
  template: '{"text":"{{text}}","voice":"{{voice}}"}',
}
const target = {
  ...source,
  model: 'reader',
  url: 'https://reader.example.invalid/speech',
  voices: ['slot'],
  template: '{"text":"{{text}}","sample":"{{reference_audio}}"}',
}
const moss = {
  url: 'https://api.moss.cn/v1/audio/speech',
  protocol: 'moss',
  auth: 'Bearer',
  price: 0.1,
  voices: [],
  model: 'moss-tts-2.0-pro-preview',
}
const fish = {
  protocol: 'fish',
  url: 'https://api.fish.audio/v1/tts',
  model: 'drama-3',
  auth: 'Bearer',
  voices: ['参考音'],
  fishInline: true,
  price: 2,
}
const hub = {
  protocol: 'hub',
  url: 'http://127.0.0.1:8787',
  model: 'breeze-tts',
  auth: 'Bearer',
  price: 0,
  voices: ['清朗温和的声音'],
}
const role = '林晴'
const book = { id: 8, series: '样例丛书' }
const second = { id: 9, series: book.series }
const text = '只用于最终朗读的句子。'
const batchId = 'reader_test'
const pick = (r, voice) => ({ profileId: r.id, routeScope: r.scope, ...(voice ? { voice } : {}) })
const origin = (r) => pick(r, r.voices[0])
const readRole = (profile) => ({
  version: 1,
  profiles: [{ series: book.series, role, aliases: ['小晴'], gender: '女', ...profile }],
  bindings: [],
  seriesRules: [],
  lexicon: {},
  global: [],
})
const noNetwork = () => {
  throw Error('unexpected network call')
}
const directory = ({ path }) => {
  if (path.endsWith('/public'))
    return Response.json({ data: [{ id: 'shared', name: '公用', language: 'zh-CN' }] })
  if (path.endsWith('/private'))
    return Response.json({ data: [{ id: 'personal', status: 'ACTIVE', name: '私有' }] })
  if (path === '/v1/audio/voices') return Response.json({ id: 'new-voice', status: 'ACTIVE' })
  return noNetwork()
}
async function setup(t, handler = noNetwork) {
  const f = await serviceFixture(t, handler)
  const samples = [],
    holds = []
  const narrator = {
    voices: async () => ['测试甲', '测试乙'],
    render: async (speech) => {
      samples.push(speech)
      return wav
    },
  }
  let api = f.api
  api.narrator = narrator
  const call = (op, p = {}) => api.call({ op, ...p })
  let state = await call('state')
  const update = async (op, p = {}) => (state = await call(op, { revision: state.revision, ...p }))
  const refresh = async () => (state = await call('state'))
  const save = (config, opts = {}) =>
    update('save', {
      kind: 'speech',
      config,
      key: config.protocol === 'hub' ? '' : 'fixture-only',
      ...(config.protocol === 'moss' ? { syncMoss: true } : {}),
      ...opts,
    })
  const saved = async (config, active) => {
    await save(config)
    const archived = await update('profileSave', {
      kind: 'speech',
      confirmed: true,
      name: '独立服务',
    })
    const id = archived.routes.find((r) => r.id).id
    await save(active)
    return state.routes.find((r) => r.id === id)
  }
  const local = async () => origin(await call('sampleLocal', { revision: state.revision }))
  const scope = actorScope(() => state.routes)
  const actors = readRole()
  const data = {
    book,
    chapter: 1,
    cues: [
      { id: 1, text, role: '小晴' },
      { id: 2, text, role },
    ],
  }
  const resolve = (b = book, name = role) => resolveActor(actors, b, name, scope)
  const check = async (reader) => call('sampleReaderCheck', { revision: state.revision, reader })
  const set = async (reader) =>
    setReader(actors, book.id, role, reader ? (await check(reader)).reader : null, scope)
  const task = { auto: true, cast: true, batchId }
  let saves = 0
  const run = (overrides = {}, options = {}) =>
    matchVoices(
      {
        call,
        refresh,
        ask: async () => true,
        readerReview: async () => true,
        mossReview: async () => true,
        yuan: String,
        ...overrides,
      },
      {
        data,
        task,
        actors: [],
        resolve,
        bind: async (b, name, v) => changeBinding(actors, b.id, name, v, scope),
        stopped: () => false,
        checkpoint: async () => {
          saves++
        },
        reserve: async (cost, auth) => holds.push({ cost, auth }),
        ...options,
      },
    )
  const ticket = async (reader, voice) => {
    const p = {
      reader,
      revision: state.revision,
      book: book.id,
      roleKey: JSON.stringify(['book', book.id, role]),
      batchId,
      targetVoice: voice,
      targetId: reader.profileId,
      pin: true,
      language: 'Chinese',
      voiceGender: 2,
      narrator: false,
    }
    return { ...p, ...(await call('sampleReaderSlot', p)) }
  }
  const cleanup = async (id) => {
    const route = (await refresh()).routes.find((r) => r.id === id)
    for (const voice of route.references)
      await update('sampleDetach', { targetId: id, targetVoice: voice, confirmed: true })
  }
  return {
    f,
    call,
    update,
    refresh,
    save,
    saved,
    set,
    scope,
    data,
    task,
    resolve,
    actors,
    check,
    run,
    samples,
    holds,
    local,
    ticket,
    cleanup,
    restart: () => {
      api = f.open()
      api.narrator = narrator
      return refresh()
    },
    get saves() {
      return saves
    },
    get state() {
      return state
    },
    get api() {
      return api
    },
  }
}

test('a book reader overlays aliases, preserves the series and local voice, and never falls back after route changes', async (t) => {
  const x = await setup(t)
  const r = await x.saved(mimo, source)
  x.actors.profiles[0].voice = '系列音色'
  changeBinding(x.actors, book.id, role, { voice: '原有本卷声音' }, x.scope)
  await x.set(pick(r))
  const actor = x.resolve(book, '小晴')
  assert.equal(actor.voice, undefined)
  assert.equal(actor.readerPending, true)
  assert.equal(actor.readerRole, role)
  assert.equal(x.resolve(second).voice, '系列音色')
  assert.deepEqual(autoVoices(x.actors, x.data, ['Windows 声音']), [])
  assert.throws(
    () => changeBinding(x.actors, book.id, role, { voice: '本机声音' }, x.scope),
    /独立朗读/,
  )
  assert.throws(
    () => changeBinding(x.actors, book.id, role, origin(x.state.routes[0]), x.scope),
    /独立朗读/,
  )
  const manual = { ...origin(r), locked: true }
  changeBinding(x.actors, book.id, role, manual, x.scope)
  assert.equal(x.resolve().voice, manual.voice)
  assert.equal(x.resolve().reader.locked, true)
  assert.throws(
    () =>
      changeBinding(x.actors, book.id, role, { ...manual, readerExpected: actor.reader }, x.scope),
    /已改变/,
  )
  const unified = setProfile(
    x.actors,
    book,
    { role, voice: '新的共享音色' },
    [book, second],
    true,
    x.scope,
  )
  assert.equal(resolveActor(unified, book, role, x.scope).voice, manual.voice)
  assert.equal(resolveActor(unified, second, role, x.scope).voice, '新的共享音色')
  await x.update('profileDelete', { kind: 'speech', id: r.id, confirmed: true })
  assert.equal(x.resolve().voice, undefined)
  assert.equal(x.resolve().readerPending, false)
  await assert.rejects(x.run(), /移除/)
  await x.set(null)
  assert.equal(x.resolve().voice, '原有本卷声音')
  assert.equal(x.f.requests.length, 0)
})

test('series keys and independent choices survive save, reload, and retiring the series', async (t) => {
  const x = await setup(t)
  await x.save(source)
  const r = x.state.routes[0]
  await x.set(pick(r))
  let stored = { ...x.actors, seriesKeys: [{ series: book.series, key: '原系列' }] }
  const cast = castLibrary({
    prefs: {},
    services: { routeScope: x.scope },
    voices: () => ['系统语音'],
    call: async (op, p) =>
      op === 'library'
        ? { books: [book, second] }
        : p.data
          ? (stored = structuredClone(p.data))
          : structuredClone(stored),
  })
  await cast.load()
  assert.equal(cast.resolve(book, role).seriesKey, '原系列')
  await cast.assign(x.data)
  assert.equal(cast.resolve(book, role).readerPending, true)
  await cast.bind(book, '小晴', { ...origin(r), locked: true })
  await cast.load()
  assert.equal(cast.resolve(book, role).voice, r.voices[0])
  assert.equal(cast.resolve(second, role).reader, undefined)
  assert.equal((await cast.actors(second)).filter((a) => a.voice === r.voices[0]).length, 1)
  assert.deepEqual(stored.seriesKeys, [{ series: book.series, stableId: '原系列' }])
  await cast.dissolve(book.series)
  assert.ok(stored.seriesKeys[0].stableId)
  assert.ok(!Object.hasOwn(stored.seriesKeys[0], 'key'))
  assert.notEqual(cast.resolve(book, role).seriesKey, '原系列')
  assert.equal(cast.resolve({ ...book, series: '' }, role).voice, r.voices[0])
  await cast.forgetBooks([book.id], [])
  assert.equal(cast.resolve(book, role).reader, undefined)
})

test('independent archived voices are matched once per canonical role, only after review, even in local-cast mode', async (t) => {
  const x = await setup(t)
  const r = await x.saved(mimo, source)
  const reader = pick(r)
  await x.set(reader)
  assert.deepEqual(estimateRoutes(x.state, [{ ...reader, text, pendingReader: true }]).hosts, [
    r.host,
  ])
  assert.equal(await x.run({ ask: async () => false }), false)
  assert.equal(x.saves, 0)
  assert.equal(await x.run({}, { stopped: () => true }), false)
  let count = 0
  assert.equal(
    await x.run({
      ask: async (_, detail) => {
        assert.ok(detail.includes(r.host))
        count++
        return true
      },
    }),
    true,
  )
  assert.equal(x.resolve().profileId, r.id)
  assert.ok(r.voices.includes(x.resolve().voice))
  assert.equal(x.resolve().readerPending, false)
  assert.equal(count, 1)
  assert.equal(x.saves, 1)
  assert.equal(await x.run({ ask: noNetwork }), true)
  assert.equal(x.saves, 1)
  assert.equal(x.holds.length, 0)
  assert.equal(x.f.requests.length, 0)
})

test('reference generation uses the exact primary, asks separately after failure, and only attaches to a reviewed saved target', async (t) => {
  const x = await setup(t, (req) =>
    req.host === 'reader.example.invalid' ? new Response(wav) : new Response(null, { status: 503 }),
  )
  const r = await x.saved(target, source)
  const primary = origin(x.state.routes[0])
  const reader = { ...pick(r), primary, fallback: await x.local() }
  await x.set(reader)
  const initial = x.state.revision
  const prompts = []
  try {
    assert.equal(
      await x.run({
        ask: async (title, description) => {
          prompts.push([title, description])
          return true
        },
        readerReview: async ({ draft, target }) => {
          assert.equal(target.id, r.id)
          assert.deepEqual(x.state.routes.find((v) => v.id === r.id).references, [])
          assert.ok(draft.bytes.length)
          return true
        },
      }),
      true,
    )
    assert.equal(prompts.length, 2)
    assert.match(prompts[1][0], /备用/)
    assert.match(prompts[1][1], /可能已计费/)
    assert.deepEqual(x.holds, [
      { cost: 0, auth: { host: 'source.example.invalid', confirmed: true, revision: initial } },
      { cost: 0, auth: { local: true, confirmed: true, revision: initial } },
    ])
    assert.equal(x.samples.length, 1)
    assert.equal(x.f.requests.length, 1)
    assert.equal(x.f.requests[0].body.voice, 'a')
    assert.equal(x.f.requests[0].body.text, x.samples[0].text)
    for (const privateText of [text, role, '小晴', book.series])
      assert.ok(!x.samples[0].text.includes(privateText))
    await x.restart()
    const { voice, profileId } = x.resolve()
    assert.match(voice, /角色样音/)
    assert.equal(profileId, r.id)
    assert.deepEqual(x.state.routes[0].references, [])
    assert.equal(x.state.sampleSources, null)
    const speech = {
      voice,
      profileId,
      text,
      serviceRevision: x.state.revision,
      routeScope: r.scope,
    }
    assert.deepEqual(estimateRoutes(x.state, [speech]).referenceHosts, [r.host])
    await x.api.render(speech)
    assert.equal(x.f.requests.length, 2)
    assert.equal(x.f.requests[1].host, r.host)
    assert.deepEqual(Object.keys(x.f.requests[1].body).sort(), ['sample', 'text'])
    assert.equal(x.f.requests[1].body.text, text)
    assert.ok(x.f.requests[1].body.sample.length > 100)
  } finally {
    await x.cleanup(r.id)
  }
  assert.equal(x.resolve().readerPending, true)
})

test('audition decline, stale in-flight edit and complete cues do not create a slot or write the character', async (t) => {
  const x = await setup(t)
  await x.save(target)
  const r = x.state.routes[0]
  await x.set({ ...pick(r), primary: await x.local() })
  assert.equal(await x.run({ ask: async () => false }), false)
  assert.equal(x.samples.length, 0)
  assert.equal(await x.run({ readerReview: async () => false }), false)
  assert.equal(x.samples.length, 1)
  await assert.rejects(
    x.run({
      readerReview: async () => {
        await x.set(null)
        return true
      },
    }),
    /已改变/,
  )
  assert.equal(x.samples.length, 2)
  assert.equal(x.resolve().reader, undefined)
  await x.set({ ...pick(r), primary: await x.local() })
  for (const cue of x.data.cues) cue.current = { version: 1 }
  assert.equal(await x.run({ ask: noNetwork }), true)
  assert.equal(x.saves, 0)
  assert.deepEqual((await x.refresh()).routes[0].voices, r.voices)
  assert.equal(x.f.requests.length, 0)
})

test('reader tickets prevent changed role, destination, language or source, repeated send and unscoped attach', async (t) => {
  const x = await setup(t)
  await x.save({
    ...target,
    template: '{"text":"{{text}}","sample":"{{reference_audio}}","voice":"{{voice}}"}',
  })
  const r = x.state.routes[0]
  const primary = await x.local()
  const reader = { ...pick(r), primary }
  assert.equal((await x.check(reader)).spare, null)
  await assert.rejects(x.ticket(reader, '在线 · 新造编号'))
  await assert.rejects(x.check({ ...reader, fallback: primary }), /不同/)
  await assert.rejects(x.check({ ...pick(r), fallback: primary }))
  await assert.rejects(x.check(origin(r)), /参考音/)
  const p = await x.ticket(reader, r.voices[0])
  for (const patch of [
    { roleKey: 'other' },
    { book: second.id },
    { batchId: 'different' },
    { language: 'English' },
    { narrator: true },
    { targetId: 'other' },
    { targetVoice: '在线 · 不存在' },
    { revision: 0 },
    { readerTicket: 'stale' },
  ])
    await assert.rejects(x.call('sampleSuggest', { ...p, ...patch }))
  const args = { ...p, ...primary }
  await assert.rejects(x.call('sampleMake', args), /请先确认/)
  await assert.rejects(x.call('sampleMake', { ...args, confirmed: true, voice: '系统 · 其他' }))
  assert.equal(x.samples.length, 0)
  const draft = await x.call('sampleMake', { ...args, confirmed: true })
  await assert.rejects(x.call('sampleMake', { ...args, confirmed: true }), /已提交/)
  await assert.rejects(
    x.call('sampleAttach', { ...p, ticket: draft.ticket, confirmed: true, reader: undefined }),
    /角色/,
  )
  await assert.rejects(
    x.call('sampleAttach', { ...p, ticket: draft.ticket, confirmed: true, book: second.id }),
  )
  await x.call('sampleDiscard', { ticket: draft.ticket })
  assert.equal(x.samples.length, 1)
  assert.equal(x.f.requests.length, 0)
})

test('linked account changes invalidate previously planned sample requests before generation', async (t) => {
  const x = await setup(t)
  const fixture = (k) =>
    writeFile(x.f.source, JSON.stringify({ skey_list: [{ name: 'mimo', skey: k }] }))
  await fixture('fixture-first')
  const ticket = await x.api.link(x.f.source, { protocol: 'mimo', revision: 0 })
  await x.save({ ...mimo, model: mimoClone, voices: ['slot'] }, { ticket, key: undefined })
  const r = x.state.routes[0]
  const reader = { ...origin(r), primary: await x.local() }
  const p = await x.ticket(reader, reader.voice)
  await fixture('fixture-second')
  await assert.rejects(x.call('sampleSuggest', p), /变化/)
  await assert.rejects(x.call('sampleMake', { ...p, ...reader.primary, confirmed: true }), /变化/)
  assert.equal(x.samples.length, 0)
  assert.equal(x.f.requests.length, 0)
})

test('archived MOSS auto-matching uses only synced public entries and keeps hand-picked private IDs', async (t) => {
  const x = await setup(t, directory)
  const r = await x.saved(moss, source)
  const initial = x.f.requests.length
  await x.set(pick(r))
  assert.equal(await x.run(), true)
  assert.equal(x.resolve().voice, '在线 · shared')
  await x.set({ ...pick(r, '在线 · personal'), locked: true })
  assert.equal(await x.run({ ask: noNetwork }), true)
  assert.equal(x.resolve().voice, '在线 · personal')
  const voices = voiceIndex([{ ...book, title: '本卷' }], x.actors, [r], [{ id: 'personal' }])
  assert.deepEqual([...voices.get('personal').roles], [role])
  assert.equal(
    voiceIndex(
      [{ ...book, title: '本卷' }],
      x.actors,
      [{ ...r, scope: 'other' }],
      [{ id: 'personal' }],
    ).size,
    0,
  )
  assert.equal(x.f.requests.length, initial)
})

test('archived MOSS registration reviews a draft across restart, then uploads only once to the chosen target', async (t) => {
  const x = await setup(t, directory)
  const r = await x.saved(moss, source)
  const initial = x.f.requests.length
  const reader = { ...pick(r), primary: await x.local(), registerPrice: 0.2 }
  await assert.rejects(x.check({ ...reader, registerPrice: undefined }), /价格/)
  await assert.rejects(x.check({ ...reader, primary: origin(r) }), /其他协议/)
  await x.set(reader)
  const revision = x.state.revision
  assert.equal(await x.run({ mossReview: async () => false }), false)
  assert.equal(x.f.requests.length, initial)
  assert.equal(x.samples.length, 1)
  await x.restart()
  assert.equal(
    await x.run({
      mossReview: async ({ bytes, cost }) => {
        assert.ok(bytes.length > 100)
        assert.equal(cost, 0.2)
        return true
      },
    }),
    true,
  )
  assert.equal(x.resolve().voice, '在线 · new-voice')
  assert.equal(x.resolve().profileId, r.id)
  assert.equal(x.samples.length, 1)
  assert.deepEqual(x.holds, [
    { cost: 0, auth: { local: true, confirmed: true, revision } },
    { cost: 0.2, auth: { host: 'api.moss.cn', confirmed: true, revision } },
  ])
  assert.equal(x.f.requests.length, initial + 1)
  const last = x.f.requests.at(-1)
  assert.equal(last.path, '/v1/audio/voices')
  assert.deepEqual([...last.body.keys()], ['audio_sample'])
  assert.equal(x.state.routes[0].voices.includes('在线 · new-voice'), false)
  await x.set(reader)
  assert.equal(await x.run(), true)
  assert.equal(x.resolve().voice, '在线 · new-voice')
  assert.equal(x.f.requests.length, initial + 1)
})

test('an unselected source finds an unused voice locally and respects fixed source choices', async (t) => {
  const x = await setup(t, () => new Response(wav))
  const r = await x.saved(target, source)
  const primary = pick(x.state.routes[0])
  const reader = { ...pick(r), primary }
  await x.set(reader)
  try {
    assert.equal(await x.run(), true)
    const next = await x.check(reader)
    assert.equal(next.reader.primary.voice, undefined)
    const params = await x.ticket(reader, next.spare)
    assert.equal((await x.call('sampleSuggest', params)).primary.voice, '在线 · b')
    const fixed = { ...reader, primary: origin(x.state.routes[0]) }
    await assert.rejects(x.call('sampleSuggest', await x.ticket(fixed, next.spare)), /没有独立/)
    assert.equal(x.f.requests.length, 1)
  } finally {
    await x.cleanup(r.id)
  }
})

test('an independent reader can match Fish public candidates without a configured source ID or active global auto-cast', async (t) => {
  const entries = ['1', '2', '3'].map((s, i) => ({
    _id: s.repeat(32),
    type: 'tts',
    state: 'trained',
    title: '声音' + s,
    tags: [i === 0 ? 'male' : 'female', 'young'],
    visibility: i === 1 ? 'private' : 'public',
  }))
  const x = await setup(t, (req) =>
    req.method === 'GET'
      ? Response.json({ items: entries })
      : new Response(wav.subarray(44), { headers: { 'content-type': 'audio/pcm' } }),
  )
  const r = await x.saved(target, fish)
  const extras = await x.call('sampleReaderCheck', { revision: x.state.revision, list: true })
  assert.equal(extras.public.length, 2)
  const reader = { ...pick(r), primary: pick(extras.public[0]), discover: true }
  await assert.rejects(x.check({ ...reader, discover: false }), /逐人/)
  await assert.rejects(x.check({ ...reader, primary: origin(x.state.routes[0]) }))
  await x.set(reader)
  assert.equal(await x.run({ ask: async () => false }), false)
  assert.equal(x.f.requests.length, 0)
  assert.equal(await x.run({ ask: async (title) => title.includes('查询制样') }), false)
  assert.equal(x.f.requests.length, 1)
  try {
    assert.equal(await x.run(), true)
    assert.equal(x.f.requests.length, 3)
    const send = x.f.requests.at(-1)
    assert.equal(send.headers.model, 's3-pro-free')
    assert.equal(send.body.reference_id, entries[2]._id)
    assert.ok(!JSON.stringify(send.body).includes(text))
    assert.ok(!JSON.stringify(send.body).includes(role))
    assert.equal(x.holds.length, 1)
    assert.equal(x.holds[0].auth.host, 'api.fish.audio')
  } finally {
    await x.cleanup(r.id)
  }
})

test('Hub directory confirmation covers a single ticket and never authorizes other characters or a different host', async (t) => {
  const x = await setup(t, () =>
    Response.json([{ id: 'ready', modelId: 'qwen3_tts_voicedesign', status: 'READY' }]),
  )
  await x.save(hub, { key: '' })
  await x.update('profileSave', { kind: 'speech', confirmed: true, name: '制样助手' })
  await x.save(target)
  const [r, s] = x.state.routes
  const reader = { ...origin(r), primary: pick(s), discover: true }
  const p = await x.ticket(reader, reader.voice)
  const { query } = await x.call('sampleSuggest', p)
  const request = { ...p, ...query, confirmed: true }
  await assert.rejects(x.call('sampleDiscover', { ...request, book: second.id }))
  await assert.rejects(x.call('sampleDiscover', { ...request, reader: undefined }))
  assert.equal(x.f.requests.length, 0)
  const { discovery } = await x.call('sampleDiscover', request)
  await assert.rejects(x.call('sampleDiscover', request))
  const { primary } = await x.call('sampleSuggest', { ...p, discovery })
  assert.equal(primary.model, 'qwen3_tts_voicedesign')
  assert.equal(primary.host, s.host)
  const alt = await x.ticket(reader, reader.voice)
  await assert.rejects(x.call('sampleSuggest', { ...alt, discovery }), /候选/)
  assert.equal(x.f.requests.length, 1)
})

test('a failed role directory query offers an independently confirmed fallback with no paid retry', async (t) => {
  const x = await setup(t, () => new Response(null, { status: 503 }))
  const r = await x.saved(target, fish)
  const extras = await x.call('sampleReaderCheck', { revision: x.state.revision, list: true })
  await x.set({
    ...pick(r),
    primary: pick(extras.public[0]),
    discover: true,
    fallback: await x.local(),
  })
  assert.equal(await x.run({ ask: async (title) => !title.includes('备用') }), false)
  assert.equal(x.samples.length, 0)
  assert.equal(x.f.requests.length, 1)
  try {
    assert.equal(await x.run(), true)
    assert.equal(x.f.requests.length, 2)
    assert.equal(x.samples.length, 1)
    assert.equal(x.holds.length, 1)
    assert.equal(x.holds[0].auth.local, true)
  } finally {
    await x.cleanup(r.id)
  }
})

test('manual reader checks work before recasting existing takes and never submit the old dialogue', async (t) => {
  const x = await setup(t)
  await x.save(target)
  const r = x.state.routes[0]
  await x.set({ ...origin(r), locked: true, primary: await x.local() })
  const cues = x.data.cues.map((c) => ({
    ...c,
    current: { recording: 'old' },
    delivery: { language: 'English' },
  }))
  const data = { ...x.data, cues }
  assert.deepEqual(estimateRoutes(x.state, [{ ...pick(r), text, pendingReader: true }]).hosts, [
    r.host,
  ])
  try {
    assert.equal(
      await checkReaderNow({
        data,
        role,
        resolve: x.resolve,
        actors: async () => [],
        stopped: () => false,
        bind: async (b, n, v) => changeBinding(x.actors, b.id, n, v, x.scope),
        services: {
          refresh: x.refresh,
          matchVoices: (params) => {
            assert.ok(!JSON.stringify(params.data).includes(text))
            return x.run({}, params)
          },
        },
      }),
      true,
    )
    assert.equal(x.samples.length, 1)
    assert.match(x.samples[0].text, /sun/)
    assert.equal(x.resolve().voice, r.voices[0])
    assert.equal(x.resolve().reader.locked, true)
    assert.equal(cues[0].current.recording, 'old')
    assert.equal(x.f.requests.length, 0)
  } finally {
    await x.cleanup(r.id)
  }
})

test('saved prompt readers add an approved description to only the requested model without synthesizing', async (t) => {
  const x = await setup(t)
  const cfg = { ...mimo, model: mimoDesign, voices: ['原声音'] }
  const r = await x.saved(cfg, source)
  x.actors.profiles[0].brief = '干净清朗的女声'
  await x.set(pick(r))
  assert.equal(await x.run({ ask: async () => false }), false)
  assert.equal((await x.refresh()).routes[1].voices.length, 1)
  const args = { revision: x.state.revision, reader: pick(r), voice: '安全的描述' }
  await assert.rejects(x.call('sampleReaderVoice', args))
  await assert.rejects(
    x.call('sampleReaderVoice', { ...args, voice: 'https://invalid.test', confirmed: true }),
  )
  await assert.rejects(
    x.call('sampleReaderVoice', { ...args, reader: pick(x.state.routes[0]), confirmed: true }),
  )
  assert.equal(await x.run(), true)
  assert.equal(x.resolve().voice, '在线 · 干净清朗的女声')
  assert.equal(x.state.routes[0].voices.includes(x.resolve().voice), false)
  assert.equal(x.state.routes[1].voices.includes(x.resolve().voice), true)
  assert.equal(x.f.requests.length, 0)
})

test('saved Hub directory matches require two decisions and never expose a role or server path in requests', async (t) => {
  const x = await setup(t, () =>
    Response.json([
      { vid: '1', name: '成年男声', path: 'cache/a.wav', text: '样句。' },
      { vid: '2', name: '小晴 · 青年女声', path: 'cache/b.wav', text: '样句。' },
    ]),
  )
  const r = await x.saved(
    { ...hub, model: 'qwen3_tts_base', autoCast: true, hubDirectory: true },
    source,
  )
  await x.set(pick(r))
  assert.equal(await x.run({ ask: async () => false }), false)
  assert.equal(x.f.requests.length, 0)
  assert.equal(await x.run({ hubReview: async () => false }), false)
  assert.equal(x.f.requests.length, 1)
  try {
    assert.equal(
      await x.run({
        hubReview: async ({ host, rows }) => {
          assert.equal(host, r.host)
          assert.equal(rows[0].role, role)
          assert.match(rows[0].voice, /小晴/)
          return true
        },
      }),
      true,
    )
    assert.equal(x.state.routes[1].references.includes(x.resolve().voice), true)
    assert.ok(x.f.requests.every((r) => r.path === '/api/voices' && !r.body && r.query.size === 0))
  } finally {
    await x.cleanup(r.id)
  }
})

test('Fish ID readers exclude the narrator, stop public lookup once enough, and scope the confirmation to book and session', async (t) => {
  const actorId = 'b'.repeat(32)
  const narratorId = 'a'.repeat(32)
  const x = await setup(t, ({ query }) =>
    Response.json({
      items: [
        {
          _id: query.get('page_number') === '1' ? narratorId : actorId,
          type: 'tts',
          state: 'trained',
          visibility: 'public',
          title: '候选',
        },
      ],
      has_more: true,
    }),
  )
  const r = await x.saved({ ...fish, fishInline: false, voices: [narratorId] }, source)
  const reader = pick(r)
  await x.set(reader)
  assert.equal(await x.run({ ask: async () => false }), false)
  assert.equal(x.f.requests.length, 0)
  const roleKey = JSON.stringify(['book', book.id, role])
  const scope = { reader, book: book.id, batchId, revision: x.state.revision }
  const { session } = await x.call('fishActorState', { ...scope, roles: [roleKey] })
  const fields = { ...scope, session, roleKey, cursor: '', language: 'zh' }
  await assert.rejects(x.call('fishActorPublic', fields))
  await assert.rejects(x.call('fishActorPublic', { ...fields, book: second.id, confirmed: true }))
  await assert.rejects(x.call('fishActorAdmit', { ...fields, confirmed: true, id: actorId }))
  assert.equal(x.f.requests.length, 0)
  assert.equal(await x.run(), true)
  assert.equal(x.f.requests.length, 2)
  assert.ok(
    x.f.requests.every(
      (r) =>
        r.method === 'GET' && r.path === '/model' && r.query.get('language') === 'zh' && !r.body,
    ),
  )
  assert.equal(x.resolve().voice, '在线 · ' + actorId)
  assert.equal(x.resolve().profileId, r.id)
  assert.equal(x.state.routes[1].voices.length, 2)
})

test('paid Fish reader design splits consent for the preview, private save and final binding', async (t) => {
  const id = 'b'.repeat(32)
  const x = await setup(t, ({ path }) => {
    if (path === '/apikey/self') return Response.json({ effective_scopes: ['*'] })
    if (path === '/v1/voice-design')
      return Response.json({ candidates: [{ audio_base64: wav.toString('base64') }] })
    if (path === '/model')
      return Response.json({ _id: id, visibility: 'private', type: 'tts', state: 'trained' })
    return noNetwork()
  })
  const r = await x.saved(
    {
      ...fish,
      fishInline: false,
      voices: ['d'.repeat(32)],
      autoCast: true,
      autoDesign: true,
      designLimit: 1,
      designRank: 1,
      designPrice: 0.25,
      registerPrice: 0.5,
    },
    source,
  )
  x.actors.profiles[0].priority = '主角'
  await x.set(pick(r))
  const revision = x.state.revision
  assert.equal(await x.run({ fishReview: async () => false }), false)
  assert.equal(x.f.requests.length, 0)
  assert.equal(
    await x.run({ fishReview: async ({ bytes }) => (bytes ? false : '沉稳女声') }),
    false,
  )
  assert.equal(x.f.requests.length, 2)
  await x.restart()
  assert.equal(await x.run({ fishReview: async () => true, ask: async () => false }), false)
  assert.equal(x.resolve().readerPending, true)
  assert.equal(x.f.requests.length, 3)
  await x.restart()
  assert.equal(await x.run(), true)
  assert.equal(x.f.requests.length, 3)
  assert.equal(x.resolve().voice, '在线 · ' + id)
  assert.deepEqual(
    x.holds,
    [0.25, 0.5].map((cost) => ({
      cost,
      auth: { host: 'api.fish.audio', revision, confirmed: true },
    })),
  )
  assert.ok(!JSON.stringify(x.f.requests[1].body).includes(text))
  assert.equal(x.f.requests[2].body.get('visibility'), 'private')
})

test('native MOSS design uses the archived price, requires an explicit review and keeps the role and dialogue local', async (t) => {
  const x = await setup(t, (req) =>
    req.path.endsWith('/generations')
      ? Response.json({ status: 'SUCCESS', voice_id: 'native-created' })
      : directory(req),
  )
  const target = await x.saved({ ...moss, designPrice: 0.75 }, source)
  const reader = { ...pick(target), nativeDesign: true }
  await assert.rejects(x.check({ ...reader, primary: await x.local() }))
  await assert.rejects(x.check({ ...pick(x.state.routes[0]), nativeDesign: true }))
  await x.set(reader)
  const initial = x.f.requests.length
  const revision = x.state.revision
  assert.equal(await x.run({ review: async () => false }), false)
  assert.equal(x.f.requests.length, initial)
  let expected
  assert.equal(
    await x.run({
      review: async ({ batch, account, cost }) => {
        assert.equal(account, target.label)
        expected = Math.ceil(Array.from(batch[0].sample).length * 75) / 1e6
        assert.equal(cost, expected)
        batch[0].brief = '温和稳重的成年女声'
        return true
      },
    }),
    true,
  )
  assert.equal(x.resolve().voice, '在线 · native-created')
  assert.equal(x.resolve().profileId, target.id)
  assert.deepEqual(x.holds, [
    { cost: expected, auth: { host: target.host, revision, confirmed: true } },
  ])
  assert.equal(x.f.requests.length, initial + 1)
  const body = x.f.requests.at(-1).body
  assert.equal(body.create_voice, true)
  assert.equal(body.instruction, '温和稳重的成年女声')
  for (const value of [role, text, '小晴', book.series])
    assert.ok(!JSON.stringify(body).includes(value))
  await x.set(reader)
  await x.restart()
  assert.equal(await x.run(), true)
  assert.equal(x.f.requests.length, initial + 1)
})

test('remembered sources can be copied for a book and later global changes never replace the role choice', async (t) => {
  const x = await setup(t)
  await x.save(target)
  const primary = await x.local()
  await x.update('sampleSources', { primary })
  const { preferred } = await x.call('sampleReaderCheck', {
    revision: x.state.revision,
    list: true,
  })
  assert.equal(preferred.length, 1)
  assert.deepEqual(preferred[0].primary, primary)
  await x.set(preferred[0])
  await x.update('sampleSources', { clear: true })
  assert.equal(x.state.sampleSources, null)
  assert.deepEqual(x.resolve().reader.primary, primary)
  assert.equal(await x.run({ ask: async () => false }), false)
  assert.equal(x.f.requests.length, 0)
})

test('MiMo preset ranking keeps language and gender first and avoids the default narrator on ties', async (t) => {
  const x = await setup(t)
  await x.save({ ...mimo, voices: ['冰糖', '茉莉', 'Dean', 'Mia'] })
  const route = x.state.routes[0]
  await x.set(pick(route))
  assert.equal(await x.run(), true)
  assert.equal(x.resolve().voice, '在线 · 茉莉')
  for (const cue of x.data.cues) cue.language = 'English'
  await x.set(pick(route))
  assert.equal(await x.run(), true)
  assert.equal(x.resolve().voice, '在线 · Mia')
  assert.equal(x.f.requests.length, 0)
})

test('a user-confirmed profile copy keeps the selected voice after switching providers without exposing credentials', async (t) => {
  const x = await setup(t)
  await x.save(mimo)
  const args = {
    state: x.state,
    call: (_, p) => x.api.call(p),
    services: { refresh: x.refresh },
    choice: origin(x.state.routes[0]),
    name: '本卷专用',
  }
  assert.equal(await archiveReader({ ...args, ask: async () => false }), null)
  assert.equal((await x.refresh()).profiles.length, 0)
  const saved = await archiveReader({ ...args, ask: async () => true })
  assert.ok(saved.profileId)
  assert.deepEqual(Object.keys(saved).sort(), ['profileId', 'routeScope', 'voice'])
  await x.set(saved)
  await x.save(source)
  await x.restart()
  assert.equal(x.resolve().profileId, saved.profileId)
  assert.equal(x.resolve().readerPending, false)
  assert.equal(x.resolve().voice, saved.voice)
  assert.equal(x.f.requests.length, 0)
})

test('a new role profile is independent, does not inherit keys, and is only selected for review', async (t) => {
  const x = await setup(t)
  await x.save(mimo)
  const current = x.state.speech
  const params = { readerProfile: true, profileName: '角色专用', confirmed: true }
  await assert.rejects(x.save(mimo, { ...params, key: '' }), /密钥/)
  await assert.rejects(x.save(mimo, { ...params, confirmed: false }), /确认/)
  await assert.rejects(x.save(mimo, { ...params, remember: true }), /常用配置/)
  await assert.rejects(x.save(mimo, { ...params, profileName: undefined }), /常用配置/)
  await assert.rejects(x.save(moss, { ...params, syncMoss: false }), /常用配置/)
  const state = await x.save(mimo, params)
  const id = state.profiles[0].id
  assert.deepEqual(state.speech, current)
  assert.equal(readerChoice(state.routes, null, id).selected, id)
  assert.equal(x.resolve().reader, undefined)
  assert.equal(state.routes[1].id, id)
  assert.notEqual(state.routes[1].scope, state.routes[0].scope)
  assert.equal(JSON.stringify(state).includes('fixture-only'), false)
  await x.set(origin(state.routes[1]))
  await x.save(source)
  await x.restart()
  assert.equal(x.resolve().profileId, id)
  assert.equal(x.resolve().voice, '在线 · 冰糖')
  assert.equal(x.f.requests.length, 0)
})

test('a new MOSS role profile syncs only under explicit confirmation and leaves the global speech route unchanged', async (t) => {
  const x = await setup(t, directory)
  await x.save(source)
  const speech = x.state.speech
  const state = await x.save(moss, { readerProfile: true, profileName: '专用', confirmed: true })
  assert.deepEqual(state.speech, speech)
  assert.equal(state.routes[1].protocol, 'moss')
  assert.ok(state.routes[1].voices.includes('在线 · shared'))
  assert.equal(x.f.requests.length, 2)
  assert.ok(x.f.requests.every((r) => !r.body))
})

test('a switched global model stays blocked until its exact dormant route is reactivated', async (t) => {
  const x = await setup(t)
  await x.save(source, { remember: true })
  const saved = origin(x.state.routes[0])
  await x.set(saved)
  await x.save(mimo, { remember: true })
  await x.restart()
  const list = (previous) =>
    x.call('sampleReaderCheck', {
      list: true,
      previous,
      revision: x.state.revision,
    })
  assert.equal(x.resolve().voice, undefined)
  assert.equal(x.resolve().readerPending, false)
  assert.match(x.resolve().readerIssue, /切回/)
  assert.equal(readerChoice(x.state.routes, saved).selected, '@unavailable')
  assert.equal(readerChoice(x.state.routes, null).selected, '@none')
  assert.deepEqual((await list(saved)).recover, {
    protocol: 'custom',
    model: 'free',
    host: 'source.example.invalid',
  })
  assert.equal((await list({ ...saved, profileId: 'archived' })).recover, undefined)
  assert.equal((await list({ ...saved, routeScope: 'a'.repeat(64) })).recover, undefined)
  const restore = { restoreReader: saved.routeScope, remember: true, key: '' }
  await assert.rejects(x.save({ ...source, model: 'different' }, restore), /原朗读服务/)
  await assert.rejects(x.save({ ...source, url: target.url }, restore), /原朗读服务/)
  await assert.rejects(x.save(source, { ...restore, remember: false }), /原朗读服务/)
  assert.equal((await x.refresh()).speech.protocol, 'mimo')
  assert.equal(x.resolve().voice, undefined)
  await x.save(source, restore)
  assert.equal(readerChoice(x.state.routes, saved).selected, '')
  assert.equal((await list(saved)).recover, undefined)
  assert.equal(x.resolve().voice, saved.voice)
  assert.equal(x.state.speech.hasKey, true)
  assert.equal(x.f.requests.length, 0)
})

test('archiving an inline Fish reader copies its own public sample selector onto the new account route', async (t) => {
  const x = await setup(t)
  await x.save(fish)
  const { public: publicRoutes } = await x.call('sampleReaderCheck', {
    list: true,
    revision: x.state.revision,
  })
  const copied = await archiveReader({
    state: x.state,
    call: (_, p) => x.api.call(p),
    services: { refresh: x.refresh },
    ask: async () => true,
    choice: { ...pick(x.state.routes[0]), primary: pick(publicRoutes[0]), discover: true },
    name: '免注册角色',
  })
  assert.equal(copied.primary.profileId, publicRoutes[0].id + copied.profileId)
  await x.save(mimo)
  await x.set(copied)
  assert.equal(x.resolve().readerPending, true)
  assert.equal(x.f.requests.length, 0)
})

test('custom source descriptions provide a neutral independent direction without forwarding actor or book metadata', async (t) => {
  const x = await setup(t, () => new Response(wav))
  const r = await x.saved(target, {
    ...source,
    template: '{"text":"{{input}}","style":"{{style}}","instruction":"{{prompt}}"}',
  })
  const actor = x.actors.profiles[0]
  actor.brief = '本地档案字段'
  const primary = pick(x.state.routes[0])
  await x.set({ ...pick(r), primary })
  let preview
  try {
    assert.equal(
      await x.run({
        ask: async (_, details) => {
          preview = details
          return true
        },
      }),
      true,
    )
    const body = x.f.requests[0].body
    assert.equal(body.style, body.instruction)
    assert.ok(body.style.includes('女声') && preview.includes(body.style))
    assert.ok(
      ![text, role, actor.brief, book.series].some((value) => JSON.stringify(body).includes(value)),
    )
  } finally {
    await x.cleanup(r.id)
  }
  await x.save({ ...source, template: '{"text":"{{input}}"}' })
  await assert.rejects(x.check({ ...pick(r), primary }), /声音描述/)
})

for (const slot of ['age', 'gender', 'role', 'speaker']) {
  test(
    'custom samples support only ' + slot + ' without an ID, using reviewed anonymous fields',
    async (t) => {
      const x = await setup(t, () => new Response(wav))
      const r = await x.saved(target, {
        ...source,
        voices: [],
        template: JSON.stringify({ text: '{{text}}', selector: '{{' + slot + '}}' }),
      })
      x.actors.profiles[0].age = '青年'
      x.actors.profiles[0].brief = '不要发给制样服务'
      assert.deepEqual(x.state.speech.voices, ['按角色参数'])
      const reader = { ...pick(r), primary: pick(x.state.routes[0]) }
      await x.set(reader)
      const ticket = await x.ticket(reader, r.voices[0])
      await assert.rejects(x.call('sampleSuggest', { ...ticket, voiceAge: 3 }), /变化/)
      assert.equal(await x.run({ ask: async () => false }), false)
      assert.equal(x.f.requests.length, 0)
      let message
      try {
        assert.equal(
          await x.run({
            ask: async (_, details) => {
              message = details
              return true
            },
          }),
          true,
        )
        const body = x.f.requests[0].body
        assert.deepEqual(Object.keys(body).sort(), ['selector', 'text'])
        if (slot === 'age') assert.equal(body.selector, 'adult')
        else if (slot === 'gender') assert.equal(body.selector, 'female')
        else assert.match(body.selector, /^speaker-[a-f0-9]{12}$/)
        assert.ok(message.includes(body.selector))
        assert.ok(
          ![role, text, book.series, '小晴', x.actors.profiles[0].brief, batchId].some((s) =>
            JSON.stringify(body).includes(s),
          ),
        )
        assert.equal(x.f.requests.length, 1)
      } finally {
        await x.cleanup(r.id)
      }
    },
  )
}

test('custom role samples deduplicate rendered parameters, not local aliases, and fall back only on approval', async (t) => {
  const x = await setup(t, () => new Response(wav))
  const r = await x.saved(
    { ...target, voices: ['slot', 'slot2'] },
    {
      ...source,
      template: '{"text":"{{input}}","gender":"{{gender}}"}',
    },
  )
  const primary = pick(x.state.routes[0])
  const reader = { ...pick(r), primary }
  await x.set(reader)
  try {
    assert.equal(await x.run(), true)
    assert.equal(x.f.requests[0].body.gender, 'female')
    const params = await x.ticket(reader, r.voices[1])
    await assert.rejects(x.call('sampleSuggest', params), /独立的来源音色/)
    const fallback = await x.local()
    const next = await x.ticket({ ...reader, fallback }, r.voices[1])
    const proposal = await x.call('sampleSuggest', next)
    assert.equal(proposal.primary, null)
    assert.equal(proposal.fallback.voice, fallback.voice)
    assert.equal(x.samples.length, 0)
    assert.equal(x.f.requests.length, 1)
  } finally {
    await x.cleanup(r.id)
  }
})

test('an ID-based custom source cannot skip the ID list or reuse the same ID under another prompt', async (t) => {
  const x = await setup(t, () => new Response(wav))
  const template =
    '{"text":"{{input}}","id":"{{voice_id}}","tag":"{{role}}","gender":"{{gender}}","age":"{{age}}"}'
  await assert.rejects(x.save({ ...source, voices: [], template }), /音色 ID/)
  const r = await x.saved(
    { ...target, voices: ['slot', 'slot2'] },
    {
      ...source,
      voices: ['unique'],
      template,
    },
  )
  const reader = { ...pick(r), primary: pick(x.state.routes[0]) }
  await x.set(reader)
  try {
    assert.equal(await x.run(), true)
    const body = x.f.requests[0].body
    assert.equal(body.id, 'unique')
    assert.equal(body.age, 'unknown')
    assert.equal(body.gender, 'female')
    assert.match(body.tag, /^speaker-[a-f0-9]{12}$/)
    const next = await x.ticket(reader, r.voices[1])
    await assert.rejects(x.call('sampleSuggest', next), /独立的来源音色/)
    assert.equal(x.f.requests.length, 1)
  } finally {
    await x.cleanup(r.id)
  }
})
