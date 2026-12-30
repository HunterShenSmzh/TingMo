import { test } from 'node:test'
import assert from 'node:assert/strict'
import { serviceFixture } from './services-fixture.mjs'
import { policy } from '../shell/services-casting.cjs'
import { matchVoices } from '../ui/services-casting.mjs'
import { pcm16 } from '../shell/services-audio.cjs'

const moss = {
  url: 'https://api.moss.cn/v1/audio/speech',
  model: 'moss-tts-2.0-pro-preview',
  protocol: 'moss',
  auth: 'Bearer',
  price: 1,
  voices: ['base'],
}
const role = '测试角色'
const words = '不应发送的对白。'
const image = Buffer.alloc(48000 * 2)
for (let i = 0; i < 48000; i++) image.writeInt16LE(i % 2 ? 3000 : -3000, i * 2)
const wave = pcm16(image, 24000)
async function fixture(t, reply = () => Response.json({ id: 'new-voice', status: 'ACTIVE' })) {
  const { api, open, requests } = await serviceFixture(t, reply)
  let service = api
  const samples = []
  const narrator = {
    voices: async () => ['朗读甲', '朗读乙'],
    render: async (speech) => {
      samples.push(speech)
      return wave
    },
  }
  service.narrator = narrator
  const call = (op, p = {}) => service.call({ op, ...p })
  await call('save', { kind: 'speech', config: moss, key: 'fixture-only', revision: 0 })
  await call('voicePolicy', { config: { ...policy(), mode: 'design', limit: 3 }, revision: 1 })
  const route = await call('sampleLocal', { revision: 2 })
  const primary = { profileId: route.id, routeScope: route.scope, voice: route.voices[0] }
  await call('sampleSources', { revision: 2, primary, suggest: true, registerPrice: 0.2 })
  const actors = [{ role, priority: '主角' }],
    holds = []
  const data = {
    book: { id: 8, series: '系列丙' },
    chapter: 1,
    cues: [{ id: 1, text: words, role }],
  }
  const task = { batchId: 'mock-takes', auto: true }
  const options = {
    task,
    data,
    actors,
    resolve: (_, name) => actors.find((a) => a.role === name),
    bind: async (_, name, changes) =>
      Object.assign(
        actors.find((a) => a.role === name),
        changes,
      ),
    checkpoint: async () => {},
    stopped: () => false,
    reserve: async (cost) => holds.push(cost),
  }
  const deps = {
    call,
    refresh: () => call('state'),
    ask: async () => true,
    yuan: String,
    mossReview: async () => true,
  }
  const run = (change = {}) => matchVoices({ ...deps, ...change }, options)
  function restart() {
    service = open()
    service.narrator = narrator
  }
  return { call, run, samples, actors, data, holds, requests, restart, primary }
}

test('MOSS cross-source drafts survive a pause and restart, upload once after separate review and never send role data', async (t) => {
  const { call, run, samples, actors, holds, requests, restart } = await fixture(t)
  assert.equal(await run({ ask: async () => false }), false)
  assert.equal(samples.length, 0)
  assert.equal(await run({ mossReview: async () => false }), false)
  assert.equal(samples.length, 1)
  assert.equal(requests.length, 0)
  assert.equal(actors[0].voice, undefined)
  restart()
  assert.equal(
    await run({
      mossReview: async ({ bytes, cost }) => {
        assert.equal(cost, 0.2)
        assert(bytes.equals(wave))
        return true
      },
    }),
    true,
  )
  assert.deepEqual(holds, [0, 0.2])
  assert.equal(samples.length, 1)
  assert.equal(requests.length, 1)
  const { body, path } = requests[0]
  assert.equal(path, '/v1/audio/voices')
  assert.deepEqual([...body.keys()], ['audio_sample'])
  assert.equal(body.get('audio_sample').size, wave.length)
  assert(!samples[0].text.includes(role) && !samples[0].text.includes(words))
  assert.equal(actors[0].voice, '在线 · new-voice')
  assert.equal((await call('usage', { kind: 'register', book: 8 })).totals.spend, 0.2)
  actors[0].voice = ''
  restart()
  assert.equal(await run(), true)
  assert.equal(requests.length, 1)
})

test('unconfirmed or substituted MOSS registrations are blocked, and discarding a staged take never uploads it', async (t) => {
  const { call, run, samples, requests } = await fixture(t)
  assert.equal(await run({ mossReview: async () => false }), false)
  const roleKey = JSON.stringify(['series', '系列丙', role])
  const base = { revision: 3, protocol: 'moss', batchId: 'mock-takes', book: 8, roleKey }
  const { session } = await call('mossRoles', { ...base, roles: [roleKey] })
  const args = { ...base, matchSession: session }
  const draft = await call('mossSource', args)
  const plan = { ...args, price: 0.2, mode: 'register', sampleId: draft.sampleId }
  for (const patch of [
    {},
    { authorized: true, clip: wave },
    { authorized: true, sampleId: 'stale' },
    { authorized: true, price: 0 },
    { authorized: true, matchSession: 'other' },
  ])
    await assert.rejects(call('mossPlan', { ...plan, ...patch }))
  assert.equal(await run({ mossReview: async () => 'discard' }), false)
  assert.equal(samples.length, 1)
  assert.equal(requests.length, 0)
  await assert.rejects(call('mossPlan', { ...plan, authorized: true }))
})

test('lost private registration receipt prevents second upload and allows reconciliation with the existing catalogue', async (t) => {
  const { call, requests, restart, run, data, samples } = await fixture(t, ({ path }) => {
    if (path === '/v1/audio/voices/private')
      return Response.json({ data: [{ id: 'recovered', status: 'ACTIVE', name: '已有' }] })
    return new Response(null, { status: 503 })
  })
  await assert.rejects(run(), /待确认/)
  restart()
  data.book = { ...data.book, id: 9 }
  await assert.rejects(run(), /待核对/)
  assert.equal(samples.length, 1)
  assert.equal(requests.length, 1)
  const account = { revision: 3, protocol: 'moss' }
  const { pending } = await call('mossList', account)
  assert.equal(pending.length, 1)
  await call('mossSync', account)
  await call('mossResolve', { ...account, id: pending[0].id, voice: 'recovered', confirmed: true })
  assert.equal(await run(), true)
  assert.equal(requests.filter((r) => r.method === 'POST').length, 1)
})
