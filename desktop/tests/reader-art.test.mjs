import test from 'node:test'
import assert from 'node:assert/strict'
import { chapterRuns, bindArticle, bindFilteredArticle } from '../ui/reader-position.mjs'
import { inlineImageURL } from '../ui/reader-art.mjs'
import { excerpt } from '../ui/reader-selection.mjs'
import { finishDrag, wheelDelta } from '../ui/reader-turn.mjs'

const body = '🌊潮[12]。<script>字面文字</script>\n近岸'
const note = { kind: 'note', id: 1, anchor: 3, width: 4 }
const image = { kind: 'image', id: 2, anchor: 8, w: 140, h: 90, label: '海浪' }

test('选文按原文保存，朗读跳过脚注、静音段落和已修订手稿', () => {
  const section = {
    book: { id: 14 },
    chapter: 2,
    body: '🌊灯[1]。\n注释\n潮声。',
    cues: [
      { start: 0, end: 7, text: '🌊灯   。', speech: '手写稿' },
      { start: 11, end: 14, text: '潮声。' },
    ],
  }
  assert.deepEqual(excerpt(section, 2, 13), {
    book: 14,
    chapter: 2,
    start: 2,
    end: 13,
    text: '灯[1]。\n注释\n潮声',
    spoken: '灯   。\n潮声',
  })
  assert.equal(excerpt(section, 3, 6).spoken, '')
  assert.equal(excerpt(section, 8, 10).spoken, '')
  assert.equal(excerpt(section, 0, 0), null)
  assert.equal(excerpt(section, null, 6), null)
})

test('页边点按、快速轻扫与越过阈值可翻页，拖回会取消', () => {
  assert.equal(finishDrag(0, 0, 700, 0), true)
  assert.equal(finishDrag(40, 40, 700, 0.8), true)
  assert.equal(finishDrag(330, 330, 700, 0.1), true)
  assert.equal(finishDrag(12, 400, 700, 0.8), false)
  assert.equal(finishDrag(80, 80, 700, 0.1), false)
})

test('滚动翻页保留缩放快捷键并统一触控板和滚轮的方向与单位', () => {
  assert.equal(wheelDelta({ deltaX: 2, deltaY: 3, deltaMode: 1 }), 54)
  assert.equal(wheelDelta({ deltaX: -150, deltaY: 7, deltaMode: 0 }), -150)
  assert.equal(wheelDelta({ deltaY: 5, ctrlKey: true }), 0)
  assert.equal(wheelDelta({ deltaY: 5, shiftKey: true }), 0)
})

test('插图不占原文字数，脚注和图片重合时仍保留全部文本', () => {
  const plate = { ...image, anchor: 0 }
  const tail = { ...image, anchor: body.length }
  const inside = { ...image, anchor: 4 }
  const runs = chapterRuns(body, [image, note, tail, plate, inside])
  assert.equal(runs.map((r) => body.slice(r.start, r.end)).join(''), body)
  assert.equal(
    runs
      .filter((r) => r.note)
      .map((r) => body.slice(r.start, r.end))
      .join(''),
    '[12]',
  )
  assert.deepEqual(
    runs.filter((r) => r.image).map((r) => r.start),
    [0, 4, 8, body.length],
  )
  assert.equal(
    runs.filter((r) => r.image).every((r) => r.start === r.end),
    true,
  )
})
test('跳过外链、无效图像、破坏代理对的标记及重叠脚注', () => {
  const runs = chapterRuns(body, [
    { ...note, kind: 'web', target: 'https://example.invalid/' },
    { ...note, anchor: 0, width: 1 },
    { ...note, anchor: 1 },
    { ...image, anchor: 1 },
    { ...image, w: 50000 },
    { ...image, h: -1 },
    { ...note, anchor: 8, width: body.length },
    { ...note, anchor: 4 },
    note,
  ])
  assert.deepEqual(
    runs.filter((r) => r.note).map((r) => r.note),
    [note],
  )
  assert.ok(runs.every((r) => !r.image))
})
test('只允许本地 JPEG 数据，拒绝 URL 和超大图片', () => {
  assert.equal(inlineImageURL({ image: '/9j/AA==' }), 'data:image/jpeg;base64,/9j/AA==')
  for (const image of [
    'javascript:alert(1)',
    'https://example.invalid',
    '/9j/!',
    'data:image/svg+xml,',
    '/9j/' + '0'.repeat(5600000),
    null,
  ])
    assert.throws(() => inlineImageURL({ image }))
})

function article() {
  const doc = {
    createDocumentFragment: () => doc.createElement('fragment'),
    createTextNode: (text) => ({ textContent: text, nodeType: 3 }),
    createRange: () => ({
      setStart(node, offset) {
        this.startContainer = node
        this.startOffset = offset
      },
      setEnd(node, offset) {
        this.endContainer = node
        this.endOffset = offset
      },
    }),
    createElement: (tag) => ({
      tag,
      nodeType: 1,
      childNodes: [],
      ownerDocument: doc,
      setAttribute() {},
      style: { setProperty() {} },
      append(el) {
        this.childNodes.push(el)
      },
      replaceChildren(fragment) {
        this.childNodes = fragment.childNodes
      },
      get textContent() {
        return this.childNodes.map((n) => n.textContent).join('')
      },
    }),
  }
  return doc.createElement('article')
}

test('净化与简繁转换用原始标注定位，保留插图和脚注的原坐标', () => {
  const el = article()
  const text = '🌊潮[12]。岸'
  const data = { text, source: [0, 0, 2, 3, 4, 5, 6, 7, body.length - 1, body.length] }
  const mapping = bindFilteredArticle(el, body, [note, image], { paragraphs: true }, data)
  assert.equal(el.textContent, text)
  assert.equal(mapping.ordered[1], image)
  assert.equal(mapping.entry(mapping.targets.get(note)), note)
  const r = mapping.range(3, 7)
  assert.equal(mapping.source(r.startContainer, r.startOffset), 3)
  assert.equal(mapping.source(r.endContainer, r.endOffset), 7)
  const tail = mapping.range(body.length - 1, body.length)
  assert.equal(mapping.source(tail.startContainer, tail.startOffset), body.length - 1)
  assert.equal(mapping.source(tail.endContainer, tail.endOffset), body.length)
})

test('段落、空行与人物标记不占原文偏移，脚注、图片和 emoji 可精确往返', () => {
  const text = body + '\n\n下一段。'
  const el = article()
  const mapping = bindArticle(el, text, [note, image], {
    paragraphs: true,
    speaker: 'roles',
    cues: [
      { start: 0, role: '小舟' },
      { start: 8, role: '旁白' },
    ],
  })
  assert.equal(el.textContent, text)
  assert.equal(el.childNodes.length, 3)
  assert.equal(el.childNodes[0].childNodes[0].className, 'speakerBadge')
  assert.equal(mapping.source(el.childNodes[0].childNodes[0], 0), 0)
  for (let i = 0; i <= text.length; i++) {
    const range = mapping.range(i)
    assert.equal(mapping.source(range.startContainer, range.startOffset), i === 1 ? 0 : i)
  }
})

test('文本、嵌套脚注、图片、跨节点选区与原文 UTF-16 偏移双向对应', () => {
  const el = article()
  const map = bindArticle(el, body, [image, note])
  assert.equal(el.textContent, body)
  assert.deepEqual(map.ordered, [note, image])
  assert.equal(map.source(map.targets.get(note), 0), 3)
  assert.equal(map.source(map.targets.get(note), 1), 7)
  assert.equal(map.anchor(8), map.targets.get(image))
  assert.equal(map.source(el, el.childNodes.length), body.length)
  for (let start = 0; start <= body.length; start++) {
    const range = map.range(start, body.length)
    assert.equal(map.source(range.startContainer, range.startOffset), start === 1 ? 0 : start)
    assert.equal(map.source(range.endContainer, range.endOffset), body.length)
  }
  const span = map.range(2, 8)
  assert.equal(map.source(span.startContainer, span.startOffset), 2)
  assert.equal(map.source(span.endContainer, span.endOffset), 8)
  assert.notEqual(span.startContainer, span.endContainer)
})
test('旧库无标记时保留单文本节点和原始换行，不解释正文中的 HTML', () => {
  const el = article()
  const map = bindArticle(el, body)
  assert.equal(el.childNodes.length, 1)
  assert.equal(el.childNodes[0].nodeType, 3)
  assert.equal(el.textContent, body)
  assert.equal(map.source(el.childNodes[0], body.length - 2), body.length - 2)
  assert.equal(map.source(undefined, 0), null)
})
