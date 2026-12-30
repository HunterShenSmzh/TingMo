import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { encodeWave } from '../ui/pcm.mjs'
import { estimateRoutes } from '../ui/services-routes.mjs'
import { models, tools, hubEndpoint, hubBody } from '../shell/services-hub.cjs'
import { options } from '../shell/services-hub-models.cjs'
import { toolInput, output } from '../shell/services-hub-tools.cjs'
import { waveInfo } from '../shell/recordings.cjs'

const signal = Float32Array.from({ length: 48000 }, (_, i) => Math.sin(i * 0.083) * 0.16)
const wav = Buffer.from(encodeWave({ sampleRate: 24000, channels: [signal, signal] }))
const bytes = wav.toString('base64')
const url = 'http://127.0.0.1:8001/'
const base = {
  auth: 'Bearer',
  price: 0,
  url,
  model: 'qwen3_tts_base',
  protocol: 'hub',
  voices: ['读者甲'],
  hubInstance: 'selected',
}
const voice = '在线 · 读者甲'
const save = (api, config = base, revision = 0) =>
  api.call({ op: 'save', kind: 'speech', revision, config })
const submit = {
  op: 'hubSubmit',
  url,
  revision: 0,
  confirmed: true,
  instance: 'selected',
  model: 'htdemucs',
  source: wav,
}
const instances = (modelId) => [
  { id: 'sleeping', modelId, status: 'OFF' },
  { id: 'first', modelId, status: 'READY' },
  { id: 'selected', modelId, status: 'READY' },
]
const task = (modelId) => ({ modelId, id: 'offline', instanceId: 'selected', status: 'DONE' })

test('Index keeps a separate configuration-wide emotion sample, suppresses mood hints and reuses each upload only in its batch', async (t) => {
  const model = 'index_tts2_5'
  let uploads = 0
  const { api, open, requests, file } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/instances') return Response.json(instances(model))
    if (path === '/api/audio/upload')
      return Response.json({ path: 'cache/voice-' + ++uploads + '.wav' })
    if (path === '/api/tasks' || path === '/api/tasks/offline') return Response.json(task(model))
    if (path === '/api/history/' + model + '/offline/audio') return new Response(wav)
    throw new Error()
  })
  const config = { ...base, model }
  let { revision } = await save(api, config)
  for (const emotion of [false, true]) {
    const p = { revision, emotion, targetVoice: voice, confirmed: true }
    const { ticket } = await api.call({ ...p, op: 'sampleImport', bytes: wav })
    if (emotion)
      await assert.rejects(api.call({ ...p, op: 'sampleAttach', ticket, emotion: false }), /目标/)
    const next = await api.call({ ...p, op: 'sampleAttach', ticket })
    assert.equal(next.routes[0].hasEmotion, emotion)
    assert.deepEqual(next.routes[0].references, [voice])
    assert.equal(Object.hasOwn(next.speech, 'emotionId'), false)
    revision = next.revision
  }
  await assert.rejects(
    save(api, { ...config, hubExtra: '{"emotion_text":"激动"}' }, revision),
    /只能使用一种/,
  )
  const restarted = open()
  const line = {
    text: '清晨。',
    voice,
    mood: '激动',
    serviceRevision: revision,
    batchId: 'local_batch',
  }
  await restarted.render(line)
  await restarted.render({ ...line, text: '傍晚。' })
  assert.equal(uploads, 2)
  const req = requests.find((r) => r.path === '/api/tasks').body.request
  assert.equal(req.voice_ref, 'cache/voice-1.wav')
  assert.equal(req.audio, 'cache/voice-2.wav')
  assert.ok(!req.options.emotion_text && !req.options.use_emotion_text)
  assert.ok(!(await readFile(file, 'utf8')).includes('cache/voice-'))
  const detach = async (emotion) => {
    const result = await restarted.call({
      op: 'sampleDetach',
      revision,
      emotion,
      targetVoice: voice,
      confirmed: true,
    })
    revision = result.revision
  }
  await detach(true)
  await restarted.render({ ...line, serviceRevision: revision })
  const third = requests.filter((r) => r.path === '/api/tasks').at(-1).body.request
  assert.equal(third.options.emotion_text, '激动')
  assert.ok(!third.audio)
  assert.equal(uploads, 2)
  await detach(false)
})

test('an interrupted Hub narration resumes after restart without duplicate submissions or charges', async (t) => {
  const model = 'qwen3_tts_customvoice'
  let interrupt = true
  const { api, open, requests, file } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/instances') return Response.json(instances(model))
    if (path === '/api/tasks') return Response.json(task(model))
    if (path === '/api/tasks/offline') {
      if (interrupt) return new Response('not part of diagnostics', { status: 503 })
      return Response.json(task(model))
    }
    if (path === '/api/history/' + model + '/offline/audio') return new Response(wav)
    throw new Error()
  })
  const { revision } = await save(api, { ...base, model, price: 5, voices: ['Vivian'] })
  const speech = {
    voice: '在线 · Vivian',
    text: '重试也不重复投递。',
    book: 4,
    batchId: 'first',
    cueId: 51,
    serviceRevision: revision,
  }
  await assert.rejects(api.render(speech), /继续取回/)
  const pending = await readFile(file, 'utf8')
  assert.ok(!pending.includes(speech.text))
  assert.equal(Object.keys(JSON.parse(pending).hubTickets).length, 1)
  assert.equal((await api.call({ op: 'usage' })).totals.unknown, 1)
  const resumed = open()
  interrupt = false
  const retry = { ...speech, batchId: 'retry' }
  await Promise.all([resumed.render(retry), resumed.render(retry)])
  assert.equal(requests.filter((r) => r.method === 'POST').length, 1)
  assert.equal(requests.length, 5)
  assert.equal(Object.keys(JSON.parse(await readFile(file, 'utf8')).hubTickets).length, 0)
  const report = await resumed.call({ op: 'usage' })
  assert.equal(report.totals.calls, 1)
  assert.equal(report.totals.spend, (speech.text.length * 5) / 10000)
  assert.equal(report.totals.unknown, 0)
  assert.equal(report.rows[0].batchId, 'first')
})

test('Hub catalogue is local, typed and closed to arbitrary parameter names', () => {
  assert.equal(models.length, 15)
  assert.equal(models.filter((m) => m.requiresReference).length, 5)
  assert.equal(models.filter((m) => m.acceptsReference).length, 12)
  assert.equal(new Set([...models, ...tools].map((m) => m.id)).size, 26)
  for (const m of models) {
    const req = hubBody(m.id, m.voices[0], '短句', 1)
    assert.ok(!Object.hasOwn(req, 'voice_ref'))
    assert.ok(req.text.endsWith('短句'))
  }
  const qwen = hubBody('qwen3_tts_voicedesign', '轻声', '早安', 1, {
    hubExtra: '{"language":"japanese","seed":4,"top_k":21}',
  })
  assert.equal(qwen.language, 'japanese')
  assert.equal(qwen.seed, 4)
  assert.equal(qwen.options.top_k, 21)
  assert.ok(!Object.hasOwn(qwen.options, 'language') && !Object.hasOwn(qwen.options, 'seed'))
  const index = hubBody('index_tts2_5', '甲', '早安', 1, {}, { language: 'English', mood: '欣喜' })
  assert.equal(index.options.lang, 'en')
  assert.equal(index.options.emotion_text, '欣喜')
  assert.equal(index.options.use_emotion_text, true)
  assert.equal(
    hubBody(
      'index_tts2',
      '甲',
      '早安',
      1,
      { hubExtra: '{"emotion_vector":[1,0,0,0,0,0,0,0]}' },
      { mood: '愉快' },
    ).options.use_random_emotion,
    false,
  )
  for (const extra of [
    '{"voice_ref":"bad"}',
    '{"__proto__":true}',
    '{"temperature":999}',
    '{"top_k":0.5}',
    '{"seed":-1}',
    '{"emotion_vector":[1]}',
    '{"emotion_text":"a","emotion_vector":[1,0,0,0,0,0,0,0]}',
  ]) {
    assert.throws(() => options('index_tts2', extra))
  }
  assert.throws(() => options('unknown', '{}'))
})
test('Hub only accepts private IPv4 or loopback for HTTP and never follows a URL from the server', async (t) => {
  for (const raw of [
    '10.0.0.1:3333',
    '172.16.2.4:9000',
    '192.168.3.2:8080',
    'http://localhost:1234',
    'https://hub.example.invalid',
  ])
    assert.ok(hubEndpoint(raw))
  for (const raw of [
    'http://172.32.0.1',
    'http://example.invalid',
    'http://169.254.169.254',
    'http://10.0.1',
    'http://127.1',
    'https://example.invalid/api',
    'https://x@y',
    'https://x?y',
    'http://10.0.0.1:0',
    'http://0x0a000001',
    'http://10.0.0.1/../',
  ])
    assert.throws(() => hubEndpoint(raw))
  const { api, requests } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/models')
      return Response.json([{ id: 'htdemucs', url: 'https://other.example.invalid/' }])
    if (path === '/api/instances') return Response.json(instances('htdemucs'))
    if (path === '/api/audio/upload')
      return Response.json({ path: 'https://other.example.invalid/unsafe.wav' })
    throw new Error()
  })
  const catalog = await api.call({ op: 'hubCatalog', url, revision: 0 })
  assert.deepEqual(catalog.ids, ['htdemucs'])
  assert.equal(catalog.instances.length, 2)
  await assert.rejects(api.call(submit), /路径/)
  assert.equal(requests.length, 4)
  assert.ok(
    requests.every(
      (r) =>
        r.host === '127.0.0.1' &&
        r.redirect === 'error' &&
        r.credentials === 'omit' &&
        !r.headers.Authorization,
    ),
  )
})
test('Hub validates tools, source, route and authorization before upload, with no silent fallback', async (t) => {
  const { api, requests } = await serviceFixture(t, () => Response.json(instances('htdemucs')))
  for (const change of [
    { confirmed: false },
    { revision: 3 },
    { model: 'breeze-tts' },
    { source: undefined },
    { reference: wav },
    { language: 'zh' },
    { text: 'x' },
    { source: Buffer.from('not-wave') },
    { extra: '{"path":"bad"}' },
    { route: 'unknown' },
  ])
    await assert.rejects(api.call({ ...submit, ...change }))
  assert.equal(requests.length, 0)
  await assert.rejects(api.call({ ...submit, instance: 'sleeping' }), /就绪/)
  assert.equal(requests.length, 1)
  for (const model of tools) {
    const reference = ['Vevo 2', '换声'].includes(model.group) ? wav : undefined
    const routes = model.routes ? Object.keys(model.routes) : ['']
    for (const route of routes) {
      const p = toolInput({
        model: model.id,
        language: model.languages[0],
        route,
        source: model.group === '音频生成' ? undefined : wav,
        reference,
        text: ['Vevo 2', '对齐', '音频生成'].includes(model.group) ? 'short sound' : '',
      })
      assert.equal(p.tool.id, model.id)
      assert.ok(!p.request.audio && !p.request.voice_ref)
    }
  }
  assert.throws(
    () => toolInput({ model: 'qwen3_forced_aligner', language: 'zh', source: wav }),
    /文本/,
  )
  assert.throws(() => toolInput({ model: 'miocodec', source: wav }), /参考音/)
})
test('Hub tool pause and resume never resubmit; tracks retain stereo, metadata excludes audio and paths', async (t) => {
  let polls = 0
  const { api, requests } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/instances') return Response.json(instances('htdemucs'))
    if (path === '/api/audio/upload') return Response.json({ path: '/cache/one.wav' })
    if (path === '/api/tasks') return Response.json(task('htdemucs'))
    if (path === '/api/tasks/offline')
      return Response.json({ ...task('htdemucs'), status: polls++ ? 'DONE' : 'QUEUED' })
    if (path === '/api/tasks/offline/result')
      return Response.json({
        audio: bytes,
        named_audio_outputs: [
          { id: 'vocals', audio: bytes, path: 'redacted' },
          { id: 'instrumental', audio: bytes },
        ],
      })
    throw new Error()
  })
  const { ticket } = await api.call(submit)
  assert.equal(requests[1].headers['Content-Type'], 'audio/wav')
  assert.ok(wav.equals(requests[1].body))
  assert.deepEqual(requests[2].body, {
    instanceId: 'selected',
    request: { audio: '/cache/one.wav', options: {} },
  })
  const query = { op: 'hubPoll', ticket, revision: 0 }
  assert.equal((await api.call(query)).status, 'QUEUED')
  const result = await api.call(query)
  assert.equal(result.status, 'DONE')
  assert.deepEqual(result.tracks, ['人声', '伴奏'])
  assert.ok(!result.json.includes('redacted') && !result.json.includes('UklGR'))
  await api.call(query)
  assert.equal(requests.length, 6)
  assert.ok(wav.equals(await api.call({ ...query, op: 'hubTrack', index: 0 })))
  await api.call({ ...query, op: 'hubDrop' })
  await assert.rejects(api.call(query), /失效/)
  assert.equal(requests.length, 6)
  assert.equal((await api.call({ op: 'state' })).usage.calls, 0)
  const text = output(
    tools.find((t) => t.id === 'qwen3_asr'),
    { text: '声', segments: [{ time: 0 }], audio: bytes },
  )
  assert.equal(text.text, '声')
  assert.equal(text.tracks.length, 0)
  assert.ok(!text.json.includes('UklGR') && text.json.includes('segments'))
})
test('local Hub samples stay scoped across restart; Vevo uses the task result and never the history endpoint', async (t) => {
  const model = 'vevo2'
  const { api, requests, open } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/instances') return Response.json(instances(model))
    if (path === '/api/audio/upload') return Response.json({ path: 'upload/voice.wav' })
    if (path === '/api/tasks' || path === '/api/tasks/offline') return Response.json(task(model))
    if (path === '/api/tasks/offline/result') return Response.json({ audio: bytes })
    throw new Error()
  })
  const { revision } = await save(api, { ...base, model })
  await assert.rejects(api.render({ voice, text: '句子', serviceRevision: revision }), /绑定/)
  const params = { targetVoice: voice, targetId: '', revision, confirmed: true }
  await assert.rejects(
    api.call({ ...params, op: 'sampleImport', confirmed: false, bytes: wav }),
    /确认/,
  )
  const draft = await api.call({ ...params, op: 'sampleImport', bytes: wav })
  const attached = await api.call({ ...params, op: 'sampleAttach', ticket: draft.ticket })
  assert.equal(requests.length, 0)
  const line = { voice, serviceRevision: attached.revision, text: '句子' }
  assert.deepEqual(estimateRoutes(attached, [line]).referenceHosts, ['127.0.0.1:8001'])
  const restarted = open()
  const audio = await restarted.render(line)
  assert.equal(waveInfo(audio).frames, 48000)
  assert.equal(requests[2].body.request.task_route, 'zero_shot_tts')
  assert.equal(requests[2].body.request.voice_ref, 'upload/voice.wav')
  assert.equal(requests[2].body.instanceId, 'selected')
  assert.equal(requests.length, 5)
  const detached = await restarted.call({
    ...params,
    op: 'sampleDetach',
    revision: attached.revision,
  })
  assert.equal(detached.routes[0].references.length, 0)
})
test('Hub library resolves the saved ID only at the original Hub and never persists a server path', async (t) => {
  const model = 'omnivoice'
  let serverPath = 'cache/initial.wav'
  const { api, requests, file } = await serviceFixture(t, ({ path }) => {
    if (path === '/api/voices')
      return Response.json([{ vid: 7, name: '样声', path: serverPath, text: '逐字原文' }])
    if (path === '/api/voices/7/audio' || path === '/api/history/omnivoice/offline/audio')
      return new Response(wav)
    if (path === '/api/instances') return Response.json(instances(model))
    if (path === '/api/tasks' || path === '/api/tasks/offline') return Response.json(task(model))
    throw new Error()
  })
  const { revision } = await save(api, { ...base, model })
  const params = { targetVoice: voice, targetId: '', revision, confirmed: true }
  assert.deepEqual(await api.call({ ...params, op: 'sampleVoices' }), [
    { id: '7', name: '样声', text: '逐字原文' },
  ])
  await assert.rejects(api.call({ ...params, op: 'sampleVoice', vid: '7' }), /原文/)
  const draft = await api.call({ ...params, op: 'sampleVoice', vid: '7', text: '逐字原文' })
  const attached = await api.call({ ...params, op: 'sampleAttach', ticket: draft.ticket })
  assert.ok(!(await readFile(file, 'utf8')).includes(serverPath))
  serverPath = 'cache/updated.wav'
  const line = { voice, serviceRevision: attached.revision, text: '例句' }
  assert.equal(estimateRoutes(attached, [line]).referenceHosts.length, 1)
  await api.render(line)
  const req = requests.find((r) => r.path === '/api/tasks').body.request
  assert.equal(req.voice_ref, serverPath)
  assert.equal(req.reference_text, '逐字原文')
  assert.ok(!requests.some((r) => r.path === '/api/audio/upload'))
  await assert.rejects(
    api.call({ op: 'samplePlan', revision: attached.revision, voice, language: 'Chinese' }),
    /参考音/,
  )
  await api.call({ ...params, op: 'sampleDetach', revision: attached.revision })
})
