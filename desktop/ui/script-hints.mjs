// A model can suggest delivery, but only the user can replace existing marks.
// Offsets in normalized analysis text may not match the script or narration.
export function suggestedEdit(cue, row) {
  const edit = { id: row.id, role: row.role.trim(), ...(row.mood ? { mood: row.mood } : {}) }
  if (row.actor?.role === edit.role) edit.actor = row.actor
  if (cue.delivery) edit.delivery = cue.delivery
  if (
    cue.checked ||
    cue.current ||
    cue.pendingVersion ||
    cue.speech ||
    cue.delivery ||
    (cue.analysisText != null && cue.analysisText !== cue.text) ||
    (cue.voiceText != null && cue.voiceText !== cue.text)
  )
    return edit
  if (row.pause != null && (cue.pause == null || cue.pause === 0.3)) edit.pause = row.pause
  if (row.delivery && (!row.delivery.text || row.delivery.text === cue.text))
    edit.delivery = row.delivery
  return edit
}
export function markSummary(cue, row) {
  const applied = suggestedEdit(cue, row)
  const d = applied.delivery !== cue.delivery ? applied.delivery : null
  return [
    applied.pause != null && applied.pause !== cue.pause && '句末 ' + applied.pause + ' 秒',
    d?.language && d.language,
    d?.lineRate && '语速 ' + d.lineRate + '%',
    d?.pauses?.length && d.pauses.length + ' 处停顿',
    d?.readings?.length && d.readings.map((r) => r.word + ' ' + r.pinyin).join('、'),
  ]
    .filter(Boolean)
    .join(' · ')
}
