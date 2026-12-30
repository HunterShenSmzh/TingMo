'use strict'

// Optional metadata may never introduce new lines, spoken words or routes.
const languages = new Set([
  'Chinese',
  'English',
  'Japanese',
  'Korean',
  'French',
  'German',
  'Spanish',
  'Russian',
])
const clean = (raw, max) =>
  typeof raw === 'string' &&
  raw.length <= max &&
  raw.isWellFormed() &&
  !/[\p{Cc}\p{Cf}<>]|:\/\/|\b(?:sk-|bearer\s)/iu.test(raw)
    ? raw.trim()
    : ''
const allowed = '，。；：、！？…,.!?;:'
function directionPrompt(context) {
  if (!context?.directions || context.recheck) return ''
  return [
    '请逐句完成说话人、情绪、语种、发音和节奏核对。每句必须标记 language。不要复述原文。',
    'language 是本句实际语言，取 Chinese、English、Japanese、Korean、French、German、Spanish 或 Russian。',
    '每个具名说话人首次发言须附 actor。只写原文支持的性别 gender、年龄 age、说话风格 style 和别名 aliases，未知项省略。不要提供声音或服务。',
    context.rhythm
      ? '节奏明确时用 pauseMs 表示句末附加停顿，pauses 为最多三项 [句中标点后的 UTF-16 位置,毫秒]，停顿只取 200 至 900 的整百毫秒。明确加速或放慢时用整数 lineRate 表示 90 至 110 的速度百分比。'
      : '',
    context.pronunciation
      ? '检查姓氏、地名、多音词。readings 为 [原词,读音] 对的数组，必须逐字出现在本句中，小写拼音一字一音，轻声不标，ü 用 v。不写常规或不确定的读音。'
      : '',
    '例如某句中有人低声提到单于，输出 ' +
      JSON.stringify({
        lines: [
          {
            id: 1,
            role: '林夏',
            mood: '低语',
            language: 'Chinese',
            actor: { style: '轻声细语' },
            ...(context.pronunciation ? { readings: [['单于', 'chan2 yu2']] } : {}),
            ...(context.rhythm ? { pauseMs: 400 } : {}),
          },
        ],
      }) +
      '。不要沿用例句人名或读音。',
  ].join('')
}
function directionFields(raw, row, context) {
  if (!context?.directions || context.recheck) return {}
  const fields = {},
    delivery = {}
  const text = row.text
  if (languages.has(raw.language)) delivery.language = raw.language
  const duration = (n) => Number.isInteger(n) && n >= 200 && n <= 900 && n % 100 === 0
  if (context.rhythm) {
    if (duration(raw.pauseMs)) fields.pause = raw.pauseMs / 1000
    if (
      Number.isInteger(raw.lineRate) &&
      raw.lineRate >= 90 &&
      raw.lineRate <= 110 &&
      raw.lineRate !== 100
    )
      delivery.lineRate = raw.lineRate
    const gaps = new Map()
    if (Array.isArray(raw.pauses))
      for (const p of raw.pauses.slice(0, 16)) {
        if (!Array.isArray(p)) continue
        const [offset, ms] = p
        if (
          Number.isInteger(offset) &&
          offset > 0 &&
          offset < text.length &&
          allowed.includes(text[offset - 1]) &&
          duration(ms)
        )
          gaps.set(offset, ms)
        if (gaps.size === 3) break
      }
    if (gaps.size)
      delivery.pauses = [...gaps].sort(([a], [b]) => a - b).map(([offset, ms]) => ({ offset, ms }))
  }
  if (
    context.pronunciation &&
    (!delivery.language || delivery.language === 'Chinese') &&
    Array.isArray(raw.readings)
  ) {
    const byWord = new Map()
    for (const pair of raw.readings.slice(0, 20)) {
      if (!Array.isArray(pair)) continue
      const word = clean(pair[0], 32)
      const pinyin = clean(pair[1], 128).toLowerCase().replaceAll('ü', 'v').replace(/ +/g, ' ')
      if (
        !word ||
        !/^\p{Script=Han}+$/u.test(word) ||
        !text.includes(word) ||
        !/^[a-z]{1,7}[1-5]?( [a-z]{1,7}[1-5]?)*$/.test(pinyin) ||
        pinyin.split(' ').length !== Array.from(word).length
      )
        continue
      byWord.set(word, pinyin)
      if (byWord.size === 10) break
    }
    if (byWord.size) delivery.readings = [...byWord].map(([word, pinyin]) => ({ word, pinyin }))
  }
  if (delivery.readings || delivery.pauses) delivery.text = text
  if (Object.keys(delivery).length) fields.delivery = delivery
  const actor = raw.actor
  if (
    actor &&
    typeof actor === 'object' &&
    !['旁白', '对白'].includes(raw.role.trim()) &&
    !(row.role === '旁白' && context.protect)
  ) {
    const profile = {}
    for (const [name, len] of [
      ['gender', 16],
      ['age', 16],
      ['style', 120],
    ]) {
      const value = clean(actor[name], len)
      if (value) profile[name] = value
    }
    if (Array.isArray(actor.aliases)) {
      const aliases = actor.aliases
        .slice(0, 12)
        .map((s) => clean(s, 32))
        .filter(
          (s) =>
            s &&
            !['我', '他', '她', '旁白', '对白', raw.role.trim()].includes(s) &&
            /^[\p{L}\p{N}·・ -]+$/u.test(s),
        )
      if (aliases.length) profile.aliases = [...new Set(aliases)]
    }
    if (Object.keys(profile).length) fields.actor = { role: raw.role.trim(), ...profile }
  }
  return fields
}
module.exports = { directionFields, directionPrompt }
