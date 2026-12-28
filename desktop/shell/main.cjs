'use strict'

const { app, BrowserWindow, dialog, ipcMain, protocol, net, session } = require('electron')
const { join, resolve, basename, extname } = require('node:path')
const { pathToFileURL } = require('node:url')
const { mkdirSync, promises: fs } = require('node:fs')
const { spawn } = require('node:child_process')
const { createInterface } = require('node:readline')
const { Narrator } = require('./narrator.cjs')
const { Recordings } = require('./recordings.cjs')

const project = join(__dirname, '..')
const argument = (prefix) => process.argv.find((s) => s.startsWith(prefix))?.slice(prefix.length)
const base =
  process.platform === 'win32'
    ? process.env.LOCALAPPDATA
    : process.platform === 'linux'
      ? process.env.XDG_DATA_HOME || join(app.getPath('home'), '.local/share')
      : app.getPath('appData')
const directory = resolve(
  argument('--data-dir=') || join(base || app.getPath('appData'), 'TingMoDesktop'),
)
const profile = join(directory, 'studio')
mkdirSync(profile, { recursive: true })
app.setPath('userData', profile)
app.setPath('sessionData', profile)
app.setAppUserModelId('cn.tingmo.studio')
app.commandLine.appendSwitch('disable-background-networking')
if (process.argv.includes('--ui-test')) app.disableHardwareAcceleration()
protocol.registerSchemesAsPrivileged([
  {
    scheme: 'tingmo',
    privileges: { secure: true, standard: true, supportFetchAPI: true },
  },
])

const narrator = new Narrator(directory)
const recordings = new Recordings(directory, request, narrator)
let win,
  service,
  seq = 0,
  closing = false,
  canHandleClose = false
const waiting = new Map()
function startService() {
  const executable = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
  const args = [
    '-Dfile.encoding=UTF-8',
    '-XX:ActiveProcessorCount=4',
    '-Xmx640m',
    '-cp',
    join(project, 'build/studio/lib/*'),
    'cn.tingmo.desktop.StudioBridge',
    directory,
  ]
  const child = spawn(executable, args, { stdio: ['pipe', 'pipe', 'inherit'], windowsHide: true })
  service = child
  const fail = () => {
    if (service !== child) return
    service = null
    for (const entry of waiting.values())
      entry.reject(new Error('书库进程已退出，请检查 JDK 21 和 studioRuntime 构建。'))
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
  'open',
  'saveReading',
  'updateCue',
  'bookmark',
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
  if (apiMethods.has(method)) return request(method, p)
  switch (method) {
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
    case 'chooseBook': {
      const path = await pick(['txt', 'epub'])
      return path ? request('importBook', { path }) : null
    }
    case 'chooseImage': {
      const path = await pick(['jpg', 'jpeg', 'png'])
      return path ? request('prepareImage', { path, banner: p.slot === 'banner' }) : null
    }
    case 'voices':
      return narrator.voices()
    case 'speak':
      return narrator.render(p)
    case 'speakCue':
      return recordings.run(p, 'play')
    case 'retakeCue':
      return recordings.run(p, 'retake')
    case 'restoreCue':
      return recordings.run(p, 'restore')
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
    win?.restore()
    win?.focus()
  })
  app.whenReady().then(async () => {
    protocol.handle('tingmo', resources)
    session.defaultSession.setPermissionRequestHandler((_web, _permission, reply) => reply(false))
    ipcMain.handle('studio', async (e, method, params) => {
      if (e.senderFrame !== win.webContents.mainFrame || e.senderFrame.url !== home)
        throw new Error('无效来源')
      try {
        return { value: await command(method, params) }
      } catch (err) {
        if (err.code === 'EEXIST') return { error: '文件已存在，请另选文件名，保留原件。' }
        return { error: err.code ? '文件操作失败，请检查位置和权限。' : err.message }
      }
    })
    win = new BrowserWindow({
      width: 1240,
      height: 850,
      minWidth: 780,
      minHeight: 620,
      show: false,
      autoHideMenuBar: true,
      backgroundColor: '#181936',
      title: '听墨',
      webPreferences: {
        preload: join(__dirname, 'preload.cjs'),
        sandbox: true,
        contextIsolation: true,
        nodeIntegration: false,
        backgroundThrottling: !process.argv.includes('--ui-test'),
      },
    })
    win.removeMenu()
    win.webContents.setWindowOpenHandler(() => ({ action: 'deny' }))
    win.webContents.on('will-navigate', (event) => event.preventDefault())
    win.once('ready-to-show', () => {
      if (!process.argv.includes('--ui-test')) win.show()
    })
    win.webContents.on('did-start-navigation', (_event, details) => {
      if (details.isMainFrame) canHandleClose = false
    })
    win.on('close', (event) => {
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
    await win.loadURL(home)
  })
}
app.on('window-all-closed', () => app.quit())
app.on('before-quit', () => {
  if (closing || !win || win.isDestroyed()) {
    narrator.close()
    service?.stdin.end()
  }
})
