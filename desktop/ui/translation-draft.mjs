// The effective speech stays compatible with old desktop recordings. A non-empty
// line is always protected unless it carries a matching, explicit automatic draft.
export const languages = {
  '': '保留原文',
  Chinese: '中文',
  English: '英语',
  Japanese: '日语',
  Korean: '韩语',
  French: '法语',
  German: '德语',
  Spanish: '西班牙语',
  Russian: '俄语',
}
export function chapterLanguage(cues, targets) {
  const names = new Set()
  for (const cue of cues) {
    if (!cue.current) continue
    const value = cue.route?.language
    names.add(
      cue.route?.direct
        ? '原文'
        : value
          ? languages[value] || '未标注'
          : cue.route?.input
            ? '原文'
            : '未标注',
    )
  }
  const narrator = languages[targets?.narrator] || '原文'
  const dialogue = languages[targets?.dialogue] || '原文'
  const next = targets
    ? narrator === dialogue
      ? narrator
      : '旁白 ' + narrator + ' / 对白 ' + dialogue
    : '沿用当前稿'
  return (names.size ? '已有录音 · ' + [...names].join('、') + '　' : '') + '下次配音 · ' + next
}
export function draftOf(cue) {
  const row = cue.delivery?.translation
  if (
    !row?.target ||
    !Object.hasOwn(languages, row.target) ||
    typeof row.words !== 'string' ||
    !row.words.trim() ||
    row.words.length > 1000 ||
    !Object.hasOwn(languages, row.sourceLanguage) ||
    !['auto', 'source', 'manual'].includes(row.use)
  )
    return null
  if (
    row.use === 'source'
      ? !!cue.speech
      : row.use === 'auto'
        ? cue.speech !== row.words
        : !cue.speech
  )
    return null
  return row
}
export function protectedSpeech(cue) {
  return !!cue.speech && draftOf(cue)?.use !== 'auto'
}
// Only a desktop projection can attest to the text actually sent. In particular,
// an imported mobile draft has no verified desktop input, even when its language fits.
export function draftStatus(cue, row = draftOf(cue)) {
  if (!row) return ''
  if (!row.role || !row.inputKey) return 'legacy'
  if (
    row.role !== cue.role ||
    cue.translationBlocked ||
    (cue.translationKey && row.inputKey !== cue.translationKey)
  )
    return 'changed'
  return 'current'
}
export function speechLabel(cue) {
  const row = draftOf(cue)
  if (row?.use === 'auto') {
    const status = draftStatus(cue, row)
    const label =
      status === 'changed'
        ? '译稿原文或角色已变'
        : status === 'legacy'
          ? '旧译稿未核验'
          : '自动译稿'
    return label + ' · ' + languages[row.target]
  }
  return cue.speech ? '手写稿 · 保留' : '使用原文'
}
export function targetFor(cue, targets) {
  const language = (cue.role === '旁白' ? targets.narrator : targets.dialogue) || ''
  if (!Object.hasOwn(languages, language)) throw Error('配音语言无效，请重新设置。')
  return language
}
function direction(cue, language) {
  const { lineRate } = cue.delivery || {}
  return { language, ...(lineRate && lineRate !== 100 ? { lineRate } : {}) }
}
export function manualDelivery(cue, speech, values, use) {
  const row = draftOf(cue)
  const selected = !speech
    ? 'source'
    : use === 'auto' && speech === row?.words
      ? 'auto'
      : use === 'manual' || speech !== cue.speech
        ? 'manual'
        : row?.use
  const delivery =
    values ||
    direction(cue, row && selected === 'source' ? row.sourceLanguage : cue.delivery?.language || '')
  return row ? { ...delivery, translation: { ...row, use: selected } } : delivery
}
export function editFields({ id, role, mood, pause, checked, speech, delivery }) {
  return { id, role, mood, pause, checked, speech, ...(delivery ? { delivery } : {}) }
}
export function translatedEdit(cue, target, words, speech = words) {
  if (protectedSpeech(cue)) throw Error('这句已有手写稿，请先在修订中核对。')
  const saved = draftOf(cue)
  const sourceLanguage = saved?.sourceLanguage ?? cue.delivery?.language ?? ''
  const translation = target
    ? {
        target,
        words,
        sourceLanguage,
        use: words === speech ? 'auto' : 'manual',
        ...(cue.translationKey ? { role: cue.role, inputKey: cue.translationKey } : {}),
      }
    : { ...saved, use: 'source' }
  return {
    id: cue.id,
    expectedDraft: editFields(cue),
    speech: target ? speech : '',
    delivery: { ...direction(cue, target || sourceLanguage), translation },
  }
}
export function checkLanguages(data, targets) {
  if (!targets) return
  for (const cue of data.cues) {
    if (protectedSpeech(cue)) continue
    const row = draftOf(cue)
    const current = row?.use === 'auto' ? row.target : ''
    const recorded = cue.route?.direct ? '' : current
    const target = targetFor(cue, targets)
    const where = '第 ' + data.chapter + ' 章第 ' + cue.id + ' 句'
    if ((cue.current || cue.pendingVersion) && target !== recorded)
      throw Error(where + '已有不同语种的录音。请沿用该语种，或先在修订中清除冲突录音再重配。')
    if (target === current) continue
    if (cue.checked && current)
      throw Error(where + '的自动译稿已核对。请先取消核对，或将此句转为手写稿。')
  }
}
export function translationPlan(data, targets, refreshLegacy = false) {
  checkLanguages(data, targets)
  const requests = [],
    cached = []
  for (const cue of data.cues) {
    if (cue.checked || cue.current || cue.pendingVersion || protectedSpeech(cue)) continue
    const target = targetFor(cue, targets)
    const row = draftOf(cue)
    const status = draftStatus(cue, row)
    if (!target) {
      if (row?.use === 'auto') cached.push(translatedEdit(cue, '', ''))
    } else if (
      row?.target === target &&
      (status === 'current' || (status === 'legacy' && refreshLegacy !== true))
    ) {
      if (row.use === 'source')
        cached.push({
          id: cue.id,
          expectedDraft: editFields(cue),
          speech: row.words,
          delivery: { ...direction(cue, target), translation: { ...row, use: 'auto' } },
        })
    } else {
      if (cue.translationBlocked)
        throw Error('第 ' + data.chapter + ' 章第 ' + cue.id + ' 句净化失败，请调整规则后重试。')
      const text = (cue.translationText ?? cue.analysisText ?? cue.voiceText ?? cue.text)?.trim()
      if (text && /[\p{L}\p{N}]/u.test(text)) requests.push({ id: cue.id, role: cue.role, text })
      else if (row?.use === 'auto') cached.push(translatedEdit(cue, '', ''))
    }
  }
  return { requests, cached }
}
