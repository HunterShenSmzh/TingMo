import { panel } from './dialog.mjs'

// Offsets are UTF-16 source positions. A page can start inside a sentence or
// between two paragraphs. Recorded audio always starts at a complete cue.
export function pagePlan(data, anchor = data.offset) {
  const cues = data.cues
  if (!cues.length) throw Error('本章没有可朗读的内容。')
  const at = Number.isSafeInteger(anchor) ? Math.max(0, anchor) : 0
  const found = cues.findIndex((cue) => cue.end > at)
  const index = found < 0 ? cues.length - 1 : found
  let available = 0,
    contiguous = 0,
    next = -1
  for (let i = index; i < cues.length; i++) {
    if (!cues[i].current) continue
    available++
    if (next < 0) next = i
    if (i === index + contiguous) contiguous++
  }
  return {
    index,
    first: cues[index].id,
    available,
    missing: cues.length - index - available,
    contiguous,
    next,
  }
}

export function inProduction(queue, active, data, id) {
  return !!(
    active &&
    queue &&
    !queue.recast &&
    !queue.scriptOnly &&
    data &&
    queue.book === data.book.id &&
    queue.chapter === data.chapter &&
    (!queue.trial || (id >= (queue.startCue || 1) && id <= (queue.endCue || 10)))
  )
}

// The queue updates the visible cue only after its immutable recording has been
// committed. A later line finishing first must not release or reorder playback.
export async function awaitRecording({
  cue,
  making,
  read,
  stopped,
  detached = () => false,
  wait = () => new Promise((r) => setTimeout(r, 160)),
}) {
  let ticks = 0
  while (!stopped()) {
    const running = making()
    // Production updates the visible page's in-memory cues. When the reader
    // browses away, recheck this one line in storage at most once per second.
    // A read is never a request to generate a missing take.
    if (cue.current || !running || (detached() && ++ticks >= 7)) {
      ticks = 0
      const result = await read()
      if (stopped()) return null
      if (result?.current && result.current !== cue.pendingVersion) return result
      if (!running) throw Error('本句尚未完成，已停止收听。可在制作队列中查看进度。')
      // Completion may race the asynchronous check. Always read once after
      // the task ends before reporting an unavailable recording.
      if (!making()) continue
    }
    await wait()
  }
  return null
}

export function listeningMenu({
  data,
  plan,
  automatic,
  making,
  start,
  read,
  sample,
  options,
  configure,
  guard,
}) {
  const p = panel(
    '朗读与听书',
    `
    <section class="pageListening">
      <p class="pageSummary"></p>
      <button type="button" class="listenPage"><strong></strong><span></span></button>
      <button type="button" class="listenCached"><strong>仅播放已缓存片段</strong><span></span></button>
      <button type="button" class="temporaryPage"><strong>临时朗读原文</strong><span>从本页逐段朗读到章末，跳过配音，不写入录音。</span></button>
      <button type="button" class="listenSample"><strong>试配样片</strong><span>从书中选取片段试听，已有录音可直接播放。</span></button>
      <div class="listenMore"><button type="button" class="temporaryOptions">朗读音色与语速</button><button type="button" class="configureListening">连播设置</button></div>
    </section>`,
    '',
  )
  const { index, first, available, missing, contiguous, next } = plan
  p.get('.pageSummary').textContent =
    data.chapters[data.chapter - 1].title +
    ' · 第 ' +
    first +
    ' 句至章末 · 已录 ' +
    available +
    ' / ' +
    (available + missing) +
    ' 句'
  p.get('.listenPage strong').textContent = missing ? '从本页开始听' : '从本页播放配音'
  p.get('.listenPage span').textContent = !missing
    ? '从页首所在的完整句开始播放。'
    : making
      ? '跟随当前制作任务，遇到未完成的句子时等待。'
      : automatic
        ? '按已授权的自动合成计划补齐缺句并提前准备后续章节。'
        : '仅补齐到章末的 ' + missing + ' 个缺句，下一步选择配音方式并确认用量。'
  p.get('.listenCached').hidden = !available || (!missing && !automatic)
  p.get('.listenCached span').textContent = contiguous
    ? '从本页连续播放 ' + contiguous + ' 句，遇缺句停止。不会合成新录音。'
    : '本页起点尚无录音，跳至第 ' + (next + 1) + ' 句。只播放已有录音。'
  const bind = (selector, action) =>
    (p.get(selector).onclick = guard(async () => {
      p.close()
      await action()
    }))
  bind('.listenPage', () => start(index, 'page'))
  bind('.listenCached', () => start(next, 'cache'))
  bind('.temporaryPage', read)
  bind('.listenSample', sample)
  bind('.temporaryOptions', options)
  bind('.configureListening', configure)
}
