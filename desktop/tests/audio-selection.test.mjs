import { test } from 'node:test'
import assert from 'node:assert/strict'
import { ruler, moveEdge, edgeKey } from '../ui/audio-selection.mjs'

test('ruler places whole-second grid lines at regular intervals without rounding the last mark', () => {
  const ticks = ruler(18.16, 1038)
  assert.deepEqual(
    ticks.map((t) => t.label),
    ['00:00', '00:02', '00:04', '00:06', '00:08', '00:10', '00:12', '00:14', '00:16', '00:18'],
  )
  for (const [i, t] of ticks.entries()) assert.ok(Math.abs(t.fraction * 18.16 - i * 2) < 1e-9)
  assert.ok(ruler(18.16, 490).length < ticks.length)
  assert.deepEqual(ruler(0, 650), [])
  assert.deepEqual(ruler(8, 0), [])
  assert.equal(ruler(0.1, 820)[1].label, '00:00.010')
  assert.equal(ruler(1200, 800)[1].label, '02:00')
})

test('moving a handle leaves the opposite sample untouched even when the ends meet', () => {
  assert.deepEqual(moveEdge(0, 1.50045, 'start', 0.123, 5), [0.123, 1.50045])
  assert.deepEqual(moveEdge(0.123, 1, 'end', -0.123, 5), [0.123, 0.123])
  assert.deepEqual(moveEdge(0, 1, 'start', 2, 5), [1, 1])
  assert.deepEqual(moveEdge(0.123, 1, 'end', 7, 5), [0.123, 5])
  assert.deepEqual(moveEdge(0.123, 1, 'start', -1, 5), [0, 1])
  assert.equal(edgeKey(0.5, 'ArrowLeft', false, 5), 0.499)
  assert.equal(edgeKey(0.5, 'ArrowRight', true, 5), 0.51)
  assert.equal(edgeKey(0.5, 'Home', false, 5), 0)
  assert.equal(edgeKey(0.5, 'End', false, 5.00555), 5.00555)
  assert.equal(edgeKey(0.5, 'Tab', false, 5), null)
})

test('editor accepts waveform drags, independent handle drags and keyboard undo without intercepting text input', async (t) => {
  const elements = new Map()
  const el = (id) => {
    if (!elements.has(id))
      elements.set(id, {
        style: {},
        lastChild: {},
        classList: { toggle() {} },
        dataset: {},
        setAttribute(name, value) {
          this[name] = value
        },
        click() {
          if (!this.disabled) this.onclick?.()
        },
        replaceChildren(...items) {
          this.children = items
        },
      })
    return elements.get(id)
  }
  const canvas = el('canvas')
  Object.assign(canvas, {
    clientWidth: 1000,
    clientHeight: 100,
    getBoundingClientRect: () => ({ left: 20 }),
    getContext: () => ({
      clearRect() {},
      fillRect() {},
      createLinearGradient: () => ({ addColorStop() {} }),
    }),
  })
  const cut = el('cut')
  cut.dataset.op = 'cut'
  const track = el('.track')
  track.setPointerCapture = (id) => {
    track.id = id
  }
  let keydown
  const mocks = {
    document: {
      querySelector: (selector) =>
        selector === 'dialog[open]' ? null : el(selector.replace(/^\.audio-page /, '')),
      querySelectorAll: (selector) => (selector.includes('[data-op]') ? [cut] : []),
      createElement: () => ({ style: {} }),
      addEventListener: (type, callback) => {
        if (type === 'keydown') keydown = callback
      },
    },
    AudioContext: class {},
    ResizeObserver: class {
      observe() {}
    },
    cancelAnimationFrame: () => {},
  }
  for (const [name, mock] of Object.entries(mocks)) {
    const original = Object.getOwnPropertyDescriptor(globalThis, name)
    globalThis[name] = mock
    t.after(() =>
      original ? Object.defineProperty(globalThis, name, original) : delete globalThis[name],
    )
  }
  const { editor } = await import('../ui/editor.mjs')
  const api = editor({ guard: (fn) => fn, currentScreen: () => 'audio' })
  assert.equal(el('.emptyAudio').hidden, false)
  api.load({ channels: [new Float32Array(2000)], sampleRate: 1000 }, '短音频')
  assert.equal(cut.disabled, true)
  const drag = (target, x, y) => {
    track.onpointerdown({ target, clientX: x + 20, pointerId: 4, button: 0 })
    assert.equal(track.id, 4)
    track.onpointermove({ pointerId: 4, clientX: y + 20 })
    track.onlostpointercapture({ pointerId: 4 })
  }
  const start = el('.edgeStart'),
    end = el('.edgeEnd')
  drag(canvas, 800, 200)
  assert.equal(el('.selection').textContent, '选区 1.200 秒')
  drag(start, 204, 304)
  assert.equal(el('.start').value, '0.600')
  assert.equal(el('.end').value, '1.600')
  drag(end, 800, 250)
  assert.equal(cut.disabled, true)
  end.onkeydown({ key: 'End', preventDefault() {} })
  start.onkeydown({ key: 'ArrowRight', preventDefault() {} })
  assert.equal(start['aria-valuenow'], '0.601')
  assert.equal(end['aria-valuenow'], '2.000')
  cut.click()
  assert.equal(el('.end').value, '0.601')
  const event = { ctrlKey: true, key: 'z', target: {}, preventDefault() {} }
  keydown({ ...event, target: { closest: () => true } })
  assert.equal(el('.end').value, '0.601')
  keydown(event)
  assert.equal(el('.end').value, '2.000')
  keydown({ ...event, shiftKey: true })
  assert.equal(el('.end').value, '0.601')
  api.load(null, '')
  assert.equal(start.hidden, true)
  assert.equal(el('.timelineScale').children.length, 0)
})
