import assert from 'node:assert/strict'
import { mkdir, mkdtemp, readFile, readdir, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { createBackup } from '../shell/backup.cjs'
import { Recordings } from '../shell/recordings.cjs'
import { encodeWave } from '../ui/pcm.mjs'

// Small, generated fixtures under the test build tree, never a real library or system profile.
async function fixture() {
  const build = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(build, { recursive: true })
  const parent = await mkdtemp(join(build, 'backup-case-'))
  const directory = join(parent, 'active')
  await mkdir(directory)
  const originals = new Recordings(directory)
  const make = (frames) =>
    originals.store(encodeWave({ sampleRate: 24000, channels: [new Float32Array(frames)] }))
  const current = await make(160)
  const previous = await make(200)
  await make(300) // Unreferenced audio should never be copied.
  await writeFile(join(directory, 'library.sqlite'), 'active')
  await writeFile(join(directory, 'services.json'), 'exclude')
  const choices = []
  const dialog = { showOpenDialog: async () => ({ filePaths: choices.splice(0, 1) }) }
  const request = async (method, params) => {
    if (method === 'snapshot') {
      const meta = { books: 2, versions: params.audio ? [current, previous, current] : [] }
      await writeFile(params.path, JSON.stringify(meta), { flag: 'wx' })
      return meta
    }
    assert.equal(method, 'verifySnapshot')
    return JSON.parse(await readFile(params.path, 'utf8'))
  }
  const api = createBackup({ directory, request, dialog, window: () => null })
  return { api, directory, parent, current, previous, choices }
}

test('backup keeps referenced current and previous audio only and restores to a fresh library', async () => {
  const { api, directory, parent, current, previous, choices } = await fixture()
  choices.push(parent)
  const saved = await api.create({ audio: true })
  assert.equal(saved.books, 2)
  assert.equal(saved.recordings, 2)
  assert.deepEqual((await readdir(saved.path)).sort(), [
    'books.sqlite',
    'recordings',
    'tingmo.json',
  ])
  assert.deepEqual(
    (await readdir(join(saved.path, 'recordings'))).sort(),
    [current + '.wav', previous + '.wav'].sort(),
  )
  choices.push(saved.path, parent)
  const restored = await api.restore()
  assert.notEqual(restored.path, directory)
  assert.equal(restored.bytes, saved.bytes)
  assert.equal(await readFile(join(directory, 'library.sqlite'), 'utf8'), 'active')
  assert.deepEqual(
    await readFile(join(restored.path, 'library.sqlite')),
    await readFile(join(saved.path, 'books.sqlite')),
  )
  const record = new Recordings(restored.path)
  assert.equal((await record.read(current)).length, 364)
  assert.equal((await record.read(previous)).length, 444)
})

test('library-only backup, cancellation, mutually exclusive jobs, and protected live directory', async () => {
  const { api, directory, parent, choices } = await fixture()
  assert.equal(await api.restore(), null)
  choices.push(directory)
  await assert.rejects(api.create(), /当前书库/)
  choices.push(parent)
  const pending = api.create({ audio: false })
  assert.equal(api.busy, true)
  await assert.rejects(api.restore(), /正在进行/)
  const saved = await pending
  assert.equal(api.busy, false)
  assert.equal(saved.audio, false)
  assert.equal(saved.recordings, 0)
  choices.push(saved.path, parent)
  const restored = await api.restore()
  assert.deepEqual(await readdir(restored.path), ['library.sqlite'])
})

test('bad database digest and damaged recording never publish an active library file', async () => {
  const { api, parent, current, choices } = await fixture()
  choices.push(parent)
  const saved = await api.create()
  const file = join(saved.path, 'books.sqlite')
  const bytes = await readFile(file)
  const corrupt = Buffer.from(bytes)
  corrupt[0] ^= 1
  await writeFile(file, corrupt)
  choices.push(saved.path, parent)
  await assert.rejects(api.restore(), /校验失败/)
  await writeFile(file, bytes)
  const wav = new Recordings(saved.path).file(current)
  const damaged = await readFile(wav)
  damaged[96] ^= 1
  await writeFile(wav, damaged)
  choices.push(saved.path, parent)
  await assert.rejects(api.restore(), /录音损坏/)
  const folders = (await readdir(parent)).filter((name) => name.startsWith('听墨恢复-'))
  assert.equal(folders.length, 2)
  for (const name of folders)
    assert.equal((await readdir(join(parent, name))).includes('library.sqlite'), false)
})
