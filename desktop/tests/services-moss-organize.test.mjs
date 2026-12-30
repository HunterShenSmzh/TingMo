import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { readVoiceList, voiceIndex, keptVoices } from '../ui/services-moss.mjs'

const voices = ['new-voice', 'east', 'north'].map((id) => ({ id, name: id, status: 'ACTIVE' }))
const ids = new Set(voices.map((v) => v.id))
const account = { key: 'example-voice-own', protocol: 'moss', revision: 0 }
const another = 'example-voice-other'

test('private voice imports match complete IDs only, preserve UTF-8 and reject truncated or ambiguous lists', () => {
  const names = readVoiceList('\ufeff {" 轻风 ":"east", "旁白":" north "}', ids)
  assert.deepEqual(
    [...names],
    [
      ['east', '轻风'],
      ['north', '旁白'],
    ],
  )
  const selected = new Set(['east', 'new-voice'])
  assert.deepEqual(keptVoices(voices, selected, names), [
    { id: 'new-voice' },
    { id: 'east', name: '轻风' },
  ])
  for (const bad of [
    'null',
    '{}',
    '[]',
    '[{"旁白":"east"}]',
    '{"旁白":42}',
    '{"旁白":null}',
    '{"旁白":"eas"}',
    '{"旁白":"EAST"}',
    '{"甲":"east","乙":"east"}',
    '{"甲":"east","甲":"north"}',
    '{"甲":"east"," 甲 ":"north"}',
    '{"甲":"east","\\u7532":"north"}',
    '{" ":"east"}',
    '{"甲\\u0000乙":"east"}',
    '{"a":"missing"}',
    '{"a":',
    JSON.stringify({ ['甲'.repeat(51)]: 'east' }),
    JSON.stringify({ ['甲'.repeat(90000)]: 'north' }),
  ])
    assert.throws(() => readVoiceList(bad, ids))
})

test('voice index correlates local bindings, series profiles, route alternatives and legacy IDs without matching other accounts', () => {
  const books = [
    { id: 6, title: '水声', series: '远行' },
    { id: 7, title: '林间', series: '远行' },
  ]
  const casting = {
    bindings: [
      { book: 6, role: '阿岚', voice: '在线 · east', routeScope: 'other' },
      { book: 6, role: '行者', voice: '在线 · east', routeScope: 'A', profileId: 'P' },
      {
        book: 7,
        role: '清晨',
        voice: '在线 · east',
        routeScope: 'X',
        voiceRoutes: [{ voice: '在线 · north', routeScope: 'A' }],
      },
      { book: 7, role: '旧角色', voice: '在线 · north' },
      { book: 7, role: '别的书', voice: '在线 · east-2' },
    ],
    profiles: [
      {
        series: '远行',
        role: '旁白',
        aliases: ['讲述人'],
        voice: '在线 · east',
        profileId: 'P',
        routeScope: 'B',
      },
    ],
  }
  const scopes = [
    { id: '', scope: 'A' },
    { id: 'P', scope: 'B' },
  ]
  const index = voiceIndex(books, casting, scopes, voices)
  assert.deepEqual([...index.get('east').roles], ['旁白', '讲述人'])
  assert.deepEqual([...index.get('east').books], ['水声', '远行', '林间'])
  assert.deepEqual([...index.get('north').roles], ['清晨', '旧角色'])
  assert.equal(index.size, 2)
  assert.equal(voiceIndex(books, casting, [], voices).size, 0)
})

async function setup(t) {
  let roster = voices
  const fixture = await serviceFixture(t, () => Response.json({ data: roster }))
  const call = (op, p = {}, api = fixture.api) => api.call({ ...account, ...p, op })
  const start = () => call('mossOrganizeStart')
  const organize = (organization, keep, extra = {}) =>
    call('mossOrganize', { organization, keep, confirmed: true, ...extra })
  return {
    ...fixture,
    call,
    start,
    organize,
    add: () => {
      roster = [...voices, { id: 'future', status: 'ACTIVE' }]
    },
  }
}

test('batch keep restores selected hidden entries, only labels selected IDs and never edits the cloud or another account', async (t) => {
  const { call, start, organize, requests, file, open, add } = await setup(t)
  await call('mossSync')
  const other = await call('mossSync', { key: another })
  await call('mossEdit', { ids: ['east'], hidden: true, confirmed: true })
  await call('mossEdit', { ids: ['north'], name: '初始名称' })
  const before = await call('mossList')
  const cancelled = await start()
  await assert.rejects(
    organize(cancelled.organization, [{ id: 'east' }], { confirmed: false }),
    /确认/,
  )
  assert.deepEqual(await call('mossList'), before)
  const current = await start()
  const keep = [{ id: 'east', name: '晨曦' }, { id: 'new-voice' }]
  await assert.rejects(organize(current.organization, keep, { key: another }), /账号/)
  const result = await organize(current.organization, keep)
  assert.equal(result.voices.find((v) => v.id === 'east').name, '晨曦')
  assert.equal(result.voices.find((v) => v.id === 'east').hidden, false)
  assert.equal(result.voices.find((v) => v.id === 'north').name, '初始名称')
  assert.equal(result.voices.find((v) => v.id === 'north').hidden, true)
  assert.deepEqual(await call('mossList', {}, open()), result)
  assert.deepEqual(await call('mossList', { key: another }), other)
  await assert.rejects(organize(current.organization, keep), /变化/)
  assert.equal(requests.length, 2)
  assert(!(await readFile(file, 'utf8')).includes(current.organization))
  add()
  const synced = await call('mossSync')
  assert.equal(synced.voices.find((v) => v.id === 'future').hidden, false)
  assert.equal(synced.voices.find((v) => v.id === 'north').hidden, true)
  assert.equal(synced.voices.find((v) => v.id === 'east').name, '晨曦')
  assert(requests.every((r) => r.method === 'GET' && !r.body && !r.query.has('keyword')))
})

test('stale catalogues and malformed keep lists make no partial changes', async (t) => {
  const { call, start, organize, requests, add } = await setup(t)
  const initial = await call('mossSync')
  for (const keep of [
    [],
    [{ id: 'east', name: account.key }],
    [{ id: 'east', name: '先改名' }, { id: 'unknown' }],
    [{ id: 'east' }, { id: 'east' }],
    [{ id: 'east', name: 'a'.repeat(51) }],
    [{ id: 'east', name: 'https://example.invalid' }],
  ]) {
    const { organization } = await start()
    await assert.rejects(organize(organization, keep))
    assert.deepEqual(await call('mossList'), initial)
  }
  const renamed = await start()
  await call('mossEdit', { ids: ['east'], name: '并发更新' })
  await assert.rejects(organize(renamed.organization, [{ id: 'north' }]), /变动/)
  const expanded = await start()
  add()
  const latest = await call('mossSync')
  await assert.rejects(organize(expanded.organization, [{ id: 'north' }]), /变动/)
  assert.deepEqual(await call('mossList'), latest)
  assert.equal(requests.length, 2)
})

test('studio context exposes only current route scopes, never keys or unverified accounts', async (t) => {
  const { api, requests } = await setup(t)
  const config = {
    protocol: 'moss',
    auth: 'Bearer',
    price: 0,
    model: 'moss-tts-2.0-pro-preview',
    url: 'https://api.moss.cn/v1/audio/speech',
    voices: ['east'],
  }
  await api.call({ op: 'save', kind: 'speech', revision: 0, config, key: account.key })
  const state = await api.call({
    op: 'profileSave',
    kind: 'speech',
    revision: 1,
    name: '副本',
    confirmed: true,
  })
  const query = { op: 'mossList', revision: state.revision, protocol: 'moss', context: true }
  const view = await api.call(query)
  assert(view.searchRoutes.some(({ scope }) => scope === state.routes[0].scope))
  assert(view.searchRoutes.some(({ scope }) => scope === state.routes[1].scope))
  assert(!JSON.stringify(view).includes(account.key))
  assert.deepEqual((await api.call({ ...query, key: another })).searchRoutes, [])
  assert.equal(requests.length, 0)
})
