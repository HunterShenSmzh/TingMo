'use strict'

const { join } = require('node:path')
const { promises: fs } = require('node:fs')
const allowed = new Set([
  'start',
  'chapter',
  'saved',
  'failure',
  'limit',
  'format',
  'pause',
  'finished',
  'offline',
  'online',
  'timeout',
  'lock-screen',
  'unlock-screen',
  'suspend',
  'resume',
  'unavailable',
])
const safe = (row) =>
  row &&
  Number.isSafeInteger(row.at) &&
  allowed.has(row.event) &&
  Number.isSafeInteger(row.chapter) &&
  row.chapter >= 0 &&
  row.chapter <= 30000
const causes = new Set([
  'auth',
  'limit',
  'busy',
  'network',
  'timeout',
  'provider',
  'format',
  'voice',
  'storage',
  'changed',
  'other',
])
const publicRow = ({ at, event, chapter, reason, status }) => ({
  at,
  event,
  chapter,
  ...(event === 'failure' || event === 'limit' || event === 'format'
    ? {
        ...(causes.has(reason) ? { reason } : {}),
        ...(Number.isInteger(status) && status >= 400 && status <= 599 ? { status } : {}),
      }
    : {}),
})

// The diagnostics file is separate from the library, contains no request data
// and uses a bounded list of event codes instead of exception messages.
function productionMonitor({ directory, blocker, power, testing = false }) {
  const file = join(directory, 'production-log.json')
  let active = false,
    id,
    rows = [],
    ready = false,
    queue = Promise.resolve()
  function release() {
    if (id != null) {
      try {
        blocker.stop(id)
      } catch {}
      id = undefined
    }
    active = false
  }
  function command({ event, chapter = 0, awake, reason, status } = {}) {
    if (event && !allowed.has(event)) throw Error('不支持此诊断事件。')
    const row = publicRow({ at: Date.now(), event, chapter, reason, status })
    if (event && !safe(row)) throw Error('请指定有效的章节。')
    if (event === 'start') {
      release()
      active = true
      if (awake && !testing) {
        try {
          id = blocker.start('prevent-app-suspension')
        } catch {
          row.event = 'unavailable'
        }
      }
    } else if (event === 'pause' || event === 'finished') release()
    queue = queue
      .catch(() => {})
      .then(async () => {
        if (!ready) {
          try {
            if ((await fs.stat(file)).size <= 65536) {
              const data = JSON.parse(await fs.readFile(file, 'utf8'))
              if (Array.isArray(data)) rows = data.filter(safe).slice(-100).map(publicRow)
            }
          } catch {}
          ready = true
        }
        if (event) {
          rows.push(row)
          rows = rows.slice(-100)
          await fs.writeFile(file, JSON.stringify(rows), { mode: 0o600 })
          return null
        }
        return { active, awake: id != null, rows: rows.slice().reverse() }
      })
    return queue
  }
  for (const event of ['suspend', 'resume', 'lock-screen', 'unlock-screen'])
    power.on(event, () => {
      if (active) command({ event }).catch(() => {})
    })
  return { release, command }
}
module.exports = { productionMonitor }
