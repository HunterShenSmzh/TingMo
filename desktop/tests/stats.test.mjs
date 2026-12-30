import assert from 'node:assert/strict'
import { mkdir, mkdtemp, readFile, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { UsageStats } from '../shell/stats.cjs'
import { compressionPage, compressionRows } from '../ui/stats-compression.mjs'

async function fixture() {
  const build = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(build, { recursive: true })
  return mkdtemp(join(build, 'stats-case-'))
}

test('session time splits at local midnight, tracks books separately and survives reopening', async () => {
  const root = await fixture()
  let now = new Date(2026, 4, 19, 23, 59, 57).getTime()
  const clock = () => now
  const stats = new UsageStats(root, null, clock)
  await stats.call({ action: 'activity', kind: 'read', book: 1 })
  now += 6000
  await stats.call({ action: 'activity', kind: 'listen', book: 2 })
  now += 4500
  await stats.call({ action: 'activity' })
  now += 120000
  const { days } = await stats.call({ action: 'summary' })
  assert.equal(days.length, 7)
  assert.deepEqual(days.slice(-2), [
    { date: '2026-05-19', read: 3000, listen: 0 },
    { date: '2026-05-20', read: 3000, listen: 4500 },
  ])
  await stats.call({ action: 'activity', kind: 'read', book: 2 })
  now += 1000
  await stats.close()
  const other = new UsageStats(root, null, clock)
  const data = await other.call({ action: 'summary', book: 2 })
  assert.deepEqual([data.readMs, data.listenMs], [1000, 4500])
  assert.ok(!('history' in data))
  assert.deepEqual((await other.call({ action: 'summary', book: 2, history: true })).history, [
    { date: '2026-05-20', read: 1000, listen: 4500 },
  ])
  assert.equal((await other.call({ action: 'summary', date: '2026-05-01' })).readMs, 7000)
  assert.deepEqual(data.days.at(-1), { date: '2026-05-20', read: 1000, listen: 4500 })
  assert.equal(data.days.at(-2).read, 0)
  assert.equal((await other.call({ action: 'summary', date: '2026-05-19' })).days.at(-1).read, 3000)
})

test('a suspended renderer cannot count idle time or duplicate overlapping events', async () => {
  let now = Date.now()
  const stats = new UsageStats(await fixture(), null, () => now)
  const start = stats.call({ action: 'activity', kind: 'read', book: 1 })
  now += 90000
  const resume = stats.call({ action: 'activity', kind: 'listen', book: 2 })
  now += 3000
  const pause = stats.call({ action: 'activity' })
  await Promise.all([start, resume, pause])
  const { days } = await stats.call({ action: 'summary' })
  assert.equal(
    days.reduce((sum, d) => sum + d.read, 0),
    0,
  )
  assert.equal(
    days.reduce((sum, d) => sum + d.listen, 0),
    3000,
  )
  await assert.rejects(stats.call({ action: 'activity', kind: 'preview', book: 2 }), /无效/)
  await assert.rejects(stats.call({ action: 'summary', date: '2026-02-29' }), /日期/)
})

test('unreadable usage data is preserved without blocking close', async () => {
  const root = await fixture()
  await writeFile(join(root, 'usage.json'), '{}')
  const stats = new UsageStats(root, null)
  await assert.rejects(stats.call({ action: 'activity', kind: 'read', book: 1 }), /使用统计/)
  await stats.close()
  assert.equal(await readFile(join(root, 'usage.json'), 'utf8'), '{}')
})

test('storage uses real file lengths, counts shared versions once and separates unreferenced audio', async () => {
  const root = await fixture()
  const current = 'a'.repeat(64),
    previous = 'b'.repeat(64),
    other = 'c'.repeat(64)
  const stats = new UsageStats(root, async (method, { book }) => {
    assert.equal(method, 'recordingStats')
    return book === 1
      ? { cues: 2, versions: [current, previous, current] }
      : { cues: 3, versions: [current, previous, other] }
  })
  await writeFile(join(root, 'library.sqlite'), Buffer.alloc(500))
  await writeFile(join(root, 'library.sqlite-wal'), Buffer.alloc(200))
  const dir = join(root, 'recordings')
  await mkdir(dir)
  await writeFile(join(dir, current + '.wav'), Buffer.alloc(600))
  await writeFile(join(dir, previous + '.wav'), Buffer.alloc(400))
  await writeFile(join(dir, 'd'.repeat(64) + '.wav'), Buffer.alloc(250))
  await writeFile(join(dir, 'unrelated.wav'), Buffer.alloc(800))
  const selected = await stats.call({ action: 'storage', book: 1 })
  assert.deepEqual(selected, {
    database: 700,
    total: 1250,
    recordingBytes: 1000,
    cues: 2,
    missing: 0,
  })
  assert.equal((await stats.call({ action: 'storage' })).missing, 1)
  const space = await stats.call({ action: 'storage', capacity: true })
  assert.ok(space.available === null || (Number.isFinite(space.available) && space.available >= 0))
  await writeFile(join(dir, other + '.wav'), Buffer.alloc(100))
  assert.equal((await stats.call({ action: 'storage' })).missing, 0)
  assert.equal((await stats.call({ action: 'storage', refresh: true })).recordingBytes, 1100)
})

test('remaining audio ignores missing files and series storage counts shared versions and copies once', async () => {
  const root = await fixture()
  const ids = ['a', 'b', 'c', 'd', 'e', 'f'].map((v) => v.repeat(64))
  const [current, previous, copy, sibling, missing, unknown] = ids
  const dir = join(root, 'recordings')
  await mkdir(dir)
  for (const [version, suffix, n] of [
    [current, 'wav', 900],
    [previous, 'wav', 800],
    [copy, 'mp3', 200],
    [sibling, 'mp3', 300],
    [unknown, 'wav', 450],
  ])
    await writeFile(join(dir, version + '.' + suffix), Buffer.alloc(n))
  let old = false
  const stats = new UsageStats(
    root,
    async (method, p) => {
      if (method === 'recordingStats')
        return { versions: [current, previous, unknown, missing], cues: 5 }
      assert.equal(method, 'manageAudio')
      assert.equal(p.operation, 'copies')
      assert.equal(p.storage, true)
      const data = { copies: [[current, copy]] }
      if (!old)
        data.storage = {
          durations: [
            [current, 3300, 2100, 0],
            [missing, 1500, 1500, 0],
            [unknown, 0, 0, 2],
          ],
          siblings: [current, copy, previous, sibling, sibling],
        }
      return data
    },
    Date.now,
    { recordings: { directory: dir } },
  )
  const args = { action: 'storage', book: 1, capacity: true }
  const info = await stats.call(args)
  assert.equal(info.recordingBytes, 2150)
  assert.equal(info.copyBytes, 200)
  assert.equal(info.seriesBytes, 2650)
  assert.equal(info.durationMs, 3300)
  assert.equal(info.remainingMs, 2100)
  assert.equal(info.unmeasured, 2)
  assert.equal(info.missing, 1)
  old = true
  const previousRuntime = await stats.call(args)
  assert.equal(previousRuntime.remainingMs, undefined)
  assert.equal(previousRuntime.copyBytes, 200)
})

test('compression search retains row identity across bounded pages and selects all matching chapters', () => {
  const rows = compressionRows(
    Array.from({ length: 126 }, (_, index) => ({
      chapter: index + 1,
      book: 1,
      title: index % 2 ? '青山' : '明月',
      bytes: 100,
      extra: 10,
      copies: 0,
      count: 1,
    })),
    1,
  )
  const page = compressionPage(rows, '明月', 0)
  assert.equal(page.filtered.length, 63)
  assert.equal(page.items.length, 60)
  assert.equal(page.pages, 2)
  const tail = compressionPage(rows, '明月', 3)
  assert.equal(tail.items.length, 3)
  assert.equal(tail.items.at(-1), rows[124])
  assert.equal(compressionPage(rows, '第 １２６ 章', 0).items[0], rows[125])
  assert.equal(compressionPage(rows, '无此章节', 0).pages, 0)
})
