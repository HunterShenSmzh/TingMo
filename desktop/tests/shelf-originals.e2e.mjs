import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { crc32 } from 'node:zlib'

// A tiny deterministic UTF-8 ZIP fixture with only stored entries and no external source files.
function archive(rows) {
  const parts = [],
    directory = []
  let offset = 0
  for (const [name, body] of rows) {
    const title = Buffer.from(name),
      data = Buffer.from(body)
    const header = Buffer.alloc(30)
    header.writeUInt32LE(0x04034b50)
    header.writeUInt16LE(20, 4)
    header.writeUInt16LE(0x800, 6)
    header.writeUInt32LE(crc32(data), 14)
    header.writeUInt32LE(data.length, 18)
    header.writeUInt32LE(data.length, 22)
    header.writeUInt16LE(title.length, 26)
    parts.push(header, title, data)
    const entry = Buffer.alloc(46)
    entry.writeUInt32LE(0x02014b50)
    entry.writeUInt16LE(20, 4)
    header.copy(entry, 6, 4)
    entry.writeUInt32LE(offset, 42)
    directory.push(entry, title)
    offset += header.length + title.length + data.length
  }
  const index = Buffer.concat(directory)
  const end = Buffer.alloc(22)
  end.writeUInt32LE(0x06054b50)
  end.writeUInt16LE(rows.length, 8)
  end.writeUInt16LE(rows.length, 10)
  end.writeUInt32LE(index.length, 12)
  end.writeUInt32LE(offset, 16)
  return Buffer.concat([...parts, index, end])
}

export async function verifyOriginals(app, page, root) {
  const call = (method, params = {}) =>
    page.evaluate(([m, p]) => window.tingmo.call(m, p), [method, params])
  const click = (s) => page.locator(s).click()
  const shelf = async () => {
    await click('[data-screen=shelf]')
    await page.waitForSelector('[data-page=shelf][data-busy=false]')
  }
  const choose = (path) =>
    app.evaluate(({ dialog }, path) => {
      dialog.showOpenDialog = async () => ({ filePaths: [path], canceled: false })
    }, path)
  const confirm = (response) =>
    app.evaluate(({ dialog }, response) => {
      const original = dialog.showMessageBox
      dialog.showMessageBox = async (_parent, options) => {
        dialog.showMessageBox = original
        if (
          options.title !== '移出书架' ||
          options.defaultId !== 0 ||
          !options.detail.includes('所有原文件都会保留')
        )
          throw new Error('需要单独确认并默认保留原文件')
        return { response }
      }
    }, response)
  const before = new Set((await call('library')).books.map((b) => b.id))
  const pasted = await call('importText', {
    title: '群鸟样书 · 草稿',
    text: '第一章 晨雾\n雾消散后，群鸟从湖面掠过。',
  })
  const source = join(root, '群鸟样书.zip')
  const bytes = archive([
    ['群鸟样书 · 渔船.txt', '第一章 飞鸟\n渔船在海面慢慢前行。'],
    ['不选的书.txt', '第一章 山色\n小路蜿蜒穿过山谷。'],
  ])
  await writeFile(source, bytes, { flag: 'wx' })
  await choose(source)
  await shelf()
  await click('.import')
  await click('.archivePreview .archiveToggle')
  assert.ok(await page.locator('.archivePreview .submit').isDisabled())
  await page.check('.archivePreview label:has-text("渔船") input')
  assert.equal(await page.textContent('.archivePreview .submit'), '导入 1 本')
  await click('.archivePreview .submit')
  await page.waitForSelector('[data-page=read][data-busy=false]')
  const imported = (await call('library')).books.filter(
    (b) => !before.has(b.id) && b.id !== pasted.id,
  )
  assert.equal(imported.length, 1)
  assert.ok(imported[0].title.includes('渔船'))
  await shelf()
  await page.selectOption('.bookGroup', '')
  await page.fill('.librarySearch input', imported[0].title)
  await page.waitForFunction(
    (title) => document.querySelector('.hero h1').textContent === title,
    imported[0].title,
  )
  await click('.bookInfo')
  await click('.bookShortcuts .removeBook')
  const inspect = async () => {
    await page.waitForSelector('.removeBooks .submit:enabled')
    assert.equal(await page.locator('.removeBooks [name=trash]').count(), 0)
    const checkbox = page.locator('.removeBooks [name=cleanAudio]')
    assert.ok(await checkbox.isDisabled())
    assert.ok(!(await checkbox.isChecked()))
    assert.match(await page.textContent('.audioEstimate'), /预计释放 0 B/)
  }
  const submit = async (response) => {
    await confirm(response)
    await click('.removeBooks .submit')
    await page.waitForSelector('.removeBooks', { state: 'detached' })
  }
  await inspect()
  await submit(0)
  assert.ok((await call('library')).books.some((b) => b.id === imported[0].id))
  await page.fill('.librarySearch input', '群鸟样书')
  await click('.multiBooks')
  await click('.selectBooks')
  await click('[data-batch=remove]')
  await inspect()
  assert.equal(await page.locator('.removeList li').count(), 2)
  await submit(1)
  assert.deepEqual(new Set((await call('library')).books.map((b) => b.id)), before)
  assert.deepEqual(await readFile(source), bytes)
  console.log('PASS ZIP preview and selection, native cancel, two-book removal, preserved archive')
}
