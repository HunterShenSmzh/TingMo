import test from 'node:test'
import assert from 'node:assert/strict'
import { continuousSynthesis } from '../ui/continuity.mjs'
import { scriptOptions, requireConsent, prepareForListening } from '../ui/continuous-script.mjs'

test('本机选声尊重角色独立朗读模型，未授权接收方先阻断，单次制样与后续合成分开核对', async () => {
  const data = { book: { id: 1 }, cues: [{ id: 1, role: '甲', text: '试读。' }] }
  const entry = { cast: 'local', revision: 3, hosts: ['voice.invalid'] }
  const source = { host: 'samples.invalid', confirmed: true, revision: 3 }
  const state = { revision: 3, routes: [{ id: 'pin', scope: 'model', host: 'bad.invalid' }] }
  const actor = { reader: { profileId: 'pin', routeScope: 'model' }, readerPending: true }
  const calls = []
  const run = () =>
    prepareForListening({
      data,
      entry,
      check() {},
      casting: { async assign() {}, resolve: () => actor, actors: async () => [actor] },
      services: {
        refresh: async () => state,
        matchVoices: async ({ reserve }) => {
          await reserve(0.01, source)
          actor.readerPending = false
          return true
        },
      },
      reserve: (...args) => calls.push(args),
    })
  await assert.rejects(run(), /独立朗读服务/)
  assert.deepEqual(calls, [])
  state.routes[0].host = 'voice.invalid'
  await run()
  await run()
  assert.deepEqual(calls, [[0.01, undefined, source]])
  actor.readerPending = true
  state.revision = 4
  await assert.rejects(run(), /重新确认/)
  assert.equal(calls.length, 1)
})

function scenario(limit = 0.4) {
  const data = {
    book: { id: 2 },
    chapter: 1,
    cues: [
      { id: 1, text: '开门。', role: '对白' },
      { id: 2, text: '屋外。', role: '旁白', pendingVersion: 'pending' },
      { id: 3, text: '原稿。', role: '旁白', speech: '改过的稿。' },
      { id: 4, text: '旧稿。', role: '旁白', current: 'wav' },
    ],
  }
  const state = { revision: 4, chat: { url: 'https://text.invalid/chat' } }
  const entry = {
    enabled: true,
    book: 2,
    auto: true,
    batchId: 'batch',
    cast: 'auto',
    chatHost: 'text.invalid',
    hosts: ['speech.invalid'],
    limit,
    spent: 0,
    ahead: 2,
    revision: 4,
    targets: { narrator: '', dialogue: 'English' },
  }
  const saved = { entries: [entry] },
    log = []
  const call = async (method, p) => {
    if (method === 'workState') {
      if (p.data) Object.assign(saved, structuredClone(p.data))
      return structuredClone(saved)
    }
    if (method === 'readCue') return null
    if (method === 'services') {
      if (p.op === 'state') return state
      assert.equal(p.revision, 4)
      assert.deepEqual(
        p.cues.map((c) => c.id),
        [1],
      )
      if (p.op === 'plan') return { sizes: [1], cost: 0.1 }
      if (p.op === 'planTranslation') return { sizes: [1], ids: [1], cost: 0.1 }
      log.push([p.op, saved.entries[0].spent])
      if (p.op === 'analyze') return [{ id: 1, role: '秀秀' }]
      if (p.op === 'translate') return [{ id: 1, speech: 'Open the door.', target: 'English' }]
      assert.fail()
    }
    if (method === 'open') return data
    if (method === 'updateCues') return p
    if (method === 'speakCue') {
      assert.equal(p.speech.streaming, true)
      assert.equal(p.speech.batchId, 'batch')
      log.push([p.speech.text, saved.entries[0].spent])
      return { current: 'done' }
    }
    assert.fail(method)
  }
  const services = {
    refresh: async () => state,
    estimate: () => ({
      used: 0,
      limit: 2,
      cost: 0.1,
      host: 'speech.invalid',
      revision: state.revision,
    }),
    matchVoices: async ({ reserve }) => {
      await reserve(0.1)
      log.push(['voice', saved.entries[0].spent])
      return true
    },
  }
  const director = { prepare: async () => ({}), complete() {}, remember() {} }
  const casting = { actors: async () => [], reconcile: async (_, edits) => edits }
  const engine = continuousSynthesis({
    call,
    services,
    director,
    casting,
    prefs: {},
    book: () => data,
    busy: () => false,
    voices: () => ['在线 · A'],
    getSpeech: (cue) => ({ voice: '在线 · A', text: cue.speech || cue.text }),
  })
  return { engine, data, log, saved, state }
}
test('continuous narration scopes analysis, translation, casting and speech to one persistent budget', async () => {
  const { engine, data, log } = scenario()
  await engine.load()
  await engine.ensure(data, data.cues[0])
  assert.deepEqual(log, [
    ['analyze', 100000],
    ['translate', 200000],
    ['voice', 300000],
    ['Open the door.', 400000],
  ])
  assert.equal(data.cues[0].role, '秀秀')
  assert.equal(data.cues[0].delivery.language, 'English')
  assert.equal(data.cues[1].pendingVersion, 'pending')
  assert.equal(data.cues[2].speech, '改过的稿。')
})
test('budget blocks the next paid step, changed host blocks all and pending audio is never reused', async () => {
  const { engine, data, log } = scenario(0.29)
  await engine.load()
  await assert.rejects(engine.ensure(data, data.cues[0]), /累计上限/)
  assert.equal(log.length, 2)
  const other = scenario()
  other.state.chat.url = 'https://other.invalid'
  await other.engine.load()
  await assert.rejects(other.engine.ensure(other.data, other.data.cues[1]), /重新确认/)
  assert.deepEqual(other.log, [])
  assert.throws(() => requireConsent({ revision: 0 }, { revision: 1 }), /重新确认/)
  assert.deepEqual(scriptOptions({}), { auto: false, targets: null, cast: 'keep' })
  assert.throws(() => scriptOptions({ targets: { narrator: 'Else' } }), /语言/)
})
