'use strict'

const { createHash } = require('node:crypto')
const { mkdir, lstat, readFile, writeFile } = require('node:fs/promises')
const { join } = require('node:path')
const { createReaderFiles } = require('./reader-files.cjs')
const { mobileServiceDefaults } = require('./services.cjs')

const { portable } = require('./services-usage.cjs')
const { validUndatedRead } = require('./stats-history.cjs')
const digest = (bytes) => createHash('sha256').update(bytes).digest('hex')
const version = /^[a-f0-9]{64}$/
const exclusive = { flag: 'wx', mode: 0o600, flush: true }
const valid = (value) => {
  if (!value) throw Error('偏好、阅读资源或统计文件校验失败。')
}
const numeric =
  (min, max, fractional = false) =>
  (n) =>
    (fractional ? Number.isFinite(n) : Number.isInteger(n)) && n >= min && n <= max
const oneOf =
  (...values) =>
  (v) =>
    values.includes(v)
const bool = (v) => typeof v === 'boolean'

// Only local display and player settings. No raw configuration objects, paths,
// profile IDs, hosted voices, service credentials, job state or consent tokens.
const schema = {
  batchLimit: (v) => Number.isFinite(v) && v >= 0 && v <= 10000,
  batchAhead: oneOf(0, 1, 2, 3, 4, 5),
  theme: oneOf('light', 'dark', 'system'),
  backdrop: oneOf('auto', '0', '1', '2', '3', '4', '5'),
  layout: oneOf('grid', 'list'),
  shelfColumns: oneOf('auto', '2', '3', '4', '5', '6', '7', '8', '9', '10'),
  sort: oneOf(
    'manual',
    'recent',
    'name',
    'listen',
    'progress',
    'series',
    'added',
    'author',
    'length',
    'ready',
  ),
  font: oneOf('system', 'serif', 'sans', 'mono', 'local'),
  size: numeric(12, 44),
  leading: numeric(1, 4, true),
  readerDay: numeric(0, 4),
  readerBrightness: numeric(10, 100),
  readerAwakeMinutes: oneOf('0', '1', '3', '5', '10'),
  temporaryPitch: numeric(0.5, 2, true),
  readerNight: numeric(5, 6),
  readerMode: oneOf('auto', 'day', 'night'),
  readerSpeaker: oneOf('off', 'roles', 'all'),
  flow: oneOf('scrolled', 'paginated'),
  paper: oneOf('default', 'ivory', 'mist', 'night'),
  speed: oneOf(0.75, 1, 1.25, 1.5, 1.75, 2),
  temporarySpeed: oneOf(0.5, 0.75, 1, 1.25, 1.5, 1.75, 2),
  temporaryChunk: numeric(40, 1000),
  volume: numeric(0, 100),
  rate: numeric(-5, 5),
  rewindSec: oneOf(5, 10, 15, 30, 60),
  forwardSec: oneOf(5, 10, 15, 30, 60),
  gapMs: numeric(0, 1000),
  gapMode: oneOf('auto', 'script', 'raw', 'compact', 'natural', 'relaxed', 'custom'),
  sleepRewind: oneOf(0, 5, 10, 15),
  sampleRate: oneOf('24000', '44100', '48000'),
  encoding: oneOf('自动', 'UTF-8', 'GB18030', 'UTF-16LE', 'UTF-16BE', 'GBK', 'Big5', 'Shift_JIS'),
}
for (const key of [
  'shelfReverse',
  'seriesFolders',
  'collapseExtras',
  'reduced',
  'resume',
  'sleepFade',
  'spread',
  'autoSeries',
  'seriesContinuous',
  'continuous',
  'chapterButtons',
  'skipLongSilence',
  'expression',
  'unquoted',
  'pronunciation',
  'rhythm',
  'directorReview',
  'keepAwake',
  'continuousReading',
  'readerAwake',
  'pageDrag',
  'compressAudio',
  'levelVoice',
])
  schema[key] = bool
const pick = (source, checks) =>
  Object.fromEntries(
    Object.entries(checks)
      .filter(([k, check]) => check(source?.[k]))
      .map(([k]) => [k, source[k]]),
  )

function labelSafe(name) {
  valid(!/(?:sk-|bearer\s|[a-z0-9_-]{28,})/iu.test(name))
}

// A numeric book identifier is meaningful only inside the corresponding restored library.
// Leave some of DesktopApi's 64 KiB settings budget free for later local changes.
function projectBookSettings(raw, values) {
  let remaining = 48 * 1024 - Buffer.byteLength(JSON.stringify(values))
  const target = oneOf(
    '',
    'Chinese',
    'English',
    'Japanese',
    'Korean',
    'French',
    'German',
    'Spanish',
    'Russian',
  )
  const languages = {}
  if (raw?.languages && typeof raw.languages === 'object' && !Array.isArray(raw.languages)) {
    for (const [id, row] of Object.entries(raw.languages)) {
      if (!/^[1-9][0-9]{0,15}$/.test(id) || !Number.isSafeInteger(Number(id))) continue
      const { narrator, dialogue } = row || {}
      if (!target(narrator) || !target(dialogue) || (!narrator && !dialogue)) continue
      const entry = { narrator, dialogue }
      remaining -= id.length + JSON.stringify(entry).length + 4
      if (remaining < 0) break
      languages[id] = entry
    }
  }
  if (Object.keys(languages).length) values.languages = languages
  const unfiltered = new Set()
  if (Array.isArray(raw?.unfilteredBooks)) {
    for (const value of raw.unfilteredBooks) {
      if (
        typeof value !== 'string' ||
        unfiltered.has(value) ||
        !/^(?:book:[1-9][0-9]{0,15}|series:[^\p{Cc}]{1,80})$/u.test(value) ||
        /(?:sk-|bearer\s|[a-z0-9_-]{28,}|[a-z]:[\\/]|\\\\|:\/\/)/iu.test(value)
      )
        continue
      remaining -= Buffer.byteLength(JSON.stringify(value)) + 1
      if (remaining < 0) break
      unfiltered.add(value)
    }
  }
  if (unfiltered.size) values.unfilteredBooks = [...unfiltered]
}

async function project(
  settings,
  themes,
  labels,
  { font = true, paper = true, books = false } = {},
) {
  const { fieldSpec, checkProfile, checkProfiles } = await import('../ui/reader-theme.mjs')
  const values = pick(settings, schema)
  const controls = settings?.readerControls
  if (controls && typeof controls === 'object' && !Array.isArray(controls)) {
    const { controlPrefs } = await import('../ui/reader-controls.mjs')
    const bindings = controls.bindings
    values.readerControls = controlPrefs({
      ...controls,
      bindings:
        bindings && typeof bindings === 'object' && !Array.isArray(bindings) ? bindings : {},
    })
  }
  const slots = {}
  const style = settings?.readerStyle
  if (style?.slots) {
    for (let i = 0; i <= 6; i++) {
      if (!style.slots[i]) continue
      const profile = checkProfile(style.slots[i])
      labelSafe(profile.name)
      slots[i] = profile
    }
    const checks = Object.fromEntries(
      Object.entries(fieldSpec).map(([key, spec]) => [
        key,
        typeof spec === 'boolean' ? bool : numeric(spec[0], spec[1]),
      ]),
    )
    values.readerStyle = {
      shared: style.shared !== false,
      slots,
      common: pick(style.common, checks),
      quick: pick(style.quick, { size: schema.size, font: schema.font, leading: schema.leading }),
    }
  }
  for (const [key, keep] of [
    ['readerAssetFont', font],
    ['readerAssetPaper', paper],
  ]) {
    const id = settings?.[key]
    if (!keep || !id) continue
    valid(typeof id === 'string' && version.test(id))
    values[key] = id
  }
  if (!values.readerAssetFont && values.font === 'local') values.font = 'serif'
  if (books) projectBookSettings(settings, values)
  const checked = checkProfiles(themes)
  for (const theme of checked) labelSafe(theme.name)
  return {
    version: 1,
    settings: values,
    themes: checked,
    labels: mobileServiceDefaults(labels).importedMossLabels,
  }
}

async function readJSON(directory, name, max, hash, optional = false) {
  const path = join(directory, name)
  const info = await lstat(path).catch((error) => {
    if (error.code !== 'ENOENT' || !optional) throw error
    return null
  })
  if (!info) return null
  valid(info.isFile() && info.size > 0 && info.size <= max)
  const bytes = await readFile(path)
  valid(bytes.length === info.size && (!hash || digest(bytes) === hash))
  return { data: JSON.parse(bytes.toString('utf8')), length: bytes.length }
}

function days(data) {
  const output = { version: 1, days: {} }
  valid(
    data?.version === 1 && data.days && typeof data.days === 'object' && !Array.isArray(data.days),
  )
  valid(validUndatedRead(data.undatedRead))
  if (data.undatedRead) output.undatedRead = data.undatedRead
  for (const [date, items] of Object.entries(data.days)) {
    const time = new Date(date + 'T00:00:00Z')
    valid(
      /^\d{4}-\d{2}-\d{2}$/.test(date) &&
        Number.isFinite(time.getTime()) &&
        time.toISOString().startsWith(date),
    )
    valid(items && typeof items === 'object' && !Array.isArray(items))
    output.days[date] = {}
    for (const [book, times] of Object.entries(items)) {
      valid(/^[1-9]\d*$/.test(book) && Number.isSafeInteger(Number(book)))
      valid(
        Array.isArray(times) &&
          times.length === 2 &&
          times.every((v) => Number.isSafeInteger(v) && v >= 0),
      )
      output.days[date][book] = times
    }
  }
  return output
}

async function assetList(directory, settings) {
  const list = []
  const reader = createReaderFiles({ directory })
  for (const [kind, id] of [
    ['font', settings.readerAssetFont],
    ['paper', settings.readerAssetPaper],
  ]) {
    if (!id) continue
    const { bytes } = await reader({ action: 'load', kind, id })
    valid(bytes.length >= (kind === 'font' ? 12 : 4))
    list.push({ kind, id, bytes })
  }
  return list
}

async function installAssets(target, list) {
  if (!list.length) return
  const directory = join(target, 'reader-assets')
  try {
    await mkdir(directory, { mode: 0o700 })
  } catch (error) {
    if (error.code !== 'EEXIST') throw error
  }
  valid((await lstat(directory)).isDirectory())
  for (const { kind, id, bytes } of list) {
    const filename = id + (kind === 'font' ? '.font' : '.jpg')
    try {
      await writeFile(join(directory, filename), bytes, exclusive)
    } catch (error) {
      if (error.code !== 'EEXIST') throw error
      await createReaderFiles({ directory: target })({ action: 'load', kind, id })
    }
  }
}

function backupSettings({
  directory,
  request,
  dialog,
  window,
  flushStats,
  portableLabels,
  portableCharges,
}) {
  const prefsFile = 'preferences.json',
    statsFile = 'usage.json'
  async function save(target, scope, params) {
    let extra = 0,
      preferences = null,
      usage = null
    const write = async (file, object, limit) => {
      const bytes = Buffer.from(JSON.stringify(object))
      valid(bytes.length <= limit)
      await writeFile(join(target, file), bytes, exclusive)
      extra += bytes.length
      return digest(bytes)
    }
    if (scope !== 'library') {
      const { settings } = await request('library', {})
      const { themes = [] } = await request('workState', { name: 'themes' })
      const labels = params.labels === false ? [] : (await portableLabels?.()) || []
      const local = await project(settings, themes, labels, {
        books: scope === 'all',
        font: params.font !== false,
        paper: params.paper !== false,
      })
      const assets = await assetList(directory, local.settings)
      await installAssets(target, assets)
      for (const item of assets) extra += item.bytes.length
      preferences = await write(prefsFile, local, 8 * 1024 ** 2)
    }
    if (scope !== 'settings' && params.stats === true) {
      await flushStats?.()
      const records = await readJSON(directory, statsFile, 32 * 1024 ** 2, null, true)
      usage = await write(
        statsFile,
        {
          ...days(records?.data ?? { version: 1, days: {} }),
          ...(portableCharges ? { charges: await portableCharges() } : {}),
        },
        32 * 1024 ** 2,
      )
    }
    return { preferences, usage, extra }
  }
  async function read(source, manifest, books = false) {
    valid(manifest.version === 2 && manifest.preferences)
    const { data, length } = await readJSON(source, prefsFile, 8 * 1024 ** 2, manifest.preferences)
    valid(data?.version === 1)
    const local = await project(data.settings, data.themes, data.labels, { books })
    const assets = await assetList(source, local.settings)
    return { ...local, assets, length: length + assets.reduce((n, a) => n + a.bytes.length, 0) }
  }
  async function restore(source, target, manifest, db) {
    let extra = 0
    const services = mobileServiceDefaults()
    if (manifest.usage) {
      const usage = await readJSON(source, statsFile, 32 * 1024 ** 2, manifest.usage)
      services.history = portable(usage.data.charges)
      await writeFile(join(target, statsFile), JSON.stringify(days(usage.data)), exclusive)
      extra += usage.length
    }
    if (manifest.preferences) {
      const { settings, themes, assets, labels, length } = await read(
        source,
        manifest,
        manifest.scope === 'all',
      )
      await installAssets(target, assets)
      if (labels.length) services.importedMossLabels = labels
      await request('applyBackupSettings', {
        path: db,
        create: manifest.scope === 'settings',
        settings,
        themes,
      })
      extra += length
    }
    if (services.history?.length || services.importedMossLabels?.length)
      await writeFile(join(target, 'services.json'), JSON.stringify(services), exclusive)
    return extra
  }
  async function apply(source, manifest) {
    if (manifest.version !== 2 || !manifest.preferences)
      throw Error('此备份没有可单独导入的本地偏好。')
    const { settings, themes, assets } = await read(source, manifest)
    const { mergeThemes } = await import('../ui/reader-theme.mjs')
    const { themes: prior = [] } = await request('workState', { name: 'themes' })
    const merged = mergeThemes(prior, themes)
    const added = merged.length - prior.length
    const choice = await dialog.showMessageBox(window(), {
      type: 'question',
      title: '导入本地偏好',
      message: '将备份中的偏好应用到当前桌面？',
      detail:
        '将停止播放，更新显示、阅读和收听偏好，合并 ' +
        themes.length +
        ' 套阅读主题，导入 ' +
        assets.length +
        ' 个阅读资源。保留书籍、录音、统计、音色和服务设置。',
      defaultId: 0,
      cancelId: 0,
      buttons: ['取消', '应用偏好'],
      noLink: true,
    })
    if (choice.response !== 1) return null
    await installAssets(directory, assets)
    if (added) await request('workState', { name: 'themes', data: { themes: merged } })
    return { settings, themes: added, assets: assets.length }
  }
  return { save, restore, apply }
}

// Mobile backups contain ordinary presentation fields, separate from the optional
// service archive. Convert only supported ranges, then run the desktop validators.
async function mobilePreferences(raw, readerAssets = {}) {
  const { applyStyle, defaultProfile, fieldSpec, checkProfile } =
    await import('../ui/reader-theme.mjs')
  const { reader = {}, listen = {}, shelf = {} } = raw
  // These IDs are created by the archive bridge after validating content. Never resolve an ID
  // or path from the preferences bundled by the phone.
  const asset = (id) => (typeof id === 'string' && version.test(id) ? id : undefined)
  const fontId = asset(readerAssets.font)
  const paperId = asset(readerAssets.paper)
  // Pacing.times gives explicit minimumGap priority over the older punctuation presets.
  const gapMode = numeric(0, 1000)(listen.minimumGap)
    ? listen.minimumGap === 0
      ? 'raw'
      : 'custom'
    : numeric(0, 3)(listen.pacing)
      ? ['raw', 'compact', 'natural', 'relaxed'][listen.pacing]
      : undefined
  const gapMs =
    gapMode && gapMode !== 'custom'
      ? (await import('../ui/player-timeline.mjs')).gapPresets[gapMode]
      : listen.minimumGap
  const settings = {
    readerAssetFont: fontId,
    readerAssetPaper: paperId,
    unquoted: raw.unquoted,
    pronunciation: raw.pronunciation,
    rhythm: raw.rhythm,
    layout: bool(shelf.grid) ? (shelf.grid ? 'grid' : 'list') : undefined,
    shelfReverse: shelf.desc,
    shelfColumns: [2, 3, 4].includes(shelf.columns)
      ? String(shelf.columns)
      : shelf.columns === 0
        ? 'auto'
        : undefined,
    sort: ['recent', 'added', 'name', 'author', 'length', 'ready', 'manual'][shelf.sort],
    speed: listen.speed,
    expression: listen.expression,
    levelVoice: listen.align,
    skipLongSilence: listen.skipLongSilence,
    rewindSec: listen.backSeconds,
    forwardSec: listen.forwardSeconds,
    gapMs,
    gapMode,
    spread: reader.spread,
    continuousReading: reader.continuous,
    theme: ['system', 'light', 'dark'][listen.playerTheme],
  }
  const themes = []
  for (const item of raw.themes || []) {
    try {
      const theme = checkProfile(item)
      labelSafe(theme.name)
      if (!paperId) theme.display.image = false
      if (!fontId && theme.display.font === 4) theme.display.font = 0
      if (themes.length < 40 && !themes.some((t) => t.name === theme.name)) themes.push(theme)
    } catch {
      // A newer unsupported theme should not prevent recovery of the books.
    }
  }
  if (Object.keys(reader).length) {
    if (reader.systemBrightness === false)
      settings.readerBrightness = numeric(2, 100)(reader.brightness)
        ? Math.max(10, reader.brightness)
        : 52
    else if (reader.systemBrightness === true) settings.readerBrightness = 100
    if (numeric(0, 5)(reader.timeout)) {
      settings.readerAwake = reader.timeout > 0
      settings.readerAwakeMinutes = ['0', '1', '3', '5', '10', '0'][reader.timeout]
    }
    const zones = Array.from({ length: 9 }, (_, i) => reader['zone' + i])
    if (
      bool(reader.tap) ||
      bool(reader.select) ||
      reader.autoTime !== undefined ||
      zones.some((v) => v !== undefined)
    ) {
      settings.readerControls = {
        enabled: reader.tap !== false,
        select: reader.select,
        interval: reader.autoTime,
        zones,
      }
    }
    const slot = (v, min, max, other) => (numeric(min, max)(v) ? v : other)
    const day = slot(reader.day, 0, 4, slot(reader.theme, 0, 4, 0))
    const night = slot(reader.night, 5, 6, slot(reader.theme, 5, 6, 5))
    const mode = ['auto', 'day', 'night'][reader.appearanceMode ?? listen.playerTheme] || 'auto'
    const speaker = ['off', 'roles', 'all'][reader.speakerMode] || 'off'
    const shared = reader.shared !== false
    const color = (v, base) =>
      Number.isInteger(v) ? '#' + (v & 0xffffff).toString(16).padStart(6, '0').toUpperCase() : base
    const slots = {}
    for (let i = 0; i < 7; i++) {
      const profile = defaultProfile(i)
      const ink = color(reader['ink.' + i], profile.ink)
      const paper = color(reader['paper.' + i], profile.paper)
      if (ink !== paper) Object.assign(profile, { ink, paper })
      for (const [name, spec] of Object.entries(fieldSpec)) {
        if (name === 'theme' || name === 'image') continue
        const value = shared ? reader[name] : (reader['style.' + i + '.' + name] ?? reader[name])
        if (typeof spec === 'boolean' ? bool(value) : numeric(spec[0], spec[1])(value))
          profile.display[name] = value
      }
      profile.display.image = Boolean(paperId && reader['image.' + i] === true)
      if (!fontId && profile.display.font === 4) profile.display.font = 0
      slots[i] = profile
    }
    Object.assign(
      settings,
      applyStyle({}, slots[mode === 'night' ? night : day], {
        fontId,
        paperId,
        shared,
        mode,
        speaker,
        day,
        night,
        slots,
      }),
    )
    // Older phones could store separate appearance choices for the reader
    // and player. Preserve both until the user next chooses a shared theme.
    if (numeric(0, 2)(listen.playerTheme)) {
      settings.theme = ['system', 'light', 'dark'][listen.playerTheme]
      settings.readerMode = mode
    }
  }
  const local = await project(settings, themes, [])
  projectBookSettings(raw, local.settings)
  return { settings: local.settings, themes: local.themes }
}

async function extractMobileCharges(directory) {
  const name = 'usage.json'
  const { data } = await readJSON(directory, name, 32 * 1024 ** 2, null)
  const charges = portable(data.charges)
  // This file belongs to the unpublished, newly created destination only.
  await writeFile(join(directory, name), JSON.stringify(days(data)), { mode: 0o600, flush: true })
  return charges
}
module.exports = { backupSettings, mobilePreferences, assetList, extractMobileCharges }
