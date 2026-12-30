import { outlineChapter, outlinePlan, excerpt, recheck, markBatch } from './script-context.mjs'
import { suggestedEdit } from './script-hints.mjs'
import { carrySoundMarks } from './services-sound.mjs'
import { punctuationOnly } from './services-prosody.mjs'
// Selected ranges are saved as disjoint intervals so a long book needs no per-chapter IDs.
export function chapterRanges(raw, maximum) {
  if (!raw?.trim()) return []
  const ranges = raw
    .trim()
    .split(/[,，、]/)
    .map((piece) => {
      const match = /^\s*(\d+)\s*(?:[-~～至—]\s*(\d+))?\s*$/.exec(piece)
      if (!match) throw new Error('请用逗号分隔章号或范围，例如 2，5-8，12。')
      const first = Number(match[1])
      const last = Number(match[2] || match[1])
      if (first < 1 || last < first || last > maximum)
        throw new Error('请按目录顺序填写有效的章号范围。')
      return [first, last]
    })
    .sort((a, b) => a[0] - b[0])
  const merged = []
  for (const [a, b] of ranges) {
    const end = merged.at(-1)
    if (!end || end[1] + 1 < a) merged.push([a, b])
    else end[1] = Math.max(end[1], b)
  }
  return merged
}

// Build a temporary script. Unmodified book text and one narrator take precedence over
// role assignments, translations, pronunciation substitutions and expression presets.
export function originalLines(cues) {
  return cues.map((cue) => ({ ...cue, role: '旁白', mood: '自然', speech: cue.text }))
}

// Preserve corrections and align by cue ID. Retake drafts live in memory
// until a version-checked recording and its new script can commit together.
export function eligibleForCasting(cue) {
  return (
    !!(cue.analysisText ?? cue.text)?.trim() &&
    !punctuationOnly(cue.analysisText ?? cue.text) &&
    !cue.current &&
    !cue.pendingVersion &&
    !cue.checked &&
    !cue.speech &&
    ['旁白', '对白'].includes(cue.role)
  )
}
export function planBindings(data, bindings, voices) {
  if (!voices.length) return []
  const book = data.book.id
  const before = bindings.filter((b) => b.book === book)
  const byRole = new Map(before.map((b) => [b.role, b.voice]))
  const local = voices.filter((v) => !v.startsWith('在线 · '))
  if (!local.length) return []
  const created = []
  for (const cue of data.cues) {
    if (['旁白', '对白'].includes(cue.role) || byRole.has(cue.role)) continue
    const voice = local[byRole.size % local.length]
    byRole.set(cue.role, voice)
    created.push({ book, role: cue.role, voice })
  }
  return created
}

export async function castChapter({
  data,
  request,
  confirm,
  stopped,
  reserve,
  onApplied,
  completed = [],
  reconcile,
}) {
  const done = new Set(completed)
  const staged = new Map(data.cues.filter((c) => c.originalScript).map((c) => [c.id, c]))
  const lines = data.cues
    .filter((c) => eligibleForCasting(c) && !done.has(c.id))
    .map(({ id, text, analysisText, role }) => ({ id, text: analysisText ?? text, role }))
  if (!lines.length) return []
  const state = await request('services', { op: 'state' })
  if (!state.chat) throw new Error('请在设置中配置角色识别服务。')
  const { revision } = state
  const initial = data.context
  const call = (op, params) => request('services', { op, ...params })
  const outline = await outlinePlan(lines, revision, call, initial)
  const plan = await call('plan', { revision, cues: lines, context: initial })
  const { sizes } = plan
  const cost = plan.cost + (outline?.cost || 0)
  if (state.limit && cost + state.usage.spend > state.limit)
    throw new Error('本章识别预估超出今日限额，请缩小范围或调整服务设置。')
  if (
    stopped() ||
    !(await confirm(
      '允许自动识别第 ' + data.chapter + ' 章？',
      '将 ' +
        lines.length +
        ' 句的原文与当前角色发往 ' +
        new URL(state.chat.url).host +
        (initial ? '，包括相关角色档案、术语、导演偏好和前文' : '') +
        (outline ? '，长章先生成提要' : '') +
        '，预计预留 ' +
        Number(cost.toFixed(6)) +
        ' 元。' +
        (initial?.autoReview ? '有疑点时每批最多另行复核一次，另计用量。' : '') +
        '空标注可重试一次，标注截断时缩小批次，最多重试三次，另计用量。仅修改未核对、未录制的默认台词。',
      '识别并应用',
    ))
  )
    return null
  const changes = []
  const marks = new Map()
  const scope = { book: data.book.id, chapter: data.chapter }
  const invoke = async (op, cues, context) => {
    if (stopped()) return null
    if (reserve) {
      const part =
        op === 'analyze' &&
        sizes.length === 1 &&
        context === initial &&
        cues.length === lines.length
          ? plan
          : await call(op === 'outline' ? 'planOutline' : 'plan', { revision, cues, context })
      if (stopped()) return null
      await reserve(part.cost)
    }
    if (stopped()) return null
    return call(op, { book: data.book.id, batchId: data.batchId, revision, cues, context })
  }
  let context = await outlineChapter({ lines, context: initial, plan: outline, invoke })
  if (outline && !context) return null
  if (context?.summary) data.context = context
  const page = {}
  let start = 0
  for (let index = 0; index < sizes.length; index++) {
    const size = sizes[index]
    if (stopped()) return null
    let rows = await markBatch({ lines, start, size, context, invoke, page })
    if (!rows) return null
    if (!rows.length || rows.length > size) throw Error('台词编号、数量不匹配，该批次未应用。')
    if (rows.length < size) sizes.splice(index + 1, 0, size - rows.length)
    const batch = lines.slice(start, start + rows.length)
    const soundMarks = rows[0]?.soundMarks
    if (rows[0]?.event && data.context) data.context = { ...data.context, event: rows[0].event }
    if (context?.autoReview && !stopped()) {
      rows =
        (await recheck({
          lines: batch,
          results: rows,
          context,
          run: (lines, ctx) => invoke('analyze', lines, ctx),
        })) || rows
    }
    if (soundMarks) context = carrySoundMarks(context, rows, marks, soundMarks)
    if (context)
      context = {
        ...context,
        history: excerpt([
          ...(context.history || []),
          ...batch.map((c, i) => ({ ...c, role: rows[i].role })),
        ]),
      }
    const latest = await request('open', { ...scope, mode: 'peek', compact: true })
    const unchanged = new Map()
    for (const cue of latest.cues) {
      const draft = staged.get(cue.id)
      if (draft && cue.current !== draft.replaces)
        throw Error('本机录音已更改，请重新确认重配范围。')
      const current = draft ? { ...cue, current: null } : cue
      if (eligibleForCasting(current)) unchanged.set(cue.id, current)
    }
    const original = new Map(batch.map((c) => [c.id, c]))
    const applicable = rows
      .filter((c) => {
        const latest = unchanged.get(c.id),
          initial = original.get(c.id)
        return (
          latest &&
          initial &&
          latest.role === initial.role &&
          (latest.analysisText ?? latest.text) === initial.text
        )
      })
      .map((c) => suggestedEdit(unchanged.get(c.id), c))
    if (soundMarks) {
      const kept = new Set(applicable.map((c) => c.id))
      for (const c of batch) if (!kept.has(c.id)) marks.delete(c.id)
    }
    if (applicable.length) {
      const resolved = reconcile ? await reconcile(data, applicable) : applicable
      const edits = []
      for (const edit of resolved) {
        const draft = staged.get(edit.id)
        if (draft) Object.assign(draft, edit)
        else edits.push(edit)
      }
      if (edits.length) {
        const saved = (await request('updateCues', { ...scope, cues: edits })).cues
        changes.push(...saved)
        await onApplied?.(saved)
      }
    }
    start += batch.length
  }
  if (marks.size) data.soundMarks = [...marks.values()]
  return changes
}

export function pronounce(text, rules) {
  const active = rules
    .filter((r) => r.from && text.includes(r.from))
    .sort((a, b) => b.from.length - a.from.length)
  if (!active.length) return text
  let out = ''
  for (let i = 0; i < text.length;) {
    const match = active.find((r) => text.startsWith(r.from, i))
    if (match) {
      out += match.to
      i += match.from.length
    } else out += text[i++]
    if (out.length > 8500) throw new Error('应用发音词典后单句过长，请缩短替换词。')
  }
  return out
}
