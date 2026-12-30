'use strict'

const { randomUUID } = require('node:crypto')
const { lstat, readFile, realpath, rename, unlink, writeFile } = require('node:fs/promises')
const { basename, dirname, isAbsolute, join, normalize, parse } = require('node:path')

const invalid = '上次扫描的文件夹不可用或已更换，请重新选择。'
const unavailable = '系统加密存储不可用，请取消「记住此文件夹」后重新选择。'
const canonical = (p) => (process.platform === 'win32' ? p.toLowerCase() : p)

// Check each ancestor before walking the tree. A persisted grant may never follow
// a replacement junction, even if its final file name or directory name is unchanged.
async function folderId(path) {
  if (!isAbsolute(path) || normalize(path) !== path) throw Error(invalid)
  const root = parse(path).root
  if (process.platform === 'win32' && !/^[a-z]:\\$/i.test(root)) throw Error(invalid)
  const chain = []
  for (let p = path; p !== root; p = dirname(p)) {
    if (chain.length > 64) throw Error(invalid)
    chain.push(p)
  }
  if (!chain.length) throw Error('请选择具体的书籍文件夹。')
  const identity = []
  for (const folder of chain.reverse()) {
    const stat = await lstat(folder, { bigint: true })
    if (stat.isSymbolicLink() || !stat.isDirectory() || !stat.ino) throw Error(invalid)
    identity.push([stat.dev, stat.ino, stat.birthtimeNs].join(':'))
  }
  if (canonical(await realpath(path)) !== canonical(path)) throw Error(invalid)
  return identity.join('/')
}

// This pointer stays in the machine-specific application profile, never in a library backup.
// It is read only after an explicit user action. The renderer only sees a display name.
class RememberedFolder {
  constructor({ directory, storage } = {}) {
    this.storage = storage
    this.file = directory && join(directory, 'scan-folder.bin')
  }

  secure() {
    try {
      return Boolean(
        this.file &&
        this.storage?.isEncryptionAvailable() &&
        (process.platform !== 'linux' ||
          this.storage.getSelectedStorageBackend?.() !== 'basic_text'),
      )
    } catch {
      return false
    }
  }

  async exists() {
    if (!this.file) return false
    try {
      const info = await lstat(this.file)
      if (!info.isFile() || info.isSymbolicLink() || info.nlink !== 1 || info.size > 65536)
        throw Error(invalid)
      return true
    } catch (e) {
      if (e.code === 'ENOENT') return false
      throw Error(invalid)
    }
  }

  async save(path, id) {
    if (!this.secure()) throw Error(unavailable)
    const bytes = this.storage.encryptString(JSON.stringify({ path, id }))
    if (!bytes?.length || bytes.length > 65536) throw Error(unavailable)
    await this.exists()
    const temp = this.file + '.' + randomUUID()
    await writeFile(temp, bytes, { flag: 'wx', mode: 0o600 })
    try {
      await rename(temp, this.file)
    } catch {
      await unlink(temp).catch(() => {})
      throw Error('未能保存扫描文件夹，请检查本地存储。')
    }
  }

  async read() {
    if (!this.secure() || !(await this.exists())) throw Error(invalid)
    try {
      const item = JSON.parse(this.storage.decryptString(await readFile(this.file)))
      if (typeof item.path !== 'string' || typeof item.id !== 'string' || !item.id) throw Error()
      return item
    } catch {
      throw Error(invalid)
    }
  }

  async status() {
    const secure = this.secure()
    if (!(await this.exists())) return { secure }
    try {
      return { secure, remembered: true, name: basename((await this.read()).path) }
    } catch {
      return { secure, remembered: true }
    }
  }

  async forget() {
    if (await this.exists()) await unlink(this.file)
    return { secure: this.secure() }
  }

  async checked() {
    try {
      const { path, id } = await this.read()
      if ((await folderId(path)) !== id) throw Error()
      return { path, id }
    } catch {
      throw Error(invalid)
    }
  }
}

module.exports = { RememberedFolder, folderId }
