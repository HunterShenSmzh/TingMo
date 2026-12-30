import assert from 'node:assert/strict'
import test from 'node:test'
import { readFile, writeFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { encodeWave } from '../ui/pcm.mjs'

const wav = Buffer.from(encodeWave({ sampleRate: 24000, channels: [new Float32Array(2400)] }))
const key = 'mock-moss-only'
const generic = { protocol: 'moss', revision: 0, key }
const create = {
  mode: 'create',
  name: '秋风',
  brief: '舒缓温暖的旁白',
  sample: '安静𠀀。',
  price: 0.2,
}
const speech = {
  url: 'https://api.moss.cn/v1/audio/speech',
  protocol: 'moss',
  auth: 'Bearer',
  price: 0.2,
  model: 'moss-tts-2.0-pro-preview',
  voices: ['wind'],
}
async function fixture(t, handler) {
  const { requests, file, source, api, open } = await serviceFixture(t, handler)
  const call = (op, p = {}, service = api) => service.call({ ...generic, ...p, op })
  const plan = (p = {}) => call('mossPlan', { ...create, ...p })
  const submit = ({ planId }, p = {}, service = api) =>
    call('mossSubmit', { planId, confirmed: true, ...p }, service)
  return { call, plan, submit, requests, file, source, api, open }
}

test('long opaque MOSS cursors survive manual paging, public casting and private refresh', async (t) => {
  const token = 'a+/='.repeat(140)
  const { api, requests } = await fixture(t, ({ query }) => {
    const page = query.get('after')
    if (page !== null) assert.equal(page, token)
    return Response.json({
      data: [{ id: page ? 'sail' : 'coast', name: page ? '帆' : '海', status: 'ACTIVE' }],
      has_more: !page,
      next_cursor: page ? null : token,
    })
  })
  const { revision } = await api.call({
    op: 'save',
    kind: 'speech',
    revision: 0,
    config: speech,
    key,
  })
  const params = { protocol: 'moss', revision }
  for (const personal of [false, true]) {
    const first = await api.call({ ...params, op: 'voices', personal })
    assert.equal(first.next, token)
    assert.equal(first.voices[0].id, 'coast')
    const second = await api.call({ ...params, op: 'voices', personal, cursor: first.next })
    assert.equal(second.voices[0].id, 'sail')
    assert.equal(second.next, '')
  }
  const roster = await api.call({ ...params, op: 'mossPublic', confirmed: true })
  assert.deepEqual(
    roster.map((v) => v.id),
    ['coast', 'sail'],
  )
  const library = await api.call({ ...params, op: 'mossSync', confirmed: true })
  assert.deepEqual(library.voices.map((v) => v.id).sort(), ['coast', 'sail'])
  assert.equal(requests.filter((r) => r.query.get('after') === token).length, 4)
})

test('MOSS pagination refuses malformed, repeating and oversized tokens before any follow-up', async (t) => {
  let next = 'x'.repeat(526)
  const { call, requests } = await fixture(t, () =>
    Response.json({ data: [], has_more: true, next_cursor: next }),
  )
  await assert.rejects(call('voices', { cursor: next }), /音色列表/)
  await assert.rejects(call('mossSync'), /分页/)
  for (next of [' ', 'line\nbreak', 'a'.repeat(4097), '长'.repeat(1366)]) {
    const before = requests.length
    await assert.rejects(call('voices', { cursor: next }), /搜索条件/)
    assert.equal(requests.length, before)
    await assert.rejects(call('voices'), /音色列表/)
    await assert.rejects(call('mossSync'), /分页/)
  }
})

test('MOSS quote is local, consent is one-shot, and preview assets receive no authorization', async (t) => {
  const { call, plan, submit, requests, file } = await fixture(t, (req) =>
    req.method === 'POST'
      ? Response.json({
          status: 'SUCCESS',
          voice_id: 'must-ignore',
          url: 'https://media.example.org/demo?sig=opaque',
        })
      : new Response(wav),
  )
  const first = await plan({ mode: 'preview' })
  assert.equal(first.characters, 4)
  assert.equal(first.cost, 0.00008)
  await assert.rejects(submit(first, { confirmed: false }), /确认/)
  await assert.rejects(submit(first, { key: 'other-provider' }), /账号/)
  assert.equal(requests.length, 0)
  const result = await submit(first, { mode: 'create', sample: 'replace' })
  assert.deepEqual(result, { sample: { bytes: wav, mime: 'audio/wav' } })
  await assert.rejects(submit(first), /重新打开/)
  assert.equal(requests.length, 2)
  assert.equal(requests[0].path, '/v1/audio/voice/generations')
  assert.deepEqual(requests[0].body, {
    model: 'moss-voice-design-2.0',
    input: create.sample,
    instruction: create.brief,
    response_format: 'mp3',
    delivery_method: 'url',
    create_voice: false,
  })
  assert.ok(requests[0].headers.Authorization === 'Bearer ' + key)
  assert.ok(requests[1].query.get('sig') === 'opaque')
  assert.deepEqual(requests[1].headers, {})
  assert.ok(requests.every((r) => r.redirect === 'error' && r.credentials === 'omit'))
  const state = await call('state')
  assert.equal(state.usage.spend, first.cost)
  assert.equal(state.usage.calls, 1)
  assert.equal(state.usage.characters, 4)
  assert.deepEqual(await call('mossList'), { voices: [], pending: [] })
  const disk = await readFile(file, 'utf8')
  assert.ok(
    ![key, 'opaque', create.name, create.sample, create.brief].some((s) => disk.includes(s)),
  )
})

test('MOSS rejects insecure or missing links, foreign protocols, over-budget and discarded plans', async (t) => {
  let url
  const { call, plan, submit, requests } = await fixture(t, () =>
    Response.json({ status: 'SUCCESS', url }),
  )
  await assert.rejects(plan({ protocol: 'fish' }), /MOSS/)
  await assert.rejects(plan({ brief: key }), /密钥/)
  await assert.rejects(plan({ brief: '长'.repeat(801) }), /检查/)
  await assert.rejects(plan({ sample: '长'.repeat(301) }), /检查/)
  const discarded = await plan()
  await call('mossDiscard', { planId: discarded.planId })
  await assert.rejects(submit(discarded), /重新打开/)
  await assert.rejects(submit(await plan({ price: 1e6 })), /上限/)
  assert.equal(requests.length, 0)
  for (const candidate of [
    null,
    'http://media.example.org/wav',
    'https://127.0.0.1/sample',
    'https://[::1]/',
    'https://secret@media.example.org/x',
    'https://foo.local/sample',
  ]) {
    url = candidate
    await assert.rejects(submit(await plan({ mode: 'preview' })), /试听音频/)
  }
  assert.ok(requests.every((r) => r.method === 'POST' && r.host === 'api.moss.cn'))
})

test('MOSS keeps a private name local across full refresh, exact sample renewal, hide and restore', async (t) => {
  const { call, plan, submit, requests, file, open } = await fixture(t, (req) => {
    if (req.method === 'POST')
      return Response.json({
        status: 'SUCCESS',
        voice_id: 'a+b',
        url: 'https://audio.example.org/expired?sig=sample-only',
      })
    if (req.host === 'audio.example.org')
      return req.path === '/good' ? new Response(wav) : new Response(null, { status: 403 })
    if (req.query.get('keyword'))
      return Response.json({
        data: [
          { id: 'a+bc', preview_audio_url: 'https://audio.example.org/wrong' },
          {
            id: 'a+b',
            status: 'active',
            display_assets: {
              preview_audio_url: 'https://audio.example.org/expired',
              audio_sample_url: 'https://audio.example.org/good',
            },
          },
        ],
      })
    if (req.query.get('after'))
      return Response.json({ data: [{ id: 'pending', status: 'PROCESSING' }] })
    return Response.json({
      data: [{ voice_id: 'a+b', name: '00123', status: 'ACTIVE' }],
      has_more: true,
      next_cursor: 'c +1',
    })
  })
  const { voice } = await submit(await plan())
  assert.deepEqual(voice, { name: create.name, id: 'a+b', hidden: false, status: 'ACTIVE' })
  assert.equal(requests[0].body.create_voice, true)
  assert.ok(!JSON.stringify(requests[0].body).includes(create.name))
  const sample = await call('mossSample', { voice: voice.id })
  assert.deepEqual(sample.bytes, wav)
  assert.ok(requests.every((r) => r.path !== '/wrong'))
  assert.ok(
    requests.filter((r) => r.host === 'audio.example.org').every((r) => !r.headers.Authorization),
  )
  assert.ok(requests.some((r) => r.query.get('keyword') === 'a+b'))
  const refreshed = await call('mossSync')
  assert.deepEqual(refreshed.voices[0], voice)
  assert.equal(refreshed.voices[1].status, 'PROCESSING')
  assert.ok(requests.some((r) => r.query.get('after') === 'c +1'))
  await assert.rejects(plan({ mode: 'speak', voice: 'pending' }), /暂不可/)
  const ids = ['a+b']
  await call('mossEdit', { ids, name: '明亮' })
  await assert.rejects(call('mossEdit', { ids, hidden: true }), /确认/)
  await call('mossEdit', { ids, hidden: true, confirmed: true })
  const again = await call('mossSync')
  assert.deepEqual(again.voices[0], { ...voice, name: '明亮', hidden: true })
  const privateSearch = await call('voices', { personal: true })
  assert.equal(privateSearch.voices.length, 0)
  const restored = await call('mossEdit', { ids, hidden: false })
  assert.equal(restored.voices[0].hidden, false)
  assert.deepEqual(await call('mossList', {}, open()), restored)
  assert.equal((await call('mossList', { key: 'mock-second' })).voices.length, 0)
  const disk = await readFile(file, 'utf8')
  assert.ok(
    ![key, create.sample, create.brief, 'sample-only', 'audio.example.org'].some((s) =>
      disk.includes(s),
    ),
  )
  assert.ok(!('mossLibraries' in (await call('state'))))
})

test('MOSS registration uses an explicitly authorized and bounded local WAV with no original path', async (t) => {
  const { call, plan, submit, requests } = await fixture(t, () =>
    Response.json({ id: 'lake', status: 'PENDING' }),
  )
  const options = { mode: 'register', name: '湖畔', clip: wav, price: 0.1 }
  await assert.rejects(plan(options), /授权/)
  await assert.rejects(plan({ ...options, authorized: true, clip: new Uint8Array(1440045) }), /30/)
  const quote = await plan({ ...options, authorized: true })
  assert.equal(quote.cost, 0.1)
  assert.equal(requests.length, 0)
  const { voice } = await submit(quote)
  assert.equal(voice.status, 'PENDING')
  assert.equal(requests[0].path, '/v1/audio/voices')
  const body = requests[0].body
  assert.deepEqual([...body.keys()], ['audio_sample', 'name'])
  const clip = body.get('audio_sample')
  assert.equal(clip.name, 'sample.wav')
  assert.deepEqual(Buffer.from(await clip.arrayBuffer()), wav)
  assert.equal((await call('state')).usage.spend, 0.1)
})

test('MOSS ambiguous creation survives restart, blocks duplicate sends and requires explicit reconciliation', async (t) => {
  let refused = false
  const { call, plan, submit, requests, open } = await fixture(t, () => {
    if (refused) return new Response('never display provider response', { status: 401 })
    throw new Error('test network failure')
  })
  const a = await plan(),
    b = await plan()
  const outcomes = await Promise.allSettled([submit(a), submit(b)])
  assert.ok(outcomes.every((r) => r.status === 'rejected' && r.reason.message.includes('核对')))
  assert.equal(requests.length, 1)
  const reopened = open()
  const { pending } = await call('mossList', {}, reopened)
  assert.equal(pending.length, 1)
  await assert.rejects(call('mossPlan', create, reopened), /核对/)
  const { id } = pending[0]
  await assert.rejects(call('mossResolve', { id }, reopened), /核对/)
  await call('mossResolve', { id, confirmed: true }, reopened)
  refused = true
  await assert.rejects(submit(await call('mossPlan', create, reopened), {}, reopened), /密钥/)
  assert.equal((await call('mossList', {}, reopened)).pending.length, 0)
  assert.equal(requests.length, 2)
})

test('MOSS actor designs are limited to a configured key, billed once, and isolated after file rotation', async (t) => {
  const { api, source, open, requests } = await fixture(t, () =>
    Response.json({ status: 'SUCCESS', voice_id: 'wind-1' }),
  )
  const change = (skey) =>
    writeFile(source, JSON.stringify({ skey_list: [{ name: 'moss', skey }] }))
  await change(key)
  const ticket = await api.link(source, { protocol: 'moss', revision: 0 })
  const saved = await api.call({ op: 'save', kind: 'speech', revision: 0, ticket, config: speech })
  const ctx = { protocol: 'moss', revision: saved.revision }
  const roleKey = 'book1-role1'
  const plan = { ...ctx, ...create, op: 'mossPlan', roleKey }
  await assert.rejects(api.call({ ...plan, sample: '太'.repeat(81) }), /检查/)
  const { planId } = await api.call(plan)
  const submit = { ...ctx, op: 'mossSubmit', planId, confirmed: true }
  await change('rotated-key')
  await assert.rejects(api.call(submit), /账号/)
  await change(key)
  const result = await api.call(submit)
  assert.equal(result.voice.id, 'wind-1')
  const lookup = { ...ctx, op: 'mossRole', roleKey }
  const resumed = open()
  assert.deepEqual(await resumed.call(lookup), { pending: false, voice: result.voice })
  await assert.rejects(resumed.call(plan), /已有/)
  assert.equal(requests.length, 1)
  await change('rotated-key')
  assert.deepEqual(await resumed.call(lookup), { pending: false, voice: null })
})
