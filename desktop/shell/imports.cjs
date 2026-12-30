'use strict'

const { createHash, randomUUID } = require('node:crypto')
const { lstat, opendir } = require('node:fs/promises')
const { basename, dirname, extname, join } = require('node:path')
const { RememberedFolder, folderId } = require('./imports-folder.cjs')

const extensions = [
  'txt',
  'epub',
  'docx',
  'mobi',
  'azw3',
  'umd',
  'fb2',
  'html',
  'htm',
  'xhtml',
  'zip',
]
const allowed = new Set(extensions.map((v) => '.' + v))
const maxEntries = 50000
const maxBooks = 5000

async function archiveStamp(path) {
  const info = await lstat(path, { bigint: true })
  if (!info.isFile() || info.isSymbolicLink()) throw new Error('请重新选择压缩包。')
  return [info.dev, info.ino, info.size, info.mtimeNs, info.ctimeNs].join(':')
}

// Identify the scan location without exposing or persisting native paths.
function folderStamp(path, nested) {
  const location = process.platform === 'win32' ? path.toLowerCase() : path
  return createHash('sha256')
    .update(JSON.stringify([location, nested]))
    .digest('hex')
}

// The renderer only sees a one-use batch token and file names, never an arbitrary read API.
class Imports {
  constructor(request, originals, options) {
    this.request = request
    this.originals = originals
    this.location = new RememberedFolder(options)
    this.generation = 0
  }

  async previous(action) {
    if (action === 'status') return this.location.status()
    if (action === 'forget') return this.location.forget()
    if (action !== 'scan') throw Error('请选择扫描目录。')
    const generation = ++this.generation
    const { path, id } = await this.location.checked()
    if (generation !== this.generation) return null
    return this.begin([path], { expected: id })
  }

  async begin(roots, { remember = false, expected } = {}) {
    if (!roots.length) return null
    this.generation++
    const batch = { id: randomUUID(), files: [], seen: new Set(), failures: [], scanned: 0 }
    this.batch = batch
    const directories = new Set()
    const visit = async (path, depth) => {
      if (this.batch !== batch || batch.seen.has(path)) return
      if (++batch.scanned > maxEntries || batch.files.length >= maxBooks || depth > 32)
        throw new Error('所选目录过大，请分批选择更小的文件夹。')
      batch.seen.add(path)
      try {
        const info = await lstat(path, { bigint: true })
        if (info.isSymbolicLink()) return
        if (info.isDirectory()) {
          const identity = [info.dev, info.ino].join(':')
          if (info.ino && directories.has(identity)) return
          if (info.ino) directories.add(identity)
          if (depth === 0 && roots.length === 1) batch.folder = true
          for await (const entry of await opendir(path)) {
            if (this.batch !== batch) break
            if (
              !entry.isSymbolicLink() &&
              (entry.isDirectory() || allowed.has(extname(entry.name).toLowerCase()))
            )
              await visit(join(path, entry.name), depth + 1)
          }
        } else if (info.isFile() && allowed.has(extname(path).toLowerCase())) batch.files.push(path)
      } catch (e) {
        if (!e.code) throw e
        if (batch.failures.length < 20) batch.failures.push(basename(path))
      }
    }
    try {
      if (remember || expected) {
        if (roots.length !== 1) throw Error('一次只能记住一个扫描目录。')
        const id = await folderId(roots[0])
        if (expected && id !== expected) throw Error('扫描文件夹已变化，请重新选择。')
        if (this.batch !== batch) return null
        if (remember) await this.location.save(roots[0], id)
        batch.folderIdentity = id
      }
      for (const path of roots) await visit(path, 0)
      if (this.batch !== batch) return null
      batch.files.sort((a, b) => a.localeCompare(b, 'zh-CN', { numeric: true }))
      const files = batch.files.map((path) => {
        const folder = dirname(path)
        return { name: basename(path), folder: basename(folder), stamp: folderStamp(folder) }
      })
      return { token: batch.id, files, failures: batch.failures }
    } catch (e) {
      if (this.batch === batch) this.batch = null
      throw e
    }
  }

  async contents({ token, index }) {
    const batch = this.batch
    if (
      !batch ||
      batch.id !== token ||
      !Number.isInteger(index) ||
      !batch.files[index] ||
      extname(batch.files[index]).toLowerCase() !== '.zip'
    )
      throw new Error('请选择压缩包。')
    const path = batch.files[index]
    const stamp = await archiveStamp(path)
    const list = await this.request('archiveEntries', { path })
    if (this.batch !== batch || (await archiveStamp(path)) !== stamp)
      throw new Error('压缩包内容已变化，请重新选择。')
    batch.preview = { index, stamp, length: list.entries.length }
    return list
  }
  async next({ token, index, encoding = '自动', selected, force = false }) {
    const batch = this.batch
    if (!batch || batch.id !== token || !Number.isInteger(index) || !batch.files[index])
      throw new Error('导入已结束，请重新选择文件。')
    const path = batch.files[index]
    if (batch.folderIdentity) {
      const id = await folderId(dirname(path))
      if (id !== batch.folderIdentity && !id.startsWith(batch.folderIdentity + '/'))
        throw Error('扫描文件夹已变化，请重新选择。')
      const info = await lstat(path)
      if (
        !info.isFile() ||
        info.isSymbolicLink() ||
        this.batch !== batch ||
        batch.files[index] !== path
      )
        throw Error('文件已变化，请重新扫描。')
    }
    if (selected != null || batch.preview?.index === index) {
      if (
        !Array.isArray(selected) ||
        !selected.length ||
        batch.preview?.index !== index ||
        (await archiveStamp(path)) !== batch.preview.stamp ||
        !selected.every((i) => Number.isInteger(i) && i >= 0 && i < batch.preview.length)
      )
        throw new Error('压缩包或选择已变化，请重新选择。')
      if (this.batch !== batch || batch.files[index] !== path)
        throw new Error('导入已结束，请重新选择文件。')
    }
    batch.files[index] = null
    const run = (originStamp) =>
      this.request('importBook', { path, encoding, selected, originStamp })
    const result = this.originals
      ? await this.originals.importingFile(
          path,
          run,
          batch.folder && force !== true ? encoding : null,
        )
      : await run('')
    if (extname(path).toLowerCase() === '.zip')
      for (const entry of result.entries || []) {
        const names = entry.name.replaceAll('\\', '/').split('/')
        names.pop()
        entry.folder = names.at(-1) || basename(path, extname(path))
        entry.stamp = folderStamp(path, names.join('/'))
      }
    return result
  }
  close() {
    this.generation++
    this.batch = null
  }
}
module.exports = { Imports, extensions }
