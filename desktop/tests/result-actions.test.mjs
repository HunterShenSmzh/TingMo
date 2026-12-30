import assert from 'node:assert/strict'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import { mkdtemp, mkdir, writeFile, lstat, unlink, rmdir } from 'node:fs/promises'
import { EventEmitter } from 'node:events'
import { resultActions } from '../shell/result-actions.cjs'

async function setup(t) {
  const base = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(base, { recursive: true })
  const path = await mkdtemp(join(base, "result & (测试) ' "))
  const file = join(path, 'chapter 1.mp3')
  const db = join(path, 'library.sqlite')
  await writeFile(file, '1')
  await writeFile(db, '2')
  t.after(async () => {
    await unlink(file)
    await unlink(db)
    await rmdir(path)
  })
  const calls = []
  const results = resultActions({
    project: base,
    platform: 'win32',
    copy: async (paths) => calls.push(['copy', paths]),
    shell: {
      openPath: async (p) => {
        calls.push(['open', p])
        return ''
      },
      showItemInFolder: (p) => calls.push(['reveal', p]),
    },
    launch: (exe, args, options) => {
      calls.push(['launch', exe, args, options])
      const child = new EventEmitter()
      child.unref = () => calls.push(['detached'])
      queueMicrotask(() => child.emit('spawn'))
      return child
    },
  })
  return { path, file, db, calls, ...results }
}

test('output actions never execute a supplied command and only launch a freshly restored library', async (t) => {
  const { path, remember, use, calls } = await setup(t)
  const backup = await remember('backup', path)
  assert.ok(backup.outputToken)
  assert.equal(JSON.stringify(backup).includes(path), false)
  await assert.rejects(use({ ...backup, action: 'launch', path }), /过期/)
  const saved = await remember('restore', path)
  await assert.rejects(use({ ...saved, action: 'copy' }))
  await use({ ...saved, action: 'launch', path: '--wrong', exe: 'wrong' })
  assert.equal(calls[0][1], process.execPath)
  assert.deepEqual(calls[0][2], [calls[0][3].cwd, '--data-dir=' + path])
  assert.equal(calls[0][3].shell, false)
  await use({ ...backup, action: 'show' })
  assert.deepEqual(calls.at(-1), ['open', path])
  await remember('restore', path)
  await assert.rejects(use({ ...saved, action: 'show' }))
})
test('share and reveal validate the actual finished file, never a replacement or arbitrary path', async (t) => {
  const { path, file, db, remember, use, calls } = await setup(t)
  const row = { ...(await lstat(file)), path: file }
  assert.deepEqual(await remember('export', path, [{ ...(await lstat(db)), path: db }]), {})
  const output = await remember('export', path, [row])
  assert.equal(output.fileCount, 1)
  assert.equal(output.canCopy, true)
  await use({ ...output, action: 'copy', path: db })
  await use({ ...output, action: 'show', path: db })
  assert.deepEqual(calls, [
    ['copy', [file]],
    ['reveal', file],
  ])
  await writeFile(file, 'replacement')
  await assert.rejects(use({ ...output, action: 'copy' }), /过期/)
  assert.equal(calls.length, 2)
})
