import test from 'node:test'
import assert from 'node:assert/strict'
import { activeActor, changeBinding, saveActorVoice } from '../ui/actor-voices.mjs'
import { resolveActor, setProfile } from '../ui/cast-library.mjs'
import { actorScope } from '../ui/actor-voices.mjs'
import { routeScope, routes } from '../shell/services-profiles.cjs'

const voice = '在线 · 同名'
const a = { protocol: 'custom', url: 'https://example.invalid/service', model: 'A' }
const b = { ...a, model: 'B' }
const c = { ...a, url: 'https://other.invalid/service' }
const scope = (service) => (id) =>
  id === 'saved' ? routeScope(a, 'saved') : id ? '' : routeScope(service)
const role = '青禾',
  book = { id: 1, series: '雾港' }
const empty = () => ({ profiles: [], bindings: [] })

test('Fish voice IDs carry between selected models only if available; synthesis stays model-specific', () => {
  const id = 'abc12345'.repeat(4)
  const speech = {
    protocol: 'fish',
    url: 'https://api.fish.audio/v1/tts',
    secret: 'example',
    model: 's3-pro-free',
    voices: [id],
  }
  const source = () => routes({ profiles: [], speech })
  const service = actorScope(source)
  const choice = { voice: '在线 · ' + id }
  const saved = saveActorVoice(null, choice, service)
  speech.model = 's2.1-pro-free'
  assert.notEqual(saved.routeScope, service())
  assert.equal(activeActor(saved, service).voice, choice.voice)
  assert.deepEqual(saveActorVoice(saved, {}, service), {})
  speech.fishInline = true
  assert.equal(activeActor(saved, service).voice, undefined)
  speech.fishInline = false
  speech.voices = ['c'.repeat(32)]
  assert.equal(activeActor(saved, service).voice, undefined)
})
test('per-book voice choices remain independent under model and host changes', () => {
  const s = empty()
  changeBinding(s, 1, role, { voice }, scope(a))
  const read = (service) => resolveActor(s, book, role, scope(service)).voice
  assert.equal(read(a), voice)
  assert.equal(read(b), undefined)
  assert.equal(read(c), undefined)
  changeBinding(s, 1, role, { voice: '在线 · 另一位' }, scope(b))
  assert.equal(read(a), voice)
  assert.equal(read(b), '在线 · 另一位')
  changeBinding(s, 1, role, {}, scope(b))
  assert.equal(read(a), voice)
  assert.equal(read(b), undefined)
  changeBinding(s, 1, role, { voice: '系统音色' }, scope(b))
  assert.equal(read(a), '系统音色')
  changeBinding(s, 1, role, {}, scope(b))
  assert.equal(read(a), voice)
  assert.throws(
    () => saveActorVoice(null, { voice, routeScope: scope(c)('') }, scope(a)),
    /重新选声/,
  )
})
test('a pinned profile stays pinned and a deleted profile or a legacy voice needs confirmation', () => {
  const saved = saveActorVoice(null, { voice, profileId: 'saved' }, scope(a))
  assert.equal(activeActor(saved, scope(b)).profileId, 'saved')
  assert.equal(activeActor(saved, () => '').voice, undefined)
  assert.equal(activeActor({ voice }, scope(a)).unverifiedVoice, voice)
  assert.equal(activeActor({ voice }, scope(a)).voice, undefined)
})
test('series aliases and current-profile unification leave other models and volumes intact', () => {
  let s = empty()
  changeBinding(s, 1, role, { voice }, scope(a))
  changeBinding(s, 1, role, { voice: '在线 · 旧' }, scope(b))
  s = setProfile(s, book, { role, aliases: ['小青'], voice: '在线 · 新' }, [book], true, scope(b))
  const read = (name, service) => resolveActor(s, book, name, scope(service)).voice
  assert.equal(read('小青', a), voice)
  assert.equal(read(role, b), '在线 · 新')
  s = setProfile(s, book, { role, aliases: ['小青'], voice: '在线 · 卷' }, [], false, scope(c))
  assert.equal(read('小青', c), '在线 · 卷')
  assert.equal(read(role, b), '在线 · 新')
  assert.equal(read(role, a), voice)
})
