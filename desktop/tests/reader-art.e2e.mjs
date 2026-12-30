import assert from 'node:assert/strict'
import { writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { crc32 } from 'node:zlib'

// A small uncompressed EPUB fixture. No installed ZIP program, network, or user files required.
function archive(entries) {
  const local = [],
    central = []
  let at = 0
  for (const [key, raw] of Object.entries(entries)) {
    const name = Buffer.from(key),
      data = Buffer.from(raw)
    const h = Buffer.alloc(30)
    h.writeUInt32LE(0x04034b50)
    h.writeUInt16LE(20, 4)
    h.writeUInt32LE(crc32(data), 14)
    h.writeUInt32LE(data.length, 18)
    h.writeUInt32LE(data.length, 22)
    h.writeUInt16LE(name.length, 26)
    local.push(h, name, data)
    const c = Buffer.alloc(46)
    c.writeUInt32LE(0x02014b50)
    c.writeUInt16LE(20, 4)
    h.copy(c, 6, 4)
    c.writeUInt32LE(at, 42)
    central.push(c, name)
    at += h.length + name.length + data.length
  }
  const end = Buffer.alloc(22)
  end.writeUInt32LE(0x06054b50)
  end.writeUInt16LE(central.length / 2, 8)
  end.writeUInt16LE(central.length / 2, 10)
  end.writeUInt32LE(Buffer.concat(central).length, 12)
  end.writeUInt32LE(at, 16)
  return Buffer.concat([...local, ...central, end])
}

export async function verifyReaderArt(app, page, folder) {
  const path = join(folder, 'illustrated.epub')
  const image = await page.evaluate(() => {
    const canvas = document.createElement('canvas')
    canvas.width = 300
    canvas.height = 120
    const ctx = canvas.getContext('2d')
    const gradient = ctx.createLinearGradient(0, 0, 260, 140)
    gradient.addColorStop(0, '#2d7998')
    gradient.addColorStop(1, '#dec7ae')
    ctx.fillStyle = gradient
    ctx.fillRect(0, 0, 300, 120)
    ctx.fillStyle = '#fcf0c3'
    ctx.beginPath()
    ctx.arc(217, 46, 15, 0, Math.PI * 2)
    ctx.fill()
    return canvas.toDataURL('image/png').split(',')[1]
  })
  await writeFile(
    path,
    archive({
      mimetype: 'application/epub+zip',
      'META-INF/container.xml':
        '<container><rootfiles><rootfile full-path="O/main.opf"/></rootfiles></container>',
      'O/main.opf':
        '<package><metadata><title>蓝湾</title></metadata><manifest><item id="page" href="a.xhtml" media-type="application/xhtml+xml"/><item id="second" href="b.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="page"/><itemref idref="second"/></spine></package>',
      'O/b.xhtml': '<html><body><h1>返航</h1><p>灯塔的影子渐渐远去。</p></body></html>',
      'O/a.xhtml':
        '<html><body><p>🌊浮标<a epub:type="noteref" href="n.xhtml#sea">[1]</a>亮起。</p><img src="bay.png" alt="海湾"/><img src="https://example.invalid/remote.png"/><p>潮声又近了。&lt;script&gt;字面文字&lt;/script&gt;</p></body></html>',
      'O/n.xhtml':
        '<html><body><p id="sea">浮标指示航线。<script>throw Error()</script></p></body></html>',
      'O/bay.png': Buffer.from(image, 'base64'),
    }),
    { flag: 'wx' },
  )
  const click = (s) => page.locator(s).click()
  const popup = page.locator('.readerArt[open]')
  await click('[data-screen=shelf]')
  await page.waitForSelector('[data-page=shelf][data-busy=false]')
  await app.evaluate(({ dialog }, path) => {
    dialog.showOpenDialog = async () => ({ filePaths: [path], canceled: false })
  }, path)
  await click('.import')
  await page.waitForSelector('[data-page=read][data-busy=false] .chapterArt')
  await page.waitForFunction(() => {
    const doc = document.querySelector('foliate-view')?.renderer.getContents()[0]?.doc
    return doc?.querySelector('.bookPlate img')?.naturalWidth === 300
  })
  const inspect = () =>
    page.evaluate(() => {
      const doc = document.querySelector('foliate-view').renderer.getContents()[0].doc
      return {
        source: doc.querySelector('article').textContent,
        photos: doc.querySelectorAll('img').length,
        active: doc.querySelectorAll('article a,article script').length,
      }
    })
  const before = await inspect()
  assert.match(before.source, /🌊浮标\[1\]亮起。/)
  assert.match(before.source, /<script>字面文字<\/script>/)
  assert.equal(before.photos, 1)
  assert.equal(before.active, 0)
  const activate = (selector) =>
    page.evaluate((selector) => {
      document
        .querySelector('foliate-view')
        .renderer.getContents()[0]
        .doc.querySelector(selector)
        .click()
    }, selector)
  await activate('.noteRef')
  await popup.getByText('浮标指示航线。', { exact: true }).waitFor()
  await popup.locator('.submit').click()
  await popup.waitFor({ state: 'detached' })
  await activate('.bookPlate')
  await popup.locator('img').waitFor()
  await popup.locator('.zoom').click()
  await popup.locator('.fullSize').waitFor()
  await page.keyboard.press('Escape')
  await popup.waitFor({ state: 'detached' })
  assert.deepEqual(await inspect(), before)
  await click('.chapterArt')
  await popup.waitFor()
  await page.keyboard.press('Escape')
  await popup.waitFor({ state: 'detached' })
  const choose = (selector) =>
    page.evaluate((selector) => {
      const doc = document.querySelector('foliate-view').renderer.getContents()[0].doc
      const range = doc.createRange()
      range.selectNodeContents(doc.querySelector(selector).firstChild)
      doc.getSelection().removeAllRanges()
      doc.getSelection().addRange(range)
      doc.defaultView.focus()
    }, selector)
  await choose('.noteRef')
  await page.waitForSelector('.readerActions [data-selection=read]:disabled')
  await choose('article')
  await page.waitForSelector('.readerActions [data-selection=read]:enabled')
  await page.keyboard.press('Escape')
  await page.waitForSelector('.readerActions', { state: 'hidden' })
  if (
    (await page.isChecked('[data-pref=continuousReading]')) &&
    (await page.inputValue('[data-pref=flow]')) === 'scrolled'
  ) {
    await page.evaluate(() => document.querySelector('foliate-view').renderer.scrollToAnchor(1))
    await page.waitForSelector('.nextPage[data-edge=true]')
    await page.keyboard.press('PageDown')
    await page.waitForFunction(
      () =>
        document.querySelector('.chapterhead h2')?.textContent === '返航' &&
        document.querySelector('[data-page=read][data-busy=false]'),
    )
    await page.waitForSelector('.chapterArt', { state: 'detached' })
  }
}
