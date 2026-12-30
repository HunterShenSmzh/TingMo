import { test } from 'node:test'
import assert from 'node:assert/strict'
import { EventEmitter, once } from 'node:events'
import { setTimeout as wait } from 'node:timers/promises'
import { Readable } from 'node:stream'
import { mkdir, mkdtemp, readFile, writeFile, readdir, stat, unlink, rmdir } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { crc32, deflateRawSync } from 'node:zlib'
import { createSoundPacks, readPackTrack } from '../shell/sound-packs.cjs'
import { packs, pins, catalog, sha256 } from '../shell/sound-pack-catalog.cjs'

// Tiny byte markers stand in for MP3 files. No real audio, network or profile.
function zip(rows, deflate = false) {
  const files = [],
    central = []
  let offset = 0
  for (const [name, value] of rows) {
    const path = Buffer.from(name)
    const data = Buffer.from(value)
    const compressed = deflate ? deflateRawSync(data) : data
    const head = Buffer.alloc(30)
    head.writeUInt32LE(0x04034b50)
    head.writeUInt16LE(20, 4)
    head.writeUInt16LE(deflate ? 8 : 0, 8)
    head.writeUInt32LE(crc32(data), 14)
    head.writeUInt32LE(compressed.length, 18)
    head.writeUInt32LE(data.length, 22)
    head.writeUInt16LE(path.length, 26)
    const index = Buffer.alloc(46)
    index.writeUInt32LE(0x02014b50)
    head.copy(index, 6, 4, 30)
    index.writeUInt32LE(0x81a40000, 38)
    index.writeUInt32LE(offset, 42)
    files.push(head, path, compressed)
    central.push(index, path)
    offset += head.length + path.length + compressed.length
  }
  const end = Buffer.alloc(22)
  end.writeUInt32LE(0x06054b50)
  end.writeUInt16LE(rows.length, 8)
  end.writeUInt16LE(rows.length, 10)
  end.writeUInt32LE(Buffer.concat(central).length, 12)
  end.writeUInt32LE(offset, 16)
  return Buffer.concat([...files, ...central, end])
}

function group(id, n) {
  const key = { ambience: 'rain', music: 'bg_demo', effects: 'md_demo' }[id]
  const bytes = Buffer.from(id + n)
  const label = {
    ambience: '',
    music: '\t长曲\t静静的海面、晴朗\t125\t清晨',
    effects: '\tshot\t木门\t敲了敲门|敲门\t动作\t1230\t实木门\t木门',
  }[id]
  const table = key + '\t' + sha256(bytes) + label + '\n'
  const rows = [
    [id + '.tsv', table],
    [key + '.mp3', bytes],
    ['CREDITS.md', 'test'],
  ]
  return { key, bytes, table, rows, file: zip(rows, true) }
}
const ambience = group('ambience', 2),
  music = group('music', 2),
  effects = group('effects', 2)
const first = group('ambience', 1),
  oldFx = group('effects', 1)
function bundle(legacy = false, fx = legacy ? oldFx.file : effects.file, notice = 'test') {
  const files = [legacy ? first.file : ambience.file, music.file, fx]
  const list = packs.map(({ id, version }, i) => [
    'TingMo-' + id + '-v' + (version - Number(legacy)) + '.zip',
    files[i],
  ])
  if (!legacy) list.push(['AUDIO-LICENSE.md', notice])
  return zip(list)
}
const v2 = bundle(),
  early = bundle(false, effects.file, 'early'),
  v1 = bundle(true)
const fixturePins = {
  bundles: [v2, early, v1].map(sha256),
  music: [sha256(music.table)],
  effects: [effects, oldFx].map((row) => sha256(row.table)),
  ambience: [ambience, first].map((row) => sha256(row.table)),
  original: { rain: sha256('original rain'), calm: sha256('original calm') },
}

// Some Windows volumes briefly show delete-pending files as NAME.tmp.
async function settledFiles(path) {
  for (let attempt = 0; ; attempt++) {
    const names = (await readdir(path)).sort()
    if (attempt === 12 || !names.some((name) => name.endsWith('.tmp'))) return names
    await wait(20)
  }
}

async function fixture(t) {
  const build = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(build, { recursive: true })
  const directory = await mkdtemp(join(build, 'sounds-'))
  const root = join(directory, 'sound-packs')
  const source = join(directory, 'picker.zip')
  const choice = { canceled: false, filePaths: [source] }
  const open = (options) =>
    createSoundPacks({
      directory,
      allowed: fixturePins,
      window: () => null,
      dialog: { showOpenDialog: async () => choice },
      get: () => {
        throw Error('unexpected network request')
      },
      ...options,
    })
  const instance = open()
  const load = async (data, packs = instance) => {
    await writeFile(source, data)
    return packs.call({ action: 'import' })
  }
  t.after(async () => {
    const hashes = [ambience, first, oldFx, effects, music].map((row) => sha256(row.bytes))
    hashes.push(...Object.values(fixturePins.original), 'a'.repeat(64))
    const owned = [
      'library.json',
      'pending.json',
      'incoming.part',
      'download.part',
      ...hashes.map((h) => h + '.mp3'),
    ]
    for (const path of [source, ...owned.map((name) => join(root, name))]) {
      await unlink(path).catch((error) => {
        if (error.code !== 'ENOENT') throw error
      })
    }
    for (const path of [root, directory]) {
      for (let attempt = 0; ; attempt++) {
        try {
          await rmdir(path)
          break
        } catch (error) {
          if (error.code === 'ENOENT') break
          if (attempt === 12 || error.code !== 'ENOTEMPTY') throw error
          await wait(20)
        }
      }
    }
  })
  return { instance, root, source, choice, open, load }
}

test('verified bundles and separate packs share the same IDs, labels and transactional upgrades', async (t) => {
  const { instance, open, choice, source, root, load } = await fixture(t)
  assert.equal((await instance.call({ action: 'state' })).assets.length, 0)
  const initial = await load(ambience.file)
  assert.equal(initial.version, '')
  assert.equal(initial.assets[0].name, '雨夜')
  assert.equal((await load(v1)).version, 'v1')
  const previous = instance.file('rain')
  assert.equal((await load(ambience.file)).version, '')
  const full = await load(effects.file)
  assert.equal(full.version, 'v2')
  assert.deepEqual(
    full.assets.map((a) => a.kind),
    ['beds', 'music', 'shots'],
  )
  assert.deepEqual(
    full.packs.map((p) => p.count),
    [1, 1, 1],
  )
  assert.deepEqual(full.assets[2].tags, ['敲了敲门', '敲门'])
  assert.equal(full.assets[2].seconds, 1.23)
  assert.equal(full.assets[2].family, '木门')
  assert.ok(full.assets[1].tags.includes('长配'))
  await assert.rejects(stat(previous), { code: 'ENOENT' })
  assert.equal((await load(early)).version, 'v2')
  assert.deepEqual(await load(v2), full)
  choice.canceled = true
  assert.equal((await instance.call({ action: 'import' })).canceled, true)
  assert.deepEqual(await readFile(source), v2)
  const restarted = open()
  assert.deepEqual(await restarted.call({ action: 'state' }), full)
  assert.deepEqual((await restarted.call({ action: 'read', id: 'md_demo' })).bytes, effects.bytes)
  assert.equal(restarted.digest('md_demo'), sha256(effects.bytes))
  assert.equal(restarted.file('../picker.zip'), '')
  const removed = await restarted.call({ action: 'remove', pack: 'effects' })
  assert.equal(removed.version, '')
  assert.deepEqual(
    removed.assets.map((a) => a.kind),
    ['beds', 'music'],
  )
  await assert.rejects(restarted.call({ action: 'read', id: 'md_demo' }), /校验失败/)
  await assert.rejects(restarted.call({ action: 'remove', pack: '../../' }))
  const cleared = await restarted.call({ action: 'remove', pack: 'all' })
  assert.equal(cleared.assets.length, 0)
  assert.deepEqual(await settledFiles(root), ['library.json'])
  assert.deepEqual(await readFile(source), v2)
})

test('rejected packages retain the previous audio, including late failure in a trusted outer archive', async (t) => {
  const { instance, open, root, load } = await fixture(t)
  const ok = await load(v1)
  const names = await settledFiles(root)
  const brokenRows = [effects.rows[0], ['md_demo.mp3', 'different'], effects.rows[2]]
  const corrupted = bundle(false, zip(brokenRows))
  const pinnedBroken = open({ allowed: { ...fixturePins, bundles: [sha256(corrupted)] } })
  await assert.rejects(load(corrupted, pinnedBroken), /原有音库已保留/)
  assert.deepEqual(await pinnedBroken.call({ action: 'state' }), ok)
  const invalid = [
    v2.subarray(0, v2.length - 3),
    zip([['../outside.mp3', 'unexpected']]),
    zip([['effects.tsv', 'untrusted'], effects.rows[1]]),
    zip([effects.rows[0]]),
    zip([...effects.rows, effects.rows[1]]),
    zip([effects.rows[0], ['../md_demo.mp3', 'bad']]),
    zip(brokenRows),
    zip([...effects.rows, ['extra.mp3', 'unexpected']]),
    zip([['effects.tsv', Buffer.alloc(512 * 1024 + 1)]], true),
    zip([effects.rows[0], ['md_demo.mp3', Buffer.alloc(10 * 1024 ** 2 + 1)]], true),
  ]
  for (const bad of invalid) {
    await assert.rejects(load(bad), /原有音库已保留/)
    assert.deepEqual(await instance.call({ action: 'state' }), ok)
  }
  assert.deepEqual(await settledFiles(root), names)
  assert.deepEqual(await readPackTrack(instance.file('rain')), first.bytes)
  await assert.rejects(load(v2, open({ allowed: pins })), /原有音库已保留/)
})

test('modified files are rejected at read and restart, then recover through reimport', async (t) => {
  const { instance, open, root, load } = await fixture(t)
  await load(v2)
  await writeFile(instance.file('rain'), 'changed')
  await assert.rejects(instance.call({ action: 'read', id: 'rain' }), /校验失败/)
  await assert.rejects(readPackTrack(join(root, 'library.json')), /校验失败/)
  const restarted = open()
  const state = await restarted.call({ action: 'state' })
  assert.match(state.packs[0].error, /校验失败/)
  assert.equal(state.version, '')
  assert.equal(state.assets.length, 2)
  assert.equal((await load(ambience.file, restarted)).version, 'v2')
  assert.deepEqual(await readPackTrack(restarted.file('rain')), ambience.bytes)
  const manifest = JSON.parse(await readFile(join(root, 'library.json')))
  manifest.effects = manifest.effects.replace('木门', '任意素材')
  await writeFile(join(root, 'library.json'), JSON.stringify(manifest))
  const forged = await open().call({ action: 'state' })
  assert.match(forged.packs[2].error, /校验失败/)
  assert.equal(forged.assets.length, 2)
})

test('an interrupted swap keeps the active catalog and removes only authenticated stale blobs', async (t) => {
  const { root, open, load } = await fixture(t)
  const initial = await load(v1)
  const before = JSON.parse(await readFile(join(root, 'library.json')))
  const after = { ...before, ambience: ambience.table }
  const pending = join(root, 'pending.json')
  const incoming = join(root, sha256(ambience.bytes) + '.mp3')
  const unrelated = join(root, 'a'.repeat(64) + '.mp3')
  await writeFile(incoming, ambience.bytes)
  await writeFile(unrelated, 'untouched')
  await writeFile(pending, JSON.stringify({ before, after }))
  assert.deepEqual(await open().call({ action: 'state' }), initial)
  await assert.rejects(stat(incoming), { code: 'ENOENT' })
  await assert.rejects(stat(pending), { code: 'ENOENT' })
  assert.equal(await readFile(unrelated, 'utf8'), 'untouched')
})

test('unindexed original archives are limited to the pinned track set', async (t) => {
  const { load } = await fixture(t)
  assert.equal((await load(zip([['rain.mp3', 'original rain']]))).assets[0].id, 'rain')
  assert.equal((await load(zip([['calm.mp3', 'original calm']]))).assets[1].name, '静谧')
  await assert.rejects(load(zip([['rain.mp3', 'wrong bytes']])))
  assert.throws(() => catalog('effects', 'original'))
  assert.throws(() => catalog('music', music.table))
})

test('the 1.7 catalog scale and older loop, sting and variant columns normalize to editor assets', () => {
  const rows = Array.from({ length: 1836 }, (_, i) => {
    const type = i < 1505 ? 'shot' : i < 1716 ? 'loop' : 'sting'
    const columns = ['md_' + i, sha256('marker' + i), type, '样本' + i, '触发词' + i]
    if (i !== 0) columns.push('类别', '1250')
    if (i > 1) columns.push('听感', i === 2 || i === 3 ? '同类录音' : '')
    if (i === 3) columns[4] = ''
    return columns.join('\t')
  })
  const table = rows.join('\n')
  const { assets } = catalog('effects', table, { effects: [sha256(table)] })
  assert.deepEqual(
    ['shots', 'beds', 'stings'].map((kind) => assets.filter((a) => a.kind === kind).length),
    [1505, 211, 120],
  )
  assert.equal(assets[0].seconds, 0)
  assert.equal(assets[1].seconds, 1.25)
  assert.equal(assets[3].family, assets[2].family)
  assert.deepEqual(assets[3].tags, [])
  assert.ok(assets.every((a) => /^[a-zA-Z0-9_-]{1,120}$/.test(a.id)))
})

function mockNetwork(responses) {
  const calls = []
  const get = (url, options, accept) => {
    calls.push({ url, options })
    const request = new EventEmitter()
    request.setTimeout = () => {}
    queueMicrotask(() => {
      const { body, location } = responses.shift()
      const stream = Readable.from(body ? [body] : [])
      stream.statusCode = location ? 302 : 200
      stream.headers = location ? { location } : { 'content-length': String(body.length) }
      request.emit('response', stream)
      accept(stream)
    })
    return request
  }
  return { get, calls }
}
test('only explicit download follows secure release redirects and requires the current bundle digest', async (t) => {
  const { open } = await fixture(t)
  const network = mockNetwork([
    { location: 'https://release-assets.githubusercontent.com/unsigned' },
    { body: v2 },
    { body: v1 },
    { location: 'http://github.com/insecure' },
  ])
  const client = open({ get: network.get })
  await client.call({ action: 'state' })
  assert.equal(network.calls.length, 0)
  assert.equal((await client.call({ action: 'download', url: 'http://untrusted/' })).version, 'v2')
  assert.equal(network.calls.length, 2)
  assert.equal(network.calls[0].url.hostname, 'github.com')
  assert.equal(
    network.calls[0].url.pathname,
    '/HunterShenSmzh/TingMo/releases/download/1.7.0/TingMo-Immersive-v2.zip',
  )
  for (const { options } of network.calls)
    assert.deepEqual(Object.keys(options.headers), ['User-Agent'])
  await assert.rejects(client.call({ action: 'download' }), /校验或安装失败/)
  await assert.rejects(client.call({ action: 'download' }), /下载中断/)
  assert.equal(network.calls.length, 4)
  assert.equal((await client.call({ action: 'state' })).version, 'v2')
})

test('a pending download can be canceled while playback continues from the old catalog', async (t) => {
  const { open, root, load } = await fixture(t)
  const signals = new EventEmitter()
  const get = (_url, { signal }) => {
    const request = new EventEmitter()
    request.setTimeout = () => {}
    signal.addEventListener('abort', () => {
      request.emit('error', signal.reason)
      request.emit('close')
    })
    queueMicrotask(() => signals.emit('started'))
    return request
  }
  const initial = await load(v1)
  const client = open({ get })
  const task = client.call({ action: 'download' })
  await once(signals, 'started')
  assert.equal(client.busy, true)
  assert.equal((await client.call({ action: 'state' })).phase, 'download')
  await assert.rejects(client.call({ action: 'remove', pack: 'all' }), /正在更新/)
  assert.deepEqual((await client.call({ action: 'read', id: 'rain' })).bytes, first.bytes)
  await client.call({ action: 'cancel' })
  assert.equal((await task).canceled, true)
  assert.deepEqual(await client.call({ action: 'state' }), initial)
  await assert.rejects(stat(join(root, 'download.part')), { code: 'ENOENT' })
})
