// Only explicit production and chapter actions enter this helper. Playback
// is intentionally independent of model settings, billing and requests.
export function carrySoundMarks(context, rows, marks, batch = rows[0]?.soundMarks) {
  if (!context?.soundHints || !batch?.length) return context
  const soundHints = { ...context.soundHints }
  const roles = new Map(rows.map((row) => [row.id, row.role]))
  for (const mark of batch) {
    if (!roles.has(mark.id) || ((mark.scene || mark.score) && roles.get(mark.id) !== '旁白'))
      continue
    marks.set(mark.id, mark)
    if (mark.scene) soundHints.previousScene = mark.scene
    if (mark.score) soundHints.previousScore = mark.score
  }
  return { ...context, soundHints }
}

export async function requestDirection(
  { refresh, call, ask, yuan },
  { book, cues, memory, batchId },
  { meteredCall, approve } = {},
) {
  const { chat, revision } = await refresh()
  if (!chat || chat.disabled) throw Error('请先在「设置 → 服务」保存可用的语言模型。')
  const params = {
    revision,
    book,
    batchId,
    memory,
    cues: cues.map(({ role, text, analysisText, durationMs }) => ({
      role,
      text: analysisText ?? text,
      durationMs,
    })),
  }
  const { quote, cost, count } = await call('planDirection', params)
  const approved = approve
    ? await approve({ cost, model: chat.model, revision, count })
    : await ask(
        '用 AI 编排本章音效？',
        '将过滤后的 ' +
          count +
          ' 句台本、候选音效目录及相关的前情编号发送至 ' +
          chat.model +
          '（' +
          new URL(chat.url).host +
          '）' +
          '，独立请求 1 次，预计预留 ' +
          yuan(cost) +
          '。不会发送音频或前章原文。',
        '确认编排',
      )
  if (!approved) return null
  const payload = { ...params, confirmed: true, quote }
  try {
    return await (meteredCall
      ? meteredCall('services', { op: 'directSound', ...payload })
      : call('directSound', payload))
  } finally {
    await refresh().catch(() => {})
  }
}
