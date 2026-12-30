import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { mkdir, mkdtemp, readFile, readdir, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { createBackup } from '../shell/backup.cjs'
import { mobilePreferences } from '../shell/backup-settings.cjs'
import { defaultProfile } from '../ui/reader-theme.mjs'

const digest = (bytes) => createHash('sha256').update(bytes).digest('hex')
const read = async (folder, name) => JSON.parse(await readFile(join(folder, name), 'utf8'))
const usage = { version: 1, days: { '2026-01-02': { 2: [1200, 5800] } } }
const labels = [{ id: 'speaker_1', label: '溪水', hidden: true }]
const marker = 'private-fixture-omitted'

test('mobile presentation values are projected without credentials, device paths or unavailable assets', async () => {
  const theme = defaultProfile(2)
  theme.display.image = true
  theme.display.font = 4
  const { settings, themes } = await mobilePreferences({
    reader: {
      day: 2,
      night: 6,
      appearanceMode: 2,
      speakerMode: 1,
      turn: 3,
      shared: false,
      font: 4,
      'style.6.size': 24,
      'style.2.size': 999,
      'ink.2': -16777216,
      'paper.2': -1,
      fontPath: marker,
    },
    listen: { speed: 1.25, minimumGap: 320, playerTheme: 2, backSeconds: 999, key: marker },
    shelf: { grid: true, sort: 2 },
    unfilteredBooks: [
      'book:8',
      'series:日记',
      'book:-1',
      'series:sk-fixture',
      'series:https://local.example',
    ],
    themes: [theme, { ...theme, name: 'sk-invalid' }],
    account: marker,
  })
  assert.equal(settings.readerStyle.slots[2].ink, '#000000')
  assert.equal(settings.readerStyle.slots[2].paper, '#FFFFFF')
  assert.equal(settings.readerStyle.slots[2].display.size, 21)
  assert.equal(settings.size, 24)
  assert.equal(settings.font, 'system')
  assert.equal(settings.speed, 1.25)
  assert.equal(settings.gapMs, 320)
  assert.deepEqual((await mobilePreferences({ listen: { minimumGap: 0 } })).settings, {
    gapMs: 0,
    gapMode: 'raw',
  })
  assert.equal(settings.flow, 'scrolled')
  assert.equal(settings.readerMode, 'night')
  assert.equal(settings.readerSpeaker, 'roles')
  assert.equal(settings.sort, 'name')
  assert.equal(settings.layout, 'grid')
  assert.ok(!('rewindSec' in settings))
  assert.deepEqual(settings.unfilteredBooks, ['book:8', 'series:日记'])
  assert.deepEqual(themes, [defaultProfile(2)])
  assert.ok(!JSON.stringify({ settings, themes }).includes(marker))
  assert.deepEqual(await mobilePreferences({}), { settings: {}, themes: [] })
})

test('phone assets can only refer to verified files created for this migration', async () => {
  const font = digest(Buffer.from('font')),
    paper = digest(Buffer.from('paper'))
  const theme = defaultProfile(4)
  theme.display.image = true
  theme.display.font = 4
  const input = {
    reader: { font: 4, 'image.3': true, day: 3 },
    themes: [theme],
    readerAssetFont: font,
    readerAssetPaper: paper,
  }
  const unverified = await mobilePreferences(input, { font: '../' + font, paper: marker })
  assert.equal(unverified.settings.readerAssetPaper, undefined)
  assert.equal(unverified.settings.readerAssetFont, undefined)
  assert.equal(unverified.settings.readerStyle.slots[3].display.image, false)
  assert.equal(unverified.themes[0].display.font, 0)
  const { settings, themes } = await mobilePreferences(input, { font, paper })
  assert.equal(settings.readerAssetFont, font)
  assert.equal(settings.readerAssetPaper, paper)
  assert.equal(settings.font, 'local')
  assert.equal(settings.readerStyle.slots[3].display.image, true)
  assert.equal(settings.readerStyle.slots[4].display.image, false)
  assert.equal(themes[0].display.font, 4)
  assert.equal(themes[0].display.image, true)
})

test('mobile zones, auto-turn and language defaults are bounded, with no input routes or consent', async () => {
  const { settings } = await mobilePreferences({
    reader: {
      tap: true,
      autoTime: 30,
      zone0: 9,
      zone1: 7,
      zone2: 100,
      zone4: 9,
      zone7: -1,
      key12: 3,
    },
    languages: {
      1: { narrator: '', dialogue: 'Japanese', model: marker, consent: true },
      2: { narrator: marker, dialogue: 'Japanese' },
      3: { narrator: '', dialogue: '' },
      '9007199254740993': { narrator: '', dialogue: 'English' },
      [marker]: { narrator: 'French', dialogue: '' },
    },
  })
  assert.deepEqual(settings.readerControls, {
    enabled: true,
    interval: 30,
    edge: 22,
    zones: [9, 7, 2, 0, 1, 2, 0, 2, 2],
    bindings: {},
  })
  assert.deepEqual(settings.languages, { 1: { narrator: '', dialogue: 'Japanese' } })
  const many = Object.fromEntries(
    Array.from({ length: 2500 }, (_, i) => [i + 1, { narrator: 'English', dialogue: 'Japanese' }]),
  )
  const large = await mobilePreferences({ reader: { tap: false, autoTime: 300 }, languages: many })
  assert.ok(Buffer.byteLength(JSON.stringify(large.settings)) < 64 * 1024)
  assert.equal(large.settings.readerControls.enabled, false)
  assert.equal(large.settings.readerControls.interval, 14)
})

async function setup(portableCharges) {
  const build = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(build, { recursive: true })
  const parent = await mkdtemp(join(build, 'backup-prefs-'))
  const directory = join(parent, 'active')
  const assets = join(directory, 'reader-assets')
  await mkdir(assets, { recursive: true })
  await writeFile(join(directory, 'services.json'), marker)
  const store = async (bytes, extension) => {
    const id = digest(bytes)
    await writeFile(join(assets, id + extension), bytes)
    return id
  }
  const font = await store(Buffer.concat([Buffer.from('OTTO'), Buffer.alloc(8)]), '.font')
  const paper = await store(Buffer.from([255, 216, 255, 217]), '.jpg')
  await store(Buffer.from(marker), '.font')
  const settings = {
    theme: 'dark',
    size: 26,
    font: 'local',
    speed: 1.75,
    readerAssetFont: font,
    readerAssetPaper: paper,
    readerControls: { enabled: true, zones: [6, 1, 9], bindings: { KeyK: 5, [marker]: 9 } },
    languages: { 8: { narrator: 'English', dialogue: '', model: marker } },
    unfilteredBooks: ['book:8'],
    readerStyle: {
      shared: true,
      common: { size: 26, metadata: marker },
      slots: { 0: defaultProfile(0), 8: marker },
      quick: { size: 26, font: 'local', metadata: marker },
    },
    temporaryVoice: marker,
    keyFile: marker,
    endpoint: marker,
    diagnostics: marker,
    production: marker,
  }
  const calls = []
  const themes = [defaultProfile(2)]
  const request = async (method, params) => {
    calls.push(method)
    if (method === 'library') return { settings }
    if (method === 'workState') {
      assert.equal(params.name, 'themes')
      if (params.data) themes.splice(0, themes.length, ...params.data.themes)
      return { themes }
    }
    if (method === 'snapshot') {
      const data = { books: 2, versions: [] }
      await writeFile(params.path, JSON.stringify(data), { flag: 'wx' })
      return data
    }
    if (method === 'verifySnapshot') return JSON.parse(await readFile(params.path, 'utf8'))
    assert.equal(method, 'applyBackupSettings')
    if (!params.create) await readFile(params.path)
    await writeFile(
      params.path,
      JSON.stringify({ settings: params.settings, themes: params.themes, create: params.create }),
      { flag: params.create ? 'wx' : 'w' },
    )
    return { ok: true }
  }
  const choices = []
  const approvals = []
  const dialog = {
    showOpenDialog: async () => ({ filePaths: choices.splice(0, 1) }),
    showMessageBox: async (_, opts) => {
      assert.equal(opts.defaultId, 0)
      assert.equal(opts.cancelId, 0)
      return { response: approvals.shift() }
    },
  }
  const backup = createBackup({
    directory,
    request,
    dialog,
    window: () => null,
    flushStats: async () => {
      calls.push('flush')
      await writeFile(
        join(directory, 'usage.json'),
        JSON.stringify({ ...usage, diagnostics: marker }),
      )
    },
    portableCharges,
    portableLabels: async () => {
      calls.push('labels')
      return [
        { ...labels[0], owner: marker },
        { id: 'invalid/name', label: marker },
        { id: 'speaker_2', label: 'sk-' + marker },
      ]
    },
  })
  return { directory, parent, backup, calls, choices, approvals, font, paper, themes }
}

test('fee history survives scoped library transfer without service profiles, request details or current holds', async () => {
  const { Services } = await import('../shell/services.cjs')
  const { journal } = await import('../ui/stats-period.mjs')
  const { displayCost } = await import('../ui/stats-charges.mjs')
  const { portable } = await import('../shell/services-usage.cjs')
  const row = {
    book: 2,
    day: '2026-01-02',
    kind: 'chat',
    protocol: 'deepseek',
    model: 'test',
    band: 'peak',
    batchId: marker,
    unit: 'tokens',
    calls: 1,
    spend: 200000,
    minimum: 150000,
    units: 5,
    input: 3,
    output: 2,
    cached: 1,
    written: 0,
    reported: 1,
    local: 0,
    unknown: 0,
    characters: 0,
    pending: 0,
    headers: marker,
  }
  const { parent, backup, choices } = await setup(async () => portable([row]))
  choices.push(parent)
  const saved = await backup.create({ scope: 'library', stats: true })
  assert.ok(!JSON.stringify(await read(saved.path, 'usage.json')).includes(marker))
  choices.push(saved.path, parent)
  const restored = await backup.restore()
  const services = new Services(restored.path)
  const state = await services.call({ op: 'state' })
  assert.equal(state.chat, null)
  assert.equal(state.usage.spend, 0)
  const { rows } = await services.call({ op: 'usage', book: 2 })
  assert.equal(rows.length, 1)
  assert.equal(rows[0].minimum, 0.15)
  assert.equal(rows[0].spend, 0.2)
  const { summary } = journal({ today: row.day, fees: rows, period: 'day' })
  assert.equal(displayCost(summary), '0.15 元 至 0.2 元')
  assert.equal((await services.portableCharges()).length, 1)
  assert.throws(() => portable([{ ...row, minimum: 300000 }]))
  assert.equal(portable([{ ...row, model: 'https://example.invalid' }])[0].model, '其他模型')
})
test('full backup projects themes, reader assets, labels and usage without secrets or unrelated resources', async () => {
  const { directory, parent, backup, choices, font, paper } = await setup()
  choices.push(parent)
  const saved = await backup.create({ scope: 'all', stats: true })
  assert.equal(saved.stats, true)
  const prefs = await read(saved.path, 'preferences.json')
  assert.equal(JSON.stringify(prefs).includes(marker), false)
  assert.deepEqual(prefs.labels, labels)
  assert.deepEqual(prefs.themes, [defaultProfile(2)])
  assert.equal(prefs.settings.readerStyle.slots[0].name, defaultProfile(0).name)
  assert.deepEqual(prefs.settings.readerControls.bindings, { KeyK: 5 })
  assert.deepEqual(prefs.settings.languages, { 8: { narrator: 'English', dialogue: '' } })
  assert.deepEqual(prefs.settings.unfilteredBooks, ['book:8'])
  assert.deepEqual(await read(saved.path, 'usage.json'), usage)
  assert.deepEqual(
    (await readdir(join(saved.path, 'reader-assets'))).sort(),
    [font + '.font', paper + '.jpg'].sort(),
  )
  choices.push(saved.path, parent)
  const restored = await backup.restore()
  assert.equal(restored.bytes, saved.bytes)
  const db = await read(restored.path, 'library.sqlite')
  assert.equal(db.create, false)
  assert.deepEqual(db.settings, prefs.settings)
  assert.deepEqual(await read(restored.path, 'usage.json'), usage)
  const services = await read(restored.path, 'services.json')
  assert.equal(services.speech, null)
  assert.equal(services.chat, null)
  assert.deepEqual(services.importedMossLabels, labels)
  assert.equal(await readFile(join(directory, 'services.json'), 'utf8'), marker)
  for (const id of [font + '.font', paper + '.jpg']) {
    const bytes = await readFile(join(restored.path, 'reader-assets', id))
    assert.equal(digest(bytes), id.split('.')[0])
  }
})

test('preferences can be restored to a new empty library or merged after native confirmation', async () => {
  const { directory, parent, backup, choices, approvals, calls, themes } = await setup()
  choices.push(parent)
  const saved = await backup.create({
    scope: 'settings',
    stats: true,
    audio: true,
    labels: false,
    font: false,
    paper: false,
  })
  assert.deepEqual(calls, ['library', 'workState'])
  assert.deepEqual((await readdir(saved.path)).sort(), ['preferences.json', 'tingmo.json'])
  assert.equal(saved.audio, false)
  assert.equal(saved.stats, false)
  assert.equal(saved.books, 0)
  const { settings } = await read(saved.path, 'preferences.json')
  assert.equal(settings.font, 'serif')
  assert.equal(settings.readerAssetFont, undefined)
  assert.equal(settings.readerAssetPaper, undefined)
  assert.equal(settings.languages, undefined)
  assert.equal(settings.unfilteredBooks, undefined)
  assert.equal(settings.readerControls.zones[0], 6)
  choices.push(saved.path, parent)
  const restored = await backup.restore()
  assert.deepEqual(await readdir(restored.path), ['library.sqlite'])
  assert.equal((await read(restored.path, 'library.sqlite')).create, true)
  themes.splice(0, 1, defaultProfile(0))
  choices.push(saved.path, saved.path)
  approvals.push(0, 1)
  assert.equal(await backup.restore({ settingsOnly: true }), null)
  assert.deepEqual(themes, [defaultProfile(0)])
  const merged = await backup.restore({ settingsOnly: true })
  assert.deepEqual(merged.settings, settings)
  assert.equal(merged.themes, 1)
  assert.equal(merged.assets, 0)
  assert.deepEqual(themes, [defaultProfile(0), defaultProfile(2)])
  assert.equal(await readFile(join(directory, 'services.json'), 'utf8'), marker)
})

test('applying preferences from a full backup never changes book-specific language or filtering', async () => {
  const { parent, backup, choices, approvals } = await setup()
  choices.push(parent)
  const saved = await backup.create({ scope: 'all' })
  choices.push(saved.path)
  approvals.push(1)
  const merged = await backup.restore({ settingsOnly: true })
  assert.equal(merged.settings.languages, undefined)
  assert.equal(merged.settings.unfilteredBooks, undefined)
  assert.equal(merged.settings.readerControls.zones[0], 6)
})

test('corrupt assets, settings and statistics never publish a library file or bypass confirmation', async () => {
  const { parent, backup, choices, approvals, font } = await setup()
  for (const file of ['preferences.json', 'usage.json', join('reader-assets', font + '.font')]) {
    choices.push(parent)
    const saved = await backup.create({ scope: 'all', stats: true })
    await writeFile(join(saved.path, file), Buffer.alloc(20, 1))
    choices.push(saved.path, parent)
    await assert.rejects(backup.restore(), /校验|损坏/)
    if (file !== 'usage.json') {
      choices.push(saved.path)
      approvals.push(1)
      await assert.rejects(backup.restore({ settingsOnly: true }), /校验|损坏/)
      assert.equal(approvals.pop(), 1)
    }
  }
  const failed = (await readdir(parent)).filter((v) => v.startsWith('听墨恢复-'))
  assert.equal(failed.length, 3)
  for (const folder of failed)
    assert.equal((await readdir(join(parent, folder))).includes('library.sqlite'), false)
})

test('library-only export skips all optional sources, reads v1 manifests and refuses unsafe destinations', async () => {
  const { parent, directory, backup, choices, calls } = await setup()
  await assert.rejects(backup.create({ scope: 'invalid' }), /范围/)
  choices.push(parent)
  const saved = await backup.create({ scope: 'library', stats: false })
  assert.deepEqual(calls, ['snapshot'])
  choices.push(saved.path)
  await assert.rejects(backup.restore({ settingsOnly: true }), /没有可单独导入/)
  const manifest = await read(saved.path, 'tingmo.json')
  await writeFile(
    join(saved.path, 'tingmo.json'),
    JSON.stringify({
      ...manifest,
      version: 1,
      scope: undefined,
      usage: undefined,
      preferences: undefined,
    }),
  )
  choices.push(saved.path, parent)
  const restored = await backup.restore()
  assert.equal(restored.books, 2)
  assert.equal(restored.settings, false)
  assert.equal(await backup.restore({ android: true, path: directory }), null)
  choices.push(join(saved.path, 'tingmo.json'))
  await assert.rejects(backup.restore({ android: true }), /有效 ZIP/)
  const zip = join(parent, 'fixture.zip')
  await writeFile(zip, 'synthetic')
  choices.push(zip, directory)
  await assert.rejects(backup.restore({ android: true }), /当前书库/)
})
