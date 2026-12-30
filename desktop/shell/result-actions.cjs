'use strict'

const { randomUUID } = require('node:crypto')
const { lstat, realpath } = require('node:fs/promises')
const { join, dirname, resolve } = require('node:path')
const { spawn } = require('node:child_process')
const { once } = require('node:events')

// The shell can act only on an output it has just produced. Neither the UI nor
// an imported manifest gets to supply a path or a command.
const expired = () => new Error('文件已变化或结果已过期，请在保存位置核对。')
function matches(s, f) {
  return s.dev === f.dev && s.ino === f.ino && !s.isSymbolicLink()
}
async function inspect(r) {
  if (!r || resolve(await realpath(r.path)) !== r.path) throw expired()
  const directory = await lstat(r.path)
  if (!directory.isDirectory() || !matches(directory, r.directory)) throw expired()
  if (r.library) {
    const db = await lstat(join(r.path, 'library.sqlite'))
    if (!db.isFile() || !matches(db, r.library)) throw expired()
  }
  for (const f of r.files) {
    if (dirname(f.path) !== r.path || !/\.(wav|mp3|m4a|m4b|zip)$/i.test(f.path)) throw expired()
    const s = await lstat(f.path)
    if (!s.isFile() || !matches(s, f) || s.size !== f.size || s.mtimeMs !== f.mtimeMs)
      throw expired()
  }
}

async function copyFiles(paths) {
  // Pass only JSON on stdin, never interpolate filenames in PowerShell.
  const program = [
    "$ErrorActionPreference = 'Stop'",
    'Add-Type -AssemblyName System.Windows.Forms',
    '$list = New-Object System.Collections.Specialized.StringCollection',
    '$json = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::In.ReadToEnd()))',
    'foreach ($item in (ConvertFrom-Json -InputObject $json)) { [void]$list.Add($item) }',
    '[Windows.Forms.Clipboard]::SetFileDropList($list)',
  ].join('\n')
  const child = spawn(
    join(process.env.SystemRoot, 'System32/WindowsPowerShell/v1.0/powershell.exe'),
    [
      '-NoLogo',
      '-NoProfile',
      '-STA',
      '-NonInteractive',
      '-EncodedCommand',
      Buffer.from(program, 'utf16le').toString('base64'),
    ],
    { stdio: ['pipe', 'ignore', 'ignore'], windowsHide: true, timeout: 15000 },
  )
  child.stdin.on('error', () => {})
  const done = once(child, 'close')
  child.stdin.end(Buffer.from(JSON.stringify(paths)).toString('base64'))
  const [code] = await done
  if (code !== 0) throw Error('复制失败，请在文件夹中选择要分享的文件。')
}

function resultActions({
  project,
  shell,
  packaged,
  testing = false,
  platform = process.platform,
  copy = copyFiles,
  launch = spawn,
}) {
  const records = new Map()
  async function remember(kind, path, files = []) {
    records.delete(kind)
    if (!path) return {}
    try {
      const r = {
        kind,
        path: resolve(path),
        token: randomUUID(),
        directory: await lstat(path),
        files,
      }
      if (kind === 'restore') r.library = await lstat(join(path, 'library.sqlite'))
      await inspect(r)
      records.set(kind, r)
      return {
        outputToken: r.token,
        canCopy: platform === 'win32' && files.length > 0,
        fileCount: files.length,
      }
    } catch {
      // A network volume may not provide stable file identities. The export
      // itself still succeeded and its normal location remains visible.
      return {}
    }
  }
  async function use({ outputToken, action }) {
    const r = [...records.values()].find((row) => row.token === outputToken)
    try {
      await inspect(r)
    } catch {
      throw expired()
    }
    if (action === 'show') {
      if (!testing) {
        if (r.files.length === 1) shell.showItemInFolder(r.files[0].path)
        else if (await shell.openPath(r.path)) throw Error('无法打开文件夹，请检查保存位置。')
      }
    } else if (action === 'copy' && platform === 'win32' && r.kind === 'export' && r.files.length) {
      if (!testing) await copy(r.files.map((f) => f.path))
    } else if (action === 'launch' && r.kind === 'restore' && r.library) {
      if (!testing) {
        const args = packaged ? [] : [project]
        const child = launch(process.execPath, [...args, '--data-dir=' + r.path], {
          cwd: project,
          windowsHide: true,
          detached: true,
          stdio: 'ignore',
          shell: false,
        })
        await once(child, 'spawn')
        child.unref()
      }
    } else throw expired()
    return true
  }
  return { remember, use }
}
module.exports = { resultActions }
