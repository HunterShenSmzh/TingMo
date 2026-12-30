import assert from 'node:assert/strict'
import test from 'node:test'
import { readFile } from 'node:fs/promises'
import { MossStudio, mossIdentity } from '../shell/services-moss.cjs'
import { serviceFixture } from './services-fixture.mjs'

const first = 'Bearer mock-catalogue-one'
const second = 'Bearer mock-catalogue-two'
const owner = mossIdentity(first)
const bytes = (page) => Buffer.from(JSON.stringify(page))
const page = (data) => bytes({ data, has_more: false })
const personal = (url) => new URL(url).pathname.endsWith('/private')
const prepare = (studio, request, options = {}) =>
  studio.prepareCatalogue({
    authorization: first,
    confirmed: true,
    revision: 0,
    request,
    ...options,
  })
const list = (id) => (url) => page(personal(url) ? [{ id: 'private', status: 'ACTIVE' }] : [{ id }])
const offline = () => assert.fail('unexpected request')

test('all-language MOSS sync pages both directories, keeps local edits and casts from disk after restart', async (t) => {
  const { api, open, file } = await serviceFixture(t, offline)
  const { moss } = api
  const visited = []
  const token = '+a/ ='.repeat(120)
  const link = 'https://assets.example.org/sample?sig=mock-signature'
  const snapshot = await prepare(moss, (url) => {
    const { origin, pathname, searchParams } = new URL(url)
    assert.equal(origin, 'https://api.moss.cn')
    assert.equal(searchParams.get('limit'), personal(url) ? '150' : '100')
    assert.equal(searchParams.get('language'), null)
    const next = searchParams.has('after')
    if (next) assert.equal(searchParams.get('after'), token)
    visited.push([pathname.split('/').at(-1), next])
    if (!next) {
      const data = Array.from({ length: personal(url) ? 150 : 100 }, (_, i) =>
        personal(url)
          ? { id: 'waiting-' + i, status: 'PENDING' }
          : { id: 'public-' + i, language: 'en-US' },
      )
      return bytes({ data, has_more: true, next_cursor: token })
    }
    if (personal(url))
      return page([
        { id: 'private', name: '新名字', status: 'ACTIVE', preview_audio_url: link },
        { id: 'hidden', status: 'ACTIVE' },
        { id: 'import', characteristics: { status: 'active' } },
        { id: 'waiting-0', status: 'PROCESSING' },
      ])
    return page([
      ...Array.from({ length: 50 }, (_, i) => ({ id: 'public-' + (i + 100), language: 'en-US' })),
      { id: 'public-1', status: 'FAILED' },
      { id: 'hidden' },
      { id: 'private' },
      { id: 'gone' },
      { id: 'skip', visibility: 'private' },
      { id: 'skip-too', personal: true },
      { id: 'unknown', name: first.slice(7), tags: [first, link] },
      {
        id: 'null',
        voice_id: 'chinese',
        characteristics: { name: '中文', language: 'zh-CN', gender: 'male', tone: '温暖' },
        voice_tags: [{ label_zh: '温暖' }, { label_zh: '沙哑' }],
        preview_audio_url: link,
      },
    ])
  })
  assert.deepEqual(visited, [
    ['public', false],
    ['public', true],
    ['private', false],
    ['private', true],
  ])
  assert.equal(moss.cachedCatalogue(await api.transaction(), first), null)
  const prior = {
    pending: [{ id: 'task', name: '确认中' }],
    assigned: { role: 'private' },
    batches: { role: 'created' },
    sourceRoles: { role: { id: 'retained' } },
    voices: [
      { id: 'private', label: '旧别名', localClip: 'retained' },
      { id: 'hidden', hidden: true },
      { id: 'gone', label: '云端下架', status: 'ACTIVE' },
    ],
  }
  const other = { ...prior, voices: [{ id: 'private', label: '其他账号', status: 'ACTIVE' }] }
  let view
  const committed = await api.transaction((d) => {
    d.mossLibraries = { [owner]: prior, [mossIdentity(second)]: other }
    d.importedMossLabels = [
      { id: 'import', label: '导入别名' },
      { id: 'later', label: '待核对' },
    ]
    view = moss.commitCatalogue(d, snapshot, first)
    d.revision++
  })
  assert.equal(view.publicCount, 151)
  assert.equal(view.privateCount, 2)
  assert.equal(view.availableCount, 153)
  assert.deepEqual(view.voices[0], { id: 'chinese', name: '中文', personal: false })
  assert.deepEqual(view.voices.at(-2), { id: 'private', name: '旧别名', personal: true })
  assert.deepEqual(view.voices.at(-1), { id: 'import', name: '导入别名', personal: true })
  const account = committed.mossLibraries[owner]
  for (const field of ['pending', 'assigned', 'batches', 'sourceRoles'])
    assert.deepEqual(account[field], prior[field])
  assert.equal(account.voices.find((v) => v.id === 'private').localClip, 'retained')
  assert.equal(account.voices.find((v) => v.id === 'gone').status, 'UNAVAILABLE')
  assert.deepEqual(committed.mossLibraries[mossIdentity(second)], other)
  assert.deepEqual(
    committed.importedMossLabels.map((v) => v.id),
    ['later'],
  )
  const disk = await readFile(file, 'utf8')
  assert.equal(/mock-catalogue|mock-signature|example\.org|Bearer /.test(disk), false)
  const reopened = open()
  const data = await reopened.transaction()
  const studio = reopened.moss
  assert.equal(studio.hasCatalogue(data, first), true)
  assert.equal(studio.hasCatalogue(data, second), false)
  assert.equal(studio.cachedCatalogue(data, second), null)
  assert.deepEqual(studio.cachedCatalogue(data, first), view)
  const ctx = { authorization: first, data, request: offline, change: (fn) => fn(data) }
  const { cachedPublic, session } = await studio.run({ op: 'mossRoles', roles: ['甲'] }, ctx)
  assert.equal(cachedPublic, view.publicCount)
  const voices = await studio.run(
    { op: 'mossPublic', matchSession: session, cachedOnly: true },
    ctx,
  )
  assert.equal(voices.length, 151)
  assert.equal(voices[0].id, 'chinese')
  assert.equal(voices[0].gender, 'male')
  assert.equal(voices[0].tags, '温暖 沙哑')
  assert.equal(voices[0].zh, true)
  assert.ok(!voices.some((v) => ['hidden', 'gone', 'private', 'public-1'].includes(v.id)))
  data.speech = { voices: voices.map((v) => v.id) }
  const admit = (id) =>
    studio.run(
      {
        op: 'mossAdmit',
        confirmed: true,
        matchSession: session,
        assignments: [{ roleKey: '甲', id }],
      },
      ctx,
    )
  await assert.rejects(admit('hidden'), /不可用/)
  await admit('chinese')
  await studio.run({ op: 'mossEdit', ids: ['private'], hidden: true, confirmed: true }, ctx)
  assert.equal(studio.cachedCatalogue(data, first).privateCount, 1)
  await studio.run({ op: 'mossEdit', ids: ['hidden'], hidden: false }, ctx)
  await studio.run({ op: 'mossEdit', ids: ['hidden'], name: '重命名' }, ctx)
  assert.equal(
    studio.cachedCatalogue(data, first).voices.find((v) => v.id === 'hidden').name,
    '重命名',
  )
  await studio.run({ op: 'mossSync' }, { ...ctx, request: () => page([]) })
  assert.equal(studio.cachedCatalogue(data, first).privateCount, 0)
  assert.equal(studio.cachedCatalogue(data, first).publicCount, 151)
})

test('MOSS sync needs explicit consent, matching account, live draft and a single-use handle', async () => {
  const studio = new MossStudio()
  const draft = { revision: 0 }
  await assert.rejects(prepare(studio, offline, { confirmed: false }), /确认/)
  await assert.rejects(prepare(studio, offline, { authorization: 'bad' }), /账号/)
  const snapshot = await prepare(studio, list('public'))
  const commit = (data, handle, auth) => studio.commitCatalogue(data, handle, auth)
  assert.throws(() => commit(draft, snapshot, second), /账号/)
  assert.throws(() => commit({ revision: 1 }, snapshot, first), /账号/)
  assert.throws(() => commit(draft, { ...snapshot }, first), /账号/)
  assert.deepEqual(draft, { revision: 0 })
  const view = commit(draft, snapshot, first)
  assert.throws(() => commit(draft, snapshot, first), /账号/)
  const stale = { data: draft, authorization: second, request: offline }
  await assert.rejects(
    studio.run({ op: 'mossPublic', cachedOnly: true, confirmed: true }, stale),
    /目录/,
  )
  await assert.rejects(studio.run({ op: 'mossPublic' }, stale), /确认/)
  const another = await prepare(studio, list('second'), { authorization: second })
  commit(draft, another, second)
  assert.deepEqual(studio.cachedCatalogue(draft, first), view)
  assert.equal(studio.cachedCatalogue(draft, second).voices[0].id, 'second')
  const ctx = { authorization: first, data: draft, request: offline, change: (fn) => fn(draft) }
  await studio.run({ op: 'mossPublic', cachedOnly: true }, ctx)
  commit(draft, await prepare(studio, list('replacement')), first)
  await assert.rejects(
    studio.run(
      {
        op: 'mossAdmit',
        confirmed: true,
        assignments: [{ roleKey: '甲', id: 'public' }],
      },
      ctx,
    ),
    /不可用/,
  )
})

test('incomplete MOSS pages, cursor loops and ambiguous empty catalogues cannot replace a working cache', async () => {
  const studio = new MossStudio()
  const data = { revision: 0 }
  studio.commitCatalogue(data, await prepare(studio, list('working')), first)
  const before = structuredClone(data)
  for (const failInPrivate of [false, true]) {
    for (const invalid of [
      { data: [], has_more: true, next_cursor: 'loop' },
      { data: [], has_more: true },
      { data: [], has_more: 'false' },
      { data: [], next_cursor: 'orphan' },
      { data: [null] },
      { data: Array.from({ length: 151 }, () => ({ id: 'invalid' })) },
    ]) {
      const mock = (url) => (personal(url) === failInPrivate ? bytes(invalid) : list('new')(url))
      await assert.rejects(prepare(studio, mock), /分页|格式/)
    }
  }
  await assert.rejects(
    prepare(studio, () => page([])),
    /公用音色/,
  )
  const duplicate = await prepare(studio, list('private'))
  assert.throws(() => studio.commitCatalogue(data, duplicate, first), /公用音色/)
  assert.deepEqual(data, before)
})

test('all-language sync handles high page counts, enforces directory bounds and never truncates active voices', async () => {
  const studio = new MossStudio()
  const draft = { revision: 0 }
  const many = (shared, own) => (url) => {
    const q = new URL(url).searchParams
    const size = personal(url) ? 150 : 100
    assert.equal(Number(q.get('limit')), size)
    const count = personal(url) ? own : shared
    const offset = Number(q.get('after') || 0)
    const data = Array.from({ length: Math.min(size, count - offset) }, (_, i) => ({
      id: (personal(url) ? 'private-' : 'public-') + (i + offset),
      status: 'ACTIVE',
    }))
    const more = count > offset + size
    return bytes({ data, has_more: more, next_cursor: more ? String(offset + size) : null })
  }
  const atLimit = await prepare(studio, many(9000, 9000))
  const view = studio.commitCatalogue(draft, atLimit, first)
  assert.equal(view.availableCount, 18000)
  assert.equal(view.voices.at(-1).id, 'private-8999')
  const overLimit = await prepare(studio, many(9001, 9000))
  assert.throws(() => studio.commitCatalogue(draft, overLimit, first), /18000/)
  assert.equal(studio.cachedCatalogue(draft, first).availableCount, 18000)
  for (const isPrivate of [false, true]) {
    let pages = 0
    await assert.rejects(
      prepare(studio, (url) => {
        if (isPrivate !== personal(url)) return page([{ id: 'shared' }])
        return bytes({ data: [], has_more: true, next_cursor: String(++pages) })
      }),
      /分页/,
    )
    assert.equal(pages, isPrivate ? 61 : 91)
  }
})
