import { test } from 'node:test'
import assert from 'node:assert/strict'
import { groupImported } from '../ui/collection-folders.mjs'
import { Imports } from '../shell/imports.cjs'
import { mkdir, mkdtemp, writeFile, readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { join } from 'node:path'

const rows = (stamp, names, base = 0) =>
  names.map((name, i) => ({ id: base + i + 1, folder: '群岛', stamp, name: name + '.txt' }))
const books = (rows) => rows.map(({ name, id }) => ({ id, title: name.slice(0, -4) }))
const changes = (plan) => plan.changes.map((row) => [row.book, row.series, row.volume])
test('目录仅在明确选择后记住，校验身份，支持增量、强制重扫及忘记目录', async () => {
  const build = fileURLToPath(new URL('../build/', import.meta.url))
  await mkdir(build, { recursive: true })
  const dir = await mkdtemp(join(build, 'fixture-remember-'))
  const books = join(dir, '航路')
  await mkdir(books)
  await writeFile(join(books, '卷一.txt'), '仅供模拟扫描。', { flag: 'wx' })
  let payload
  const storage = {
    isEncryptionAvailable: () => true,
    getSelectedStorageBackend: () => 'fixture',
    encryptString: (value) => {
      payload = value
      return Buffer.from('test-handle')
    },
    decryptString: (value) => {
      assert.equal(value.toString(), 'test-handle')
      return payload
    },
  }
  const scans = []
  const setup = () =>
    new Imports(
      async () => ({ id: 1 }),
      {
        importingFile: async (_path, run, mode) => {
          scans.push(mode)
          return run('')
        },
      },
      { directory: dir, storage },
    )
  const worker = setup()
  await worker.begin([books])
  assert.deepEqual(await worker.previous('status'), { secure: true })
  await worker.begin([books], { remember: true })
  assert.equal((await readFile(join(dir, 'scan-folder.bin'))).toString(), 'test-handle')
  const reopened = setup()
  assert.deepEqual(await reopened.previous('status'), {
    secure: true,
    remembered: true,
    name: '航路',
  })
  for (const force of [false, true]) {
    const batch = await reopened.previous('scan')
    assert.ok(!JSON.stringify(batch).includes(dir))
    await reopened.next({ token: batch.token, index: 0, force })
  }
  assert.deepEqual(scans, ['自动', null])
  payload = JSON.stringify({ path: books, id: 'replaced' })
  await assert.rejects(reopened.previous('scan'), /重新选择/)
  assert.deepEqual(await reopened.previous('forget'), { secure: true })
  await assert.rejects(worker.previous('scan'), /重新选择/)
  assert.equal(await readFile(join(books, '卷一.txt'), 'utf8'), '仅供模拟扫描。')
  const basic = new Imports(async () => assert.fail(), null, {
    directory: dir,
    storage: { isEncryptionAvailable: () => false },
  })
  await assert.rejects(basic.begin([books], { remember: true }), /系统加密/)
  assert.deepEqual(await basic.previous('status'), { secure: false })
})
test('纯数字与中文卷号、同名不同目录分开归档，单卷和重复卷号不擅自归档', () => {
  const items = [
    ...rows('a', ['00', '01', '02', '其他故事 Vol.1']),
    ...rows('b', ['第一卷', '第二卷'], 4),
    ...rows('c', ['01', '01', '02'], 6),
  ]
  assert.deepEqual(changes(groupImported(items, books(items))), [
    [1, '群岛', 0],
    [2, '群岛', 1],
    [3, '群岛', 2],
    [5, '群岛 (2)', 1],
    [6, '群岛 (2)', 2],
  ])
})
test('重扫保留手动卷序、脱离和其他系列成员，只补缺卷，重复内容不抢占归属', () => {
  const items = rows('a', ['01', '02', '03', '04', '05', '06'])
  const lib = books(items)
  Object.assign(lib[0], { series: '远航', volume: 2 })
  Object.assign(lib[1], { series: '远航', volume: 1 })
  Object.assign(lib[4], { series: '灯塔', volume: 3 })
  const next = groupImported([...items, { ...items[5], stamp: 'b' }], lib, {
    bindings: [{ stamp: 'a', series: '远航' }],
    detached: [3],
  })
  assert.deepEqual(changes(next), [[4, '远航', 3]])
  assert.equal(next.bindings.length, 1)
})
test('未指定源目录的散卷可在同册重扫后按原编号补入', () => {
  const items = rows('a', ['第1卷', '第2卷', '第3卷'])
  const lib = books(items)
  Object.assign(lib[0], { series: '群岛', volume: 1 })
  Object.assign(lib[2], { series: '群岛', volume: 3 })
  assert.deepEqual(changes(groupImported(items, lib)), [[2, '群岛', 2]])
})
test('导入器只返回同目录标识，压缩包内分层目录和根目录彼此独立', async () => {
  const base = fileURLToPath(new URL('../build/ui-test/', import.meta.url))
  await mkdir(base, { recursive: true })
  const dir = await mkdtemp(join(base, 'shelf-'))
  for (const name of ['01.txt', '02.txt', '云间.zip'])
    await writeFile(join(dir, name), 'fixture', { flag: 'wx' })
  const worker = new Imports(async () => ({
    entries: [
      { id: 3, name: '上/01.txt' },
      { id: 4, name: '下/02.txt' },
      { id: 5, name: '03.txt' },
    ],
  }))
  const batch = await worker.begin([dir])
  assert.ok(!JSON.stringify(batch.files).includes(base))
  assert.equal(new Set(batch.files.map((f) => f.stamp)).size, 1)
  const zip = await worker.next({
    token: batch.token,
    index: batch.files.findIndex((f) => f.name.endsWith('.zip')),
  })
  assert.equal(new Set(zip.entries.map((e) => e.stamp)).size, 3)
  assert.deepEqual(
    zip.entries.map((e) => e.folder),
    ['上', '下', '云间'],
  )
})
