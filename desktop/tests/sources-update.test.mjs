import assert from 'node:assert/strict'
import test from 'node:test'
import { mkdir, mkdtemp, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { SourceBrowser } from '../shell/sources.cjs'
import { missingChapters } from '../ui/sources.mjs'

const build = fileURLToPath(new URL('../build/', import.meta.url))
const host = 'books.example'
const url = 'https://books.example/blue'
const hit = { url, title: '蓝湾', author: '船夫' }
const chapters = [1, 2, 3].map((n) => ({ title: '第' + n + '章', url: url + '/' + n }))

test('缺章按目录顺序且每次至多 100 章', () => {
  assert.deepEqual([...missingChapters(5, [0, 2])], [1, 3, 4])
  assert.equal(missingChapters(500, [0, 17]).size, 100)
  assert.deepEqual([...missingChapters(3, new Set([0, 1, 2]))], [])
})

test('源站只调整顺序时先确认，按链接保留重名章节，不重新下载正文', async () => {
  const { api, calls, net } = fixture()
  const previous = { book: 4, host, ...hit, links: chapters.map((c) => c.url) }
  const reordered = [...chapters].reverse().map((c) => ({ ...c, title: '同一标题' }))
  api.run = async (p) => {
    net.push(p)
    assert.equal(p.action, 'details')
    return { ...hit, chapters: reordered, intro: '海上探险' }
  }
  const catalog = await api.catalog(api.rules[0].fields, hit, true, previous)
  assert.equal(catalog.reorders, true)
  assert.equal(catalog.removed, 0)
  const request = { action: 'subscribe', id: catalog.id, selected: [] }
  await assert.rejects(api.call(request), /确认/)
  assert.equal(calls.length, 0)
  await api.call({ ...request, allowReorder: true })
  assert.equal(net.length, 1)
  assert.deepEqual(
    calls[0].order,
    reordered.map((c) => c.url),
  )
  assert.deepEqual(calls[0].entries, [])
  assert.equal(calls[0].intro, '海上探险')
  assert.equal(calls[0].allowReorder, true)
  const ambiguous = await api.catalog(api.rules[0].fields, hit, true, {
    ...previous,
    links: [...previous.links, url + '/gone'],
  })
  assert.match(ambiguous.conflict, /无法安全重排/)
  await assert.rejects(
    api.call({ ...request, id: ambiguous.id, selected: [1], allowReorder: true }),
    /无法安全重排/,
  )
  assert.equal(calls.length, 1)
})

function fixture() {
  const calls = [],
    net = []
  const api = new SourceBrowser({
    directory: build,
    request: async (method, p) => {
      assert.equal(method, 'sourceUpdate')
      calls.push(p)
      switch (p.action) {
        case 'lookup':
        case 'origin':
          return { book: 4, host, ...hit, links: [chapters[1].url, url + '/inactive'] }
        case 'subscriptions':
          return { books: [{ id: 4, host, title: '蓝湾', count: 2 }] }
        case 'network':
          return { id: 4, changed: true, added: p.entries.length }
        default:
          assert.fail(p.action)
      }
    },
  })
  api.rules = [{ origin: host, fields: { base: 'https://books.example/' } }]
  api.run = async (p) => {
    net.push(p)
    if (p.action === 'search') return { hits: [hit] }
    if (p.action === 'details') return { ...hit, chapters }
    if (p.action === 'content') return { bodies: p.selected.map((n) => '潮声' + n + '。') }
    assert.fail('unexpected request')
  }
  return { api, calls, net }
}

test('离线列表不访问网络，手动检查不暴露链接，补更不会请求已保存章节', async () => {
  const { api, calls, net } = fixture()
  const shelf = await api.call({ action: 'subscriptions' })
  assert.equal(shelf.books[0].title, '蓝湾')
  assert.equal(net.length, 0)
  const catalog = await api.call({ action: 'refresh', book: 4, url: 'https://invalid.example/' })
  assert.deepEqual(catalog.saved, [1])
  assert.equal(catalog.removed, 1)
  assert.ok(!JSON.stringify(catalog).includes('https://'))
  assert.deepEqual(net[0].hit, hit)
  const item = { action: 'subscribe', id: catalog.id }
  assert.deepEqual(await api.call({ ...item, selected: [1] }), { id: 4, changed: false })
  assert.equal(net.length, 1)
  await api.call({ ...item, selected: [2, 0, 1, 0] })
  assert.deepEqual(net[1].selected, [0, 2])
  assert.deepEqual(calls.at(-1), {
    action: 'network',
    host,
    ...hit,
    book: 4,
    order: chapters.map((c) => c.url),
    entries: [
      { index: 0, title: '第1章', body: '潮声0。' },
      { index: 2, title: '第3章', body: '潮声2。' },
    ],
  })
  assert.equal((await api.call({ ...item, selected: [2] })).changed, false)
  assert.equal(net.length, 2)
})

test('搜索与追更共享来源身份，取消和跨站目录均不允许继续请求', async () => {
  const { api, calls, net } = fixture()
  const search = await api.call({ action: 'search', origin: host, page: 1, query: '蓝湾' })
  const item = await api.call({ action: 'details', id: search.id, index: 0, track: true })
  assert.equal(item.book, 4)
  assert.deepEqual(calls[0], { action: 'lookup', host, url })
  await api.call({ action: 'cancel' })
  await assert.rejects(api.call({ action: 'subscribe', id: item.id, selected: [0] }))
  api.request = async () => ({ book: 4, host, ...hit, url: 'https://other.example/blue' })
  await assert.rejects(api.call({ action: 'refresh', book: 4 }), /站点不符/)
  assert.equal(net.length, 2)
})

test('本地比较只接受系统挑选的文件，窗口不接收路径或版本指纹，令牌一次有效', async () => {
  await mkdir(build, { recursive: true })
  const directory = await mkdtemp(join(build, 'revision-test-'))
  const path = join(directory, '海边.txt')
  await writeFile(path, '第一章 海边\n船。', { flag: 'wx' })
  const seen = []
  const api = new SourceBrowser({
    directory,
    window: () => null,
    dialog: { showOpenDialog: async () => ({ filePaths: [path] }) },
    request: async (method, p) => {
      assert.equal(method, 'sourceUpdate')
      seen.push(p)
      return p.action === 'inspect'
        ? { before: 1, after: 2, revision: 'private' }
        : { id: 9, added: 1 }
    },
  })
  const preview = await api.call({
    action: 'inspectEdition',
    path: 'not-selected',
    book: 9,
    encoding: 'UTF-8',
  })
  assert.equal(preview.name, '海边.txt')
  assert.ok(!('path' in preview) && !('revision' in preview))
  assert.deepEqual(seen[0], { action: 'inspect', path, book: 9, encoding: 'UTF-8' })
  const save = {
    action: 'saveEdition',
    mode: 'merge',
    book: 9,
    token: preview.token,
    path: 'not-selected',
    revision: 'stale',
  }
  await assert.rejects(api.call({ ...save, book: 4 }))
  await assert.rejects(api.call({ ...save, mode: 'replace' }))
  await api.call(save)
  assert.deepEqual(seen[1], {
    action: 'merge',
    book: 9,
    path,
    encoding: 'UTF-8',
    revision: 'private',
  })
  await assert.rejects(api.call(save))
  const second = await api.call({ action: 'inspectEdition', book: 9 })
  await api.call({ action: 'cancel' })
  await assert.rejects(api.call({ ...save, token: second.token }))
  assert.equal(seen.length, 3)
})
