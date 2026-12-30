import { test } from 'node:test'
import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { serviceFixture } from './services-fixture.mjs'
import { sampleIdentity } from '../shell/services-sample-tools.cjs'

const used = 'a'.repeat(32)
const fresh = 'b'.repeat(32)
const fish = {
  url: 'https://api.fish.audio/v1/tts',
  protocol: 'fish',
  model: 's3-pro-free',
  auth: 'Bearer',
  price: 0,
  voices: [used],
}
const reader = {
  url: 'https://speech.invalid/test',
  protocol: 'custom',
  model: 'example',
  auth: 'Bearer',
  price: 0,
  voices: ['先前', '目标'],
  autoCast: true,
  template: '{"text":"{{text}}","ref":"{{reference_audio}}"}',
}
const row = (_id) => ({ _id, title: '候选', type: 'tts', state: 'trained', visibility: 'public' })

async function setup(t, reply) {
  const { api, requests } = await serviceFixture(t, (req) =>
    Response.json(reply(Number(req.query.get('page_number')))),
  )
  await api.call({ op: 'save', kind: 'speech', config: fish, revision: 0, key: 'fixture-key' })
  await api.call({
    op: 'profileSave',
    kind: 'speech',
    name: '样音来源',
    revision: 1,
    confirmed: true,
  })
  const state = await api.call({
    op: 'save',
    kind: 'speech',
    config: reader,
    revision: 2,
    clear: true,
  })
  const helper = state.routes[1]
  await api.call({
    op: 'sampleSources',
    revision: 3,
    primary: { profileId: helper.id, routeScope: helper.scope, voice: helper.voices[0] },
    suggest: true,
    discover: true,
  })
  await api.transaction((data) => {
    data.speech.references = [
      { id: randomUUID(), voice: '先前', sampleSource: sampleIdentity(fish, '在线 · ' + used) },
    ]
  })
  const target = {
    op: 'sampleSuggest',
    pin: true,
    revision: 4,
    targetId: '',
    targetVoice: '在线 · 目标',
    language: 'Chinese',
    book: 123,
    batchId: 'not_for_query',
    voiceGender: 2,
  }
  const { query } = await api.call(target)
  const search = {
    ...query,
    op: 'sampleDiscover',
    revision: 4,
    language: 'Chinese',
    confirmed: true,
  }
  return { api, requests, target, search }
}

test('Fish sample discovery pages past occupied and ineligible IDs and stops at the first usable page', async (t) => {
  const { api, requests, target, search } = await setup(t, (page) => ({
    items:
      page === 1
        ? [row(used)]
        : page === 2
          ? [{ ...row(fresh), visibility: 'private' }]
          : [row(fresh)],
    has_more: true,
  }))
  await assert.rejects(api.call({ ...search, confirmed: false }), /确认/)
  await assert.rejects(api.call({ ...search, language: 'Japanese' }), /确认/)
  await assert.rejects(api.call({ ...search, search: 'untrusted' }), /确认/)
  assert.equal(requests.length, 0)
  const { discovery } = await api.call({ ...search, cursor: '99', query: '不得传出' })
  const { primary } = await api.call({ ...target, discovery })
  assert.equal(primary.voice, '在线 · ' + fresh)
  await assert.rejects(api.call(search), /确认/)
  assert.equal(requests.length, 3)
  for (const [i, r] of requests.entries()) {
    assert.equal(r.method, 'GET')
    assert.equal(r.body, undefined)
    assert.equal(r.query.get('page_number'), String(i + 1))
    assert.equal(r.query.get('page_size'), '40')
    assert.equal(r.query.get('language'), 'zh')
    assert.deepEqual([...r.query.keys()].sort(), [
      'language',
      'page_number',
      'page_size',
      'sort_by',
    ])
  }
  assert.equal((await api.call({ op: 'usage' })).totals.calls, 0)
})
test('a repeating Fish page ends the search without an audio request', async (t) => {
  const { api, requests, target, search } = await setup(t, () => ({
    items: [row(used)],
    has_more: true,
  }))
  const { discovery } = await api.call(search)
  await assert.rejects(api.call({ ...target, discovery }), /独立/)
  assert.equal(requests.length, 2)
  assert(requests.every((r) => r.method === 'GET'))
})
test('the Fish sample search caps empty pages at the mobile limit and never retries a failed request', async (t) => {
  const { api, requests, search } = await setup(t, () => ({ items: [], has_more: true }))
  await api.call(search)
  assert.equal(requests.length, 100)
  const failed = await setup(t, () => {
    throw Error('offline')
  })
  await assert.rejects(failed.api.call(failed.search))
  await assert.rejects(failed.api.call(failed.search), /确认/)
  assert.equal(failed.requests.length, 1)
})
