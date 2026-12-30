import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile, readdir } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { encodeWave } from '../ui/pcm.mjs'

const wave = (seed = 0, length = 48000) =>
  Buffer.from(
    encodeWave({
      sampleRate: 24000,
      channels: [Float32Array.from({ length }, (_, i) => Math.sin(i * 0.089 + seed) * 0.22)],
    }),
  )
const text = '这是为样音架测试准备的虚构逐字稿。'
const name = '温柔旁白'
const input = { op: 'sampleShelfImport', name, text, bytes: wave(), confirmed: true, revision: 0 }
const voice = '在线 · 本机旁白'
const fish = {
  url: 'https://api.fish.audio/v1/tts',
  auth: 'Bearer',
  protocol: 'fish',
  model: 's3-pro-free',
  price: 0,
  voices: ['本机旁白'],
  fishInline: true,
}
const save = (api, revision) =>
  api.call({ op: 'save', config: fish, key: 'mock-only-test', kind: 'speech', revision })
const remove = (api, item, revision) =>
  api.call({ op: 'sampleShelfDelete', id: item.id, name: item.name, confirmed: true, revision })
const fixture = (t) =>
  serviceFixture(t, () => {
    throw new Error('unexpected request')
  })

test('Local sample shelf survives reopen and separates manual reuse from voices, exports and targets', async (t) => {
  const { api, file, requests, open } = await fixture(t)
  const stored = await api.call(input)
  const [item] = stored.sampleShelf
  assert.equal(item.name, name)
  assert.equal(item.transcript, true)
  assert.equal(item.duration, 2000)
  assert.deepEqual(stored.routes, [])
  assert.deepEqual(await api.portableLabels(), [])
  assert.equal(stored.revision, 0)
  assert.ok(!(await readFile(file, 'utf8')).includes(text))
  assert.ok(!JSON.stringify(stored).includes(text))
  const fresh = open()
  const initial = await fresh.call({ op: 'state' })
  assert.deepEqual(initial.sampleShelf, stored.sampleShelf)
  const pick = { revision: 0, id: item.id, name }
  const read = await fresh.call({ ...pick, op: 'sampleShelfRead' })
  assert.equal(read.text, text)
  assert.ok(input.bytes.equals(read.bytes))
  assert.equal(fresh.samples.draft, undefined)
  const rename = { ...pick, op: 'sampleShelfRename', newName: '晨光' }
  await assert.rejects(fresh.call(rename), /确认/)
  const renamed = await fresh.call({ ...rename, confirmed: true })
  await assert.rejects(remove(fresh, item, 0), /重新打开/)
  assert.equal(renamed.sampleShelf[0].name, '晨光')
  const state = await save(fresh, 0)
  assert.deepEqual(state.routes[0].references, [])
  const candidate = await fresh.call({ ...pick, name: '晨光', revision: 1, op: 'sampleShelfPick' })
  const bind = { op: 'sampleAttach', revision: 1, targetVoice: voice, ticket: candidate.ticket }
  await assert.rejects(fresh.call(bind), /确认/)
  const attached = await fresh.call({ ...bind, confirmed: true })
  assert.deepEqual(attached.routes[0].references, [voice])
  const after = await remove(fresh, renamed.sampleShelf[0], 2)
  assert.deepEqual(after.sampleShelf, [])
  assert.deepEqual(after.routes[0].references, [voice])
  const copy = await fresh.call({ op: 'sampleRead', targetVoice: voice, revision: 2 })
  assert.equal(copy.text, text)
  assert.ok(input.bytes.equals(copy.bytes))
  await fresh.call({ op: 'sampleDetach', targetVoice: voice, revision: 2, confirmed: true })
  assert.deepEqual(await readdir(api.samples.directory), [])
  assert.equal(requests.length, 0)
})

test('A generated candidate can be kept without changing its approval, but pinned and remote inputs stay scoped', async (t) => {
  const { api, requests } = await fixture(t)
  api.narrator = { voices: async () => ['样例'], render: async () => wave() }
  const local = await api.call({ op: 'sampleLocal', revision: 0 })
  const sample = await api.call({
    op: 'sampleMake',
    language: 'Chinese',
    profileId: local.id,
    routeScope: local.scope,
    voice: local.voices[0],
    revision: 0,
    confirmed: true,
  })
  const saveDraft = {
    op: 'sampleShelfSave',
    name,
    revision: 0,
    ticket: sample.ticket,
    confirmed: true,
  }
  await assert.rejects(api.call({ ...saveDraft, ticket: 'invalid' }), /失效/)
  const state = await api.call(saveDraft)
  assert.equal(api.samples.draft.id, sample.ticket)
  const [item] = state.sampleShelf
  const kept = await api.call({ op: 'sampleShelfRead', id: item.id, name, revision: 0 })
  assert.equal(kept.text, sample.text)
  await assert.rejects(api.call({ ...saveDraft, name: '另一份' }), /同一份/)
  assert.equal((await readdir(api.samples.directory)).length, 1)
  await save(api, 0)
  const scoped = await api.call({
    op: 'sampleImport',
    targetVoice: voice,
    bytes: wave(1),
    text,
    revision: 1,
    confirmed: true,
  })
  await assert.rejects(
    api.call({ ...saveDraft, name: '作用域测试', ticket: scoped.ticket, revision: 1 }),
    /失效/,
  )
  await api.call({ op: 'sampleDiscard', ticket: scoped.ticket })
  await remove(api, item, 1)
  assert.equal(requests.length, 0)
})

test('Shelf rejects unsafe labels, bad audio, stale sessions and missing transcripts required by a model', async (t) => {
  const { api, requests } = await fixture(t)
  for (const patch of [
    { confirmed: false },
    { revision: 1 },
    { name: '../x' },
    { name: 'bearer mock' },
    { name: 'x'.repeat(41) },
    { text: 'https://example.invalid/' },
    { text: 'x'.repeat(401) },
    { bytes: Buffer.alloc(40) },
    { bytes: wave(0, 20000) },
    { bytes: wave(0, 490000) },
  ])
    await assert.rejects(api.call({ ...input, ...patch }))
  const state = await api.call({ ...input, text: '' })
  const [item] = state.sampleShelf
  const bad = { op: 'sampleShelfDelete', revision: 0, id: item.id, name }
  await assert.rejects(api.call(bad), /确认/)
  await assert.rejects(api.call({ ...bad, id: '../file', confirmed: true }))
  await assert.rejects(api.call({ ...input, bytes: wave(1) }), /同名/)
  await save(api, 0)
  const candidate = await api.call({ op: 'sampleShelfPick', id: item.id, name, revision: 1 })
  await assert.rejects(
    api.call({
      op: 'sampleAttach',
      targetVoice: voice,
      ticket: candidate.ticket,
      revision: 1,
      confirmed: true,
    }),
    /原文/,
  )
  await api.call({ op: 'sampleDiscard', ticket: candidate.ticket })
  await remove(api, item, 1)
  assert.equal(requests.length, 0)
})
