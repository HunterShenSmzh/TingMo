import test from 'node:test'
import assert from 'node:assert/strict'
import { serviceFixture } from './services-fixture.mjs'
import { estimateRoutes } from '../ui/services-routes.mjs'
import { MossGate, retryAfter } from '../shell/services-moss-gate.cjs'
import { groupRequest } from '../shell/services-group.cjs'
import { routeScope } from '../shell/services-profiles.cjs'
import { splitGroup } from '../shell/services-pauses.cjs'
import { pcm16 } from '../shell/services-audio.cjs'
import { portable, readSettings } from '../shell/services-transfer.cjs'

const moss = {
  url: 'https://api.moss.cn/v1/audio/speech',
  model: 'moss-tts-2.0-pro-preview',
  protocol: 'moss',
  auth: 'Bearer',
  voices: ['mist'],
  price: 1,
  merge: true,
}
const fish = {
  ...moss,
  url: 'https://api.fish.audio/v1/tts',
  protocol: 'fish',
  model: 's3-pro-free',
  voices: ['a'.repeat(32)],
}
const hub = {
  ...moss,
  url: 'http://127.0.0.1:8001/',
  protocol: 'hub',
  model: 'qwen3_tts_customvoice',
  voices: ['Vivian'],
}
function save(api, config = moss, revision = 0) {
  return api.call({
    op: 'save',
    kind: 'speech',
    revision,
    config,
    key: config.protocol === 'hub' ? '' : 'fixture-credential',
  })
}
function lines(state, texts = ['早安。', '晚安。'], profileId = '') {
  const route = state.routes.find((r) => r.id === profileId)
  return texts.map((text, i) => ({
    text,
    voice: route.voices[0],
    role: '旁白',
    mood: '平静',
    language: 'Chinese',
    lineRate: 100,
    rate: 0,
    book: 17,
    chapter: 3,
    batchId: 'offline-batch',
    cueId: 10 + i,
    pauseMs: 300,
    routeScope: route.scope,
    serviceRevision: state.revision,
    profileId,
  }))
}
function audio(gaps = [50]) {
  const pcm = Buffer.alloc(24000 * 2)
  for (let i = 0; i < 24000; i++) {
    const here = Math.floor(i / 240)
    if (!gaps.some((at) => here >= at - 5 && here < at + 5))
      pcm.writeInt16LE((i % 2 ? 1 : -1) * 1200, i * 2)
  }
  return pcm
}
function sse(raw, count) {
  const events = [
    { type: 'speech.created', sample_rate: 24000, bit_depth: 16, channels: 1, format: 'pcm' },
    { type: 'speech.audio.delta', audio: raw.toString('base64') },
    { type: 'speech.audio.done', usage: { input_characters: count } },
  ]
  return new Response(events.map((e) => 'data: ' + JSON.stringify(e) + '\n').join(''))
}
function mockClock() {
  let ms = 0
  const waits = []
  return {
    waits,
    clock: () => ms,
    wait: async (n) => {
      waits.push(n)
      ms += n
    },
    advance: (n) => {
      ms += n
    },
  }
}

test('one merged MOSS call keeps every PCM sample and one metered receipt', async (t) => {
  const raw = audio()
  const { api, requests } = await serviceFixture(t, () => sse(raw, 18))
  const state = await save(api)
  const route = state.routes[0]
  assert.equal(route.merge, true)
  assert.equal(route.concurrency, 2)
  const input = lines(state)
  const result = await api.renderGroup(input)
  assert.equal(requests.length, 1)
  const { body } = requests[0]
  assert.equal(body.input, '早安。[pause 0.3s]晚安。')
  assert(!('cueId' in body || 'batchId' in body || 'book' in body || 'role' in body))
  assert.equal(result.waves.length, 2)
  assert.equal(result.waves[0].length, 24044)
  assert.equal(result.warning, undefined)
  assert(Buffer.concat(result.waves.map((w) => w.subarray(44))).equals(raw))
  const { totals } = await api.call({ op: 'usage', book: 17, batchId: 'offline-batch' })
  assert.equal(totals.calls, 1)
  assert.equal(totals.reported, 1)
  assert.equal(totals.units, 18)
  const budget = estimateRoutes(state, input)
  assert(budget.characters >= body.input.length && budget.cost >= totals.spend)
})

test('MOSS templates preserve the fixed model and input, derive SSE locally, and cannot interpolate billing or credentials', async (t) => {
  const { api, requests } = await serviceFixture(t, () => sse(audio(), 18))
  const base = {
    model: moss.model,
    voice_id: '{{voice_id}}',
    input: '{{input}}',
    language: '{{language}}',
    style: '角色 {{role}}，语气 {{mood}}',
    stream: false,
    async: false,
    response_format: 'mp3',
    delivery_method: 'audio',
    sample_rate: 32000,
  }
  const config = (patch) => ({ ...moss, mossTemplate: JSON.stringify({ ...base, ...patch }) })
  for (const patch of [
    { model: 'other' },
    { stream: true },
    { delivery_method: 'url' },
    { voice_id: 'fixed' },
    { input: 'prefix-{{input}}' },
    { input: '{{text}}' },
    { copy: '{{input}}' },
    { voice_data: 'forbidden' },
    { stream_format: 'sse' },
    { extra: { file_id: '123' } },
    { extra: { headers: {} } },
    { api_key: 'unsafe' },
    { extra: '{{batch_id}}' },
    { extra: '{{book}}' },
    { extra: '{{reference_audio}}' },
    { extra: 'https://example.invalid' },
  ])
    await assert.rejects(save(api, config(patch)))
  const chosen = config({})
  const preview = await api.call({ op: 'preview', config: { ...chosen, streaming: false } })
  assert.equal(preview.async, false)
  assert.equal(preview.sample_rate, 32000)
  assert.equal(preview.response_format, 'mp3')
  const state = await save(api, chosen)
  assert.equal(portable('speech', state.speech).config.mossTemplate, undefined)
  assert.equal(requests.length, 0)
  await api.renderGroup(lines(state))
  assert.equal(requests.length, 1)
  const { body } = requests[0]
  assert.equal(body.style, '角色 旁白，语气 平静')
  assert.equal(body.input, '早安。[pause 0.3s]晚安。')
  assert.equal(body.stream_format, 'sse')
  for (const key of ['sample_rate', 'delivery_method', 'async', 'book', 'batchId'])
    assert(!Object.hasOwn(body, key))
  await assert.rejects(api.render({ ...lines(state)[0], role: 'file:///sample' }), /路径/)
  assert.equal(requests.length, 1)
})

test('unsafe groups decline before any request, including estimated budget and profile boundaries', async (t) => {
  const { api, requests } = await serviceFixture(t, () => {
    throw new Error()
  })
  const state = await save(api)
  const [a, b] = lines(state)
  for (const patch of [
    { book: 99 },
    { chapter: 8 },
    { batchId: 'other' },
    { serviceRevision: 0 },
    { cueId: 16 },
    { cueId: 10 },
    { role: '配角' },
    { voice: '在线 · fog' },
    { routeScope: 'other' },
    { profileId: 'other' },
    { mood: '悲伤' },
    { language: 'Japanese' },
    { rate: 1 },
    { lineRate: 80 },
    { direct: true },
    { pendingVersion: 2 },
    { pauseMs: 900 },
    { style: '舒缓' },
    { silent: true },
    { pauses: [{ ms: 200, offset: 1 }] },
    { skipCache: true },
    { text: '一'.repeat(156) },
    { text: '' },
  ])
    assert.equal(await api.renderGroup([a, { ...b, ...patch }]), null)
  for (const value of [
    null,
    [],
    [a],
    [a, b, a, b],
    [null, b],
    [a, undefined],
    [{ ...a, routeScope: '' }, b],
  ]) {
    assert.equal(await api.renderGroup(value), null)
  }
  const second = await save(api, { ...moss, merge: false }, state.revision)
  assert.equal(await api.renderGroup(lines(second)), null)
  assert.equal(await api.renderGroup([a, b]), null)
  for (const concurrency of [0, 5, 1.5, '2'])
    await assert.rejects(save(api, { ...moss, concurrency }, second.revision), /并发/)
  const blocked = await save(api, { ...moss, price: 1000000 }, second.revision)
  await assert.rejects(api.renderGroup(lines(blocked)), /费用上限/)
  assert.equal(requests.length, 0)
})

test('Fish joins under the archived route and bills UTF-8 bytes, excluding inline sample mode', async (t) => {
  const raw = audio([33, 67])
  const { api, open, requests } = await serviceFixture(
    t,
    () => new Response(raw, { headers: { 'content-type': 'audio/pcm' } }),
  )
  const state = await save(api, fish)
  const saved = await api.call({
    op: 'profileSave',
    kind: 'speech',
    name: '短句测试',
    confirmed: true,
    revision: state.revision,
  })
  const other = await save(api, { ...moss, merge: false }, saved.revision)
  const route = other.routes.find((r) => r.id === other.profiles[0].id)
  assert.equal(route.concurrency, 1)
  assert.equal(route.merge, true)
  const input = lines(other, ['白云', '飘过', '山岗'], route.id)
  input[0].continuous = true
  const reopened = open()
  const result = await reopened.renderGroup(input)
  assert.equal(requests.length, 1)
  assert.equal(requests[0].body.text, '白云飘过\n山岗')
  assert.deepEqual(
    result.waves.map((w) => w.length - 44),
    [15840, 16320, 15840],
  )
  assert(Buffer.concat(result.waves.map((w) => w.subarray(44))).equals(raw))
  const { totals } = await reopened.call({ op: 'usage' })
  assert.equal(totals.units, 19)
  assert(estimateRoutes(other, input).cost >= totals.spend)
  const inline = await save(
    reopened,
    { ...fish, fishInline: true, voices: ['试音'] },
    other.revision,
  )
  assert.equal(inline.routes.find((r) => !r.id).merge, false)
  assert.equal(await reopened.renderGroup(lines(inline)), null)
  assert.equal(requests.length, 1)
})

test('Hub refuses incompatible per-line readings and sends one compatible task', async (t) => {
  const raw = audio()
  const { api, requests } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/instances')
      return Response.json([{ id: 'one', modelId: hub.model, status: 'READY' }])
    if (path === '/api/tasks' || path === '/api/tasks/job')
      return Response.json({ id: 'job', instanceId: 'one', modelId: hub.model, status: 'DONE' })
    if (path === '/api/history/' + hub.model + '/job/audio') return new Response(pcm16(raw, 24000))
    throw new Error()
  })
  const state = await save(api, hub)
  const input = lines(state)
  input[0].readings = [{ word: '早', pinyin: 'zao3' }]
  assert.equal(await api.renderGroup(input), null)
  assert.equal(requests.length, 0)
  delete input[0].readings
  const result = await api.renderGroup(input)
  assert.equal(requests.find((r) => r.path === '/api/tasks').body.request.text, '早安。 晚安。')
  assert.equal((await api.call({ op: 'usage' })).totals.calls, 1)
  assert(Buffer.concat(result.waves.map((w) => w.subarray(44))).equals(raw))
  const vibe = { ...hub, model: 'vibevoice' }
  const merged = groupRequest(
    vibe,
    input.map((v) => ({ ...v, routeScope: routeScope(vibe) })),
    state.revision,
  )
  assert.equal(merged.request.body.text, 'Speaker 1: 早安。 晚安。')
})

test('tight cuts ignore distant silence, preserve speech, warn when approximate and reject invalid audio', () => {
  const wav = pcm16(audio([35]), 24000)
  assert.equal(splitGroup(wav, [1, 1], [false]).waves[0].length, 16844)
  const tight = splitGroup(wav, [1, 1], [true])
  assert.equal(tight.waves[0].length, 24044)
  assert.match(tight.warning, /试听/)
  assert.throws(() => splitGroup(wav, [0, 1]), /分段/)
  assert.throws(() => splitGroup(pcm16(Buffer.alloc(7000), 24000), [1, 1]), /过短/)
})

test('MOSS scheduling measures actual start times, limits outstanding calls, and honors cooldowns', async () => {
  const fake = mockClock()
  const gate = new MossGate(fake)
  const paused = Promise.withResolvers(),
    started = Promise.withResolvers()
  const starts = []
  const request = async () => {
    starts.push(fake.clock())
    if (starts.length === 2) started.resolve()
    await paused.promise
  }
  const calls = [0, 1, 2].map((i) =>
    gate.run('b', 2, request, async () => {
      if (!i) fake.advance(750)
    }),
  )
  await started.promise
  assert.deepEqual(starts, [750, 2350])
  paused.resolve()
  await Promise.all(calls)
  assert.deepEqual(starts, [750, 2350, 3950])
  assert.equal(retryAfter('3.5'), 3500)
  assert.equal(retryAfter('Thu, 01 Jan 1970 00:00:05 GMT', 0), 5000)
  assert.equal(retryAfter('invalid'), 0)
})

test('MOSS reports actual mono frames during a fragmented SSE response, before the last network chunk', async (t) => {
  let stream
  const { api, requests } = await serviceFixture(
    t,
    () =>
      new Response(
        new ReadableStream({
          start(value) {
            stream = value
          },
        }),
      ),
  )
  const state = await save(api)
  const [speech] = lines(state)
  const progress = []
  const first = Promise.withResolvers()
  api.onProgress = (event) => {
    progress.push(event)
    first.resolve()
    throw new Error('closed window')
  }
  const send = (event) => {
    const bytes = Buffer.from('data: ' + JSON.stringify(event) + '\r\n\r\n')
    for (let i = 0; i < bytes.length; i += 23) stream.enqueue(bytes.subarray(i, i + 23))
  }
  const done = api.render(speech)
  while (!stream) await new Promise((resolve) => setImmediate(resolve))
  send({
    type: 'speech.created',
    sample_rate: 24000,
    bit_depth: 16,
    channels: 2,
    format: 'pcm',
    description: '离线样例',
  })
  send({ type: 'speech.audio.delta', audio: Buffer.alloc(4800).toString('base64') })
  await first.promise
  assert.equal(requests[0].body.stream, true)
  assert.deepEqual(progress[0], {
    batchId: 'offline-batch',
    book: 17,
    cueId: 10,
    frames: 1200,
    rate: 24000,
  })
  send({ type: 'speech.audio.delta', audio: Buffer.alloc(9600).toString('base64') })
  send({ type: 'speech.audio.done', usage: { input_characters: 3 } })
  stream.close()
  assert.equal((await done).length, 7244)
  assert.equal(progress.at(-1).frames, 3600)
  assert.equal((await api.call({ op: 'usage' })).totals.reported, 1)
})

test('synchronous MOSS MP3 remains optional, while listening and multi-cue production can force SSE', async (t) => {
  const frame = Buffer.alloc(417)
  frame.set([255, 251, 144, 192])
  const mp3 = Buffer.concat([frame, frame, frame])
  const { api, requests } = await serviceFixture(t, ({ body }) =>
    body.stream ? sse(audio(), body.input.length) : new Response(mp3),
  )
  const state = await save(api, { ...moss, streaming: false })
  const input = lines(state)
  let conversions = 0
  api.mp3Decoder = async (bytes) => {
    conversions++
    assert(bytes.equals(mp3))
    return Buffer.alloc(1200)
  }
  api.mossGate = new MossGate(mockClock())
  assert.equal((await api.render({ ...input[0], language: 'Spanish' })).length, 1244)
  assert.deepEqual(requests[0].body, {
    model: moss.model,
    voice_id: 'mist',
    language: 'Spanish (Spain)',
    input: input[0].text,
    stream: false,
    response_format: 'mp3',
    delivery_method: 'audio',
  })
  await api.render({ ...input[0], streaming: true })
  await api.renderGroup(input)
  assert.equal(conversions, 1)
  assert(
    requests
      .slice(1)
      .every((r) => r.body.stream && r.body.stream_format === 'sse' && !r.body.delivery_method),
  )
  assert.equal(portable('speech', state.speech).config.streaming, false)
})

test('MOSS retries explicit throttling and failed connections without recharging the same take', async (t) => {
  let attempt = 0
  const { api, requests } = await serviceFixture(t, () => {
    attempt++
    if (attempt === 1) throw new Error('offline', { cause: { code: 'ECONNREFUSED' } })
    if (attempt === 2) return new Response(null, { status: 429, headers: { 'retry-after': '12' } })
    if (attempt === 3) return new Response(null, { status: 429 })
    return sse(audio(), 7)
  })
  const fake = mockClock()
  api.mossGate = new MossGate(fake)
  const state = await save(api, { ...moss, concurrency: 4 })
  assert.equal(state.routes[0].concurrency, 4)
  const input = lines(state)
  await api.renderGroup(input)
  assert.equal(requests.length, 4)
  assert.deepEqual(fake.waits, [4000, 12000, 25000])
  assert.equal(api.mossGate.limits.get(input[0].batchId), 1)
  const { totals } = await api.call({ op: 'usage' })
  assert.equal(totals.calls, 1)
  assert.equal(totals.spend, 0.0007)
  assert.equal(totals.reported, 1)
  const safe = portable('speech', state.speech)
  assert.equal(safe.config.concurrency, 4)
  assert.equal(safe.config.merge, true)
  assert.deepEqual(readSettings(JSON.stringify(safe)), safe)
})

test('MOSS stops on an ambiguous response, incomplete split, changed settings or excessive retry delay', async (t) => {
  const replies = [
    () => new Response(null, { status: 500 }),
    () => new Response('data: {"type":"speech.error"}\n'),
    () => sse(Buffer.alloc(4800), 9),
    () => {
      throw new Error('connection reset', { cause: { code: 'ECONNRESET' } })
    },
    () => new Response(null, { status: 429, headers: { 'retry-after': '121' } }),
  ]
  const { api, requests } = await serviceFixture(t, () => replies.shift()())
  api.mossGate = new MossGate(mockClock())
  const state = await save(api)
  const input = lines(state)
  for (const regex of [/500/, /音频/, /过短/, /连接/, /上限/])
    await assert.rejects(api.renderGroup(input), regex)
  assert.equal(requests.length, 5)
  const { totals } = await api.call({ op: 'usage' })
  assert.equal(totals.unknown, 3)
  assert.equal(totals.units, 18 * 3 + 9)
  const failure = await serviceFixture(t, () => new Response(null, { status: 429 }))
  const again = await save(failure.api)
  const fake = mockClock()
  failure.api.mossGate = new MossGate({
    ...fake,
    wait: async (n) => {
      await save(failure.api, { ...moss, merge: false }, again.revision)
      fake.advance(n)
    },
  })
  await assert.rejects(failure.api.renderGroup(lines(again)), /设置/)
  assert.equal(failure.requests.length, 1)
  assert.equal((await failure.api.call({ op: 'usage' })).totals.spend, 0)
})
