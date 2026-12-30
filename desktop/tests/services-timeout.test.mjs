import test from 'node:test'
import { getGlobalDispatcher } from 'undici'
import assert from 'node:assert/strict'
import { serviceFixture } from './services-fixture.mjs'
import { encodeWave } from '../ui/pcm.mjs'
import { portable, readSettings } from '../shell/services-transfer.cjs'
import { mobileDrafts } from '../shell/services-mobile.cjs'
const wav = Buffer.from(encodeWave({ sampleRate: 24000, channels: [new Float32Array(2400)] }))
const chat = {
  protocol: 'openai',
  url: 'https://fixture.invalid/chat',
  auth: 'Bearer',
  model: 'reading',
  price: 1,
  outputPrice: 1,
}
const speech = {
  protocol: 'openai',
  url: 'https://fixture.invalid/tts',
  auth: 'Bearer',
  model: 'voice',
  voices: ['读者'],
  format: 'wav',
  price: 1,
}
const cues = [{ id: 1, role: '旁白', text: '雪。' }]
const line = { voice: '在线 · 读者', text: '雪。', volume: 100, rate: 0 }
const save = (api, kind, revision, config) => api.call({ op: 'save', kind, config, revision })

test('long model requests extend transport idle limits without replacing proxy routing', async (t) => {
  const { api, requests } = await serviceFixture(t, () => new Response(wav))
  const { revision } = await save(api, 'speech', 0, { ...speech, timeoutSeconds: 1800 })
  await api.render({ ...line, serviceRevision: revision })
  const original = getGlobalDispatcher()
  const routed = []
  t.mock.method(original, 'dispatch', (options, handler) => {
    routed.push({ options, handler })
    return true
  })
  const dispatcher = requests[0].dispatcher
  const handler = {}
  for (const origin of ['https://fixture.invalid', 'http://127.0.0.1:8123']) {
    assert.equal(dispatcher.dispatch({ origin, path: '/speak' }, handler), true)
    assert.deepEqual(routed.at(-1).options, {
      origin,
      path: '/speak',
      headersTimeout: 1800000,
      bodyTimeout: 1800000,
    })
    assert.equal(routed.at(-1).handler, handler)
  }
  assert.equal(getGlobalDispatcher(), original)
})

test('saved text, voice, local narration and portable profiles keep independent, bounded request timeouts', async (t) => {
  const { api, open } = await serviceFixture(t, ({ path }) =>
    path === '/tts'
      ? new Response(wav)
      : Response.json({
          choices: [
            { message: { content: JSON.stringify({ lines: [{ ...cues[0], mood: '自然' }] }) } },
          ],
        }),
  )
  for (const timeoutSeconds of [null, 1.2, -1, 3601, '3600']) {
    await assert.rejects(save(api, 'chat', 0, { ...chat, timeoutSeconds }), /超时/)
    assert.throws(() => portable('speech', { ...speech, timeoutSeconds }), /导出/)
  }
  await save(api, 'chat', 0, { ...chat, timeoutSeconds: 180 })
  await save(api, 'speech', 1, { ...speech, timeoutSeconds: 3600 })
  const service = open()
  const { revision, chat: restored, speech: tts } = await service.call({ op: 'state' })
  assert.equal(restored.timeoutSeconds, 180)
  assert.equal(tts.timeoutSeconds, 3600)
  assert.equal(readSettings(JSON.stringify(portable('speech', tts))).config.timeoutSeconds, 3600)
  assert.equal(
    mobileDrafts({ openAi: { active: true, timeoutSeconds: 15 } })[0].config.timeoutSeconds,
    15,
  )
  assert.equal(
    mobileDrafts({ moss: { active: true, timeoutSeconds: 3601 } })[0].config.timeoutSeconds,
    undefined,
  )
  const times = []
  t.mock.method(AbortSignal, 'timeout', (ms) => {
    times.push(ms)
    return new AbortController().signal
  })
  await service.call({ op: 'analyze', revision, cues })
  await service.render({ ...line, serviceRevision: revision })
  service.narrator = { render: (_s, _force, timeout) => times.push(timeout) }
  await service.render({ ...line, voice: '本机' })
  const defaults = await save(service, 'chat', revision, { ...chat, timeoutSeconds: 0 })
  await service.call({ op: 'analyze', revision: defaults.revision, cues })
  assert.deepEqual(times, [180000, 3600000, 3600000, 90000])
})

test('a model timing out after accepting a paid request is not retried or billed twice', async (t) => {
  const { api, requests } = await serviceFixture(t, ({ signal }) => {
    signal.throwIfAborted()
    throw Error('unexpected')
  })
  const { revision } = await save(api, 'speech', 0, { ...speech, timeoutSeconds: 60 })
  t.mock.method(AbortSignal, 'timeout', () => AbortSignal.abort())
  await assert.rejects(api.render({ ...line, serviceRevision: revision }), /超时/)
  assert.equal(requests.length, 1)
  assert.equal((await api.call({ op: 'state' })).usage.calls, 1)
})

test('Hub polling shares the inference deadline, then continues the same saved job without another submission', async (t) => {
  const model = 'qwen3_tts_customvoice'
  const config = {
    protocol: 'hub',
    auth: 'Bearer',
    price: 1,
    url: 'http://127.0.0.1:8012/',
    model,
    voices: ['Vivian'],
    hubInstance: 'one',
    timeoutSeconds: 60,
  }
  let now = Date.now(),
    slow = true
  t.mock.method(Date, 'now', () => now)
  const { api, requests, open } = await serviceFixture(t, ({ path }) => {
    const status = { modelId: model, id: 'job', instanceId: 'one', status: 'DONE' }
    if (path === '/api/instances')
      return Response.json([{ id: 'one', modelId: model, status: 'READY' }])
    if (path === '/api/tasks') return Response.json(status)
    if (path === '/api/tasks/job') {
      if (slow) {
        now += 61000
        return Response.json({ ...status, status: 'QUEUED' })
      }
      return Response.json(status)
    }
    if (path === '/api/history/' + model + '/job/audio') return new Response(wav)
    throw Error('unexpected request')
  })
  const { revision } = await save(api, 'speech', 0, config)
  const voice = {
    ...line,
    voice: '在线 · Vivian',
    book: 18,
    cueId: 12,
    batchId: 'first',
    serviceRevision: revision,
  }
  await assert.rejects(api.render(voice), /超时.*继续取回/)
  slow = false
  const service = open()
  await service.render({ ...voice, batchId: 'resume' })
  assert.equal(requests.filter((r) => r.method === 'POST').length, 1)
  assert.equal((await service.call({ op: 'state' })).usage.calls, 1)
})
