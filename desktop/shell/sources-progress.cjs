'use strict'

const { spawn } = require('node:child_process')
const maxResponse = 16 * 1024 * 1024

// Read the producer sequentially: SQLite must commit one complete chapter before reading the
// next. No partial text or response metadata can be mistaken for a chapter.
async function readChapters(stream, commit, active) {
  let pending = '',
    size = 0,
    finished = false
  for await (const chunk of stream) {
    size += Buffer.byteLength(chunk)
    if (size > maxResponse) throw Error('本次正文过长，请分批导入。')
    pending += chunk
    let at
    while ((at = pending.indexOf('\n')) !== -1) {
      if (!active()) throw Error('已停止读取。')
      const raw = pending.slice(0, at)
      pending = pending.slice(at + 1)
      let row
      try {
        row = JSON.parse(raw)
      } catch {
        throw Error('书源返回了不完整的章节。')
      }
      if (finished) throw Error('书源返回了多余的数据。')
      if (row.error) throw Error(row.error)
      if (row.result) {
        finished = true
        continue
      }
      if (
        !Number.isInteger(row.index) ||
        typeof row.body !== 'string' ||
        !row.body.trim() ||
        row.body.length > 256 * 1024
      )
        throw Error('书源未返回有效正文。')
      await commit(row.index, row.body)
    }
  }
  if (!active()) throw Error('已停止读取。')
  if (!finished || pending.trim()) throw Error('书源读取中断，请重试。')
}

async function runChapters(api, java, args, input, commit) {
  const child = spawn(java, args, { windowsHide: true, stdio: ['pipe', 'pipe', 'ignore'] })
  api.child = child
  const active = () => api.child === child
  let timedOut = false
  const timeout = setTimeout(() => {
    timedOut = true
    if (active()) child.kill()
  }, 150000)
  const finished = new Promise((resolve) => {
    child.once('error', () => resolve(false))
    child.once('close', (code) => resolve(code === 0))
  })
  child.stdin.on('error', () => {})
  child.stdin.end(input, 'utf8')
  try {
    await readChapters(child.stdout.setEncoding('utf8'), commit, active)
    if (!(await finished)) throw Error('书源组件未能正常退出。')
  } catch (error) {
    if (timedOut) throw Error('读取超时。')
    if (!active()) throw Error('已停止读取。')
    if (!child.pid) throw Error('书源组件启动失败，请检查桌面运行库。')
    throw error
  } finally {
    clearTimeout(timeout)
    if (active()) {
      api.child = null
      if (child.exitCode === null && child.signalCode === null) child.kill()
    }
    await finished
  }
}
module.exports = { runChapters, readChapters }
