import assert from 'node:assert/strict'
import { mkdir, mkdtemp, readFile, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { SourceBrowser } from '../shell/sources.cjs'
import { chapterRange } from '../ui/sources.mjs'

const build = fileURLToPath(new URL('../build/', import.meta.url))
const origin = 'books.example'
const rule = {
  name: '示例',
  base: 'https://books.example/',
  search: '/s?q={{key}}&p={{page}}',
  items: 'a',
  chapters: 'li a',
  body: 'article',
}
const brief = { origin, name: rule.name, paged: true }
const query = { action: 'search', query: '归船', page: 1, origin }
async function setup() {
  await mkdir(build, { recursive: true })
  const directory = await mkdtemp(join(build, 'source-case-'))
  const saved = []
  const api = new SourceBrowser({
    directory,
    window: () => null,
    request: async (action, args) => {
      assert.equal(action, 'importText')
      saved.push(args)
      return { id: 77 }
    },
  })
  api.run = async (p) => {
    if (p.action === 'parse') {
      assert.ok([JSON.stringify(rule), JSON.stringify([rule])].includes(p.raw))
      return { rules: [{ origin, fields: rule }], errors: [] }
    }
    assert.deepEqual(p.rule, rule)
    if (p.action === 'search')
      return { hits: [{ title: '归船', author: '风', url: 'https://books.example/book' }] }
    if (p.action === 'details') {
      assert.equal(p.hit.url, 'https://books.example/book')
      return {
        title: '归船',
        author: '风',
        intro: '夜航',
        chapters: [
          { title: '启程', url: '/1' },
          { title: '第二章 雨', url: '/2' },
        ],
      }
    }
    assert.equal(p.action, 'content')
    return { bodies: p.selected.map((i) => ['起风。', '下雨。'][i]) }
  }
  return { api, saved, directory }
}

test('chapter ranges support Chinese punctuation and enforce batch limits', () => {
  assert.deepEqual([...chapterRange('1-3，3至4,7', 10)], [0, 1, 2, 3, 6])
  for (const invalid of ['', '0', '5-2', '1-101', '201', '1,']) {
    assert.throws(() => chapterRange(invalid, 200))
  }
})

test('only saved rules and valid handles are usable; preview never writes and save orders chapters', async () => {
  const { api, saved } = await setup()
  assert.deepEqual(await api.call({ action: 'list' }), { rules: [] })
  const draft = await api.call({ action: 'parse', raw: JSON.stringify(rule) })
  assert.deepEqual(draft, { rules: [brief], errors: [] })
  await assert.rejects(api.call(query))
  assert.deepEqual(await api.call({ action: 'store' }), { rules: [brief] })
  await assert.rejects(api.call({ ...query, origin: 'invalid.example' }))
  const results = await api.call(query)
  assert.deepEqual(results.hits, [{ title: '归船', author: '风' }])
  const book = await api.call({
    action: 'details',
    id: results.id,
    index: 0,
    hit: { url: 'https://invalid.example/' },
  })
  assert.deepEqual(book.chapters, ['启程', '第二章 雨'])
  assert.deepEqual(await api.call({ action: 'preview', id: book.id, index: 1 }), { body: '下雨。' })
  const save = { action: 'save', id: book.id, selected: [1, 0, 0] }
  for (const selected of [[], [2], [-1], ['1'], Array(101).fill(0)]) {
    await assert.rejects(api.call({ ...save, selected }))
  }
  assert.equal(saved.length, 0)
  assert.deepEqual(await api.call(save), { id: 77 })
  assert.deepEqual(saved, [{ title: '归船', text: '第1章 启程\n起风。\n\n第二章 雨\n下雨。' }])
  await api.call({ action: 'cancel' })
  await assert.rejects(api.call(save))
  assert.equal(saved.length, 1)
})

test('JSON picker validates size and exporting never overwrites an existing file', async () => {
  const { api, directory } = await setup()
  const input = join(directory, 'input.json')
  const output = join(directory, 'output.json')
  api.dialog = {
    showOpenDialog: async () => ({ filePaths: [input] }),
    showSaveDialog: async () => ({ filePath: output }),
  }
  await assert.rejects(api.call({ action: 'parse', raw: '书'.repeat(400000) }), /1 MiB/)
  await writeFile(input, JSON.stringify(rule))
  await api.call({ action: 'parse', file: true })
  await api.call({ action: 'store' })
  assert.deepEqual(await api.call({ action: 'export' }), { count: 1 })
  assert.deepEqual(JSON.parse(await readFile(output, 'utf8')), [rule])
  await assert.rejects(api.call({ action: 'export' }), { code: 'EEXIST' })
  api.rules = null
  assert.deepEqual(await api.call({ action: 'list' }), { rules: [brief] })
})
