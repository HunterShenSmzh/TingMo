'use strict'

// The same waveform as the toolbar, in the BGRA format used by nativeImage.
function studioBitmap(side = 32) {
  const bitmap = Buffer.alloc(side * side * 4)
  const levels = [4, 8, 6, 10, 5, 3]
  const corner = (n) => Math.max(0, Math.abs(n - 16) - 7)
  for (let y = 0; y < side; y++)
    for (let x = 0; x < side; x++) {
      const px = ((x + 0.5) * 32) / side,
        py = ((y + 0.5) * 32) / side
      if (corner(px) ** 2 + corner(py) ** 2 > 81) continue
      const bar =
        px >= 5 &&
        px < 27 &&
        (px - 5) % 4 < 2 &&
        Math.abs(py - 16) < levels[Math.floor((px - 5) / 4)]
      const t = (x + y) / (2 * side - 2)
      bitmap.set(
        bar ? [255, 255, 255, 255] : [134 + 121 * t, 152 - 58 * t, 255 - 111 * t * t, 255],
        (y * side + x) * 4,
      )
    }
  return bitmap
}
function studioIcon(nativeImage) {
  return nativeImage.createFromBitmap(studioBitmap(), { width: 32, height: 32 })
}

// Keep screen and system wake requests independent. The document can only
// request display wakefulness for its own visible reading window.
function desktopControls({ win, electron, activate, pause, testing = false }) {
  const { powerSaveBlocker, Tray, Menu, nativeImage, powerMonitor } = electron
  let awake = false,
    id,
    tray,
    locked = false,
    suspended = false
  function refresh() {
    const needed =
      awake && !locked && !suspended && !win.isDestroyed() && win.isVisible() && !win.isMinimized()
    if (testing) return false
    if (needed && id == null) {
      try {
        id = powerSaveBlocker.start('prevent-display-sleep')
      } catch {
        return false
      }
    } else if (!needed && id != null) {
      try {
        powerSaveBlocker.stop(id)
      } catch {}
      id = undefined
    }
    return id != null
  }
  function reader(enabled) {
    if (typeof enabled !== 'boolean') throw Error('常亮选项无效。')
    awake = enabled
    const held = refresh()
    if (
      enabled &&
      !testing &&
      !held &&
      !locked &&
      !suspended &&
      !win.isDestroyed() &&
      win.isVisible() &&
      !win.isMinimized()
    ) {
      awake = false
      throw Error('暂时无法保持屏幕常亮。')
    }
    return held
  }
  function clear() {
    if (tray && !tray.isDestroyed()) tray.destroy()
    tray = null
  }
  function production(event) {
    if (event === 'pause' || event === 'finished') return clear()
    if (event !== 'start' || testing || tray) return
    try {
      tray = new Tray(studioIcon(nativeImage))
      tray.setToolTip('听墨 · 制作中')
      tray.setContextMenu(
        Menu.buildFromTemplate([
          { label: '显示听墨', click: activate },
          { label: '暂停制作', click: pause },
        ]),
      )
      tray.on('click', activate)
    } catch {
      clear()
    }
  }
  const events = {
    'lock-screen': () => {
      locked = true
      refresh()
    },
    'unlock-screen': () => {
      locked = false
      refresh()
    },
    suspend: () => {
      suspended = true
      refresh()
    },
    resume: () => {
      suspended = false
      refresh()
    },
  }
  for (const [event, fn] of Object.entries(events)) powerMonitor.on(event, fn)
  for (const event of ['show', 'hide', 'minimize', 'restore']) win.on(event, refresh)
  function reset() {
    reader(false)
    clear()
  }
  win.webContents.on('render-process-gone', reset)
  win.webContents.on('did-start-navigation', (_event, details) => {
    if (details.isMainFrame) reset()
  })
  win.on('closed', () => {
    reset()
    for (const [event, fn] of Object.entries(events)) powerMonitor.off(event, fn)
  })
  return { reader, production }
}
module.exports = { desktopControls, studioIcon, studioBitmap }
