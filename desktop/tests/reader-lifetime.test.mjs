import assert from 'node:assert/strict'
import test from 'node:test'
import { loadReaderSource, readerLifetime } from '../ui/reader-lifetime.mjs'

test('还原窗口时只跳过正文尚未载入的排版，完成后恢复原方法', async () => {
  const doc = { body: null }
  const sizes = []
  const original = {
    render(width) {
      const { style } = this.getContents()[0].doc.body
      style.width = width
      sizes.push(width)
    },
  }
  const renderer = Object.assign(Object.create(original), { getContents: () => [{ doc }] })
  const view = {
    renderer,
    async goTo() {
      renderer.render(800)
      doc.body = { style: {} }
      renderer.render(920)
    },
  }
  await loadReaderSource(view)
  assert.equal(Object.hasOwn(renderer, 'render'), false)
  renderer.render(1220)
  assert.deepEqual(sizes, [920, 1220])
  renderer.render = original.render
  view.goTo = async () => {
    throw Error('load failed')
  }
  await assert.rejects(loadReaderSource(view), /load failed/)
  assert.equal(renderer.render, original.render)
})

function paper({ scrolled = true, loaded = true } = {}) {
  const events = []
  const fonts = Promise.withResolvers()
  const doc = {
    fonts: { ready: fonts.promise },
    getSelection: () => ({ removeAllRanges: () => events.push('clear') }),
  }
  const renderer = Object.assign(new EventTarget(), {
    scrolled,
    getContents: () => (loaded ? [{ doc }] : []),
  })
  const view = {
    style: {},
    renderer,
    setAttribute(key, value) {
      this[key] = value
    },
    async goTo(source) {
      events.push(source)
      loaded = true
    },
    close() {
      events.push('close')
      this.renderer = null
    },
    remove() {
      events.push('remove')
    },
  }
  return { events, fonts, view }
}
test('快速换书时先撤销旧页交互，再等待页面、字体、背景帧与最后一次延迟滚动', async () => {
  const { events, fonts, view } = paper()
  const turn = Promise.withResolvers()
  let waits = 0
  const life = readerLifetime(
    view,
    async () => {
      assert.ok(view.renderer)
      events.push('frame')
    },
    async (ms) => {
      assert.ok(ms > 250)
      if (!waits++) view.renderer.dispatchEvent(new Event('scroll'))
      events.push('scroll')
    },
  )
  const pending = life.track(turn.promise)
  const retiring = life.close()
  assert.equal(life.close(), retiring)
  assert.equal(view.inert, true)
  assert.equal(view['aria-hidden'], 'true')
  assert.deepEqual(events, [])
  turn.resolve()
  await pending
  await new Promise((resolve) => setImmediate(resolve))
  assert.deepEqual(events, ['clear'])
  fonts.resolve()
  await retiring
  assert.deepEqual(events, [
    'clear',
    'frame',
    'scroll',
    'frame',
    'scroll',
    'frame',
    'close',
    'remove',
  ])
})
test('未创建引擎提前取消不调用 destroy，已创建但未载入的分页视图仍完成初始化', async () => {
  const first = paper()
  first.view.renderer = undefined
  await readerLifetime(first.view).close()
  assert.deepEqual(first.events, ['remove'])
  const { view, fonts, events } = paper({ scrolled: false, loaded: false })
  fonts.resolve()
  await readerLifetime(view, async () => events.push('frame')).close()
  assert.deepEqual(events, ['source', 'clear', 'frame', 'close', 'remove'])
})
test('真实加载异常仍返回调用方，释放不会屏蔽引擎异常', async () => {
  const { view, fonts } = paper({ scrolled: false })
  fonts.resolve()
  const life = readerLifetime(view, async () => {})
  await assert.rejects(life.track(Promise.reject(Error('load failed'))), /load failed/)
  view.close = () => {
    throw Error('destroy failed')
  }
  await assert.rejects(life.close(), /destroy failed/)
})
