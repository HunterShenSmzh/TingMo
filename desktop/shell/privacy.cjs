'use strict'
const { readFile, writeFile, rename, unlink } = require('node:fs/promises')
const { randomUUID } = require('node:crypto')
const { join } = require('node:path')
const durations = [0, 30, 120, 300]

function checked(value) {
  if (!value || typeof value.enabled !== 'boolean' || !durations.includes(value.delay))
    throw Error('请选择有效的后台锁定时间。')
  return { enabled: value.enabled, delay: value.delay }
}
function privacyStore(directory) {
  const file = join(directory, 'privacy.json')
  return {
    async load() {
      try {
        return checked(JSON.parse(await readFile(file, 'utf8')))
      } catch (e) {
        // Never expose a previously protected library just because its lock preference is damaged.
        return e.code === 'ENOENT' ? { enabled: false, delay: 30 } : { enabled: true, delay: 0 }
      }
    },
    async save(config) {
      const tmp = file + '.' + randomUUID()
      await writeFile(tmp, JSON.stringify(checked(config)), {
        flag: 'wx',
        mode: 0o600,
        flush: true,
      })
      try {
        await rename(tmp, file)
      } catch (e) {
        await unlink(tmp).catch(() => {})
        throw e
      }
    },
  }
}

// Authentication is owned by the main process. The lock window has no studio bridge.
// A Windows session lock always cancels outstanding authentication, even at startup.
async function privacyControl({
  store,
  verify,
  protect,
  cover,
  reveal,
  now = Date.now,
  after = setTimeout,
  cancel = clearTimeout,
}) {
  let config = await store.load(),
    locked = config.enabled,
    settings = false,
    attempt = false,
    epoch = 0,
    deadline,
    alarm
  const state = () => ({ ...config, locked })
  const capture = () => protect(config.enabled && (locked || !settings))
  const clear = () => {
    if (alarm !== undefined) cancel(alarm)
    deadline = alarm = undefined
  }
  function lock() {
    clear()
    epoch++
    if (!config.enabled || locked) return
    locked = true
    capture()
    cover()
  }
  function background() {
    if (!config.enabled || locked || attempt || deadline !== undefined) return
    if (!config.delay) return lock()
    deadline = now() + config.delay * 1000
    alarm = after(lock, config.delay * 1000)
  }
  function foreground() {
    if (deadline !== undefined && now() >= deadline) lock()
    clear()
  }
  async function authenticate(target, change) {
    if (attempt) throw Error('请先完成当前身份验证。')
    const previous = epoch
    attempt = true
    try {
      if ((await verify(target)) !== true || previous !== epoch || target.isDestroyed())
        return false
      if (change) {
        await store.save(change)
        config = change
        if (previous !== epoch) {
          if (config.enabled) lock()
          else if (locked) {
            locked = false
            reveal()
          }
          return false
        }
        clear()
      } else {
        locked = false
        reveal()
      }
      capture()
      return true
    } finally {
      attempt = false
      if (change && config.enabled && !locked && !target.isDestroyed() && !target.isFocused())
        background()
    }
  }
  capture()
  return {
    state,
    background,
    foreground,
    lock,
    clear,
    get locked() {
      return locked
    },
    async unlock(target) {
      if (!locked) throw Error('已经解锁。')
      if (!(await authenticate(target, null))) throw Error('没有完成身份验证，请重试。')
    },
    async command(p, target) {
      if (locked) throw Error('请先解锁听墨。')
      if (p.action === 'lock') lock()
      else if (p.action === 'page') {
        settings = p.settings === true
        capture()
      } else if (p.action === 'save') {
        const change = checked(p)
        if ((change.enabled || config.enabled) && !(await authenticate(target, change)))
          throw Error('身份验证未完成，设置保持不变。')
      } else if (p.action !== 'state') throw Error('无效的隐私操作。')
      return state()
    },
  }
}

async function attachPrivacy({
  directory,
  win,
  BrowserWindow,
  ipcMain,
  powerMonitor,
  home,
  testing,
}) {
  const gateUrl = 'tingmo://studio/lock.html'
  let gate,
    loaded = false,
    closing = false
  const reveal = () => {
    if (!loaded) {
      loaded = true
      void win.loadURL(home)
    } else if (!testing) {
      win.show()
      win.focus()
    }
    if (gate && !gate.isDestroyed()) gate.destroy()
    gate = null
  }
  function cover() {
    if (win.isDestroyed()) return
    const active = win.isFocused() || !loaded
    const minimized = win.isMinimized()
    win.hide()
    if (gate && !gate.isDestroyed()) return
    gate = new BrowserWindow({
      width: 484,
      height: 412,
      minWidth: 420,
      minHeight: 360,
      resizable: false,
      maximizable: false,
      show: false,
      title: '听墨 · 已锁定',
      backgroundColor: '#171925',
      autoHideMenuBar: true,
      webPreferences: {
        preload: join(__dirname, 'lock-preload.cjs'),
        sandbox: true,
        contextIsolation: true,
        nodeIntegration: false,
        devTools: false,
      },
    })
    const here = gate
    here.removeMenu()
    here.setContentProtection(true)
    here.webContents.setWindowOpenHandler(() => ({ action: 'deny' }))
    here.webContents.on('will-navigate', (e) => e.preventDefault())
    here.once('ready-to-show', () => {
      if (here !== gate || testing) return
      if (active) here.show()
      else here.showInactive()
      if (minimized) here.minimize()
    })
    here.on('close', (e) => {
      if (closing || gate !== here || win.isDestroyed()) return
      e.preventDefault()
      if (!loaded) win.destroy()
      else {
        here.webContents.send('exit-pending')
        win.close()
      }
    })
    void here.loadURL(gateUrl)
  }
  const controller = await privacyControl({
    store: privacyStore(directory),
    verify: require('./windows-hello.cjs').verify,
    protect: (on) => win.setContentProtection(on),
    cover,
    reveal,
  })
  ipcMain.handle('unlock', async (e) => {
    if (!gate || e.senderFrame !== gate.webContents.mainFrame || e.senderFrame.url !== gateUrl)
      throw Error('无效来源')
    try {
      await controller.unlock(gate)
    } catch (error) {
      return error.message
    }
    return null
  })
  win.on('show', () => {
    if (controller.locked) win.hide()
  })
  win.on('blur', controller.background)
  win.on('minimize', controller.background)
  win.on('focus', controller.foreground)
  win.on('restore', controller.foreground)
  win.on('closed', () => {
    closing = true
    controller.clear()
    if (gate && !gate.isDestroyed()) gate.destroy()
    powerMonitor.removeListener('lock-screen', controller.lock)
    powerMonitor.removeListener('suspend', controller.lock)
  })
  powerMonitor.on('lock-screen', controller.lock)
  powerMonitor.on('suspend', controller.lock)
  return {
    start: () => (controller.locked ? cover() : reveal()),
    get locked() {
      return controller.locked
    },
    activate() {
      const target = controller.locked ? gate : win
      target?.restore()
      target?.focus()
    },
    command: (p) => controller.command(p, win),
  }
}
module.exports = { privacyControl, privacyStore, attachPrivacy }
