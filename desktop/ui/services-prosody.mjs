// Shared by local cost estimates and the main-process adapters. Only adapters
// may insert provider control tokens. An author's text never supplies them.
const moods = new Map([
  ['喜悦', 'happy'],
  ['愤怒', 'angry'],
  ['悲伤', 'sad'],
  ['恐惧', 'scared'],
  ['惊讶', 'surprised'],
  ['低语', 'whispering'],
  ['紧张', 'nervous'],
  ['温柔', 'gentle'],
  ['疑问', 'curious'],
])
const punctuation = '。！？!?，,；;：:、….'
export const speechMoods = ['平静', ...moods.keys()]
export function lineFactor(speech) {
  const value = speech.lineRate ?? 100
  if (!Number.isInteger(value) || value < 80 || value > 120)
    throw new Error('相对语速须为 80 至 120 的整数百分比。')
  return value / 100
}
const wrappers = '「」『』“”‘’"＂（）()【】'

// Android uses codePoints().noneMatch(Character::isLetterOrDigit). In
// particular kana, astral Han and decimal digits are speech, unlike emoji.
export function punctuationOnly(text) {
  return (
    typeof text === 'string' &&
    text.length > 0 &&
    text.length <= 8500 &&
    text.isWellFormed() &&
    !/[\p{L}\p{Nd}]/u.test(text)
  )
}

export { punctuationOnly as fishSilent }

export function silentScript(text, pendingVersion) {
  if (!text.trim()) return { voice: '', text: '', silent: true, pendingVersion }
  if (punctuationOnly(text))
    return { voice: '', text: '', silent: true, fishSilent: true, pendingVersion }
}

export function fishPause(ms) {
  // The desktop default is 300 ms of automatic spacing, not a script hint.
  return Number.isInteger(ms) && ms > 0 && ms <= 10000 && ms !== 300 ? ms : 0
}
function words(raw, pauses = []) {
  if (typeof raw !== 'string' || raw.length > 8500 || !raw.isWellFormed())
    throw new Error('请检查每句朗读稿的内容与长度。')
  const offsets = new Uint16Array(raw.length + 1)
  const tag = /\[pause\s+[\d.]+s\]/iy
  let text = '',
    previous = '',
    skipTo = 0
  for (let i = 0; i < raw.length; i++) {
    const c = raw[i]
    if (c === '[') {
      tag.lastIndex = i
      if (tag.test(raw)) skipTo = tag.lastIndex
    }
    const apostrophe =
      c === '’' && /[a-z]/i.test(raw[i - 1] || '') && /[a-z]/i.test(raw[i + 1] || '')
    if (
      i >= skipTo &&
      !/[\u0001\u0002\u200b-\u200d\ufeff]/.test(c) &&
      (!wrappers.includes(c) || apostrophe) &&
      (previous || !'。，、；：'.includes(c)) &&
      !(c === '。' && previous && '。！？!?…'.includes(previous)) &&
      (text || c.trim())
    ) {
      if (punctuation.includes(c)) {
        text = text.replace(/[ 　\t]+$/, '')
        for (let j = i; j > 0 && offsets[j] > text.length; j--) offsets[j] = text.length
      }
      text += c
      if (c === '\n') previous = ''
      else if (c.trim()) previous = c
    }
    offsets[i + 1] = text.length
  }
  text = text.trimEnd()
  if (!text) throw new Error('本句没有可朗读的文字。')
  const gaps = new Map()
  if (!Array.isArray(pauses) || pauses.length > 128) throw new Error('请检查句中停顿数量。')
  for (const p of pauses) {
    if (
      !Number.isSafeInteger(p?.offset) ||
      !Number.isSafeInteger(p.ms) ||
      p.ms < 100 ||
      p.ms > 900 ||
      p.ms % 100
    )
      throw new Error('句中停顿请使用 100 至 900 毫秒，以 100 毫秒为单位。')
    const i = offsets[p.offset]
    if (i > 0 && i < text.length && !gaps.has(i) && !/[\udc00-\udfff]/.test(text[i]))
      gaps.set(i, p.ms)
  }
  return { text, gaps }
}

export function serviceText(protocol, speech) {
  if (!['moss', 'fish', 'hub'].includes(protocol)) return { text: speech.text }
  if (protocol === 'fish' && punctuationOnly(speech.text)) return { text: '', silent: true }
  const { text, gaps } = words(speech.text, speech.pauses ?? [])
  if (protocol === 'hub') return { text, pauses: [...gaps.entries()].sort(([a], [b]) => a - b) }
  const fish = protocol === 'fish'
  const chinese = !speech.language || ['Chinese', 'zh'].includes(speech.language)
  const raw = fish
    ? text.replaceAll('[', '［').replaceAll(']', '］').replaceAll('<', '＜').replaceAll('>', '＞')
    : text
  const readings = []
  if (chinese && Array.isArray(speech.readings)) {
    for (const r of speech.readings.slice(0, 128)) {
      if (
        typeof r?.word !== 'string' ||
        !r.word ||
        r.word.length > 80 ||
        !raw.includes(r.word) ||
        typeof r.pinyin !== 'string' ||
        r.pinyin.length > 256
      )
        continue
      const pinyin = r.pinyin.toLowerCase().trim().replaceAll('ü', 'v').replace(/ +/g, ' ')
      if (!/^[a-z]+[1-5]?( [a-z]+[1-5]?)*$/.test(pinyin)) continue
      const value = fish
        ? pinyin
            .split(' ')
            .map((v) => '<|phoneme_start|>' + v + (/\d$/.test(v) ? '' : '5') + '<|phoneme_end|>')
            .join('')
        : ' ' + pinyin + ' '
      readings.push({ word: r.word, value })
    }
    readings.sort((a, b) => b.word.length - a.word.length)
  }
  let out = fish && moods.has(speech.mood) ? '[' + moods.get(speech.mood) + ']' : ''
  for (let i = 0; i < raw.length;) {
    const found = readings.find((r) => raw.startsWith(r.word, i))
    if (found) {
      out += found.value
      i += found.word.length
    } else out += raw[i++]
    const ms = fish && i === raw.length ? fishPause(speech.pauseMs) : gaps.get(i)
    if (ms) out += fish ? (ms >= 600 ? '[long-break]' : '[break]') : '[pause 0.' + ms / 100 + 's]'
    if (out.length > 8500) throw new Error('加入读音提示后，本句过长，请缩短朗读稿或减少提示。')
  }
  if (chinese && !fish)
    out = out
      .replace(/<([^<>\n]{1,80})>/g, '〈$1〉')
      .replace(/ +(?=[，。！？；、：,.!?;:])/g, '')
      .replace(/ {2,}/g, ' ')
      .trim()
  return { text: out }
}
