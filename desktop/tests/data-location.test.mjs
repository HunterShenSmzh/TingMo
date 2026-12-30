import { test } from 'node:test'
import assert from 'node:assert/strict'
import { mkdir, mkdtemp, stat, link, writeFile, readFile, readdir } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { activeDirectory, createLocation } from '../shell/data-location.cjs'

async function fixture() {
  const out = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(out, { recursive: true })
  const base = await mkdtemp(join(out, 'relocate-'))
  const root = join(base, 'start'),
    destination = join(base, 'destination')
  await mkdir(root)
  await mkdir(destination)
  const name = 'library.sqlite'
  await writeFile(join(root, name), Buffer.alloc(170000, 21))
  const state = { parent: destination, events: [] }
  const open = () =>
    createLocation({
      root,
      directory: activeDirectory(root),
      window: () => null,
      progress: (event) => {
        state.events.push(event)
        state.onProgress?.()
      },
      dialog: {
        showOpenDialog: async () => ({ canceled: !state.parent, filePaths: [state.parent] }),
      },
    })
  return { root, base, destination, state, name, open, location: open() }
}
const absent = (file) => assert.rejects(stat(file), { code: 'ENOENT' })

test('relocation copies private data, preserves launcher identity, and will not copy unrelated documents', async () => {
  const { root, base, state, open, location, name } = await fixture()
  const hash = 'f'.repeat(64)
  const files = [
    'privacy.json',
    'services.json',
    'sources.json',
    'usage.json',
    'production-log.json',
    'recordings/' + hash + '.wav',
    'speech/' + hash + '.wav',
    'sound-packs/library.json',
    'sound-packs/' + hash + '.mp3',
    'reader-assets/' + hash + '.font',
    'service-samples/4aad7f03-89e7-4b6b-a258-d683962dc990.bin',
  ]
  const ignored = [
    'story.txt',
    'backup.zip',
    'studio/scan-folder.bin',
    'recordings/notes.mp3',
    'sound-packs/download.part',
    'sound-packs/unrelated.mp3',
  ]
  for (const path of [...files, ...ignored]) {
    if (path.includes('/')) await mkdir(join(root, path.split('/')[0]), { recursive: true })
    await writeFile(join(root, path), path)
  }
  const { target, token, files: count, bytes } = await location.choose()
  assert.equal(count, files.length + 1)
  assert.equal(activeDirectory(root), root)
  await location.transfer(token)
  assert.equal(activeDirectory(root), target)
  assert.equal(state.events.at(-1).done, bytes)
  for (const path of [name, ...files])
    assert.deepEqual(await readFile(join(target, path)), await readFile(join(root, path)))
  for (const path of ignored) await absent(join(target, path))
  await assert.rejects(location.transfer(token), /失效/)
  state.parent = join(base, 'other')
  await mkdir(state.parent)
  const second = open(),
    next = await second.choose()
  await second.transfer(next.token)
  assert.equal(activeDirectory(root), next.target)
  await writeFile(join(next.target, '.tingmo-data.json'), '{}')
  assert.throws(() => activeDirectory(root))
})

test('picker cancellation, nested folders, occupied targets and untrusted requests never overwrite a library', async () => {
  const { state, destination, root, location } = await fixture()
  state.parent = null
  assert.equal(await location.choose(), null)
  state.parent = root
  await assert.rejects(location.choose(), /以外/)
  state.parent = destination
  const first = await location.choose()
  await assert.rejects(location.transfer('invalid'), /失效/)
  await absent(first.target)
  const review = await location.choose()
  await mkdir(review.target)
  const another = join(review.target, 'other')
  await writeFile(another, 'keep')
  await assert.rejects(location.transfer(review.token))
  await assert.rejects(location.choose(), /已有/)
  assert.equal(await readFile(another, 'utf8'), 'keep')
  assert.equal(activeDirectory(root), root)
})

test('partial copies are discarded on interruption and the original still opens', async () => {
  const { location, root, state, name } = await fixture()
  const { token, target } = await location.choose()
  state.onProgress = () => {
    throw Error('test interruption')
  }
  await assert.rejects(location.transfer(token), /interruption/)
  assert.equal(activeDirectory(root), root)
  await absent(target)
  assert.deepEqual(await readdir(root), [name])
  assert.equal((await stat(join(root, name))).size, 170000)
})

test('uncommitted database sidecars and hard-linked data files prevent transfer', async () => {
  const { location, root, name, base } = await fixture()
  const { token, target } = await location.choose()
  await writeFile(join(root, name + '-wal'), 'pending')
  await assert.rejects(location.transfer(token), /写入/)
  await absent(target)
  await link(join(root, name), join(base, 'second-copy'))
  await assert.rejects(location.choose(), /链接/)
  assert.equal(activeDirectory(root), root)
})
