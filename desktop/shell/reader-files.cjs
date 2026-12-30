'use strict'

const { open, lstat, mkdir, writeFile } = require('node:fs/promises')
const { join, extname } = require('node:path')
const { createHash } = require('node:crypto')
const maxBytes = 32 * 1024 * 1024
const digest = (bytes) => createHash('sha256').update(bytes).digest('hex')
const fontMagic = (bytes) =>
  ['00010000', '4f54544f', '74746366', '74727565'].includes(bytes.subarray(0, 4).toString('hex'))
async function checked(path, limit) {
  const stat = await lstat(path)
  if (!stat.isFile() || stat.isSymbolicLink() || stat.size < 1 || stat.size > limit)
    throw Error('请选择有效的普通文件，主题最多 192 KB，图片或字体最多 32 MB。')
  return stat
}
async function read(path, limit = maxBytes) {
  const stat = await checked(path, limit)
  const fd = await open(path, 'r')
  try {
    const current = await fd.stat()
    if (
      !current.isFile() ||
      current.size !== stat.size ||
      current.dev !== stat.dev ||
      current.ino !== stat.ino
    )
      throw Error('文件已发生变化，请重试。')
    const bytes = Buffer.alloc(stat.size)
    let total = 0
    while (total < bytes.length) {
      const { bytesRead } = await fd.read(bytes, total, bytes.length - total)
      if (!bytesRead) throw Error('文件未读取完整。')
      total += bytesRead
    }
    return bytes
  } finally {
    await fd.close()
  }
}
function createReaderFiles({ dialog, window, directory, request }) {
  const root = join(directory, 'reader-assets')
  async function ensureRoot(create) {
    if (create) await mkdir(root, { recursive: true })
    const stat = await lstat(root)
    if (!stat.isDirectory() || stat.isSymbolicLink()) throw Error('阅读资源目录不可用。')
  }
  async function pick(extensions) {
    const result = await dialog.showOpenDialog(window(), {
      properties: ['openFile'],
      filters: [{ name: extensions.join(' / '), extensions }],
    })
    if (result.canceled || !result.filePaths.length) return null
    const path = result.filePaths[0]
    if (!extensions.includes(extname(path).slice(1).toLowerCase()))
      throw Error('文件格式不受支持。')
    return path
  }
  return async function readerFiles({ action, kind, id, themes } = {}) {
    if (action === 'readThemes') {
      const { decodeThemes, maxThemeBytes } = await import('../ui/reader-theme.mjs')
      const path = await pick(['json'])
      if (!path) return null
      return decodeThemes(
        new TextDecoder('utf-8', { fatal: true }).decode(await read(path, maxThemeBytes)),
      )
    }
    if (action === 'saveThemes') {
      const { encodeThemes } = await import('../ui/reader-theme.mjs')
      const data = encodeThemes(themes)
      const choice = await dialog.showSaveDialog(window(), {
        defaultPath: '听墨阅读主题.json',
        filters: [{ name: 'JSON', extensions: ['json'] }],
      })
      if (choice.canceled || !choice.filePath) return null
      if (extname(choice.filePath).toLowerCase() !== '.json') throw Error('请使用 .json 扩展名。')
      try {
        await writeFile(choice.filePath, data, { flag: 'wx' })
      } catch (e) {
        if (e.code === 'EEXIST') throw Error('文件已存在，请换个文件名。')
        throw e
      }
      return { count: themes.length }
    }
    if (!['font', 'paper'].includes(kind) || !['choose', 'load'].includes(action))
      throw Error('阅读资源请求无效。')
    const font = kind === 'font'
    const suffix = font ? '.font' : '.jpg'
    if (action === 'choose') {
      const path = await pick(font ? ['ttf', 'otf', 'ttc'] : ['png', 'jpg', 'jpeg'])
      if (!path) return null
      await checked(path, maxBytes)
      const bytes = font
        ? await read(path)
        : Buffer.from((await request('prepareImage', { path, banner: true })).image, 'base64')
      if (
        font
          ? !fontMagic(bytes) || bytes.length < 12
          : bytes.length < 4 || bytes[0] !== 255 || bytes[1] !== 216
      )
        throw Error(font ? '无法识别此字体。' : '背景图片无效。')
      id = digest(bytes)
      await ensureRoot(true)
      try {
        await writeFile(join(root, id + suffix), bytes, { flag: 'wx', mode: 0o600 })
      } catch (e) {
        if (e.code !== 'EEXIST') throw e
      }
    }
    if (typeof id !== 'string' || !/^[0-9a-f]{64}$/.test(id)) throw Error('阅读资源标识无效。')
    await ensureRoot(false)
    const bytes = await read(join(root, id + suffix))
    if (digest(bytes) !== id || (font ? !fontMagic(bytes) : bytes[0] !== 255 || bytes[1] !== 216))
      throw Error('阅读资源损坏，请重新导入。')
    return { id, bytes }
  }
}
module.exports = { createReaderFiles }
