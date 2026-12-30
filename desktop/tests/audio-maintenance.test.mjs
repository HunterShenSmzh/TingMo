import assert from 'node:assert/strict'
import test from 'node:test'
import { mkdir, mkdtemp, readFile, writeFile, link, stat } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { Recordings, waveInfo } from '../shell/recordings.cjs'
import { UsageStats } from '../shell/stats.cjs'
import { encodeWave } from '../ui/pcm.mjs'

const build = fileURLToPath(new URL('../build/', import.meta.url))
const hasCodec = process.env.TINGMO_TEST_FFMPEG === '1'
const wav = (n) => {
  const samples = new Float32Array(24000)
  samples[200 * n] = 0.6
  return Buffer.from(encodeWave({ sampleRate: 24000, channels: [samples] }))
}
const absent = (path) => assert.rejects(stat(path), { code: 'ENOENT' })

async function fixture() {
  await mkdir(build, { recursive: true })
  const directory = await mkdtemp(join(build, 'audio-maintenance-'))
  const state = { entries: [], messages: [], answer: 0, busy: false }
  const request = async (method, p) => {
    if (method === 'recordingStats') {
      return {
        versions: state.entries.flatMap((row) => [row.current, row.previous]).filter(Boolean),
      }
    }
    assert.equal(method, 'manageAudio')
    const inScope = (row) =>
      (!p.book || row.book === p.book) &&
      (!p.first || (row.chapter >= p.first && row.chapter <= p.last))
    if (p.action === 'scan') {
      const grouped = new Map()
      for (const row of state.entries) {
        for (const role of ['current', 'previous']) {
          const version = row[role]
          if (!version) continue
          const counts = grouped.get(version) || [version, 0, 0, 0, null]
          counts[
            !inScope(row) || (p.older && role === 'current') ? 3 : role === 'current' ? 1 : 2
          ]++
          grouped.set(version, counts)
        }
      }
      return {
        entries: [...grouped.values()],
        title: p.book ? '夜行' : undefined,
        revision: 'c'.repeat(64),
      }
    }
    if (p.action === 'clear') {
      assert.equal(p.revision, 'c'.repeat(64))
      assert.ok(p.book)
      if (p.older) {
        const affected = state.entries.filter((row) => inScope(row) && row.previous)
        for (const row of affected) row.previous = null
        return { changed: affected.length }
      }
      const old = state.entries.length
      state.entries = state.entries.filter((row) => !inScope(row))
      return { changed: old - state.entries.length }
    }
    assert.equal(p.action, 'swap')
    assert.equal(p.durationMs, 1000)
    await stat(records.file(p.old))
    await records.stored(p.next, 'mp3')
    if (state.onSwap) await state.onSwap()
    const selected = state.entries.filter((row) => row.current === p.old)
    assert.equal(p.count, selected.length)
    assert.ok(selected.every((row) => !p.book || row.book === p.book))
    assert.ok(!state.entries.some((row) => row.previous === p.old))
    for (const row of selected) row.current = p.next
    return { changed: selected.length }
  }
  const records = new Recordings(directory, request, null)
  const stats = new UsageStats(directory, request, Date.now, {
    recordings: records,
    window: () => null,
    busy: () => state.busy,
    dialog: {
      showMessageBox: async (_win, options) => {
        assert.equal(options.defaultId, 0)
        assert.equal(options.cancelId, 0)
        assert.match(options.detail, /预计释放/)
        state.messages.push(options)
        await state.onConfirm?.()
        return { response: state.answer }
      },
    },
  })
  const run = (mode, book) => stats.call({ action: 'maintain', mode, book })
  const save = (n) => records.store(wav(n))
  return { records, stats, run, state, save }
}

test('shelf removal counts distinct exclusive takes, protecting shared copies, new references and unrelated files', async () => {
  const { records, stats, state, save } = await fixture()
  const [exclusive, shared, added, copy, left, orphan] = await Promise.all(
    [1, 2, 3, 4, 5, 6].map(save),
  )
  const scan = {
    entries: [
      [exclusive, 2, 1, 0, null],
      [shared, 1, 0, 1, null],
      [added, 0, 1, 0, null],
      [left, 1, 0, 0, null],
    ],
    copies: [
      [exclusive, copy],
      [shared, copy],
    ],
  }
  const plan = await stats.audio.planRemoval(scan)
  assert.equal(plan.files.size, 3)
  assert.equal(plan.estimate, wav(1).length * 3)
  const committed = { ...scan, entries: scan.entries.filter((row) => row[0] !== left) }
  state.entries = [{ book: 3, current: added, previous: shared }]
  const result = await stats.audio.finishRemoval(plan, committed)
  assert.equal(result.removed, 1)
  assert.equal(result.saved, wav(1).length)
  await absent(records.file(exclusive))
  for (const id of [shared, added, copy, left, orphan]) await records.read(id)
})

test('shelf audio confirmation cannot unlink a file replaced or changed during confirmation', async () => {
  const { records, stats, save } = await fixture()
  const version = await save(7)
  const scan = { entries: [[version, 1, 0, 0, null]] }
  const plan = await stats.audio.planRemoval(scan)
  await writeFile(records.file(version), wav(8))
  assert.equal((await stats.audio.finishRemoval(plan, scan)).saved, 0)
  assert.deepEqual(await readFile(records.file(version)), wav(8))
})

test('silent cues store one shared 150 ms PCM take without invoking a provider', async () => {
  const { records } = await fixture()
  const assigned = new Map()
  records.request = async (action, p) => {
    if (action === 'recording') return { current: assigned.get(p.id) || null }
    assert.equal(action, 'setRecording')
    assert.equal(p.durationMs, 150)
    assigned.set(p.id, p.version)
    return { current: p.version }
  }
  records.narrator = { render: async () => assert.fail('unexpected synthesis') }
  const speech = { silent: true, text: '' }
  const cue = { book: 1, chapter: 1, id: 1, speech }
  const first = await records.run(cue, 'play')
  const second = await records.run({ ...cue, id: 2, mp3: true }, 'retake')
  assert.deepEqual(waveInfo(first.bytes), { sampleRate: 24000, frames: 3600 })
  assert.ok(first.bytes.subarray(44).every((value) => value === 0))
  assert.equal(first.current, second.current)
  assert.deepEqual(await records.read(second.current), first.bytes)
})

test('range cleanup requires an explicit mode and leaves current or neighboring references intact', async () => {
  const { records, stats, state, save } = await fixture()
  const active = await save(1),
    neighbor = await save(2),
    older = await save(3),
    extra = await save(4)
  state.entries = [
    { book: 1, chapter: 1, current: active, previous: older },
    { book: 1, chapter: 1, current: extra, previous: neighbor },
    { book: 1, chapter: 2, current: neighbor, previous: active },
  ]
  const action = { action: 'maintain', mode: 'range', book: 1, first: 1, last: 1 }
  await assert.rejects(stats.call(action), /范围/)
  await assert.rejects(stats.call({ ...action, first: 2, older: true }), /范围/)
  assert.equal(state.messages.length, 0)
  state.answer = 1
  const trimmed = await stats.call({ ...action, older: true })
  assert.match(state.messages.at(-1).message, /上一版/)
  assert.equal(trimmed.changed, 2)
  assert.equal(trimmed.removed, 1)
  await absent(records.file(older))
  for (const id of [active, neighbor, extra]) await records.read(id)
  const wiped = await stats.call({ ...action, older: false })
  assert.equal(wiped.changed, 2)
  assert.equal(wiped.removed, 1)
  await absent(records.file(extra))
  assert.equal(state.entries.length, 1)
  for (const id of [active, neighbor]) await records.read(id)
})

test('orphan cleanup requires confirmation, rechecks all versions and skips foreign or changed files', async () => {
  const { records, run, state, save } = await fixture()
  const current = await save(1),
    previous = await save(2),
    orphan = await save(3),
    afterScan = await save(4),
    changed = await save(5),
    linked = await save(6)
  state.entries = [{ book: 1, current, previous }]
  const other = join(records.directory, 'my-audio.wav')
  await writeFile(other, wav(7))
  const fakeMp3 = await records.persist(Buffer.alloc(300), 'mp3')
  await link(records.file(linked), join(records.directory, 'shared.wav'))
  const forged = records.file('f'.repeat(64))
  await writeFile(forged, wav(9))
  await assert.rejects(run('clean', 1), /全库/)
  assert.ok((await run('clean')).cancelled)
  await stat(records.file(orphan))
  state.answer = 1
  state.onConfirm = async () => {
    state.entries.push({ book: 2, current: afterScan })
    await writeFile(records.file(changed), wav(8))
  }
  const result = await run('clean')
  assert.equal(result.removed, 1)
  assert.equal(result.saved, wav(3).length)
  await absent(records.file(orphan))
  for (const id of [current, previous, afterScan, linked]) await records.read(id)
  assert.deepEqual(await readFile(records.file(changed)), wav(8))
  assert.deepEqual(await readFile(forged), wav(9))
  assert.deepEqual(await readFile(other), wav(7))
  assert.equal((await stat(records.file(fakeMp3, 'mp3'))).size, 300)
})

test('clearing one book preserves shared references, other books and unrelated orphans', async () => {
  const { records, run, state, save } = await fixture()
  const a = await save(1),
    b = await save(2),
    shared = await save(3),
    other = await save(4),
    orphan = await save(5)
  state.entries = [
    { book: 1, current: a, previous: b },
    { book: 1, current: shared },
    { book: 2, current: other, previous: shared },
  ]
  await assert.rejects(run('clear'), /单本/)
  assert.ok((await run('clear', 1)).cancelled)
  assert.equal(state.entries.length, 3)
  state.answer = 1
  const result = await run('clear', 1)
  assert.match(state.messages.at(-1).detail, /夜行/)
  assert.equal(result.changed, 2)
  assert.equal(result.removed, 2)
  await absent(records.file(a))
  await absent(records.file(b))
  for (const id of [shared, other, orphan]) await records.read(id)
})

test('maintenance, ongoing recording work, backups and exports are mutually exclusive', async () => {
  const { records, run, state, save, stats } = await fixture()
  const orphan = await save(1)
  state.busy = true
  await assert.rejects(run('clean'), /任务/)
  state.busy = false
  records.jobs.set('test', Promise.resolve())
  await assert.rejects(run('clean'), /任务/)
  records.jobs.clear()
  state.answer = 1
  state.onConfirm = async () => {
    assert.equal(stats.busy, true)
    assert.throws(() => records.run({}, 'read'), /录音管理/)
    await assert.rejects(stats.close(), /录音管理/)
    await assert.rejects(run('clean'), /任务/)
    assert.equal((await stats.call({ action: 'maintenanceStatus' })).total, 1)
    assert.equal((await stats.call({ action: 'cancelMaintenance' })).cancelled, true)
  }
  assert.equal((await run('clean')).cancelled, true)
  assert.equal(stats.busy, false)
  assert.equal(records.maintenance, false)
  await records.read(orphan)
})

test('per-book compression skips previous takes and cross-book WAVs even when FFmpeg is missing', async () => {
  const { records, run, state, save } = await fixture()
  const a = await save(1),
    b = await save(2)
  state.entries = [
    { book: 1, current: a, previous: b },
    { book: 1, current: b },
    { book: 2, current: a },
  ]
  assert.equal((await run('compress', 1)).total, 0)
  assert.equal(state.messages.length, 0)
  await records.read(a)
  await records.read(b)
})

test('a player reading another chapter waits for the short MP3 switch instead of failing', async () => {
  const { records, save } = await fixture()
  const current = await save(2)
  let unlock,
    reads = 0
  records.request = async (method) => {
    assert.equal(method, 'recording')
    reads++
    return { current, previous: null }
  }
  records.maintenance = true
  records.switching = new Promise((resolve) => {
    unlock = resolve
  })
  const read = records.run({ book: 1, chapter: 2, id: 1 }, 'read')
  await new Promise((resolve) => setImmediate(resolve))
  assert.equal(reads, 0)
  records.maintenance = false
  records.switching = null
  unlock()
  assert.equal((await read).current, current)
  assert.equal(reads, 1)
})

test(
  'real MP3 replacement verifies persisted bytes, preserves old takes, and deduplicates across books',
  { skip: !hasCodec },
  async () => {
    const { records, run, state, save } = await fixture()
    const shared = await save(1),
      unique = await save(2),
      old = await save(3)
    state.entries = [
      { book: 1, current: shared, previous: old },
      { book: 1, current: unique },
      { book: 2, current: shared },
    ]
    state.answer = 1
    const first = await run('compress', 1)
    assert.equal(first.changed, 1)
    assert.ok(first.saved > 0)
    assert.match(state.messages.at(-1).detail, /96 kbps/)
    await absent(records.file(unique))
    await records.read(shared)
    const all = await run('compress')
    assert.equal(all.changed, 2)
    assert.equal(all.removed, 1)
    assert.equal(state.entries[0].current, state.entries[2].current)
    assert.equal(state.entries[0].previous, old)
    await records.read(old)
    await absent(records.file(shared))
    assert.equal(waveInfo(await records.read(state.entries[0].current)).frames, 24000)
    assert.equal((await run('compress')).total, 0)
  },
)

test(
  'a failed database switch retains the source, and cancellation stops after one committed file',
  { skip: !hasCodec },
  async () => {
    const { records, run, state, save, stats } = await fixture()
    const a = await save(1),
      b = await save(2)
    state.entries = [
      { book: 1, current: a },
      { book: 1, current: b },
    ]
    state.answer = 1
    state.onSwap = async () => {
      throw new Error('版本已变')
    }
    await assert.rejects(run('compress'), /版本已变/)
    await records.read(a)
    await records.read(b)
    state.onSwap = async () => stats.call({ action: 'cancelMaintenance' })
    const result = await run('compress')
    assert.equal(result.cancelled, true)
    assert.equal(result.changed, 1)
    assert.equal(result.removed, 1)
    assert.equal(state.entries.filter((row) => [a, b].includes(row.current)).length, 1)
    for (const row of state.entries) await records.read(row.current)
  },
)
