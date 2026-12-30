import { panel } from './dialog.mjs'

// Match VoiceSample.kt. Desktop cues are already split and labelled. Score
// only the local original text, never transmit a chapter to find a sample.
export function sampleRanges(cues) {
  const candidates = []
  for (let first = 0; first < cues.length; first++) {
    let end = first,
      count = 0,
      quoted = 0
    const roles = new Set()
    while (end < Math.min(cues.length, first + 8)) {
      const { text, role } = cues[end]
      if (end > first && count + text.length > 180) break
      count += text.length
      if (role ? role !== '旁白' : /^[“「『‘"']/u.test(text.trimStart())) {
        if (role) roles.add(role)
        quoted++
      }
      end++
    }
    const mixed = quoted > 0 && quoted < end - first
    const score =
      Math.min(3, roles.size) * 300 +
      (mixed ? 600 : 0) +
      Math.min(2, quoted) * 100 +
      Math.min(180, count)
    candidates.push({ first, last: end - 1, score })
  }
  const choices = []
  for (const { first, last } of candidates.sort((a, b) => b.score - a.score)) {
    if (choices.some((other) => other.first <= last && first <= other.last)) continue
    choices.push({ first, last })
    if (choices.length === 5) break
  }
  return choices
}

export function sampleReady(cues, { first, last }) {
  if (
    !Number.isInteger(first) ||
    first < 0 ||
    !Number.isInteger(last) ||
    last < first ||
    last >= cues.length ||
    last - first >= 8
  )
    throw Error('样片范围无效，请重新选段。')
  const lines = cues.slice(first, last + 1)
  return { lines, ready: lines.filter((cue) => !!cue.current).length }
}

export const inSample = (range, i) => i >= range.first && i <= range.last

// A sample is a bounded preview even when the book has an approved automatic plan.
export async function playSample({ data, range, production, continuity, stopped, begin }) {
  const { lines, ready } = sampleReady(data.cues, range)
  if (ready === lines.length) return begin('cache')
  if (lines.every((cue) => cue.current || production?.making(data, cue.id))) return begin('follow')
  if (!production) throw Error('请先在制作页补齐录音。')
  await continuity?.settle?.()
  if (stopped()) return
  return production.follow(
    data,
    range.first + 1,
    () => !stopped() && begin('follow'),
    range.last + 1,
  )
}

export function samplePicker({ data, peek, start, solo }) {
  const p = panel(
    '试配样片',
    `
    <section class="samplePicker">
      <div class="sampleNav">
        <button type="button" class="earlier">上一章</button>
        <strong></strong>
        <button type="button" class="later">下一章</button>
      </div>
      <div class="sampleNav">
        <span class="sampleCount"></span>
        <button type="button" class="another">换一段</button>
      </div>
      <div class="sampleSource" tabindex="0"></div>
      <p class="muted sampleInfo"></p>
    </section>`,
    '试配选段',
  )
  const q = p.get
  let selected = data,
    choices = [],
    index = 0
  const choose = () => {
    const range = choices[index]
    q('.sampleNav strong').textContent = selected.chapters[selected.chapter - 1].title
    q('.earlier').disabled = selected.chapter === 1
    q('.later').disabled = selected.chapter === data.chapters.length
    q('.another').hidden = choices.length < 2
    q('.submit').disabled = !range
    q('.sampleSource').replaceChildren()
    if (!range) {
      q('.sampleCount').textContent = '本章没有可供试配的台词。'
      q('.sampleInfo').textContent = '请切换章节。'
      return
    }
    const { lines, ready } = sampleReady(selected.cues, range)
    q('.sampleCount').textContent =
      '第 ' +
      (range.first + 1) +
      '–' +
      (range.last + 1) +
      ' 句 · 已录 ' +
      ready +
      ' / ' +
      lines.length +
      ' 句'
    for (const cue of lines) {
      const line = document.createElement('p')
      const role = document.createElement('small')
      role.textContent = cue.role || '旁白'
      line.append(role, cue.text)
      q('.sampleSource').append(line)
    }
    q('.sampleSource').scrollTop = 0
    const cached = ready === lines.length
    q('.sampleInfo').textContent =
      (cached
        ? '已有完整录音，直接播放。'
        : (solo ? '单音色' : '多角色') +
          ' · 仅补齐选段内的缺句，下一步确认用量。正式制作可沿用录音。') +
      '只播放选段，不更新收听进度。'
    q('.submit').textContent = cached ? '播放样片' : '试配选段'
  }
  const display = (chapter) => {
    selected = chapter
    choices = sampleRanges(chapter.cues)
    index = 0
    choose()
  }
  const move = async (delta) => {
    p.error('')
    p.busy(true)
    try {
      const chapter = selected.chapter + delta
      display(chapter === data.chapter ? data : await peek(chapter))
    } catch (error) {
      p.error(error.message)
    } finally {
      p.busy(false)
    }
  }
  q('.earlier').onclick = () => move(-1)
  q('.later').onclick = () => move(1)
  q('.another').onclick = () => {
    index = (index + 1) % choices.length
    choose()
  }
  p.submit(async () => {
    const range = choices[index]
    if (!range) return false
    await start(selected, range)
  })
  display(data)
}

export function chapterMenu({ data, prefs, guard, sample, edit, schedule }) {
  const p = panel(
    '制作本章',
    `<section class="pageListening">
      <p class="pageSummary"></p>
      <button type="button" class="scheduleChapter"><strong>打开制作任务</strong><span></span></button>
      <button type="button" class="chapterEdit"><strong>仅编辑本章</strong><span></span></button>
      <button type="button" class="chapterSample"><strong>试配样片</strong><span>本地选段，试听后可沿用录音。</span></button>
    </section>`,
    '',
  )
  p.get('.pageSummary').textContent = data.chapters[data.chapter - 1].title
  const missing = data.cues.filter((cue) => !cue.current).length
  const fields = [prefs.productionSolo ? '单音色' : '多角色']
  if (prefs.batchLimit > 0) fields.push('上限 ' + prefs.batchLimit + ' 元')
  if (prefs.batchAhead > 0 && prefs.batchLimit > 0)
    fields.push('最多预制后 ' + prefs.batchAhead + ' 章')
  p.get('.scheduleChapter span').textContent = fields.join(' · ') + '。下一步确认范围与用量。'
  p.get('.chapterEdit span').textContent = missing
    ? '还缺 ' + missing + ' 句，请先通过制作任务补齐。'
    : '拼接已有录音并打开音频编辑器，不会制作后续章节。'
  p.get('.chapterEdit').disabled = missing > 0
  for (const [selector, fn] of [
    ['.chapterEdit', edit],
    ['.scheduleChapter', schedule],
    ['.chapterSample', sample],
  ])
    p.get(selector).onclick = guard(async () => {
      p.close()
      await fn()
    })
}
