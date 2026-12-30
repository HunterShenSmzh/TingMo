import { encodeWave } from './pcm.mjs'
import { pitchWave, temporaryPitch } from './player-pitch.mjs'
import { voiceLabel } from './voice-labels.mjs'

const online = (voice) => voice?.startsWith('在线 · ')
const original = (cue) => cue.voiceText ?? cue.text
export const chunkSize = (value) =>
  Number.isInteger(value) && value >= 40 && value <= 1000 ? value : 200
export const temporarySpeed = (prefs) =>
  Number.isFinite(prefs.temporarySpeed) && prefs.temporarySpeed >= 0.5 && prefs.temporarySpeed <= 2
    ? prefs.temporarySpeed
    : 1

export function readerChoices(voices, routes) {
  const choices = [
    { label: voices.some((v) => !online(v)) ? '本机默认' : '请选择音色', voice: '', profileId: '' },
  ]
  for (const voice of voices)
    choices.push({
      label: online(voice)
        ? voiceLabel(voice)
        : voice.replace(/^Microsoft /, '').replace(/ Desktop$/, ''),
      voice,
      profileId: '',
    })
  for (const route of routes) {
    if (!route.id) continue
    for (const voice of route.voices)
      choices.push({
        label: route.label + ' · ' + voiceLabel(voice).replace(/^在线 · /, ''),
        voice,
        profileId: route.id,
      })
  }
  return choices
}

// Never infer consent to a paid voice from a book's casting or the default studio voice.
export function directVoice(prefs, voices) {
  if (prefs.temporaryVoice && voices.includes(prefs.temporaryVoice)) return prefs.temporaryVoice
  if (!online(prefs.voice) && voices.includes(prefs.voice)) return prefs.voice
  return voices.find((voice) => !online(voice)) || ''
}

function requestVoice(prefs, voices, services) {
  const profileId = prefs.temporaryProfile || ''
  const voice = profileId ? prefs.temporaryVoice : directVoice(prefs, voices)
  if (!voice) throw new Error('当前没有本机语音，请在播放设置中选择可用的临时朗读音色。')
  if (profileId) {
    const selected = services.routes().find((route) => route.id === profileId)
    if (!online(voice) || !selected?.voices.includes(voice))
      throw new Error('朗读配置或音色已不可用，请在播放设置中重新选择。')
    return { voice, profileId, routeScope: selected.scope }
  }
  return online(voice) ? { voice, routeScope: services.routeScope?.('') || '' } : { voice }
}

function pieces(text, limit) {
  const parts = []
  let from = 0
  while (from < text.length) {
    let end = Math.min(from + limit, text.length)
    const block = text.slice(from, end)
    const paragraph = block.indexOf('\n')
    if (paragraph >= 0) end = from + paragraph + 1
    else if (end < text.length) {
      const tail = block.slice(Math.floor(limit * 0.42))
      const split = Math.max(
        ...['。', '！', '？', '；', '，', '!', '?', ';', ' '].map((c) => tail.lastIndexOf(c)),
      )
      if (split >= 0) end += split - tail.length + 1
      else if (/[\uD800-\uDBFF]/.test(text[end - 1])) end--
    }
    const chunk = text.slice(from, end)
    if (chunk.trim()) parts.push({ from, text: chunk })
    from = end
  }
  return parts
}

// The same UTF-16 sentence boundaries drive highlighting and the estimated
// intra-paragraph seek time. Quotation marks belong to the preceding sentence.
function selectionSteps(words, source, base, body) {
  const steps = []
  let i = 0
  while (i < words.length) {
    while (i < words.length && /\s/.test(words[i])) i++
    const start = i
    while (i < words.length) {
      const c = words[i++]
      if (
        '。！？!?；;…\n'.includes(c) ||
        (c === '.' && /\s/.test(words[i] || '')) ||
        (i - start >= 55 && '，、：, '.includes(c)) ||
        (i - start >= 90 && !/[\uD800-\uDBFF]/.test(c))
      )
        break
    }
    while (i < words.length && '…？！!?。”’」』）》】〉）"\'»)]'.includes(words[i])) i++
    let end = i
    while (end > start && /\s/.test(words[end - 1])) end--
    if (end <= start) continue
    const step = { end: i }
    if (source) {
      let offset = source(base + start)
      const last = source(base + end - 1)
      let until = Math.max(offset + 1, Math.min(source(base + end), last + 1))
      if (/[\uDC00-\uDFFF]/.test(body.charAt(offset))) offset--
      if (/[\uDC00-\uDFFF]/.test(body.charAt(until))) until++
      if (offset >= 0 && until <= body.length && until > offset)
        Object.assign(step, { offset, until })
    }
    steps.push(step)
  }
  return steps
}

export function selectionCues({ start, end, text, source }, body, limit = 800) {
  const inChapter =
    Number.isInteger(start) &&
    Number.isInteger(end) &&
    start >= 0 &&
    end > start &&
    end <= body.length
  if (typeof text !== 'string' && inChapter) text = body.slice(start, end)
  if (typeof text !== 'string' || !text.trim()) throw new Error('请先选择要朗读的正文。')
  const map =
    source?.length === text.length + 1
      ? (i) => source[i]
      : inChapter && body.slice(start, end) === text
        ? (i) => start + i
        : null
  return pieces(text, chunkSize(limit)).map(({ text, from }, i) => ({
    id: i + 1,
    text,
    steps: selectionSteps(text, map, from, body),
  }))
}

// The source offsets are UTF-16, matching the reader and the desktop book database.
// Never derive narration from a recorded take, a role's draft or an inline footnote.
export async function pageCues(data, limit, cleanPartial) {
  limit = chunkSize(limit)
  let start = Number.isSafeInteger(data.offset) ? Math.max(0, data.offset) : 0
  if (/[\uDC00-\uDFFF]/.test(data.body.charAt(start))) start--
  const cues = []
  let previous = start
  for (const [index, cue] of data.cues.entries()) {
    if (cue.end <= start) continue
    const from = Math.max(cue.start, start)
    const skip = from - cue.start
    let text = original(cue)
    let source
    if (skip) {
      const sub = cue.text.slice(skip)
      const partial = cue.voiceText === undefined ? sub : text.trim() ? await cleanPartial(sub) : ''
      text = typeof partial === 'string' ? partial : partial.text
      if (partial.source?.length === text.length + 1) source = (i) => from + partial.source[i]
    }
    if (!text.trim()) continue
    if (!source && text === cue.text.slice(skip)) source = (i) => from + i
    const gap = data.body.slice(previous, from)
    for (const part of pieces(text, limit)) {
      let current = cues.at(-1)
      const space = part.from || gap.trim() ? '' : gap
      if (
        !current ||
        part.from ||
        gap.includes('\n') ||
        current.text.endsWith('\n') ||
        current.text.length + space.length + part.text.length > limit
      ) {
        current = { id: cues.length + 1, text: '', steps: [] }
        cues.push(current)
      } else current.text += space
      const prefix = current.text.length
      current.text += part.text
      // A single script cue can contain several original sentences. Keep one
      // audio request per chunk, and seek within its duration using their spans.
      for (const step of selectionSteps(part.text, source, part.from, data.body)) {
        current.steps.push({ index, offset: from, until: cue.end, ...step, end: prefix + step.end })
      }
    }
    previous = cue.end
  }
  if (!cues.length) throw new Error('从当前位置到章末没有可朗读的正文。')
  return cues
}

export function spokenStep(cue, time, duration) {
  if (!cue.steps?.length) return
  const at = duration > 0 ? Math.max(0, time / duration) * cue.text.length : 0
  return cue.steps.find((step) => step.end > at) || cue.steps.at(-1)
}

// Paragraph audio has no per-sentence timestamps. Use the same proportional
// clock for seeking and highlighting, rounding up to land inside the target.
export function spokenStart(cue, step, duration) {
  if (!cue.steps?.[step] || !step || !Number.isFinite(duration) || duration <= 0) return 0
  const ms = Math.ceil((cue.steps[step - 1].end * duration * 1000) / cue.text.length)
  return Math.max(0, Math.min(duration - 0.001, ms / 1000))
}

export function moveSpoken(cues, index, step, delta, byParagraph = false) {
  if (Math.abs(delta) !== 1 || !cues[index]) return null
  if (!byParagraph && cues[index].steps?.[step + delta]) return { index, step: step + delta }
  const next = cues[index + delta]
  if (!next) return null
  return {
    index: index + delta,
    step: !byParagraph && delta < 0 && next.steps?.length ? next.steps.length - 1 : 0,
  }
}

// This is strictly a live narration buffer. The service still gets skipCache,
// and nothing survives a stop, a voice change or a switch to another text.
const maxClipBytes = 16 * 1024 * 1024
function retain(clips, key, bytes) {
  const size = bytes?.buffer?.byteLength ?? bytes?.byteLength
  if (!size || size > maxClipBytes) return
  clips.delete(key)
  clips.set(key, { size, bytes })
  let total = 0
  for (const clip of clips.values()) total += clip.size
  while (clips.size > 3 || total > maxClipBytes) {
    const oldest = clips.keys().next().value
    total -= clips.get(oldest).size
    clips.delete(oldest)
  }
}

export function temporaryReader({ prefs, voices, services, ask, call }) {
  let grant, session
  const resolve = () => requestVoice(prefs, voices(), services)
  async function approve(data, cue, selected, stopped) {
    const key = JSON.stringify(selected)
    const valid = () =>
      grant?.source === data &&
      grant.key === key &&
      grant.revision === services.estimate([]).revision &&
      grant.remaining.get(cue.id) === original(cue)
    if (valid()) return true
    await services.refresh()
    if (stopped() || JSON.stringify(resolve()) !== key) return false
    const remaining = data.cues
      .slice(data.cues.indexOf(cue))
      .filter((c) => !c.current && original(c).trim())
    const {
      revision,
      host,
      characters,
      cost,
      limit,
      used,
      referenceHosts = [],
    } = services.estimate(remaining.map((c) => ({ ...selected, text: original(c) })))
    if (!host) throw new Error('请先配置在线语音服务或选择本机朗读音色。')
    if (limit && used + cost > limit)
      throw new Error('朗读费用预估超过今日限额，请在设置中核对用量。')
    const lines = new Map(remaining.map((c) => [c.id, original(c)]))
    const scope = data.fromPage
      ? '本章从当前段开始的原文'
      : data.selection
        ? '所选原文'
        : '本章从当前句开始尚无录音的原文'
    const allowed = await ask(
      data.selection && !data.fromPage ? '在线朗读选文？' : '在线朗读本章原文？',
      '将' +
        scope +
        '按需发往 ' +
        host +
        (referenceHosts.length
          ? '，同时向 ' + referenceHosts.join('、') + ' 发送已绑定的样音'
          : '') +
        '，共 ' +
        characters +
        ' 字。预估 ' +
        Number(cost.toFixed(6)) +
        ' 元，实际按服务商计费。本次不保存录音，重听可能再次计费。',
      '允许朗读',
    )
    if (!allowed || stopped() || JSON.stringify(resolve()) !== key) return false
    grant = { source: data, key, revision, remaining: lines }
    return valid()
  }
  async function render(cue, current, stopped) {
    if (stopped()) return null
    const { data, clips } = current
    const text = original(cue)
    if (!text.trim()) return encodeWave({ sampleRate: 24000, channels: [new Float32Array(3600)] })
    const selected = resolve()
    const playbackCopy = (bytes) =>
      online(selected.voice) ? bytes : pitchWave(bytes, temporaryPitch(prefs), stopped)
    const line = { ...selected, text, rate: prefs.rate, volume: 100, skipCache: true }
    const key = (revision) => JSON.stringify([cue.id, selected, line.rate, text, revision])
    const lookup = key(online(selected.voice) ? services.estimate([]).revision : null)
    const cached = clips.get(lookup)
    if (cached) {
      retain(clips, lookup, cached.bytes)
      return playbackCopy(cached.bytes)
    }
    if (online(selected.voice)) {
      if (!(await approve(data, cue, selected, stopped)) || stopped()) return null
      line.serviceRevision = grant.revision
      if (Number.isSafeInteger(data.book?.id)) line.book = data.book.id
      // Seeking back to an already submitted line cannot silently spend the grant twice.
      grant.remaining.delete(cue.id)
    }
    const bytes = await call('speak', line)
    // The user may already be on the next paragraph. Keep an in-flight result
    // for a return trip, but never reattach it to a different reading session.
    if (session === current) retain(clips, key(line.serviceRevision), bytes)
    return stopped() ? null : playbackCopy(bytes)
  }
  async function read(cue, data, stopped = () => false) {
    if (stopped()) return null
    if (
      session?.data !== data ||
      session.book !== data.book?.id ||
      session.chapter !== data.chapter
    ) {
      read.revoke()
      session = {
        data,
        book: data.book?.id,
        chapter: data.chapter,
        clips: new Map(),
        tail: Promise.resolve(),
      }
    }
    const current = session
    // Serialize rapid taps so a return to a pending paragraph shares the first
    // result. Superseded destinations are discarded before asking or sending.
    const next = current.tail.then(() =>
      render(cue, current, () => session !== current || stopped()),
    )
    current.tail = next.then(
      () => {},
      () => {},
    )
    return next
  }
  read.revoke = () => {
    grant = undefined
    session?.clips.clear()
    session = undefined
  }
  return read
}
