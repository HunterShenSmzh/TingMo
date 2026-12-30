import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { serviceFixture } from './services-fixture.mjs'
import { Recordings } from '../shell/recordings.cjs'
import { runGroup } from '../shell/recording-group.cjs'
import { pcm16 } from '../shell/services-audio.cjs'

const profile = {
  protocol: 'moss',
  model: 'moss-tts-2.0-pro-preview',
  merge: true,
  price: 1,
  auth: 'Bearer',
  url: 'https://api.moss.cn/v1/audio/speech',
  voices: ['local', 'public'],
}
const own = 'mock-private-account'
const role = '从未对外发送的角色'
const text = '自写本地预览短句。'
const hash = (v) => createHash('sha256').update(v).digest('hex')
const scope = (id) => ({ book: 1, chapter: 2, id })
const script = (id) => ({ id, role, mood: '自然', speech: '', pause: 0.3 })
const speech = (state, id = 1) => ({
  ...scope(id),
  cueId: id,
  role,
  text,
  voice: '在线 · local',
  serviceRevision: state.revision,
  routeScope: state.routes[0].scope,
  rate: 0,
  pauseMs: 300,
})
const request = { op: 'mossSample', protocol: 'moss', voice: 'local', revision: 1 }

function audio(seconds) {
  const samples = Math.round(24000 * seconds)
  const raw = Buffer.alloc(samples * 2)
  for (let i = 0; i < samples; i++)
    if (Math.abs(i - samples / 2) > 2400) raw.writeInt16LE(i % 2 ? 1000 : -1000, i * 2)
  return raw
}
function sse(seconds) {
  const events = [
    { type: 'speech.created', sample_rate: 24000, bit_depth: 16, channels: 1, format: 'pcm' },
    { type: 'speech.audio.delta', audio: audio(seconds).toString('base64') },
    { type: 'speech.audio.done', usage: { input_characters: 12 } },
  ]
  return new Response(events.map((e) => 'data: ' + JSON.stringify(e) + '\n').join(''))
}

function memoryRecordings(api) {
  const map = new Map(),
    clips = new Map()
  const commit = (p) => {
    const row = { current: p.version, previous: null, script: script(p.id) }
    map.set(p.id, row)
    return row
  }
  const library = async (op, p) => {
    if (op === 'recording') return map.get(p.id) || { current: null, script: script(p.id) }
    if (op === 'setRecording') return commit(p)
    if (op === 'setRecordingGroup') return { items: p.items.map(commit) }
    throw new Error('unexpected library operation')
  }
  const recordings = new Recordings('unused', library, api)
  recordings.store = async (bytes) => {
    const key = hash(bytes)
    clips.set(key, bytes)
    return key
  }
  recordings.read = async (key) => {
    if (!clips.has(key)) throw new Error('recording unavailable')
    return clips.get(key)
  }
  api.moss.local = recordings
  return { recordings, map, clips }
}
async function setup(t) {
  const options = { seconds: 4, validLink: false, offline: false }
  const fixture = await serviceFixture(t, (req) => {
    if (req.method === 'POST') return sse(options.seconds)
    if (options.offline) throw Error('offline')
    if (req.path === '/sample')
      return options.validLink
        ? new Response(pcm16(audio(2), 24000))
        : new Response(null, { status: 403 })
    return Response.json({
      data: [
        {
          id: 'local',
          status: 'ACTIVE',
          name: '本机声',
          ...(req.query.has('keyword')
            ? {}
            : { preview_audio_url: 'https://media.example.org/sample' }),
        },
      ],
    })
  })
  const { api } = fixture
  const state = await api.call({
    op: 'save',
    kind: 'speech',
    key: own,
    revision: 0,
    config: profile,
  })
  await api.call({ ...request, op: 'mossSync' })
  const local = memoryRecordings(api)
  const play = (id = 1, changes = {}, extra = {}) =>
    local.recordings.run(
      {
        ...scope(id),
        speech: { ...speech(state, id), ...changes },
        ...extra,
      },
      'play',
    )
  return { ...fixture, ...local, play, options, state }
}

test('a failed sample URL falls back to a verified local cue before any catalogue request, including offline after restart', async (t) => {
  const { api, requests, file, play, open, recordings, options } = await setup(t)
  const take = await play()
  assert.equal(requests.length, 2)
  const result = await api.call({ ...request, localRole: role })
  assert(result?.local)
  assert(take.bytes.equals(result.bytes))
  assert.equal(requests.length, 3)
  assert.equal(requests.at(-1).path, '/sample')
  assert.deepEqual(requests.at(-1).headers, {})
  options.validLink = true
  const remote = await api.call(request)
  assert(!remote.local && remote.bytes.length < take.bytes.length)
  const reloaded = open()
  reloaded.moss.local = recordings
  options.offline = true
  assert((await reloaded.call(request)).local)
  assert.equal(requests.length, 4)
  assert.equal((await reloaded.call({ op: 'usage' })).totals.calls, 1)
  const disk = await readFile(file, 'utf8')
  assert(![own, role, text].some((s) => disk.includes(s)))
  for (const value of [
    await reloaded.portableLabels(),
    await reloaded.call({ ...request, op: 'mossList' }),
  ])
    assert(!JSON.stringify(value).includes(take.current))
  assert(requests.every((r) => !r.query.toString().includes(role)))
})

test('private previews reject other accounts, changed roles, stale edits, wrong route and changed audio IDs', async (t) => {
  const { api, play, map, requests } = await setup(t)
  const take = await play()
  const row = map.get(1)
  const check = async (changes = {}) => assert(!(await api.call({ ...request, ...changes }))?.local)
  await check({ localRole: '无关角色' })
  row.script.role = '新角色'
  await check()
  row.script.role = role
  row.pending = true
  await check()
  row.pending = false
  row.current = '0'.repeat(64)
  await check()
  row.current = take.current
  assert((await api.call(request)).local)
  const other = await api.call({
    op: 'save',
    kind: 'speech',
    config: profile,
    key: 'mock-account-b',
    revision: 1,
  })
  await api.call({ ...request, op: 'mossSync', revision: other.revision })
  await check({ revision: other.revision })
  const aliases = Object.values(api.data.mossLibraries)
  aliases[1].voices[0].clips = structuredClone(aliases[0].voices[0].clips)
  await check({ revision: other.revision })
  const different = await api.call({
    op: 'save',
    kind: 'speech',
    revision: other.revision,
    key: own,
    config: { ...profile, model: 'moss-tts-2.0-pro-preview-2026-12-15' },
  })
  await check({ revision: different.revision })
  assert.equal(requests.filter((r) => r.method === 'POST').length, 1)
})

test('previews and unsaved renders, direct or solo takes, short or long cues never become private samples', async (t) => {
  const { api, play, state, options, requests } = await setup(t)
  await api.render(speech(state))
  await api.render(speech(state), false, true)
  await play(2, { direct: true })
  await play(3, { solo: true })
  await play(4, { role: '别名' })
  options.seconds = 0.3
  await play(5)
  options.seconds = 15.1
  await play(6)
  const before = requests.length
  assert(!(await api.call(request))?.local)
  assert(requests.slice(before).every((r) => r.method === 'GET'))
  assert.equal(requests.at(-1).query.get('keyword'), 'local')
})

test('a committed group can supply a local sample and failed optional metadata writes cannot invalidate a take', async (t) => {
  const { api, recordings, state, options, play, requests } = await setup(t)
  options.seconds = 6
  const items = [1, 2].map((id) => ({
    id,
    expectedScript: script(id),
    speech: { ...speech(state, id), batchId: 'group' },
  }))
  const result = await runGroup(recordings, { book: 1, chapter: 2, items })
  assert.equal(result.items.length, 2)
  assert((await api.call(request)).local)
  api.moss.previews.remember = async () => {
    throw Error('optional metadata unavailable')
  }
  const third = await play(3)
  assert(third.current)
  assert.equal(requests.filter((r) => r.method === 'POST').length, 2)
})
test('the local-only fallback ranks by distance from four seconds and skips missing versions, including encoded takes', async (t) => {
  const { api, options, play, recordings, clips, requests } = await setup(t)
  const local = { ...request, op: 'mossLocalSample' }
  options.seconds = 7
  const long = await play(1)
  options.seconds = 3.75
  recordings.compress = async (bytes) => {
    const version = hash('encoded-test-version')
    clips.set(version, bytes)
    return { version, bytes }
  }
  const short = await play(2, {}, { mp3: true })
  options.seconds = 0.8
  await play(3)
  const before = requests.length
  assert((await api.call(local)).bytes.equals(short.bytes))
  clips.delete(short.current)
  assert((await api.call(local)).bytes.equals(long.bytes))
  assert.equal(requests.length, before)
})
