import test from 'node:test'
import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import { mkdtemp, mkdir, readFile, unlink, rmdir } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'
import { productionMonitor } from '../shell/production-monitor.cjs'
import { waitForNetwork } from '../ui/production-monitor.mjs'
test('only the task sleep inhibitor is released, diagnostic entries are bounded and do not include content', async (t) => {
  const root = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(root, { recursive: true })
  const directory = await mkdtemp(join(root, 'watch-'))
  const file = join(directory, 'production-log.json')
  t.after(async () => {
    await unlink(file)
    await rmdir(directory)
  })
  const power = new EventEmitter()
  const calls = []
  const blocker = {
    start: (kind) => {
      calls.push(kind)
      return 0
    },
    stop: (id) => calls.push(id),
  }
  const { command, release } = productionMonitor({ directory, power, blocker })
  await command({ event: 'start', awake: true, title: 'book-private' })
  assert.equal((await command()).awake, true)
  for (let i = 1; i <= 100; i++)
    await command({ event: 'chapter', chapter: i, text: 'private-body', secret: 'sensitive' })
  power.emit('suspend')
  power.emit('resume')
  await command({ event: 'pause' })
  assert.deepEqual(calls, ['prevent-app-suspension', 0])
  const snapshot = await command()
  assert.equal(snapshot.rows.length, 100)
  assert.deepEqual(
    snapshot.rows.slice(0, 3).map((r) => r.event),
    ['pause', 'resume', 'suspend'],
  )
  assert.equal(snapshot.active, false)
  assert.doesNotMatch(await readFile(file, 'utf8'), /private|sensitive/)
  assert.throws(() => command({ event: 'unknown' }))
  release()
  assert.equal(calls.length, 2)
})
test('offline wait resumes on network availability or terminates on user pause and a bounded timeout', async () => {
  const target = new EventTarget()
  target.navigator = { onLine: false }
  const controller = new AbortController()
  const ok = waitForNetwork(target, controller.signal)
  target.dispatchEvent(new Event('online'))
  assert.equal(await ok, true)
  await assert.rejects(waitForNetwork(target, controller.signal, 2), /超时/)
  const paused = waitForNetwork(target, controller.signal)
  controller.abort()
  assert.equal(await paused, false)
  assert.equal(await waitForNetwork(target, controller.signal), false)
})
