import assert from 'node:assert/strict'
import { mkdir, mkdtemp, readFile, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import {
  backupSettings,
  extractMobileCharges,
  mobilePreferences,
} from '../shell/backup-settings.cjs'
import { UsageStats } from '../shell/stats.cjs'
import { validUndatedRead } from '../shell/stats-history.cjs'
import { bookChoices, bookOptions } from '../ui/stats-books.mjs'
import { chargeScopes } from '../ui/stats-charges.mjs'
import { compressionPage, compressionRows } from '../ui/stats-compression.mjs'
import { journal, movePeriod } from '../ui/stats-period.mjs'

test('early mobile reading survives migration and new sessions without inventing an active day', async () => {
  const build = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(build, { recursive: true })
  const directory = await mkdtemp(join(build, 'stats-carry-'))
  const source = join(directory, 'usage.json')
  const undatedRead = { 1: 12345, 2: 67890 }
  await writeFile(
    source,
    JSON.stringify({
      version: 1,
      days: { '2024-04-15': { 1: [2500, 9000] } },
      undatedRead,
      charges: [],
    }),
    { flag: 'wx' },
  )
  assert.deepEqual(await extractMobileCharges(directory), [])
  let now = new Date(2024, 3, 16, 8).getTime()
  const clock = () => now
  const stats = new UsageStats(directory, null, clock)
  const second = await stats.call({ action: 'summary', book: 2, history: true })
  assert.equal(second.readMs, 67890)
  assert.equal(journal({ ...second, period: 'all' }).summary.active, 0)
  assert.equal(journal({ ...second, period: 'all' }).summary.read, 67890)
  assert.equal(journal({ ...second, period: 'year' }).summary.read, 0)
  await stats.call({ action: 'activity', book: 1, kind: 'read' })
  now += 3000
  await stats.close()
  const restored = new UsageStats(directory, null, clock)
  const data = await restored.call({ action: 'summary', history: true })
  const all = journal({ ...data, period: 'all' })
  assert.equal(all.summary.read, 12345 + 67890 + 2500 + 3000)
  assert.equal(all.summary.read, data.readMs)
  assert.equal(all.summary.listen, 9000)
  assert.equal(all.summary.active, 2)
  assert.equal(
    all.bars.reduce((sum, bar) => sum + bar.read, 0),
    5500,
  )
  assert.equal(journal({ ...data, period: 'week' }).summary.read, 5500)
  assert.deepEqual(JSON.parse(await readFile(source, 'utf8')).undatedRead, undatedRead)
  await restored.close()
  const backup = backupSettings({ directory })
  const copy = await mkdtemp(join(build, 'stats-copy-'))
  const target = await mkdtemp(join(build, 'stats-restored-'))
  assert.equal((await backup.save(copy, 'library', { stats: false })).usage, null)
  const manifest = await backup.save(copy, 'library', { stats: true })
  await backup.restore(copy, target, manifest)
  const transferred = new UsageStats(target, null, clock)
  assert.deepEqual(await transferred.call({ action: 'summary', history: true }), data)
  await transferred.close()
})

test('undated duration rejects malformed IDs and impossible millisecond values', () => {
  assert.equal(validUndatedRead(undefined), true)
  for (const value of [
    false,
    null,
    [],
    { a: 1 },
    { '01': 12 },
    { 1: 0 },
    { 1: -1 },
    { 1: '123' },
    { 1: 1.2 },
    { 1: 2147483647001 },
  ])
    assert.equal(validUndatedRead(value), false)
})

test('service filters scope identical models by provider, include mobile history and preserve reading time', () => {
  const today = '2024-10-10'
  const fee = (kind, protocol, model, spend) => ({
    day: today,
    kind,
    protocol,
    model,
    spend,
    calls: 1,
    input: 0,
    output: 0,
    characters: 0,
    unknown: 0,
  })
  const fees = [
    fee('mobileChat', 'openai', 'A', 2),
    fee('brief', 'openai', 'B', 3),
    fee('translate', 'modern', 'A', 4),
    fee('design', 'moss', 'A', 5),
    fee('mobileTts', 'moss', 'A', 6),
    { ...fee('speech', 'moss', 'B', 7), unknown: 1, pending: 7 },
    fee('legacy', 'legacy', '汇总', 1),
  ]
  const options = chargeScopes(fees)
  assert.equal(options.filter((o) => o.label === 'MOSS · A').length, 1)
  const query = (service) =>
    journal({
      today,
      fees,
      service,
      history: [{ date: today, read: 6000, listen: 1 }],
      period: 'month',
    }).summary
  const total = query('')
  assert.equal(total.language, 9000000)
  assert.equal(total.voice, 11000000)
  assert.equal(total.other, 1000000)
  assert.equal(total.cost, 21000000)
  assert.equal(query('kind:language').cost, total.language)
  assert.equal(query('kind:voice').cost, total.voice)
  assert.equal(query('openai').cost, 5000000)
  assert.equal(query(options.find((o) => o.label === 'OpenAI 兼容 · A').value).cost, 2000000)
  assert.equal(query('kind:voice').pending, 7000000)
  assert.equal(query('kind:voice').read, 6000)
  assert.equal(query('kind:language').active, 1)
})

test('period controls cross calendar boundaries and stop at the current period', () => {
  const today = '2024-03-31'
  assert.equal(movePeriod(today, today, 'month', -1), '2024-02-01')
  assert.equal(movePeriod('2024-02-29', today, 'month', 1), today)
  assert.equal(movePeriod('2024-01-01', today, 'week', -1), '2023-12-25')
  assert.equal(movePeriod('2024-02-29', today, 'year', -1), '2023-01-01')
  assert.equal(movePeriod('2024-03-04', today, 'rolling', -1), '2024-02-26')
  assert.equal(movePeriod('2024-02-29', today, 'day', 0), today)
  assert.equal(movePeriod('2024-03-25', today, 'week', 1), null)
  assert.equal(movePeriod(today, today, 'all', -1), null)
  assert.equal(movePeriod('0001-01-01', today, 'year', -1), null)
})

test('selection and MP3 planning disambiguate editions, find authors and keep selections beyond the first page', () => {
  const books = Array.from({ length: 404 }, (_, i) => ({ id: i + 1, title: '航记' }))
  Object.assign(books[403], { author: 'Hsu', series: '远海', volume: 3, hidden: true })
  const rows = bookChoices(books)
  const options = bookOptions(rows, 404)
  assert.equal(options.length, 201)
  assert.equal(options.at(-1).id, 404)
  assert.notEqual(options[0].title, options[1].title)
  assert.equal(compressionPage(rows, 'ＨＳＵ', 0).items[0].id, 404)
  assert.equal(compressionPage(rows, '远海', 0).items[0].id, 404)
  const labels = new Map(rows.map(({ id, title }) => [id, title]))
  const plan = compressionRows(
    [{ book: 404, bookTitle: '航记', chapter: 3, bytes: 10, extra: 1, count: 1, copies: 0 }],
    null,
    labels,
  )
  assert.match(plan[0].title, /已隐藏/)
  assert.equal(compressionPage(plan, 'hsu', 0).items[0].entries[0].book, 404)
})

test('phone reader behavior, pacing, loudness and script preferences use typed bounded options only', async () => {
  const project = async (input) => (await mobilePreferences(input)).settings
  const active = await project({
    reader: { systemBrightness: false, brightness: 3, timeout: 4, select: false },
    listen: { pacing: 1, align: true },
    pronunciation: false,
    rhythm: true,
  })
  assert.equal(active.readerBrightness, 10)
  assert.equal(active.readerAwake, true)
  assert.equal(active.readerAwakeMinutes, '10')
  assert.equal(active.readerControls.select, false)
  assert.equal(active.levelVoice, true)
  assert.equal(active.gapMode, 'compact')
  assert.equal(active.gapMs, 225)
  assert.equal(active.pronunciation, false)
  assert.equal(active.rhythm, true)
  const separate = await project({ reader: { appearanceMode: 1 }, listen: { playerTheme: 2 } })
  assert.equal(separate.theme, 'dark')
  assert.equal(separate.readerMode, 'day')
  for (const [timeout, on, minutes] of [
    [0, false, '0'],
    [3, true, '5'],
    [5, true, '0'],
  ]) {
    const from = await project({ reader: { timeout, systemBrightness: true, brightness: 20 } })
    assert.equal(from.readerBrightness, 100)
    assert.equal(from.readerAwake, on)
    assert.equal(from.readerAwakeMinutes, minutes)
  }
  const explicit = await project({ listen: { minimumGap: 325, pacing: 1 } })
  assert.equal(explicit.gapMs, 325)
  assert.equal(explicit.gapMode, 'custom')
  assert.deepEqual(
    await project({ pronunciation: 'yes', rhythm: 2, listen: { pacing: 99, align: 'yes' } }),
    {},
  )
})
