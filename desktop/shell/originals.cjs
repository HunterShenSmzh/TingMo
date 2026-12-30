'use strict'

const { createHash, randomUUID } = require('node:crypto')
const { lstat, open, realpath } = require('node:fs/promises')
const {
  basename,
  dirname,
  isAbsolute,
  join,
  normalize,
  parse,
  relative,
  sep,
} = require('node:path')
const { size } = require('./audio-maintenance.cjs')

const supported = /\.(?:txt|epub|docx|mobi|azw3|umd|fb2|x?html|htm)$/i
const maxBytes = 64n * 1024n * 1024n
const canonical = (path) => (process.platform === 'win32' ? path.toLowerCase() : path)

function inside(parent, path) {
  const name = relative(canonical(parent), canonical(path))
  return !isAbsolute(name) && name !== '..' && !name.startsWith('..' + sep)
}
function stamp(info) {
  if (
    !info.isFile() ||
    info.isSymbolicLink() ||
    info.nlink !== 1n ||
    !info.ino ||
    info.size <= 0n ||
    info.size > maxBytes
  )
    return null
  return [info.dev, info.ino, info.size, info.mtimeNs, info.ctimeNs, info.birthtimeNs].join(':')
}

async function isLibrary(path) {
  for (const file of ['tingmo.json', 'books.sqlite', 'library.sqlite']) {
    try {
      await lstat(join(path, file))
      return true
    } catch (error) {
      if (error.code !== 'ENOENT') return true
    }
  }
  return false
}

// No renderer-supplied path is ever opened here. Walk from the drive root before resolving
// the leaf so a replacement junction or symlink cannot redirect an old selection.
async function observe(path, protectedRoots) {
  if (
    !isAbsolute(path) ||
    path !== normalize(path) ||
    !supported.test(path) ||
    protectedRoots.some((root) => inside(root, path))
  )
    return null
  const root = parse(path).root
  if (
    process.platform === 'win32' &&
    (!/^[a-z]:\\$/i.test(root) || /[:*?"<>|]/.test(path.slice(root.length)))
  )
    return null
  const folders = []
  for (let folder = dirname(path); ; folder = dirname(folder)) {
    if (folders.length > 64) return null
    folders.push(folder)
    if (folder === root) break
  }
  try {
    for (const folder of folders.reverse()) {
      const dir = await lstat(folder)
      if (dir.isSymbolicLink() || !dir.isDirectory() || (await isLibrary(folder))) return null
    }
    const id = stamp(await lstat(path, { bigint: true }))
    if (!id || canonical(path) !== canonical(await realpath(path))) return null
    return id
  } catch {
    return null
  }
}

function checkedIds(books) {
  if (
    !Array.isArray(books) ||
    !books.length ||
    books.length > 5000 ||
    !books.every((id) => Number.isSafeInteger(id) && id > 0) ||
    new Set(books).size !== books.length
  )
    throw new Error('请每次选择 1 至 5000 本书。')
  return [...books]
}

const clean = (text) => text.replace(/[\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]/g, ' ')
function createOriginals({
  request,
  directory,
  project,
  dialog,
  window,
  audio,
  busy = () => false,
}) {
  let pending,
    removing = false,
    importing = 0
  const identify = (path) => observe(path, [project, directory])
  async function unchanged(item) {
    if (
      !item.path ||
      !item.stamp ||
      !/^[a-f0-9]{64}$/.test(item.hash) ||
      /[\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]/.test(item.path) ||
      (await identify(item.path)) !== item.stamp
    )
      return false
    try {
      const file = await open(item.path, 'r')
      try {
        if (stamp(await file.stat({ bigint: true })) !== item.stamp) return false
        const digest = createHash('sha256')
        const buffer = Buffer.alloc(64 * 1024)
        for (let size = 0; ;) {
          const { bytesRead } = await file.read(buffer)
          if (!bytesRead) break
          size += bytesRead
          if (size > Number(maxBytes)) return false
          digest.update(buffer.subarray(0, bytesRead))
        }
        if (
          digest.digest('hex') !== item.hash ||
          stamp(await file.stat({ bigint: true })) !== item.stamp
        )
          return false
      } finally {
        await file.close()
      }
      return (await identify(item.path)) === item.stamp
    } catch {
      return false
    }
  }
  const checkBusy = () => {
    if (importing || busy()) throw new Error('请等待导入、备份、导出或录音整理完成。')
  }
  async function inspect(books) {
    pending = null
    const {
      items,
      revision,
      audio: scan,
    } = await request('bookOriginals', {
      action: 'inspect',
      books,
      includeAudio: true,
    })
    if (!revision || items.length !== books.length || items.some((item, i) => item.id !== books[i]))
      throw new Error('书架已变化，请重新选择。')
    // The import path is used only during rescans. Removing a book must work even
    // when its original disk is offline and must never touch any external file.
    let plan
    try {
      if (scan) plan = await audio().planRemoval(scan)
    } catch {
      // A damaged or redirected audio store must not block library-only removal.
    }
    const token = randomUUID()
    pending = { token, books, items, revision, plan, expires: Date.now() + 300000 }
    return { token, audio: plan ? { files: plan.files.size, bytes: plan.estimate } : null }
  }
  async function confirm(items, plan) {
    const count = items.length === 1 ? '《' + clean(items[0].title) + '》' : items.length + ' 本书'
    const note = plan
      ? '同时清理 ' +
        plan.files.size +
        ' 个独占录音文件，预计释放 ' +
        size(plan.estimate) +
        '。共用录音和已导出的文件保留。'
      : '保留磁盘上的录音文件。'
    const result = await dialog.showMessageBox(window(), {
      type: 'warning',
      title: '移出书架',
      message: '确定要移出' + count + '吗？',
      detail: '将删除书库中的副本、进度、笔记和台本，无法撤销。所有原文件都会保留。\n\n' + note,
      buttons: ['取消', plan ? '移出并清理音频' : '确认移出'],
      defaultId: 0,
      cancelId: 0,
      noLink: true,
    })
    return result.response === 1
  }
  async function remove(params) {
    if (removing) throw new Error('正在处理上次书架操作。')
    checkBusy()
    const books = checkedIds(params.books)
    removing = true
    try {
      if (params.action === 'inspect') return await inspect(books)
      const review = pending
      pending = null
      if (
        params.action !== 'remove' ||
        !review ||
        params.token !== review.token ||
        Date.now() >= review.expires ||
        String(books) !== String(review.books)
      )
        throw new Error('书籍选择已失效，请重新打开移出窗口。')
      const plan = params.cleanAudio === true ? review.plan : null
      if (params.cleanAudio && !plan) throw new Error('请重新核对录音占用。')
      if (!(await confirm(review.items, plan))) return { cancelled: true }
      checkBusy()
      const manager = plan && audio()
      if (manager) manager.recordings.maintenance = true
      try {
        const { removed, audio: committed } = await request('bookOriginals', {
          action: 'remove',
          books,
          revision: review.revision,
          includeAudio: !!plan,
        })
        if (removed !== books.length) throw new Error('书架已变化，请重新选择。')
        if (!plan) return { removed }
        try {
          const result = await manager.finishRemoval(plan, committed)
          return { removed, released: result.saved, skipped: result.skipped }
        } catch {
          return { removed, cleanupFailed: true }
        }
      } finally {
        if (manager) manager.recordings.maintenance = false
      }
    } finally {
      removing = false
    }
  }
  async function importingFile(path, run, scanEncoding) {
    if (removing) throw new Error('正在整理书架，请稍后重试。')
    importing++
    try {
      const stamp = (await identify(path)) || ''
      if (stamp && scanEncoding) {
        const match = await request('bookOriginals', {
          action: 'match',
          path,
          stamp,
          encoding: scanEncoding,
        })
        if (match.id && (await unchanged({ path, stamp, hash: match.hash })))
          return {
            entries: [{ id: match.id, name: basename(path) }],
            failures: [],
            unchanged: true,
          }
      }
      return await run(stamp)
    } finally {
      importing--
    }
  }
  return {
    remove,
    importingFile,
    get busy() {
      return removing
    },
  }
}

module.exports = { createOriginals }
