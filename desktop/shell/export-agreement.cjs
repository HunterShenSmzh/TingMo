'use strict'

const { join } = require('node:path')
const { readFile, writeFile, lstat } = require('node:fs/promises')

// Local to this desktop profile. Do not put acceptance in book or settings backups.
function createAgreement(profile, { testing = false } = {}) {
  const { notice } = require('./runtime.cjs')
  const record = join(profile, 'agreement-1.0')
  const marker = 'TingMo Agreement 1.0\n'
  async function accepted() {
    if (testing) return true
    try {
      const info = await lstat(record)
      return (
        info.isFile() && info.size === marker.length && (await readFile(record, 'utf8')) === marker
      )
    } catch (error) {
      if (error.code === 'ENOENT') return false
      throw error
    }
  }
  return async ({ action = 'state' } = {}) => {
    if (action === 'text') return readFile(notice, 'utf8')
    if (action === 'state') return { accepted: await accepted() }
    if (action !== 'accept') throw new Error('未知用户协议操作。')
    if (!(await accepted())) {
      try {
        await writeFile(record, marker, { flag: 'wx', mode: 0o600 })
      } catch (error) {
        if (error.code !== 'EEXIST' || !(await accepted()))
          throw new Error('无法保存协议确认，请检查本机配置目录。')
      }
    }
    return { accepted: true }
  }
}

module.exports = { createAgreement }
