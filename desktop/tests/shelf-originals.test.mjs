import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { mkdir, mkdtemp, writeFile, readFile, link } from 'node:fs/promises'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { Imports } from '../shell/imports.cjs'
import { createOriginals } from '../shell/originals.cjs'

const base = fileURLToPath(new URL('../build/ui-test/', import.meta.url))
const sample = '第一章 远足\n夕阳照在沙滩上。'
async function fixture() {
  await mkdir(base, { recursive: true })
  const root = await mkdtemp(join(base, 'shelf-original-'))
  const project = join(root, 'app'),
    directory = join(root, 'data'),
    books = join(root, 'books')
  for (const folder of [project, directory, books]) await mkdir(folder)
  const path = join(books, '远足.txt')
  await writeFile(path, sample, { flag: 'wx' })
  const state = {
    project,
    directory,
    path,
    books,
    trash: [],
    dialogs: [],
    removed: 0,
    importsCount: 0,
  }
  const options = {
    project,
    directory,
    busy: () => !!state.busy,
    window: () => null,
    dialog: {
      showMessageBox: async (_, message) => {
        state.dialogs.push(message)
        return { response: state.cancel ? 0 : 1 }
      },
    },
    trashItem: async (file) => {
      state.trash.push(file)
      if (state.noTrash) throw new Error('mock')
    },
    request: async (method, params) => {
      if (method === 'importBook') {
        state.importsCount++
        state.item = {
          id: 5,
          title: '远足',
          path: params.path,
          stamp: params.originStamp,
          hash: createHash('sha256').update(sample).digest('hex'),
        }
        return { entries: [{ id: 5, name: '远足.txt' }] }
      }
      assert.equal(method, 'bookOriginals')
      if (params.action === 'match') return params.encoding === '自动' ? state.item : {}
      if (params.action === 'inspect') return { items: [state.item], revision: 'book-v1' }
      assert.equal(params.action, 'remove')
      assert.equal(params.revision, 'book-v1')
      if (state.changed) throw new Error('已变化')
      await state.afterRemove?.()
      state.removed++
      return { removed: 1 }
    },
  }
  const api = createOriginals(options)
  const imports = new Imports(options.request, api)
  const { token } = await imports.begin([path])
  await imports.next({ token, index: 0 })
  const inspect = () => api.remove({ action: 'inspect', books: [5] })
  const submit = (token, values = {}) =>
    api.remove({ action: 'remove', token, books: [5], ...values })
  return Object.assign(state, { api, imports, inspect, submit })
}

test('移出只清除书库副本，旧版传入的回收站请求也不触碰源文件', async () => {
  const f = await fixture()
  const review = await f.inspect()
  assert.equal(review.audio, null)
  assert.ok(!JSON.stringify(review).includes(f.path))
  assert.deepEqual(await f.submit(review.token, { trash: true }), { removed: 1 })
  assert.deepEqual(f.trash, [])
  assert.equal(f.dialogs[0].defaultId, 0)
  assert.ok(!f.dialogs[0].detail.includes(f.path))
  await assert.rejects(f.submit(review.token, { trash: true }), /失效/)
  const g = await fixture()
  g.cancel = true
  assert.equal((await g.submit((await g.inspect()).token, { trash: true })).cancelled, true)
  assert.equal(g.removed, 0)
  assert.deepEqual(g.trash, [])
  assert.ok(!g.dialogs[0].detail.includes(g.path))
  assert.ok(g.dialogs[0].detail.includes('原文件都会保留'))
  assert.equal(g.dialogs[0].cancelId, 0)
})

test('一次性确认只作用于原清单，不能注入路径、替换书号或越过正在进行的工作', async () => {
  const f = await fixture()
  const first = await f.inspect()
  await assert.rejects(f.submit(first.token, { books: [6] }), /失效/)
  const second = await f.inspect()
  f.busy = true
  await assert.rejects(f.submit(second.token), /等待/)
  f.busy = false
  const task = await f.api.importingFile(f.path, async () => {
    await assert.rejects(f.inspect(), /等待/)
    return 'accepted'
  })
  assert.equal(task, 'accepted')
  const result = await f.submit(second.token, { trash: true, path: 'untrusted' })
  assert.deepEqual(result, { removed: 1 })
  assert.deepEqual(f.trash, [])
  assert.equal(await readFile(f.path, 'utf8'), sample)
})

test('来源变化不影响删除书库副本，书库冲突仍然阻止移出', async () => {
  const f = await fixture()
  f.item.hash = '0'.repeat(64)
  assert.equal((await f.submit((await f.inspect()).token)).removed, 1)
  const g = await fixture()
  await writeFile(g.path, '覆盖后的新文件')
  assert.equal((await g.submit((await g.inspect()).token)).removed, 1)
  assert.equal(await readFile(g.path, 'utf8'), '覆盖后的新文件')
  const h = await fixture()
  await link(h.path, join(h.books, '同一个文件.txt'))
  assert.equal(await h.api.importingFile(h.path, (stamp) => stamp), '')
  const j = await fixture()
  j.changed = true
  await assert.rejects(j.submit((await j.inspect()).token, { trash: true }), /变化/)
  assert.deepEqual(j.trash, [])
  const k = await fixture()
  k.afterRemove = () => writeFile(k.path, '另一个版本')
  assert.equal((await k.submit((await k.inspect()).token, { trash: true })).removed, 1)
  assert.deepEqual(k.trash, [])
  assert.equal(await readFile(k.path, 'utf8'), '另一个版本')
})

test('受保护的库、备份、样书、压缩包均不能成为原文件，系统失败绝不退化为删除', async () => {
  const f = await fixture()
  const backup = join(f.books, 'backup')
  await mkdir(backup)
  await writeFile(join(backup, 'tingmo.json'), '{}', { flag: 'wx' })
  for (const target of [
    join(backup, '原文.txt'),
    join(f.project, '样书.txt'),
    join(f.directory, '已有.txt'),
    join(f.books, '书包.zip'),
  ]) {
    await writeFile(target, sample, { flag: 'wx' })
    assert.equal(await f.api.importingFile(target, (id) => id), '')
  }
  f.noTrash = true
  const outcome = await f.submit((await f.inspect()).token, { trash: true })
  assert.deepEqual(outcome, { removed: 1 })
  assert.equal(await readFile(f.path, 'utf8'), sample)
})

test('重选目录只跳过完全一致的文档，切换编码或文件变化会重解析', async () => {
  const f = await fixture()
  async function rescan(encoding = '自动') {
    const { token } = await f.imports.begin([f.books])
    return f.imports.next({ token, index: 0, encoding })
  }
  assert.equal((await rescan()).unchanged, true)
  assert.equal(f.importsCount, 1)
  assert.equal((await rescan('GB18030')).unchanged, undefined)
  await writeFile(f.path, '流水与沙滩')
  assert.equal((await rescan()).unchanged, undefined)
  assert.equal(f.importsCount, 3)
})

test('单包勾选必须基于刚预览的清单，变化后不得按旧序号导入', async () => {
  const f = await fixture()
  const path = join(f.books, '临时.zip')
  await writeFile(path, 'local zip stub', { flag: 'wx' })
  const imports = new Imports(async (method, p) =>
    method === 'archiveEntries' ? { entries: ['甲.txt', '乙.txt'] } : { selected: p.selected },
  )
  async function preview() {
    const { token } = await imports.begin([path])
    const params = { token, index: 0 }
    await imports.contents(params)
    return params
  }
  const first = await preview()
  await assert.rejects(imports.next({ ...first, selected: [5] }), /重新选择/)
  assert.deepEqual((await imports.next({ ...first, selected: [1] })).selected, [1])
  const second = await preview()
  await writeFile(path, 'replaced')
  await assert.rejects(imports.next({ ...second, selected: [0] }), /重新选择/)
})
