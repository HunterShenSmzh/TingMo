import assert from 'node:assert/strict'
import test from 'node:test'
import { readFile, writeFile } from 'node:fs/promises'
import { FishStudio } from '../shell/services-fish.cjs'
import { readingSettings } from '../ui/services-reading.mjs'
import { voiceFinder } from '../ui/services-voices.mjs'
import { serviceFixture } from './services-fixture.mjs'

const key = 'mock-fish-only'
const primary = 'a'.repeat(32)
const alternate = 'b'.repeat(32)
const config = {
  protocol: 'fish',
  url: 'https://api.fish.audio/v1/tts',
  auth: 'Bearer',
  model: 's3-pro-free',
  price: 0,
  voices: [],
}
const row = (_id, extra) => ({
  _id,
  type: 'tts',
  state: 'trained',
  title: '晨风',
  visibility: 'public',
  ...extra,
})
const info = (effective_scopes) => ({ effective_scopes, name: 'never return account metadata' })
function fixture(reply, list = () => assert.fail('unexpected voice lookup')) {
  const requests = []
  const request = async (raw, ...rest) => {
    assert.equal(rest.length, 0)
    const url = new URL(raw)
    assert.equal(url.origin, 'https://api.fish.audio')
    requests.push(url)
    const result = url.pathname === '/apikey/self' ? reply : list(url.searchParams)
    return Buffer.from(typeof result === 'string' ? result : JSON.stringify(result))
  }
  const studio = new FishStudio()
  const connect = (changes = {}, options = {}) =>
    studio.connect({
      authorization: 'Bearer ' + key,
      confirmed: true,
      request,
      profile: { ...config, ...changes },
      ...options,
    })
  return { requests, connect }
}

test('Fish checks only the relevant capabilities without a synthesis, model lookup or account data', async () => {
  const { connect, requests } = fixture(info(['tts:write']))
  const voices = [primary, alternate]
  assert.deepEqual(await connect({ voices }), { verified: true, narrator: null, voices })
  const inline = { voices: ['参考音 1'], fishInline: true, autoCast: true }
  assert.deepEqual(await connect(inline), { verified: true, narrator: null, voices: inline.voices })
  await assert.rejects(connect(), /models:read/)
  await assert.rejects(connect({ voices, autoCast: true }), /models:read/)
  await assert.rejects(connect({ voices, autoCast: true, autoDesign: true }), /自动设计/)
  assert.ok(requests.every((url) => url.pathname === '/apikey/self' && !url.search))
  await assert.rejects(fixture(info(['models:read'])).connect({ voices }), /tts:write/)
  const design = { voices, autoCast: true, autoDesign: true }
  const scopes = ['tts:write', 'voice_design:write', 'models:read', 'models:write']
  for (const s of scopes.slice(1)) {
    const limited = fixture(info(scopes.filter((v) => v !== s)))
    await assert.rejects(limited.connect(design), /自动设计/)
  }
  for (const granted of [scopes, ['*']]) {
    assert.equal((await fixture(info(granted)).connect(design)).verified, true)
  }
  const unknown = await fixture(info(undefined)).connect({ voices })
  assert.deepEqual(unknown, { voices, narrator: null, verified: false })
})

test('empty Fish narrator searches only allowed public candidates, paginating before relaxing locale', async () => {
  const { connect, requests } = fixture(info(['*']), (q) => {
    if (q.has('title'))
      return {
        items: [row(primary, { visibility: 'private' }), row(primary, { state: 'running' })],
        has_more: q.get('page_number') === '1',
      }
    if (q.has('language'))
      return { items: [row(primary, { dmca_taken_down: true }), row(primary, { type: 'asr' })] }
    return { items: [row('not-an-id'), row(alternate), row(primary)], has_more: true }
  })
  const result = await connect({ autoCast: true, role: '不应上传', book: 1 })
  assert.deepEqual(result, {
    verified: true,
    narrator: { id: alternate, name: '晨风' },
    voices: [alternate],
  })
  assert.equal(requests[0].pathname, '/apikey/self')
  assert.deepEqual(
    requests.slice(1).map(({ pathname, searchParams: q }) => {
      assert.equal(pathname, '/model')
      assert.equal(q.get('page_size'), '40')
      assert.equal(q.get('sort_by'), 'score')
      assert.ok(
        [...q.keys()].every((k) =>
          ['page_number', 'page_size', 'language', 'title', 'sort_by'].includes(k),
        ),
      )
      return [q.get('language'), q.get('title'), q.get('page_number')]
    }),
    [
      ['zh', '旁白', '1'],
      ['zh', '旁白', '2'],
      ['zh', null, '1'],
      [null, null, '1'],
    ],
  )
  const first = fixture(info(['*']), () => ({
    items: [row(primary, { title: key })],
    has_more: true,
  }))
  const safe = await first.connect()
  assert.equal(safe.narrator.id, primary)
  assert.equal(JSON.stringify(safe).includes(key), false)
  assert.equal(first.requests.length, 2)
})

test('Fish refuses invalid settings before any request and rejects malformed permissions without returning provider content', async () => {
  const { requests, connect } = fixture(info(['*']))
  await assert.rejects(connect({}, { confirmed: false }), /确认/)
  await assert.rejects(connect({}, { authorization: 'invalid' }), /密钥/)
  for (const invalid of [
    { url: 'https://other.example.org' },
    { protocol: 'custom' },
    { auth: 'x-api-key' },
    { model: 'unknown' },
    { voices: ['not-an-id'] },
    { fishInline: true },
  ]) {
    await assert.rejects(connect(invalid))
  }
  assert.equal(requests.length, 0)
  for (const malformed of [null, [], info('*'), info(['*', null]), { error: key }, key]) {
    const broken = fixture(malformed)
    await assert.rejects(
      broken.connect(),
      (error) => error.message.includes('权限') && !error.message.includes(key),
    )
    assert.equal(broken.requests.length, 1)
  }
})

test('Fish lookup obeys the mobile paging bound and never retries a failed query', async () => {
  const empty = fixture(info(['*']), () => ({ items: [], has_more: true }))
  await assert.rejects(empty.connect(), /公用旁白/)
  assert.equal(empty.requests.length, 301)
  assert.equal(empty.requests.at(-1).searchParams.get('page_number'), '100')
  const failed = fixture(info(['*']), () => {
    throw new Error('offline')
  })
  await assert.rejects(failed.connect(), /offline/)
  assert.equal(failed.requests.length, 2)
})

const save = (api, changes = {}) =>
  api.call({ op: 'save', revision: 0, kind: 'speech', key, config, syncFish: true, ...changes })

test('Fish connect saves the selected narrator once and keeps a rejected change out of the active service', async (t) => {
  let deny = false
  const { api, requests, open, file } = await serviceFixture(t, (req) => {
    if (req.path === '/apikey/self') return Response.json(info(deny ? ['models:read'] : ['*']))
    return Response.json({ items: [row(primary)] })
  })
  await assert.rejects(save(api, { syncFish: false }))
  await assert.rejects(save(api, { config: { ...config, voices: ['bad'] } }))
  assert.equal(requests.length, 0)
  const saved = await save(api)
  assert.deepEqual(saved.speech.voices, [primary])
  assert.deepEqual(saved.fishConnection, {
    verified: true,
    narrator: { id: primary, name: '晨风' },
  })
  assert.equal(saved.routes[0].voices[0], '在线 · ' + primary)
  assert.equal(saved.usage.calls, 0)
  assert.deepEqual(
    requests.map((r) => r.path),
    ['/apikey/self', '/model'],
  )
  assert.equal(requests[1].query.get('language'), 'zh')
  assert.ok(
    requests.every(
      (req) =>
        req.method === 'GET' &&
        req.body === undefined &&
        req.redirect === 'error' &&
        req.credentials === 'omit' &&
        req.headers.Authorization === 'Bearer ' + key,
    ),
  )
  const prior = await readFile(file, 'utf8')
  assert.equal(
    /never return|mock-fish-only|晨风|effective_scopes|fishConnection/.test(prior),
    false,
  )
  const restored = await open().call({ op: 'state' })
  assert.deepEqual(restored.speech.voices, [primary])
  assert.ok(!restored.fishConnection)
  assert.equal(requests.length, 2)
  deny = true
  await assert.rejects(
    save(api, { revision: 1, config: { ...config, voices: [alternate] } }),
    /tts:write/,
  )
  assert.equal(prior === (await readFile(file, 'utf8')), true)
  assert.equal(requests.length, 3)
  const offline = await save(api, {
    revision: 1,
    syncFish: false,
    config: { ...config, voices: [alternate] },
  })
  assert.equal(requests.length, 3)
  assert.deepEqual(offline.speech.voices, [alternate])
})

test('Fish reference-mode connection checks only synthesis scope and never reads or sends a sample', async (t) => {
  const { api, requests } = await serviceFixture(t, () => Response.json(info(['tts:write'])))
  const cfg = { ...config, voices: ['参考音一'], fishInline: true, autoCast: true }
  const saved = await save(api, { config: cfg })
  assert.deepEqual(saved.fishConnection, { verified: true, narrator: null })
  assert.equal(saved.speech.requiresReference, true)
  assert.deepEqual(saved.speech.voices, cfg.voices)
  assert.equal(saved.usage.calls, 0)
  assert.equal(requests.length, 1)
  assert.equal(requests[0].path, '/apikey/self')
  assert.equal(requests[0].method, 'GET')
  assert.equal(requests[0].body, undefined)
})

test('Fish cannot save a narrator selected with a key which changed during the lookup', async (t) => {
  const { api, requests, source } = await serviceFixture(t, async (req) => {
    if (req.path === '/apikey/self') return Response.json(info(['*']))
    await replaceKey('different-mock-value')
    return Response.json({ items: [row(primary)] })
  })
  const replaceKey = (skey) =>
    writeFile(source, JSON.stringify({ skey_list: [{ name: 'fish', skey }] }))
  await replaceKey(key)
  const ticket = await api.link(source, { protocol: 'fish', revision: 0 })
  await assert.rejects(save(api, { ticket, key: undefined }), /密钥/)
  const state = await api.call({ op: 'state' })
  assert.equal(state.speech, null)
  assert.equal(state.revision, 0)
  assert.equal(requests.length, 2)
})

test('Fish picker permits an empty ID but keeps reference slots mandatory and promotes a voice without duplicates', async (t) => {
  const previous = globalThis.Option
  globalThis.Option = class {
    constructor(label, value) {
      Object.assign(this, { label, value })
    }
  }
  t.after(() => {
    if (previous === undefined) delete globalThis.Option
    else globalThis.Option = previous
  })
  const elements = new Map()
  const input = (id) => {
    if (!elements.has(id))
      elements.set(id, {
        value: '',
        checked: false,
        required: true,
        closest: () => input(id + '-label'),
        querySelectorAll: () => [],
        replaceChildren(...items) {
          this.children = items
        },
        dispatchEvent() {},
        addEventListener() {},
        scrollIntoView() {},
      })
    return elements.get(id)
  }
  const calls = []
  input('protocol').value = 'fish'
  const fields = { q: input, input, status() {} }
  const resetFinder = voiceFinder({
    ...fields,
    perform: (fn) => fn,
    revision: () => 0,
    ticket: () => null,
    call: async (op) => {
      calls.push(op)
      return { voices: [{ id: primary, name: '晨风' }] }
    },
  })
  const form = readingSettings({
    ...fields,
    resetFinder,
    presets: { mimo: { voices: ['示例'] }, fish: { models: [config.model] } },
  })
  form.use('fish', { model: config.model })
  assert.equal(input('voices').required, false)
  assert.equal(input('voices').value, '')
  input('fishMode').value = 'ref'
  input('fishMode').onchange()
  assert.equal(input('voices').required, true)
  assert.ok(input('voices').value)
  assert.equal(input('.service-catalogue').hidden, true)
  input('fishMode').value = 'id'
  input('fishMode').onchange()
  assert.equal(input('voices').required, false)
  assert.equal(input('.service-catalogue').hidden, false)
  assert.deepEqual(calls, [])
  await input('.service-query button').onclick()
  assert.deepEqual(calls, ['voices'])
  input('.service-matches select').value = primary
  const ids = [alternate, primary.toUpperCase()]
  input('voices').value = ids.join(', ')
  input('.service-add').onclick()
  assert.equal(input('voices').value, ids.join(', '))
  input('.service-first').onclick()
  assert.equal(input('voices').value, ids.reverse().join(', '))
  assert.equal(calls.length, 1)
})
