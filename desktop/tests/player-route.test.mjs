import assert from 'node:assert/strict'
import test from 'node:test'
import {
  continuationMode,
  firstRecording,
  listeningAnchor,
  readingRoute,
  nextRecording,
} from '../ui/player-route.mjs'

const section = {
  book: { id: 42 },
  chapter: 3,
  body: '上文。🌊潮水映着月光。',
  chapters: [{ number: 1, extraReason: '出版信息' }, { number: 2 }, { number: 3 }, { number: 4 }],
  cues: [
    { id: 1, start: 0, end: 3, text: '上文。' },
    {
      id: 2,
      start: 3,
      end: 12,
      current: 'a',
      durationMs: 8000,
      text: '🌊潮水映着月光。',
      speech: 'Translated',
    },
  ],
}
const point = { book: 42, chapter: 3, id: 2, version: 'a', ms: 5000 }
test('正式边配边听可以接播，但不能把本次制作转为跨章合成授权', async () => {
  const mode = continuationMode({ intent: 'follow', continuous: true, chapters: 2 })
  assert.equal(mode, 'recorded')
  const target = { book: { id: 43, series: '海潮' }, chapter: 1, cues: [{ id: 1 }] }
  const input = {
    source: section,
    book: target.book,
    chapter: 1,
    mode,
    alive: () => true,
    call: async (op, params) => {
      assert.equal(op, 'open')
      assert.deepEqual(params, {
        book: 43,
        chapter: 1,
        mode: 'peek',
        compact: true,
        readOnly: true,
      })
      return target
    },
    shared: () => assert.fail('不检查或扩大已有授权'),
  }
  assert.equal(await nextRecording(input), undefined)
  assert.equal(await nextRecording({ ...input, making: () => true }), 'recorded')
  target.cues[0].current = 'take'
  assert.equal(await nextRecording(input), 'recorded')
  assert.equal(await nextRecording({ ...input, queued: true }), 'recorded')
  let running = true
  assert.equal(
    await nextRecording({
      ...input,
      alive: () => running,
      call: async () => {
        running = false
        return target
      },
    }),
    undefined,
  )
})

test('样片、仅播缓存、关闭连播和播完本章定时不自动翻章', () => {
  for (const intent of ['follow', 'recorded', 'ordinary']) {
    const play = { intent, continuous: true }
    assert.equal(continuationMode({ ...play, preview: true }), undefined)
    assert.equal(continuationMode({ ...play, chapters: 1 }), undefined)
    assert.equal(continuationMode({ ...play, continuous: false }), undefined)
    assert.equal(continuationMode(play), intent === 'ordinary' ? 'ordinary' : 'recorded')
  }
  assert.equal(continuationMode({ intent: 'cache', continuous: true }), undefined)
  assert.equal(continuationMode({ intent: 'preview', continuous: true }), undefined)
})

test('跨卷自动接播只读预检，不会用临时朗读替代缺句或拾取新授权', async () => {
  const target = { ...section, book: { id: 43 }, chapter: 1, cues: [{ id: 1 }] }
  const check = (options) =>
    nextRecording({
      source: section,
      book: target.book,
      chapter: 1,
      alive: () => true,
      mode: 'ordinary',
      call: async (op, p) => {
        assert.equal(op, 'open')
        assert.deepEqual(p, { book: 43, chapter: 1, mode: 'peek', compact: true, readOnly: true })
        return target
      },
      ...options,
    })
  assert.equal(await check(), undefined)
  assert.equal(await check({ making: () => true }), 'recorded')
  assert.equal(await check({ mode: 'cache', making: () => true }), undefined)
  assert.equal(await check({ shared: () => true }), 'ordinary')
  assert.equal(await check({ shared: () => true, queued: true }), undefined)
  target.cues[0].current = 'audio'
  assert.equal(await check({ shared: () => true, queued: true }), 'recorded')
  assert.equal(await check({ mode: 'cache' }), 'cache')
  let notices = 0
  assert.equal(await check({ alive: () => ++notices === 1 }), undefined)
})
const route = (params) =>
  readingRoute({
    screen: 'shelf',
    next: 'read',
    entry: section.book,
    source: section,
    target: {},
    session: 'book',
    ...params,
  })
test('悬浮条和读原文保留暂停或等待，只有明确续播会让暂停的同书继续播放', () => {
  for (const screen of ['shelf', 'settings', 'studio', 'read']) {
    assert.equal(route({ screen, target: { readAlong: true }, chapter: 3 }), 'follow')
    assert.equal(route({ screen, target: { fromListening: point }, chapter: 2 }), 'follow')
    assert.equal(route({ screen, listen: true }), 'resume')
  }
  assert.equal(route({ session: 'passage', target: { readAlong: true } }), 'follow')
  assert.equal(route({ session: 'preview', target: { readAlong: true } }), 'follow')
  for (const session of [null, 'preview', 'passage'])
    assert.equal(route({ session, listen: true }), null)
})
test('同书从阅读处打开时可独立翻页，不覆盖播放器的位置，明确跳转和换书按原流程', () => {
  assert.equal(route({ screen: 'read', entry: undefined }), 'stay')
  assert.equal(route({ screen: 'studio', entry: undefined }), 'browse')
  assert.equal(route({ chapter: 2, target: { readOffset: 15 } }), 'browse')
  assert.equal(route({ session: 'passage' }), 'browse')
  for (const explicit of [
    { target: point, listen: true },
    { chapter: 1, listen: true },
    { target: { peek: true } },
    { target: { advance: true } },
    { entry: { id: 43 }, listen: true },
    { entry: { id: 43 } },
    { entry: { index: 0 } },
    { entry: undefined, source: { book: { id: 42, hidden: true } } },
    { next: 'studio' },
    { next: 'settings' },
    { source: null },
    { session: null },
  ])
    assert.equal(route(explicit), null)
})
test('从收听处读使用原文和匹配录音时长，避开代理对中间位置，旧录音回退到句首', () => {
  assert.equal(listeningAnchor(section, point), 8)
  assert.equal(listeningAnchor(section, { ...point, ms: 1000 }), 3)
  assert.equal(listeningAnchor(section, { ...point, ms: 9000 }), 11)
  assert.equal(listeningAnchor(section, { ...point, ms: undefined }), 3)
  assert.equal(listeningAnchor(section, { ...point, version: 'b' }), 3)
  assert.equal(listeningAnchor(section, { ...point, id: 1, version: null }), 0)
  for (const stale of [{ chapter: 1 }, { book: 5 }, { id: 3 }])
    assert.throws(() => listeningAnchor(section, { ...point, ...stale }), /变化/)
})
test('首次听书优先实际配齐的自选队列，否则按非正文设置和目录顺序选择已有录音', () => {
  assert.equal(firstRecording(section, {}, [], [4, 3, 1]), 3)
  assert.equal(firstRecording(section, {}, [2, 4, 3], [1, 3, 4]), 4)
  assert.equal(firstRecording(section, {}, [1], [1, 3]), 1)
  assert.equal(firstRecording(section, { unfilteredBooks: ['book:42'] }, [], [1, 3]), 1)
  assert.equal(firstRecording(section, {}, [], [1]), undefined)
  assert.equal(firstRecording(section, {}, [2], []), undefined)
})
