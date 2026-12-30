import assert from 'node:assert/strict'
import { test } from 'node:test'
import { mkdir, mkdtemp, readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { SourceBrowser } from '../shell/sources.cjs'
import { rankHits, chapterMatches } from '../ui/sources-editor.mjs'

const root = fileURLToPath(new URL('../build/ui-test/', import.meta.url))
const origin = 'book.example',
  base = 'https://book.example/'
const profile = {
  name: '本机静态测试',
  base,
  search: '/find?q={{key}}',
  items: 'a',
  chapters: '#list a',
  body: '#content',
}
const query = { action: 'search', origin, query: '小舟', page: 1 }
const hit = { url: base + 'reader', author: '小岛', title: '小舟' }
const catalog = {
  ...hit,
  chapters: [
    { title: '启程', url: base + 'one' },
    { title: '归航', url: base + 'two' },
  ],
}
async function isolated() {
  await mkdir(root, { recursive: true })
  const directory = await mkdtemp(join(root, 'source-editor-'))
  const net = []
  const api = new SourceBrowser({
    directory,
    dialog: { showSaveDialog: async () => ({ filePath: join(directory, 'export.json') }) },
    window: () => null,
    request: async (method, input) => {
      assert.equal(method, 'sourceUpdate')
      if (input.action === 'origin' || input.action === 'lookup')
        return {
          book: 7,
          title: '小舟',
          author: '小岛',
          host: origin,
          url: hit.url,
          links: [base + 'one'],
        }
      throw Error('未请求保存')
    },
  })
  api.run = async (p) => {
    if (p.action === 'parse') {
      const rules = [JSON.parse(p.raw)].flat()
      if (rules.some((r) => !r.items)) return { rules: [], errors: ['缺少结果项'] }
      return {
        rules: rules.map((fields) => ({ fields, origin: new URL(fields.base).hostname })),
        errors: [],
      }
    }
    if (p.action === 'address') return { url: base + 'find?q=%D6%D0' }
    net.push(p.action)
    if (p.action === 'search') return { hits: [hit] }
    if (p.action === 'details') return { ...catalog, title: api.title || catalog.title }
    throw Error('未请求正文')
  }
  await api.call({ action: 'edit', fields: profile })
  return { api, net, directory }
}

test('编辑校验后才落盘，禁止静默换站及同站重复创建', async () => {
  const { api, net } = await isolated()
  await assert.rejects(
    api.call({ action: 'edit', origin, fields: { ...profile, base: 'https://other.example/' } }),
    /新建/,
  )
  await assert.rejects(
    api.call({ action: 'edit', origin, fields: { ...profile, items: '' } }),
    /结果项/,
  )
  await assert.rejects(api.call({ action: 'edit', fields: profile }), /已有/)
  assert.deepEqual((await api.call({ action: 'fields', origin })).fields, profile)
  const changed = { ...profile, name: '新规则', reverse: 'true', encoding: 'GB18030' }
  await api.call({ action: 'edit', origin, fields: changed })
  api.rules = null
  assert.deepEqual((await api.call({ action: 'fields', origin })).fields, changed)
  assert.deepEqual(net, [])
})

test('停用、导出、重新载入和移除只影响规则，停用后旧搜索和旧目录均失效', async () => {
  const { api, net, directory } = await isolated()
  const { id } = await api.call(query)
  const book = await api.call({ action: 'details', id, index: 0, track: true })
  await api.call({ action: 'enable', origin, enabled: false })
  await assert.rejects(api.call({ action: 'details', id, index: 0 }), /重新/)
  await assert.rejects(api.call({ action: 'preview', id: book.id, index: 0 }), /目录/)
  api.rules = null
  assert.equal((await api.call({ action: 'list' })).rules[0].disabled, true)
  await assert.rejects(api.call(query), /启用/)
  await assert.rejects(api.call({ action: 'refresh', book: 7 }), /启用/)
  await api.call({ action: 'parse', raw: JSON.stringify(profile) })
  assert.equal((await api.call({ action: 'store' })).rules[0].disabled, true)
  await api.call({ action: 'export' })
  assert.deepEqual(JSON.parse(await readFile(join(directory, 'export.json'), 'utf8')), [profile])
  await api.call({ action: 'enable', origin, enabled: true })
  await assert.rejects(api.call({ action: 'forget', origin }), /确认/)
  await api.call({ action: 'forget', origin, confirm: true })
  api.rules = null
  assert.deepEqual(await api.call({ action: 'list' }), { rules: [] })
  assert.deepEqual(net, ['search', 'details'])
})

test('核对地址只读已保存规则或当前搜索结果，手填链接不能触发联网', async () => {
  const { api, net } = await isolated()
  const address = (kind, params) =>
    api.call({ action: 'address', kind, url: 'https://other.example/', ...params })
  assert.equal((await address('site', { origin })).url, base)
  assert.equal(
    (await address('search', { origin, page: 1, query: '中' })).url,
    base + 'find?q=%D6%D0',
  )
  assert.deepEqual(net, [])
  const { id } = await api.call(query)
  assert.equal((await address('hit', { id, index: 0 })).url, hit.url)
  await assert.rejects(address('hit', { id, index: 2 }), /重新搜索/)
  const book = await api.call({ action: 'details', id, index: 0, track: true })
  assert.equal((await address('book', { id: book.id })).url, hit.url)
  assert.equal((await address('chapter', { id: book.id, index: 1 })).url, base + 'two')
  await assert.rejects(address('chapter', { id: 'stale', index: 1 }), /目录/)
  assert.deepEqual(net, ['search', 'details'])
})

test('发现书名变更时阻止读入正文及合并', async () => {
  const { api, net } = await isolated()
  api.title = '另一条船'
  const book = await api.call({ action: 'refresh', book: 7 })
  assert.match(book.conflict, /书名/)
  await assert.rejects(api.call({ action: 'subscribe', id: book.id, selected: [1] }), /书名/)
  assert.deepEqual(net, ['details'])
})

test('匹配全角、带书名号的标题与作者，并保留站点原始选章下标', () => {
  const hits = [
    { title: '海边' },
    { title: '舟０１的故事' },
    { title: '岸边', author: '舟01' },
    { title: '《舟 01》' },
  ]
  assert.deepEqual(
    rankHits(hits, '舟01').map((row) => row.index),
    [3, 2, 1, 0],
  )
  const names = ['出海', '第一卷 归航', '第二卷 归航', '小岛']
  assert.deepEqual(chapterMatches(names, '归 航'), [1, 2])
  assert.deepEqual(chapterMatches(names, '２'), [1])
  assert.deepEqual(chapterMatches(names, ''), [0, 1, 2, 3])
})
