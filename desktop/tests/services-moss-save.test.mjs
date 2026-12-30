import assert from 'node:assert/strict'
import test from 'node:test'
import { readFile, writeFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { matchVoices } from '../ui/services-casting.mjs'

const config = {
  url: 'https://api.moss.cn/v1/audio/speech',
  protocol: 'moss',
  model: 'moss-tts-2.0-pro-preview',
  auth: 'Bearer',
  price: 0.2,
  voices: [],
}
const first = 'mock-directory-one'
const second = 'mock-directory-two'
const save = (api, options = {}) =>
  api.call({
    op: 'save',
    kind: 'speech',
    config,
    revision: 0,
    syncMoss: true,
    key: first,
    ...options,
  })
const state = (api) => api.call({ op: 'state' })
const refresh = (api, revision) => api.call({ op: 'mossRefresh', revision, confirmed: true })
const directory = (req, ids = ['shared']) => {
  const own = req.headers.Authorization === 'Bearer ' + first ? 'first' : 'second'
  const data = req.path.endsWith('/private')
    ? [
        { id: 'private-' + own, name: '角色' + own, status: 'ACTIVE' },
        { id: 'not-ready', status: 'PROCESSING' },
      ]
    : ids.map((id) => ({ id, name: id, status: 'ACTIVE' }))
  return Response.json({ data })
}

test('saving a MOSS service syncs the complete catalogue once, including a restart and offline casting', async (t) => {
  const { api, requests, open, file } = await serviceFixture(t, (req) => {
    if (req.path.endsWith('/private')) return directory(req)
    const next = req.query.has('after')
    const data = Array.from({ length: next ? 60 : 100 }, (_, i) => ({
      id: 'shared-' + (i + (next ? 100 : 0)),
      language: next && i === 2 ? 'zh-CN' : 'en-US',
      preview_audio_url: 'https://media.example.org/audio?sig=mock-signature',
    }))
    return Response.json({ data, has_more: !next, next_cursor: next ? null : 'mock+/=' })
  })
  const saved = await save(api)
  assert.equal(saved.speech.voices.length, 161)
  assert.equal(saved.speech.voices[0], 'shared-102')
  assert.equal(saved.speech.voices.at(-1), 'private-first')
  assert.equal(saved.mossCatalogue.privateCount, 1)
  assert.equal(saved.mossCatalogue.publicCount, 160)
  assert.equal(saved.mossCatalogue.voices[0].id, saved.speech.voices[0])
  assert.equal(saved.usage.calls, 0)
  assert.ok(
    requests.every(
      (req) =>
        req.method === 'GET' &&
        req.headers.Authorization === 'Bearer ' + first &&
        req.host === 'api.moss.cn' &&
        req.redirect === 'error' &&
        req.credentials === 'omit',
    ),
  )
  assert.deepEqual(
    requests.map((req) => [
      req.path.split('/').at(-1),
      req.query.get('limit'),
      req.query.get('after'),
    ]),
    [
      ['public', '100', null],
      ['public', '100', 'mock+/='],
      ['private', '150', null],
    ],
  )
  const reopened = open()
  const again = await state(reopened)
  assert.deepEqual(again.mossCatalogue, saved.mossCatalogue)
  assert.deepEqual(again.speech.voices, saved.speech.voices)
  assert.equal(again.routes[0].voices.length, 161)
  assert.equal(
    /mock-directory|mock-signature|mossOwner|mossLibraries|Bearer /.test(JSON.stringify(again)),
    false,
  )
  assert.equal(
    /mock-directory|mock-signature|media\.example\.org/.test(await readFile(file, 'utf8')),
    false,
  )
  const options = { revision: again.revision, protocol: 'moss' }
  const pool = await reopened.call({ ...options, op: 'mossPublic', cachedOnly: true })
  assert.equal(pool.length, 160)
  assert.equal(pool[0].id, 'shared-102')
  await reopened.call({
    ...options,
    op: 'mossEdit',
    ids: ['private-first'],
    hidden: true,
    confirmed: true,
  })
  const hidden = await state(reopened)
  assert.equal(hidden.mossCatalogue.privateCount, 0)
  assert.equal(hidden.speech.voices.length, 160)
  assert.equal(requests.length, 3)
})

test('switching back to MOSS reuses its sealed credential and resyncs both catalogues before activation', async (t) => {
  const { api, open, requests } = await serviceFixture(t, (req) => directory(req))
  const one = await save(api, { config: { ...config, voices: ['private-first'] } })
  const external = {
    protocol: 'openai',
    url: 'https://speech.example.invalid/v1/tts',
    voice: 's',
    voices: ['s'],
    format: 'wav',
    auth: 'Bearer',
    model: 'fixture',
    price: 1,
  }
  const two = await api.call({
    op: 'save',
    kind: 'speech',
    remember: true,
    revision: one.revision,
    config: external,
  })
  assert.equal(two.speech.hasKey, false)
  assert.equal(two.providers.length, 1)
  assert.equal(two.providers[0].value.protocol, 'moss')
  assert.deepEqual(two.providers[0].value.voices, ['private-first'])
  assert.equal(two.routes.length, 1)
  assert.equal(two.mossCatalogue, null)
  const restarted = open()
  const draft = { revision: two.revision, key: '', remember: true, config: two.providers[0].value }
  await assert.rejects(save(restarted, { ...draft, syncMoss: false }), /同步/)
  const back = await save(restarted, draft)
  assert.equal(back.speech.voices[0], 'private-first')
  assert.equal(back.mossCatalogue.publicCount, 1)
  assert.equal(back.mossCatalogue.privateCount, 1)
  assert.equal(requests.filter((r) => r.path.endsWith('/private')).length, 2)
})

test('MOSS refresh preserves an available preferred voice and rolls back a failed private page', async (t) => {
  let fail = false
  let ids = ['favored', 'other']
  const { api, requests, file, open } = await serviceFixture(t, (req) =>
    fail && req.path.endsWith('/private')
      ? new Response(null, { status: 502 })
      : directory(req, ids),
  )
  const old = await save(api)
  const disk = await readFile(file, 'utf8')
  ids = ['new', 'favored']
  fail = true
  await assert.rejects(refresh(api, old.revision))
  assert.equal((await readFile(file, 'utf8')) === disk, true)
  assert.deepEqual((await state(open())).mossCatalogue, old.mossCatalogue)
  fail = false
  const updated = await refresh(api, old.revision)
  assert.equal(updated.revision, old.revision + 1)
  assert.deepEqual(updated.speech.voices, ['favored', 'new', 'private-first'])
  ids = ['replacement']
  const next = await refresh(api, updated.revision)
  assert.deepEqual(next.speech.voices, ['replacement', 'private-first'])
  await assert.rejects(refresh(api, old.revision))
  assert.equal(requests.length, 8)
})

test('a rotated MOSS key cannot expose or play a prior private voice, even after restart', async (t) => {
  const { api, requests, source, open } = await serviceFixture(t, (req) => directory(req))
  const rotate = (skey) =>
    writeFile(source, JSON.stringify({ skey_list: [{ name: 'moss', skey }] }))
  await rotate(first)
  const ticket = await api.link(source, { protocol: 'moss', revision: 0 })
  const old = await save(api, { key: undefined, ticket })
  assert.equal(old.mossCatalogue.voices.at(-1).name, '角色first')
  await rotate(second)
  const reopened = open()
  const changed = await state(reopened)
  assert.equal(changed.mossCatalogue, null)
  assert.equal(JSON.stringify(changed).includes('private-first'), false)
  await assert.rejects(
    reopened.render({
      voice: '在线 · private-first',
      text: '晨风。',
      serviceRevision: old.revision,
    }),
    /账号|音色/,
  )
  assert.equal(requests.length, 2)
  const fresh = await refresh(reopened, old.revision)
  assert.equal(fresh.mossCatalogue.voices.at(-1).name, '角色second')
  assert.equal(JSON.stringify(fresh).includes('private-first'), false)
  assert.ok(requests.slice(2).every((req) => req.headers.Authorization === 'Bearer ' + second))
  assert.equal(requests.length, 4)
})

test('MOSS save rechecks a linked credential after download, before writing any candidate', async (t) => {
  const { api, requests, source } = await serviceFixture(t, async (req) => {
    if (req.path.endsWith('/private')) await rotate(second)
    return directory(req)
  })
  const rotate = (skey) =>
    writeFile(source, JSON.stringify({ skey_list: [{ name: 'moss', skey }] }))
  await rotate(first)
  const ticket = await api.link(source, { protocol: 'moss', revision: 0 })
  await assert.rejects(save(api, { key: undefined, ticket }), /账号|密钥/)
  const clean = await state(api)
  assert.equal(clean.revision, 0)
  assert.equal(clean.speech, null)
  assert.equal((await api.transaction()).mossLibraries, undefined)
  assert.equal(requests.length, 2)
})

test('MOSS validates before network access and never overwrites concurrent settings changes', async (t) => {
  const { api, requests, open } = await serviceFixture(t, async (req) => {
    if (req.path.endsWith('/private'))
      await api.call({ op: 'save', kind: 'budget', revision: 0, config: { limit: 3 } })
    return directory(req)
  })
  await assert.rejects(save(api, { revision: 1 }))
  await assert.rejects(save(api, { config: { ...config, url: 'https://other.example.org' } }))
  await assert.rejects(save(api, { config: { ...config, model: 'unsupported' } }))
  await assert.rejects(save(api, { key: '' }))
  assert.equal(requests.length, 0)
  await assert.rejects(save(api), /设置|更改/)
  const kept = await state(open())
  assert.equal(kept.revision, 1)
  assert.equal(kept.limit, 3)
  assert.equal(kept.speech, null)
  assert.equal(kept.mossCatalogue, null)
  assert.equal(requests.length, 2)
})

test('private voice edits update profiles for the same account and clear detaches only the active route', async (t) => {
  const { api, requests, open } = await serviceFixture(t, (req) => directory(req))
  const loaded = await save(api)
  const saved = await api.call({
    op: 'profileSave',
    kind: 'speech',
    name: '主讲',
    confirmed: true,
    revision: loaded.revision,
  })
  await api.call({
    op: 'mossEdit',
    protocol: 'moss',
    ids: ['private-first'],
    hidden: true,
    confirmed: true,
    revision: saved.revision,
  })
  const hidden = await state(open())
  assert.equal(hidden.routes.length, 2)
  for (const r of hidden.routes) assert.deepEqual(r.voices, ['在线 · shared'])
  const cleared = await save(api, {
    key: undefined,
    clear: true,
    syncMoss: false,
    revision: hidden.revision,
  })
  assert.equal(cleared.speech.hasKey, false)
  assert.equal(cleared.speech.disabled, true)
  assert.deepEqual(cleared.speech.voices, [])
  assert.equal(cleared.mossCatalogue, null)
  assert.equal(requests.length, 2)
  assert.equal((await state(open())).routes.length, 1)
})

test('older one-voice configuration upgrades without changing its preferred voice or using speech', async (t) => {
  const { api, open, requests } = await serviceFixture(t, (req) => directory(req))
  const old = await save(api, {
    syncMoss: undefined,
    config: { ...config, voices: ['private-first'] },
  })
  assert.equal(requests.length, 0)
  const fresh = await refresh(open(), old.revision)
  assert.deepEqual(fresh.speech.voices, ['private-first', 'shared'])
  assert.equal(fresh.usage.calls, 0)
  assert.equal(requests.length, 2)
  assert.ok(requests.every((req) => req.method === 'GET'))
})

test('synced MOSS defaults to local public matching, respects narrator and explicit opt-out', async (t) => {
  const { api, requests } = await serviceFixture(t, (req) => directory(req, ['default', 'new']))
  const synced = await save(api)
  assert.equal(synced.voicePolicy.mode, 'public')
  const saved = []
  const run = () =>
    matchVoices(
      {
        call: (op, p) => api.call({ op, ...p }),
        refresh: () => state(api),
        ask: async (title) => {
          assert.match(title, /保存公用音色绑定/)
          return true
        },
        defaultVoice: () => '在线 · default',
      },
      {
        data: {
          book: { id: 1 },
          chapter: 1,
          cues: [
            { id: 1, role: '旁白', text: '夜深了。' },
            { id: 2, role: '主角', text: '晚安。' },
          ],
        },
        task: { batchId: 'test-auto' },
        resolve: (_, role) => ({ role }),
        bind: async (_, role, row) => saved.push([role, row.voice]),
        checkpoint: async () => {},
        stopped: () => false,
      },
    )
  assert.equal(await run(), true)
  assert.deepEqual(saved, [['主角', '在线 · new']])
  assert.equal(requests.length, 2)
  await api.call({
    op: 'voicePolicy',
    revision: (await state(api)).revision,
    config: { ...synced.voicePolicy, mode: 'off' },
  })
  assert.equal(await run(), true)
  assert.equal(saved.length, 1)
  assert.equal(requests.length, 2)
})
