'use strict'

const { spawn } = require('node:child_process')
const { createHash, randomUUID } = require('node:crypto')
const { mkdir, readFile, rename, writeFile } = require('node:fs/promises')
const path = require('node:path')
const readline = require('node:readline')
const { waveInfo } = require('./recordings.cjs')

// Only a fixed program is executed. Text and installed voice names travel as JSON via stdin.
const program = String.raw`
$ErrorActionPreference = 'Stop'
[Console]::InputEncoding = [Text.UTF8Encoding]::new($false)
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
Add-Type -AssemblyName System.Speech
$voice = New-Object System.Speech.Synthesis.SpeechSynthesizer
try {
    while ($null -ne ($line = [Console]::ReadLine())) {
        $stream = $null
        try {
            $inputData = ConvertFrom-Json -InputObject $line
            if ($inputData.list) {
                $voices = @($voice.GetInstalledVoices() | Where-Object Enabled | ForEach-Object { $_.VoiceInfo.Name })
                $result = @{ voices = $voices }
            } else {
                $voice.SelectVoice($inputData.voice)
                $voice.Rate = $inputData.rate
                $voice.Volume = $inputData.volume
                $stream = New-Object System.IO.MemoryStream
                $voice.SetOutputToWaveStream($stream)
                $voice.Speak([string]$inputData.text)
                $voice.SetOutputToNull()
                $result = @{ data = [Convert]::ToBase64String($stream.ToArray()) }
            }
            [Console]::WriteLine((ConvertTo-Json -InputObject $result -Compress))
        } catch { [Console]::WriteLine('{"error":true}') }
        finally { if ($stream) { $stream.Dispose() } }
    }
} finally { $voice.Dispose() }
`

class Narrator {
  constructor(directory) {
    this.directory = path.join(directory, 'speech')
    this.queue = Promise.resolve()
  }

  request(params, timeout = 45000) {
    const call = () =>
      new Promise((resolve, reject) => {
        if (!this.child) {
          const exe = path.join(
            process.env.SystemRoot,
            'System32/WindowsPowerShell/v1.0/powershell.exe',
          )
          const child = spawn(
            exe,
            [
              '-NoLogo',
              '-NoProfile',
              '-NonInteractive',
              '-EncodedCommand',
              Buffer.from(program, 'utf16le').toString('base64'),
            ],
            { windowsHide: true, stdio: ['pipe', 'pipe', 'ignore'] },
          )
          this.child = child
          const exit = () => {
            if (this.child !== child) return
            this.child = null
            this.waiting?.(null)
          }
          child.once('error', exit)
          child.stdin.on('error', exit)
          child.once('exit', exit)
          readline.createInterface({ input: child.stdout }).on('line', (line) => {
            if (this.child === child) this.waiting?.(line)
          })
        }
        const timer = setTimeout(() => {
          this.child?.kill()
          this.child = null
          this.waiting = null
          reject(new Error('系统朗读超时，请调长请求超时或缩短分段。'))
        }, timeout)
        this.waiting = (message) => {
          clearTimeout(timer)
          this.waiting = null
          let result
          try {
            result = JSON.parse(message)
          } catch {}
          if (result && !result.error) resolve(result)
          else reject(new Error('系统朗读失败，请检查 Windows 语音包及音色。'))
        }
        this.child.stdin.write(JSON.stringify(params) + '\n')
      })
    return (this.queue = this.queue.then(call, call))
  }

  async voices(timeout) {
    if (process.platform !== 'win32') return []
    if (!this.names) this.names = (await this.request({ list: true }, timeout)).voices
    return this.names
  }

  async render({ voice, text, rate, volume, skipCache }, force = false, timeout) {
    if (!(await this.voices(timeout)).includes(voice))
      throw new Error('请在设置中选择本机可用的语音。')
    if (
      typeof text !== 'string' ||
      !text.trim() ||
      text.length > 8500 ||
      !Number.isInteger(rate) ||
      Math.abs(rate) > 10 ||
      !Number.isInteger(volume) ||
      volume < 1 ||
      volume > 100
    )
      throw new Error('语音参数或文本无效。')
    const params = { voice, text, rate, volume }
    const key = createHash('sha256').update(JSON.stringify(params)).digest('hex')
    const file = path.join(this.directory, key + '.wav')
    if (!force) {
      try {
        const bytes = await readFile(file)
        try {
          waveInfo(bytes)
          return bytes
        } catch {} // Invalid transient cache is regenerated.
      } catch (e) {
        if (e.code !== 'ENOENT') throw e
      }
    }
    const result = await this.request(params, timeout)
    const bytes = Buffer.from(result.data, 'base64')
    waveInfo(bytes)
    if (skipCache) return bytes
    await mkdir(this.directory, { recursive: true })
    const tmp = file + '.' + randomUUID() + '.tmp'
    await writeFile(tmp, bytes, { flag: 'wx' })
    await rename(tmp, file)
    return bytes
  }

  close() {
    this.child?.stdin.end()
  }
}
module.exports = { Narrator }
