import test from 'node:test'
import assert from 'node:assert/strict'
import { EventEmitter } from 'node:events'
import { desktopControls } from '../shell/desktop-controls.cjs'
import { failureInfo } from '../ui/production-monitor.mjs'

test('display inhibitor observes minimize, lock, suspend and crash independently of the production tray', () => {
  const win = new EventEmitter(),
    powerMonitor = new EventEmitter()
  const events = []
  let minimized = false,
    tray
  Object.assign(win, {
    webContents: new EventEmitter(),
    isVisible: () => true,
    isDestroyed: () => false,
    isMinimized: () => minimized,
  })
  class Tray extends EventEmitter {
    constructor() {
      super()
      tray = this
    }
    isDestroyed() {
      return this.destroyed
    }
    destroy() {
      this.destroyed = true
    }
    setToolTip(value) {
      this.tip = value
    }
    setContextMenu(menu) {
      this.menu = menu
    }
  }
  const electron = {
    Tray,
    powerMonitor,
    nativeImage: { createFromBitmap: (b) => b },
    Menu: { buildFromTemplate: (items) => items },
    powerSaveBlocker: {
      start: (kind) => {
        events.push(kind)
        return 0
      },
      stop: (id) => events.push(id),
    },
  }
  const c = desktopControls({
    win,
    electron,
    activate: () => events.push('open'),
    pause: () => events.push('pause'),
  })
  assert.equal(c.reader(true), true)
  c.production('start')
  minimized = true
  win.emit('minimize')
  powerMonitor.emit('lock-screen')
  minimized = false
  win.emit('restore')
  powerMonitor.emit('unlock-screen')
  powerMonitor.emit('suspend')
  powerMonitor.emit('resume')
  tray.menu[1].click()
  assert.deepEqual(events, [
    'prevent-display-sleep',
    0,
    'prevent-display-sleep',
    0,
    'prevent-display-sleep',
    'pause',
  ])
  c.production('pause')
  assert.ok(tray.destroyed)
  win.webContents.emit('render-process-gone')
  assert.equal(events.at(-1), 0)
  win.emit('closed')
  assert.equal(powerMonitor.listenerCount('resume'), 0)
})
test('diagnostic details reduce to an allowlisted class and bounded HTTP code', () => {
  assert.deepEqual(failureInfo({ message: 'private-response', httpStatus: 429 }), {
    reason: 'busy',
    status: 429,
  })
  assert.deepEqual(failureInfo({ message: '网络超时', httpStatus: 'private-field' }), {
    reason: 'timeout',
  })
  assert.deepEqual(failureInfo({ message: 'private', httpStatus: 401 }), {
    reason: 'auth',
    status: 401,
  })
})
