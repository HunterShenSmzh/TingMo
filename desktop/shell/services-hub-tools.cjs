'use strict'

const { randomUUID } = require('node:crypto')
const { inspectWave } = require('./services-audio.cjs')
const { HubSession, tools, identifier, audioBytes, hubEndpoint } = require('./services-hub.cjs')
const { options } = require('./services-hub-models.cjs')

function checkedWave(input) {
  if (!(input instanceof Uint8Array) || input.length > 32 * 1024 * 1024)
    throw new Error('工具仅接受单份 32 MiB 以内的 WAV。')
  const bytes = Buffer.isBuffer(input) ? input : Buffer.from(input)
  try {
    inspectWave(bytes)
  } catch {
    throw new Error('请检查 WAV 格式，需使用单声道或双声道 PCM / 浮点录音。')
  }
  return bytes
}

function toolInput(p) {
  const tool = tools.find((t) => t.id === p.model)
  if (!tool) throw new Error('请选择 Hub 音频工具。')
  const route = p.route ?? '',
    language = p.language ?? '',
    text = p.text ?? ''
  if (tool.routes ? typeof route !== 'string' || !Object.hasOwn(tool.routes, route) : route !== '')
    throw new Error('请选择可用的 Vevo 2 任务。')
  if (tool.languages.length ? !tool.languages.includes(language) : language !== '')
    throw new Error('请选择此模型支持的语言。')
  const needsText =
    ['对齐', '音频生成'].includes(tool.group) ||
    ['zero_shot_tts', 'text_to_singing'].includes(route)
  const allowsText = needsText || !!route || tool.id === 'qwen3_asr'
  const needsSource =
    tool.group !== '音频生成' &&
    (!route ||
      /_s?vc$/.test(route) ||
      ['singing_style_conversion', 'humming_to_singing', 'instrument_to_singing'].includes(route))
  if (
    typeof text !== 'string' ||
    text.length > 65536 ||
    /[\u0000-\u0008\u000B-\u000C\u000E-\u001F]|(?:^|\s)(?:sk-|bearer\s)|[a-z]:[\\\/]|\\\\/i.test(
      text,
    )
  )
    throw new Error('请检查输入文本，最多 65536 字，勿包含密钥或文件路径。')
  if (needsText && !text.trim()) throw new Error('请填写此任务所需的文本。')
  if (!allowsText && text.trim()) throw new Error('此工具不接收文本。')
  if ((needsSource || (route && !text.trim())) && !p.source) throw new Error('请选择原音 WAV。')
  if (tool.group === '音频生成' && p.source) throw new Error('此任务不支持原音。')
  if (!!p.reference !== ['换声', 'Vevo 2'].includes(tool.group))
    throw new Error('请检查任务所需的参考音。')
  const request = { options: options(tool.id, p.extra) }
  if (language) request.language = language
  if (text.trim()) request.text = text.trim()
  if (route) request.task_route = route
  return {
    tool,
    request,
    source: p.source ? checkedWave(p.source) : null,
    reference: p.reference ? checkedWave(p.reference) : null,
  }
}

function output(tool, data) {
  const tracks = []
  const stems = data.named_audio_outputs
  if (stems && (!Array.isArray(stems) || stems.length > 32)) throw new Error('Hub 多轨结果无效。')
  const names = {
    vocals: '人声',
    vocal: '人声',
    drums: '鼓',
    bass: '贝斯',
    other: '其他',
    instrumental: '伴奏',
    accompaniment: '伴奏',
  }
  if (!['识别', '对齐'].includes(tool.group)) {
    for (const entry of stems || []) {
      if (typeof entry?.audio !== 'string' || !entry.audio) continue
      const id = typeof entry.id === 'string' ? entry.id.replace(/[\p{Cc}]/gu, '').slice(0, 40) : ''
      const key = id.toLowerCase()
      const label = Object.hasOwn(names, key) ? names[key] : id || '音轨 ' + (tracks.length + 1)
      tracks.push({ label, audio: entry.audio })
    }
    if ((!tracks.length || tool.group !== '分离') && typeof data.audio === 'string' && data.audio)
      tracks.push({ label: '输出音频', audio: data.audio })
    if (!tracks.length) throw new Error('Hub 未返回可用音轨。')
  }
  let json
  try {
    // Do not return audio blobs or server filenames to metadata exports.
    json = JSON.stringify(data, (key, value) =>
      ['audio', 'path', 'voice_ref', 'voice_samples', 'audio_path'].includes(key)
        ? undefined
        : value,
    )
    if (json.length > 4 * 1024 * 1024) throw new Error()
  } catch {
    throw new Error('Hub 返回的结果信息过大或格式无效。')
  }
  return { json, text: typeof data.text === 'string' ? data.text : '', tracks }
}

class HubTools {
  constructor(send) {
    this.send = send
    this.jobs = new Map()
  }
  drop(ticket) {
    clearTimeout(this.jobs.get(ticket)?.timer)
    this.jobs.delete(ticket)
  }
  async run(p, revision) {
    if (p.op === 'hubDrop') {
      this.drop(p.ticket)
      return null
    }
    if (p.revision !== revision) throw new Error('服务配置已改变，请重新确认 Hub 地址。')
    if (['hubSubmit', 'hubCatalog', 'hubInstances', 'hubEndpoint'].includes(p.op)) {
      const url = hubEndpoint(p.url)
      const hub = new HubSession(url, this.send)
      if (p.op === 'hubEndpoint') return { url }
      if (p.op === 'hubCatalog') return hub.catalog()
      if (p.op === 'hubInstances') return hub.instances()
      if (p.confirmed !== true || !identifier(p.instance))
        throw new Error('请确认授权素材、目标实例、接口和费用。')
      if (this.jobs.size >= 3 || this.submitting)
        throw new Error('请先完成当前任务或关闭其他工具窗口。')
      const { tool, request, source, reference } = toolInput(p)
      this.submitting = true
      try {
        const instance = await hub.ready(tool.id, p.instance)
        if (source) request.audio = await hub.upload(source)
        if (reference) request.voice_ref = await hub.upload(reference)
        const task = await hub.submit(tool.id, instance, request)
        const ticket = randomUUID()
        const timer = setTimeout(() => this.drop(ticket), 60 * 60000)
        timer.unref()
        this.jobs.set(ticket, { task, tool, hub, revision, timer })
        return { ticket, id: task.id }
      } finally {
        this.submitting = false
      }
    }
    const job = this.jobs.get(p.ticket)
    if (!job || job.revision !== revision) throw new Error('工具任务已失效，请在 Hub 核对任务。')
    if (p.op === 'hubTrack') {
      const track = Number.isInteger(p.index) && job.result?.tracks[p.index]
      if (!track) throw new Error('未找到音轨。')
      return checkedWave(audioBytes(track.audio))
    }
    if (p.op !== 'hubPoll' || job.busy) throw new Error('请等待当前任务。')
    job.busy = true
    try {
      if (!job.result) {
        const status = await job.hub.poll(job.task)
        if (status !== 'DONE') {
          if (['FAILED', 'CANCELLED'].includes(status)) this.drop(p.ticket)
          return { status }
        }
        job.result = output(job.tool, await job.hub.result(job.task.id))
      }
      const { text, json, tracks } = job.result
      return { status: 'DONE', text, json, tracks: tracks.map((t) => t.label) }
    } finally {
      job.busy = false
    }
  }
}
module.exports = { HubTools, toolInput, output, checkedWave }
