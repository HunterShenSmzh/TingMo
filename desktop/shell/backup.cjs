'use strict'

const { createHash } = require('node:crypto')
const { execFile } = require('node:child_process')
const { constants, createReadStream } = require('node:fs')
const {
  copyFile,
  lstat,
  mkdir,
  mkdtemp,
  readFile,
  realpath,
  rename,
  writeFile,
} = require('node:fs/promises')
const { isAbsolute, join, relative, sep, extname } = require('node:path')
const { Recordings } = require('./recordings.cjs')
const {
  backupSettings,
  mobilePreferences,
  assetList,
  extractMobileCharges,
} = require('./backup-settings.cjs')
const { mobileServiceDefaults } = require('./services.cjs')

const format = 'tingmo-desktop'
const manifestFile = 'tingmo.json'
const dbFile = 'books.sqlite'
const digest = /^[a-f0-9]{64}$/
const count = (n) => Number.isSafeInteger(n) && n >= 0
const scopes = ['all', 'library', 'settings']

// Folder paths always come from the native dialog. Never accept paths from the renderer,
// the manifest, or a row in the database. Only regular, explicitly referenced files travel.
async function folder(path) {
  if (!(await lstat(path)).isDirectory()) throw new Error('请选择本地文件夹，不能使用符号链接。')
  return realpath(path)
}
async function sizeOf(path) {
  const stat = await lstat(path)
  if (!stat.isFile() || !stat.size) throw new Error('备份文件为空、无效或为符号链接。')
  return stat.size
}
function inside(parent, child) {
  const rel = relative(parent, child)
  return !isAbsolute(rel) && rel !== '..' && !rel.startsWith('..' + sep)
}
async function hashOf(path) {
  const hash = createHash('sha256')
  for await (const chunk of createReadStream(path)) hash.update(chunk)
  return hash.digest('hex')
}

function checkSnapshot({ books, versions }, audio) {
  if (
    !count(books) ||
    !Array.isArray(versions) ||
    (!audio && versions.length) ||
    !versions.every((v) => typeof v === 'string' && digest.test(v))
  )
    throw new Error('书库中的录音索引无效。')
  return [...new Set(versions)]
}
async function copyAudio(from, to, versions) {
  if (!versions.length) return 0
  const source = new Recordings(from)
  const destination = new Recordings(to)
  await folder(source.directory)
  await mkdir(destination.directory, { mode: 0o700 })
  let total = 0
  for (const version of versions) {
    // Verify the content hash and copy the original encoded bytes without a lossy round-trip.
    const { bytes, format } = await source.stored(version)
    await writeFile(destination.file(version, format), bytes, {
      flag: 'wx',
      mode: 0o600,
      flush: true,
    })
    total += bytes.length
  }
  return total
}

async function readManifest(source) {
  const path = join(source, manifestFile)
  if ((await sizeOf(path)) > 4096) throw new Error('备份清单无效。')
  const info = JSON.parse(await readFile(path, 'utf8'))
  const hasBooks = info?.version !== 2 || info.scope !== 'settings'
  const hash = (value) => typeof value === 'string' && digest.test(value)
  if (
    info?.format !== format ||
    ![1, 2].includes(info.version) ||
    typeof info.audio !== 'boolean' ||
    !count(info.books) ||
    !count(info.recordings) ||
    !count(info.bytes) ||
    !count(info.dbBytes) ||
    info.bytes < info.dbBytes ||
    (hasBooks
      ? !hash(info.sha256)
      : info.sha256 !== null ||
        info.dbBytes ||
        info.books ||
        info.recordings ||
        info.audio ||
        info.usage) ||
    (info.version === 2 &&
      (!scopes.includes(info.scope) ||
        (info.scope === 'library' ? info.preferences !== null : !hash(info.preferences)) ||
        (info.usage !== null && !hash(info.usage))))
  )
    throw new Error('请选择当前版本支持的听墨桌面备份。')
  return info
}

// Import runs in a bounded helper process. The active library's SQLite connection
// never opens the foreign database and receives no rows from mobile settings.
async function importAndroid(source, target, audio, params, request) {
  const settings = params.mobileSettings === true
  const services = params.mobileServices === true
  const stats = params.mobileStats === true
  const { java, library } = require('./runtime.cjs')
  const args = [
    '-Dfile.encoding=UTF-8',
    '-Djava.awt.headless=true',
    '-XX:ActiveProcessorCount=2',
    '-Xmx512m',
    '-cp',
    library,
    'cn.tingmo.desktop.AndroidArchiveBridge',
  ]
  const {
    voiceLabels,
    mobilePreferences: publicValues,
    mobileReaderAssets,
    mobileServiceHints,
    ...summary
  } = await new Promise((resolve, reject) => {
    const failed = new Error('迁移组件运行失败，请检查桌面运行库和新目录空间。')
    const child = execFile(
      java,
      args,
      { windowsHide: true, timeout: 30 * 60 * 1000, maxBuffer: 12 * 1024 ** 2, encoding: 'utf8' },
      (error, out) => {
        if (error)
          return reject(
            error.killed ? new Error('迁移超时。建议先尝试不含音频的手机书库。') : failed,
          )
        try {
          const result = JSON.parse(out)
          if (result.error) reject(new Error(result.error))
          else resolve(result)
        } catch {
          reject(failed)
        }
      },
    )
    child.stdin.on('error', () => {})
    child.stdin.end(JSON.stringify({ source, target, audio, settings, services, stats }), 'utf8')
  })
  if (
    typeof summary?.audio !== 'boolean' ||
    (summary.audio && !audio) ||
    ![
      'books',
      'scripts',
      'images',
      'recordings',
      'audioBytes',
      'mp3',
      'unmatched',
      'skippedAudio',
      'skippedImages',
    ].every((k) => count(summary[k])) ||
    (summary.settingsOnly && (summary.books || summary.audio || !(settings || services))) ||
    (!summary.audio && summary.recordings)
  )
    throw new Error('手机书库迁移结果不完整。')
  const db = join(target, dbFile)
  let extra = 0
  if (settings) {
    const values = await mobilePreferences(publicValues || {}, mobileReaderAssets)
    const assets = await assetList(target, values.settings)
    summary.readerAssets = assets.length
    for (const item of assets) extra += item.bytes.length
    if (values.themes.length || Object.keys(values.settings).length) {
      await request('applyBackupSettings', { path: db, create: false, ...values })
      summary.settings = true
    }
  }
  if (settings || services || stats) {
    const defaults = mobileServiceDefaults(
      settings ? voiceLabels || [] : [],
      services ? mobileServiceHints : null,
    )
    summary.labels = defaults.importedMossLabels.length
    if (services) summary.serviceDrafts = Object.keys(defaults.mobileServiceHints || {}).length
    if (stats) defaults.history = await extractMobileCharges(target)
    if (summary.labels || summary.serviceDrafts || defaults.history?.length) {
      const data = Buffer.from(JSON.stringify(defaults))
      await writeFile(join(target, 'services.json'), data, { flag: 'wx', mode: 0o600, flush: true })
      extra += data.length
    }
  }
  if (stats) extra += await sizeOf(join(target, 'usage.json'))
  const bytes = (await sizeOf(db)) + summary.audioBytes + extra
  // Publish only in the fresh directory exclusively allocated by mkdtemp below.
  await rename(db, join(target, 'library.sqlite'))
  return { ...summary, path: target, bytes }
}

function createBackup({
  directory,
  request,
  dialog,
  window,
  flushStats,
  portableLabels,
  portableCharges,
}) {
  const local = backupSettings({
    directory,
    request,
    dialog,
    window,
    flushStats,
    portableLabels,
    portableCharges,
  })
  let busy = false
  async function choose(title, destination) {
    const options = {
      title,
      properties: destination ? ['openDirectory', 'createDirectory'] : ['openDirectory'],
    }
    const choice = await dialog.showOpenDialog(window(), options)
    if (choice.canceled || !choice.filePaths.length) return null
    const selected = await folder(choice.filePaths[0])
    if (inside(await realpath(directory), selected))
      throw new Error('请选择当前书库数据目录以外的位置。')
    return selected
  }

  async function transfer(restore, params = {}) {
    if (busy) throw new Error('另一个备份或恢复任务正在进行。')
    busy = true
    let target
    try {
      let audio = params.audio !== false
      if (restore && params.android === true) {
        const choice = await dialog.showOpenDialog(window(), {
          title: '选择听墨 Android 导出的书库或设置备份 ZIP',
          properties: ['openFile'],
          filters: [{ name: '听墨手机备份', extensions: ['zip'] }],
        })
        if (choice.canceled || !choice.filePaths.length) return null
        const source = choice.filePaths[0]
        if (
          !isAbsolute(source) ||
          extname(source).toLowerCase() !== '.zip' ||
          (await sizeOf(source)) > 73 * 1024 ** 3
        )
          throw new Error('请选择听墨手机端导出的有效 ZIP 备份。')
        const parent = await choose('选择迁移后独立书库的存放位置', true)
        if (!parent) return null
        target = await mkdtemp(
          join(parent, '听墨手机迁移-' + new Date().toISOString().slice(0, 10) + '-'),
        )
        return await importAndroid(source, target, audio, params, request)
      }
      const source = restore
        ? await choose('选择含有 tingmo.json 的听墨备份文件夹', false)
        : directory
      if (!source) return null
      const saved = restore ? await readManifest(source) : null
      if (restore && params.settingsOnly === true) return await local.apply(source, saved)
      const scope = restore
        ? saved.version === 1
          ? 'library'
          : saved.scope
        : (params.scope ?? 'library')
      if (!scopes.includes(scope)) throw Error('请选择有效的备份范围。')
      const parent = await choose(restore ? '选择新书库的存放位置' : '选择备份存放位置', true)
      if (!parent) return null
      if (restore && inside(source, parent)) throw new Error('请将新书库放在备份文件夹以外。')
      const prefix = restore ? '听墨恢复-' : '听墨备份-'
      target = await mkdtemp(join(parent, prefix + new Date().toISOString().slice(0, 10) + '-'))
      const db = join(target, dbFile)
      let summary
      if (scope === 'settings') {
        audio = false
        summary = { books: 0, versions: [] }
      } else if (restore) {
        audio = saved.audio
        const original = join(source, dbFile)
        if ((await sizeOf(original)) !== saved.dbBytes) throw new Error('备份书库大小不符。')
        await copyFile(original, db, constants.COPYFILE_EXCL)
        if ((await hashOf(db)) !== saved.sha256) throw new Error('备份书库校验失败。')
        summary = await request('verifySnapshot', { path: db })
      } else {
        // The bridge copies only portable book data in one transaction.
        summary = await request('snapshot', { path: db, audio })
      }
      const versions = checkSnapshot(summary, audio)
      const dbBytes = scope === 'settings' ? 0 : await sizeOf(db)
      const mediaBytes = await copyAudio(source, target, versions)
      const { preferences, usage, extra } = restore
        ? {
            extra: saved.version === 2 ? await local.restore(source, target, saved, db) : 0,
            preferences: saved.version === 2 && saved.preferences,
            usage: saved.version === 2 && saved.usage,
          }
        : await local.save(target, scope, params)
      const bytes = dbBytes + mediaBytes + extra
      const meta = { books: summary.books, recordings: versions.length, bytes, audio, scope }
      if (restore) {
        if (
          saved.books !== meta.books ||
          saved.recordings !== meta.recordings ||
          saved.bytes !== bytes
        )
          throw new Error('书库或录音数量与备份清单不符。')
        // Only publish the startup filename in the fresh directory once every check passes.
        await rename(db, join(target, 'library.sqlite'))
      } else {
        const manifest = {
          format,
          version: 2,
          ...meta,
          dbBytes,
          sha256: dbBytes ? await hashOf(db) : null,
          preferences,
          usage,
        }
        await writeFile(join(target, manifestFile), JSON.stringify(manifest), {
          flag: 'wx',
          mode: 0o600,
          flush: true,
        })
      }
      return { path: target, ...meta, settings: !!preferences, stats: !!usage }
    } catch (error) {
      let detail = error.message
      if (error.code === 'ENOENT') detail = '缺少书库、备份清单或录音文件。'
      else if (error.code === 'ENOSPC') detail = '目标磁盘空间不足。'
      else if (error.code) detail = '请检查文件及目录权限。'
      else if (error instanceof SyntaxError) detail = '备份清单无法读取。'
      const partial = target ? ' 未完成的目录请勿使用。' + target : ''
      throw new Error(detail + partial)
    } finally {
      busy = false
    }
  }
  return {
    create: (params) => transfer(false, params),
    restore: (params) => transfer(true, params),
    get busy() {
      return busy
    },
  }
}

module.exports = { createBackup }
