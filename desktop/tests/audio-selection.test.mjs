import { test } from 'node:test'
import assert from 'node:assert/strict'
import { waveInfo } from '../shell/recordings.cjs'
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
  const exported = [],
    applied = [],
    prompts = [],
    returns = [],
    notices = []
  let allow = false,
    failApply = false,
    cancelExport = false,
    holdExport
  const clip = { channels: [new Float32Array(24000)], sampleRate: 24000 }
  const link = { book: 1, chapter: 2, id: 3, index: 0, version: 'old' }
  const mocks = {
    window: {
      tingmo: {
        async call(method, params) {
          if (method === 'export') {
            if (cancelExport) return null
            exported.push(params)
            if (holdExport) await holdExport
            return { name: '输出.wav' }
          }
          assert.equal(method, 'applyCue')
          if (failApply) throw Error('录音已更改')
          applied.push(params)
          return { current: 'new' }
        },
      },
    },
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
  const api = editor({
    guard: (fn) => fn,
    currentScreen: () => 'audio',
    authorizeExport: async () => true,
    notify: (message) => notices.push(message),
    ask: async (...args) => {
      prompts.push(args)
      return allow
    },
    returnToCue: async (context, edited) => returns.push({ ...context, edited }),
  })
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
  await t.test(
    'book WAV export is not Apply; cancel, undo, redo and version conflict preserve edits',
    async () => {
      api.load(clip, '书内句子', link)
      const trimHalf = () => {
        el('.end').onchange({ target: { valueAsNumber: 0.5 } })
        cut.click()
      }
      trimHalf()
      assert.equal(api.dirty, true)
      await el('.exportAudio').onclick()
      assert.equal(waveInfo(exported.at(-1).bytes).frames, 12000)
      assert.equal(applied.length, 0)
      assert.equal(api.dirty, true, '另存不能标记书内编辑已应用')
      assert.match(notices.at(-1), /未应用到本书/)
      assert.equal(await api.pending(), false)
      assert.match(prompts.at(-1)[1], /未应用到本书/)
      await el('.backToCue').onclick()
      assert.equal(returns.length, 0)
      assert.equal(api.dirty, true)
      assert.equal(el('.end').value, '0.500')

      el('.undo').click()
      assert.equal(api.dirty, false, '撤销回原音无待应用更改')
      el('.redo').click()
      assert.equal(api.dirty, true)
      allow = true
      failApply = true
      await assert.rejects(el('.applyToBook').onclick(), /录音已更改/)
      assert.equal(api.dirty, true)
      assert.equal(returns.length, 0)
      failApply = false
      await el('.applyToBook').onclick()
      assert.equal(applied.at(-1).version, 'old')
      assert.equal(waveInfo(applied.at(-1).bytes).frames, 12000)
      assert.equal(api.dirty, false)
      assert.equal(returns.at(-1).version, 'new')
      assert.equal(returns.at(-1).edited, true)
      api.load(clip, '书内句子', link)
      trimHalf()
      await el('.exportAudio').onclick()
      await el('.backToCue').onclick()
      assert.equal(api.dirty, false)
      assert.equal(returns.at(-1).edited, false)
      assert.equal(el('.end').value, '1.000')
    },
  )
  await t.test(
    'standalone WAV cancellation and export keep the original clean-state semantics',
    async () => {
      api.load(clip, '独立文件')
      el('.end').onchange({ target: { valueAsNumber: 0.5 } })
      cut.click()
      cancelExport = true
      await el('.exportAudio').onclick()
      assert.equal(api.dirty, true)
      cancelExport = false
      await el('.exportAudio').onclick()
      assert.equal(api.dirty, false)
      assert.doesNotMatch(notices.at(-1), /未应用到本书/)
      assert.equal(await api.pending(), true)
      // A save completion from a different load cannot clear an unsaved edit.
      let resolve
      holdExport = new Promise((r) => (resolve = r))
      const pending = el('.exportAudio').onclick()
      await Promise.resolve()
      api.load(clip, '另一书内句子', link)
      el('.end').onchange({ target: { valueAsNumber: 0.5 } })
      cut.click()
      resolve()
      await pending
      holdExport = null
      assert.equal(api.dirty, true)
      assert.equal(el('.end').value, '0.500')
    },
  )
  api.load(null, '')
  assert.equal(start.hidden, true)
  assert.equal(el('.timelineScale').children.length, 0)
})
