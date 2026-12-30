'use strict'

const { app, BrowserWindow, dialog, ipcMain, protocol, net, session } = require('electron')
const { join, resolve, basename, extname } = require('node:path')
const { pathToFileURL } = require('node:url')
const { mkdirSync, promises: fs } = require('node:fs')
const { spawn } = require('node:child_process')
const { createInterface } = require('node:readline')
const { Narrator } = require('./narrator.cjs')
const { Recordings } = require('./recordings.cjs')
const { Imports, extensions } = require('./imports.cjs')
const { createOriginals } = require('./originals.cjs')
const { createBackup } = require('./backup.cjs')
const { createExporter } = require('./exporter.cjs')
const { UsageStats } = require('./stats.cjs')
const { SourceBrowser } = require('./sources.cjs')
const { Services, serviceTransport } = require('./services.cjs')
const { productionMonitor } = require('./production-monitor.cjs')
const { createReaderFiles } = require('./reader-files.cjs')
const { activeDirectory, createLocation } = require('./data-location.cjs')
const runtime = require('./runtime.cjs')

const project = join(__dirname, '..')
const argument = (prefix) => process.argv.find((s) => s.startsWith(prefix))?.slice(prefix.length)
const base =
  process.platform === 'win32'
    ? process.env.LOCALAPPDATA
    : process.platform === 'linux'
      ? process.env.XDG_DATA_HOME || join(app.getPath('home'), '.local/share')
      : app.getPath('appData')
const root = resolve(
  argument('--data-dir=') || join(base || app.getPath('appData'), 'TingMoDesktop'),
)
// Keep the browser profile and OS credential identity stable across relocations.
const profile = join(root, 'studio')
mkdirSync(profile, { recursive: true })
let directory
try {
  directory = activeDirectory(root)
} catch {
  dialog.showErrorBox(
    '数据位置不可用',
    '无法核实已选择的数据目录。请连接原磁盘并检查文件夹权限后重试。为避免写入旧副本，听墨本次不会打开书库。',
  )
  app.exit(1)
}
app.setPath('userData', profile)
app.setPath('sessionData', profile)
app.setAppUserModelId('cn.tingmo.studio')
app.commandLine.appendSwitch('disable-background-networking')
const testing = !app.isPackaged && process.argv.includes('--ui-test')
if (testing) app.disableHardwareAcceleration()
protocol.registerSchemesAsPrivileged([
  {
    scheme: 'tingmo',
    privileges: { secure: true, standard: true, supportFetchAPI: true },
  },
])

const narrator = new Narrator(directory)
const agreement = require('./export-agreement.cjs').createAgreement(profile, {
  testing: testing && !process.argv.includes('--test-agreement'),
})
const packs = require('./sound-packs.cjs').createSoundPacks({
  directory,
  dialog,
  window: () => win,
})
const workshop = require('./sound-workshop.cjs').createWorkshop({ request, packs })
const services = new Services(
  directory,
  require('electron').safeStorage,
  narrator,
  serviceTransport(),
)
services.files = { dialog, window: () => win }
services.soundAssets = async () => (await packs.call({ action: 'state' })).assets
services.onCatalogue = (progress) => {
  if (win && !win.isDestroyed() && !win.webContents.isDestroyed())
    win.webContents.send('catalogue-progress', progress)
}
services.onProgress = ({ batchId, book, cueId, frames, rate }) => {
  if (win && !win.isDestroyed() && !win.webContents.isDestroyed())
    win.webContents.send('production-progress', { batchId, book, cueId, frames, rate })
}
const recordings = new Recordings(directory, request, services)
services.moss.local = recordings
const originals = createOriginals({
  request,
  directory,
  project,
  dialog,
  window: () => win,
  audio: () => stats.audio,
  busy: () =>
    backup.busy || exporter.busy || stats.busy || !!recordings.jobs.size || !!pendingServices,
})
const imports = new Imports(request, originals, {
  directory: profile,
  storage: require('electron').safeStorage,
})
const backup = createBackup({
  directory,
  request,
  dialog,
  window: () => win,
  flushStats: () => stats.call({ action: 'summary' }),
  portableLabels: () => services.portableLabels(),
  portableCharges: () => services.portableCharges(),
})
const results = require('./result-actions.cjs').resultActions({
  project,
  shell: require('electron').shell,
  packaged: app.isPackaged,
  testing,
})
const exporter = createExporter({
  soundState: workshop.state,
  soundMix: workshop.mix,
  request,
  recordings,
  dialog,
  window: () => win,
  completed: (folder, files) => results.remember('export', folder, files),
})
const stats = new UsageStats(directory, request, Date.now, {
  recordings,
  dialog,
  window: () => win,
  busy: () => backup.busy || exporter.busy || originals.busy,
})
const sources = new SourceBrowser({ directory, dialog, window: () => win, request })
const readerFiles = createReaderFiles({ dialog, window: () => win, directory, request })
let monitor, privacy, controls
let win,
  service,
  seq = 0,
  closing = false,
  canHandleClose = false
const waiting = new Map()
let pendingServices = 0
let migrating = false,
  inFlight = 0
const location = createLocation({
  root,
  directory,
  dialog,
  window: () => win,
  progress: (state) => {
    if (!win.isDestroyed()) win.webContents.send('location-progress', state)
  },
})
async function switchLocation(token) {
  if (
    inFlight !== 1 ||
    waiting.size ||
    packs.busy ||
    pendingServices ||
    originals.busy ||
    backup.busy ||
    exporter.busy ||
    stats.busy ||
    recordings.jobs.size ||
    closing ||
    privacy?.locked
  )
    throw Error('还有操作正在进行，请完成导入、制作、备份或导出后再切换。')
  migrating = true
  try {
    await stats.close()
    // End SQLite's writer before taking a snapshot, including any WAL checkpoint.
    if (service) {
      const child = service
      const exit = new Promise((resolve) => child.once('close', resolve))
      child.stdin.end()
      if ((await exit) !== 0) throw Error('书库未正常关闭，已取消迁移。')
    }
    await location.transfer(token)
  } catch (error) {
    migrating = false
    stats.closing = false
    throw error
  }
  closing = true
  if (!testing)
    app.relaunch({ args: process.argv.slice(1).filter((arg) => !arg.startsWith('--import=')) })
  setImmediate(() => win.close())
  return true
}
function startService() {
  const args = [
    '-Dfile.encoding=UTF-8',
    '-XX:ActiveProcessorCount=4',
    '-Xmx640m',
    '-cp',
    runtime.library,
    'cn.tingmo.desktop.StudioBridge',
    directory,
  ]
  const child = spawn(runtime.java, args, { stdio: ['pipe', 'pipe', 'inherit'], windowsHide: true })
  service = child
  const fail = () => {
    if (service !== child) return
    service = null
    for (const entry of waiting.values())
      entry.reject(
        new Error(
          app.isPackaged
            ? '书库进程已退出，请将完整的听墨压缩包解压到新目录后重试。'
            : '书库进程已退出，请检查 JDK 21 和 studioRuntime 构建。',
        ),
      )
    waiting.clear()
  }
  child.once('error', fail)
  child.once('close', fail)
  child.stdin.on('error', fail)
  createInterface({ input: child.stdout }).on('line', (line) => {
    let message
    try {
      message = JSON.parse(line)
    } catch {
      fail()
      child.stdin.end()
      return
    }
    const item = waiting.get(message.id)
    if (!item) return
    waiting.delete(message.id)
    if (message.error) item.reject(new Error(message.error))
    else item.resolve(message.result)
  })
}
function request(method, params = {}) {
  if (!service) startService()
  const id = ++seq
  return new Promise((resolve, reject) => {
    waiting.set(id, { resolve, reject })
    service.stdin.write(JSON.stringify({ id, method, params }) + '\n')
  })
}

const apiMethods = new Set([
  'library',
  'workState',
  'readyChapters',
  'roleRecordings',
  'shelfEdit',
  'bookOverview',
  'scriptPage',
  'scriptReview',
  'inlineImage',
  'inlineNote',
  'open',
  'saveReading',
  'saveListening',
  'saveStudio',
  'history',
  'flagCue',
  'search',
  'roles',
  'updateBook',
  'importText',
  'textTools',
  'updateCues',
  'updateCue',
  'bookmark',
  'notebook',
  'saveSettings',
  'image',
  'saveImages',
])
const samples = ['雾港来信', '夏日偏航', '深林回响', '环形星夜', '漫游京都', '海的另一面']
const audioFormats = ['wav', 'mp3', 'ogg', 'flac', 'm4a']
const home = 'tingmo://studio/index.html'
let cliFile = argument('--import=')
async function pick(extensions) {
  const chosen = await dialog.showOpenDialog(win, {
    properties: ['openFile'],
    filters: [{ name: extensions.join(' / '), extensions }],
  })
  return chosen.canceled ? null : chosen.filePaths[0]
}

async function command(method, p) {
  if (migrating) {
    if (method === 'usageStats') return null
    throw Error('正在迁移数据，请等待完成。')
  }
  if (
    originals.busy &&
    [
      'backup',
      'restoreBackup',
      'exportChapters',
      'closed',
      'speakCue',
      'speakGroup',
      'retakeCue',
      'applyCue',
      'restoreCue',
      'updateCue',
      'updateCues',
      'shelfEdit',
      'textTools',
    ].includes(method)
  )
    throw new Error('正在移出书籍，请稍后再试。')
  if (stats.busy && ['backup', 'restoreBackup', 'exportChapters', 'closed'].includes(method))
    throw new Error('正在整理录音，请等处理完成或先取消本次操作。')
  if (
    method === 'scriptReview' &&
    ['rename', 'check', 'reset'].includes(p.action) &&
    (exporter.busy || backup.busy || originals.busy || stats.busy || recordings.jobs.size)
  )
    throw Error('请先完成书库操作、导出与录音制作。')
  if (apiMethods.has(method)) return request(method, p)
  switch (method) {
    case 'agreement':
      return agreement(p)
    case 'sound':
      if (privacy?.locked) throw Error('请先解锁听墨。')
      if (['import', 'download', 'remove'].includes(p.action) && (exporter.busy || packs.busy))
        throw Error('请先完成导出或音库变更。')
      return workshop.call(p)
    case 'dataLocation':
      if (privacy?.locked) throw Error('请先解锁听墨。')
      if (p.action === 'current') return { directory }
      if (p.action === 'choose') return location.choose()
      if (p.action === 'transfer') return switchLocation(p.token)
      throw Error('未知的存储操作。')
    case 'privacy':
      return privacy.command(p)
    case 'saveReaderNotes':
      return require('./reader-notes.cjs').saveReaderNotes(win, dialog, request, p)
    case 'readerFiles':
      return readerFiles(p)
    case 'readerAwake':
      return controls.reader(p.enabled)
    case 'productionMonitor':
      controls.production(p.event)
      return monitor.command(p)
    case 'projectLink': {
      const repo = 'https://github.com/HunterShenSmzh/TingMo'
      if (!['project', 'updates'].includes(p.target)) throw Error('无法打开此页面。')
      if (!testing)
        await require('electron').shell.openExternal(
          repo + (p.target === 'updates' ? '/releases/latest' : '/tree/dot/desktop'),
        )
      return null
    }
    case 'initial': {
      canHandleClose = true
      if (!cliFile) return null
      const path = resolve(cliFile)
      cliFile = null
      return request('importBook', { path })
    }
    case 'sample': {
      if (!Number.isInteger(p.index) || !samples[p.index]) throw new Error('未找到样书')
      return request('importTxt', { path: join(project, 'samples', samples[p.index] + '.txt') })
    }
    case 'removeBooks': {
      const result = await originals.remove(p)
      if (result.removed) stats.files = null
      return result
    }
    case 'chooseBooks': {
      if (p.folder && p.last) return imports.previous(p.last)
      const chosen = await dialog.showOpenDialog(win, {
        properties: p.folder ? ['openDirectory'] : ['openFile', 'multiSelections'],
        ...(p.folder ? {} : { filters: [{ name: '书籍', extensions }] }),
      })
      return chosen.canceled
        ? null
        : imports.begin(chosen.filePaths, { remember: p.folder === true && p.remember === true })
    }
    case 'droppedBooks':
      return imports.begin(p.paths)
    case 'importNext':
      return imports.next(p)
    case 'archiveContents':
      return imports.contents(p)
    case 'backup':
    case 'restoreBackup': {
      const restore = method === 'restoreBackup'
      const result = await (restore ? backup.restore(p) : backup.create(p))
      if (result?.path && !p.settingsOnly)
        Object.assign(result, await results.remember(restore ? 'restore' : 'backup', result.path))
      return result
    }
    case 'outputAction':
      if (privacy?.locked) throw new Error('请先解锁听墨。')
      return results.use(p)
    case 'exportFormats':
      return {
        ...(await exporter.mixOptions()),
        mp3: await require('./export-codecs.cjs')
          .findEncoder()
          .then(
            () => true,
            () => false,
          ),
      }
    case 'exportChapters':
      if (packs.busy) throw Error('请先完成音库变更。')
      return exporter.run(p)
    case 'exportStatus':
      return exporter.status()
    case 'cancelExport':
      return exporter.cancel()
    case 'usageStats':
      return stats.call(p)
    case 'sources':
      return sources.call(p)
    case 'endImport':
      return imports.close()
    case 'chooseImage': {
      const path = await pick(['jpg', 'jpeg', 'png'])
      return path ? request('prepareImage', { path, banner: p.slot === 'banner' }) : null
    }
    case 'saveNotes': {
      const dest = await dialog.showSaveDialog(win, {
        defaultPath: '听墨书摘.md',
        filters: [{ name: 'Markdown', extensions: ['md'] }],
      })
      if (dest.canceled || !dest.filePath) return null
      if (extname(dest.filePath).toLowerCase() !== '.md')
        throw new Error('请选择 Markdown 文件名。')
      const escape = (value) =>
        String(value)
          .replaceAll('&', '&amp;')
          .replaceAll('<', '&lt;')
          .replaceAll('>', '&gt;')
          .replaceAll('[', '&#91;')
          .replace(/[\r\n]+/g, ' ')
      const file = await fs.open(dest.filePath, 'wx')
      let start = 0
      try {
        await file.writeFile('# 听墨书摘\n\n')
        for (;;) {
          const { notes, more } = await request('notebook', { query: p.query, start })
          await file.writeFile(
            notes
              .map(
                (n) =>
                  '## ' +
                  escape(n.title) +
                  ' · ' +
                  escape(n.heading) +
                  '\n\n> ' +
                  escape(n.label) +
                  '\n\n' +
                  escape(n.note) +
                  '\n\n',
              )
              .join(''),
          )
          start += notes.length
          if (!more) break
        }
        return { count: start }
      } finally {
        await file.close()
      }
    }
    case 'voices':
      return narrator.voices()
    case 'services':
      pendingServices++
      try {
        return await services.call(p)
      } finally {
        pendingServices--
      }
    case 'chooseServiceKey': {
      const path = await pick(['json'])
      return path ? services.link(path, p) : null
    }
    case 'speak':
      return services.render(p)
    case 'matchTakes':
      return require('./recording-route.cjs').matchTakes(p.rows)
    case 'readCue':
      return recordings.run(p, 'read')
    case 'applyCue':
      return recordings.run(p, 'apply')
    case 'speakCue':
      return stats.produce(p, (options) => recordings.run(options, 'play'))
    case 'speakGroup':
      return stats.produce(p, (options) =>
        require('./recording-group.cjs').runGroup(recordings, options),
      )
    case 'retakeCue':
      return stats.produce(p, (options) => recordings.run(options, 'retake'))
    case 'restoreCue':
      return recordings.run(p, 'restore')
    case 'previousCue':
      return recordings.run(p, 'previous')
    case 'chooseAudio': {
      const file = await pick(audioFormats)
      if (!file) return null
      const fileInfo = await fs.stat(file)
      if (
        !audioFormats.includes(extname(file).slice(1).toLowerCase()) ||
        !fileInfo.isFile() ||
        !fileInfo.size ||
        fileInfo.size > 64 * 1024 * 1024
      )
        throw new Error('请选择 64 MiB 以内的受支持音频。')
      return { name: basename(file), bytes: await fs.readFile(file) }
    }
    case 'export': {
      if (
        !(p.bytes instanceof Uint8Array) ||
        p.bytes.length > 192 * 1024 * 1024 ||
        Buffer.from(p.bytes.buffer, p.bytes.byteOffset, 4).toString() !== 'RIFF'
      )
        throw new Error('导出音频超出限制或格式无效。')
      const name = String(p.name)
        .replace(/[<>:"/\\|?*\x00-\x1f]/g, '_')
        .slice(0, 90)
      const save = await dialog.showSaveDialog(win, {
        defaultPath: name + '.wav',
        filters: [{ name: 'WAV · PCM 16 bit', extensions: ['wav'] }],
      })
      if (save.canceled || !save.filePath) return null
      if (extname(save.filePath).toLowerCase() !== '.wav') throw new Error('请选择 .wav 文件名。')
      await fs.writeFile(save.filePath, p.bytes, { flag: 'wx' })
      return { name: basename(save.filePath) }
    }
    case 'closed':
      if (packs.busy) throw Error('正在更新音库，请先取消下载或等候完成。')
      if (backup.busy) throw new Error('备份或恢复进行中，请稍候再退出。')
      if (exporter.busy) throw new Error('请停止导出或等导出完成后退出。')
      if (pendingServices) throw new Error('服务仍在处理请求，请等本次操作结束后再退出。')
      // A paid synthesis may still be returning after playback has been stopped.
      const outstanding = await Promise.allSettled([...recordings.jobs.values()])
      if (outstanding.some((r) => r.status === 'rejected'))
        throw new Error('有录音未保存，请核对本章录音和服务用量后再退出。')
      if (pendingServices || recordings.jobs.size || backup.busy || exporter.busy || stats.busy)
        throw new Error('仍有任务正在处理，请稍后再退出。')
      await stats.close()
      closing = true
      win.close()
      return null
    default:
      throw new Error('未知操作')
  }
}

function resources(req) {
  const { host, pathname } = new URL(req.url)
  if (host !== 'studio' || req.method !== 'GET') return new Response(null, { status: 403 })
  if (/^\/[a-z-]+\.(html|css|mjs)$/.test(pathname))
    return net.fetch(pathToFileURL(join(project, 'ui', pathname.slice(1))).href)
  if (/^\/engine\/(view|paginator|epubcfi|overlayer|progress|text-walker)\.js$/.test(pathname))
    return net.fetch(
      pathToFileURL(join(project, 'node_modules/foliate-js', basename(pathname))).href,
    )
  return new Response(null, { status: 404 })
}
if (!app.requestSingleInstanceLock()) app.quit()
else {
  app.on('second-instance', () => {
    privacy?.activate()
  })
  app.whenReady().then(async () => {
    const { powerMonitor, powerSaveBlocker } = require('electron')
    monitor = productionMonitor({
      directory,
      power: powerMonitor,
      blocker: powerSaveBlocker,
      testing,
    })
    protocol.handle('tingmo', resources)
    session.defaultSession.setPermissionRequestHandler((_web, _permission, reply) => reply(false))
    ipcMain.handle('studio', async (e, method, params, measured = false) => {
      if (e.senderFrame !== win.webContents.mainFrame || e.senderFrame.url !== home)
        throw new Error('无效来源')
      async function invoke() {
        inFlight++
        try {
          return { value: await command(method, params) }
        } catch (err) {
          if (err.code === 'EEXIST') return { error: '文件已存在，请另选文件名，保留原件。' }
          const status =
            Number.isInteger(err.httpStatus) && err.httpStatus >= 400 && err.httpStatus <= 599
              ? err.httpStatus
              : undefined
          return { error: err.code ? '文件操作失败，请检查位置和权限。' : err.message, status }
        } finally {
          inFlight--
        }
      }
      if (measured === true && ['services', 'speakCue', 'speakGroup', 'retakeCue'].includes(method))
        return require('./request-cost.cjs').measure(invoke)
      return invoke()
    })
    const { desktopControls, studioIcon } = require('./desktop-controls.cjs')
    win = new BrowserWindow({
      width: 1240,
      height: 850,
      minWidth: 780,
      minHeight: 620,
      show: false,
      autoHideMenuBar: true,
      icon: studioIcon(require('electron').nativeImage),
      ...(process.platform === 'win32' && {
        titleBarStyle: 'hidden',
        titleBarOverlay: { color: '#00000000', symbolColor: '#ffffff', height: 72 },
      }),
      backgroundColor: '#181936',
      title: '听墨',
      webPreferences: {
        preload: join(__dirname, 'preload.cjs'),
        sandbox: true,
        contextIsolation: true,
        nodeIntegration: false,
        backgroundThrottling: !testing,
        additionalArguments: app.isPackaged ? ['--tingmo-packaged'] : [],
      },
    })
    win.removeMenu()
    win.webContents.on('context-menu', (event, params) => {
      if (!params.isEditable || privacy?.locked || win.webContents.getURL() !== home) return
      const actions = [
        { role: 'undo', label: '撤销' },
        { role: 'redo', label: '重做' },
        { type: 'separator' },
      ]
      if (params.inputFieldType !== 'password')
        actions.push({ role: 'cut', label: '剪切' }, { role: 'copy', label: '复制' })
      actions.push(
        { role: 'paste', label: '粘贴' },
        { role: 'delete', label: '删除' },
        { role: 'selectAll', label: '全选' },
      )
      require('electron').Menu.buildFromTemplate(actions).popup({ window: win })
    })
    controls = desktopControls({
      win,
      electron: require('electron'),
      activate: () => privacy?.activate(),
      pause: () => {
        if (!win.isDestroyed() && !win.webContents.isDestroyed())
          win.webContents.send('production-pause')
      },
      testing,
    })
    win.webContents.on('render-process-gone', () => monitor.release())
    win.on('closed', () => monitor.release())
    win.webContents.setWindowOpenHandler(() => ({ action: 'deny' }))
    win.webContents.on('will-navigate', (event) => event.preventDefault())
    win.once('ready-to-show', () => {
      if (!privacy?.locked && !testing) win.show()
    })
    win.webContents.on('did-start-navigation', (_event, details) => {
      if (details.isMainFrame) canHandleClose = false
    })
    win.on('close', (event) => {
      if (migrating && !closing) {
        event.preventDefault()
        return
      }
      if (
        closing ||
        !canHandleClose ||
        win.webContents.isCrashed() ||
        win.webContents.getURL() !== home
      )
        return
      event.preventDefault()
      win.webContents.send('closing')
    })
    privacy = await require('./privacy.cjs').attachPrivacy({
      directory,
      win,
      BrowserWindow,
      ipcMain,
      powerMonitor,
      home,
      testing,
    })
    privacy.start()
  })
}
app.on('window-all-closed', () => app.quit())
app.on('before-quit', () => {
  if (closing || !win || win.isDestroyed()) {
    sources.close()
    narrator.close()
    service?.stdin.end()
  }
})
