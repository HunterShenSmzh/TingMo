import { panel } from './dialog.mjs'
import { confirmAudio, confirmExport } from './agreement.mjs'
import { exportEstimate, pickChapters } from './export-picker.mjs'
import { skipExtras } from './player-scope.mjs'

const call = window.tingmo.call
const formats = { wav: 'WAV', mp3: 'MP3', aac: 'AAC', m4b: 'M4B' }

function report(result) {
  const { written, skipped, folder, issues, canceled, zip } = result
  const p = panel(
    canceled ? '已停止导出' : written ? '导出结果' : '暂时无法导出',
    '<div class="exportSummary"><strong></strong><small></small></div><p class="exportLocation"></p><div class="lineup exportActions" hidden><button type="button" class="revealExport">打开文件夹</button><button type="button" class="shareExport">复制文件去分享</button></div><p class="exportIssues" hidden></p><p class="muted exportHint"></p>',
    '完成',
  )
  p.el.classList.add('exportPanel')
  p.get('.cancelPanel').hidden = true
  p.get('strong').textContent = '已导出 ' + written + ' 章'
  p.get('small').textContent = skipped
    ? result.format === 'm4b'
      ? '缺少录音'
      : '跳过 ' + skipped + ' 章'
    : written
      ? zip
        ? 'ZIP 压缩包'
        : formats[result.format] + ' 音频'
      : ''
  p.get('.exportLocation').textContent = folder
    ? '已保存到所选位置下的「' + folder + '」。'
    : '没有生成文件。'
  if (written && result.mixed !== undefined)
    p.get('.exportLocation').textContent += result.mixed
      ? '已混入所选音轨。'
      : '未匹配到所选音效，仅含人声。'
  const list = p.get('.exportIssues')
  list.hidden = !issues.length
  list.textContent =
    issues.join('\n') +
    (issues.length < skipped ? '\n还有 ' + (skipped - issues.length) + ' 章未列出。' : '')
  p.get('.exportHint').textContent = skipped
    ? '请先在制作页补齐缺句，损坏的录音请重配后再导出。'
    : canceled
      ? '已完成的章节会保留。'
      : '导出采用本书当前生效的录音版本。'
  if (result.outputToken) {
    p.get('.exportActions').hidden = false
    p.get('.shareExport').hidden = !result.canCopy
    p.get('.shareExport').textContent = zip
      ? '复制 ZIP 去分享'
      : result.fileCount > 1
        ? '复制 ' + result.fileCount + ' 个音频文件'
        : '复制音频去分享'
    for (const [selector, action] of [
      ['.shareExport', 'copy'],
      ['.revealExport', 'show'],
    ])
      p.get(selector).onclick = async () => {
        p.busy(true)
        p.error('')
        try {
          if (action === 'copy' && !(await confirmAudio('分享'))) return
          await call('outputAction', { outputToken: result.outputToken, action })
          if (action === 'copy')
            p.get('.exportHint').textContent = zip
              ? '已复制压缩包，可粘贴到聊天或文件夹中。'
              : '已复制音频文件，可直接粘贴。独立字幕和时间表仍保存在导出目录。'
        } catch (e) {
          p.error(e.message)
        } finally {
          p.busy(false)
        }
      }
  }
  p.submit(() => true)
}

async function exportRange(options) {
  const view = panel(
    '导出有声书',
    '<p role="status">正在选择保存位置…</p><progress></progress><p class="muted detail">仅使用已生成的本机录音。</p><div class="lineup"><button type="button" class="stopExport">停止导出</button></div>',
    '',
  )
  view.el.classList.add('exportPanel')
  view.get('.dismiss').hidden = true
  view.el.oncancel = (e) => e.preventDefault()
  const stop = view.get('.stopExport')
  const progress = view.get('progress')
  const status = view.get('[role=status]')
  const detail = view.get('.detail')
  stop.onclick = async () => {
    stop.disabled = true
    try {
      await call('cancelExport')
      status.textContent = '正在停止导出…'
    } catch (e) {
      view.error(e.message)
      stop.disabled = false
    }
  }
  const refresh = async () => {
    try {
      const job = await call('exportStatus')
      if (!job || !view.el.open || job.canceled || job.phase === 'choose') return
      detail.textContent = '已完成 ' + job.written + ' 章　·　跳过 ' + job.skipped + ' 章'
      if (job.phase === 'check') {
        status.textContent = options.bundle ? '正在检查各卷录音…' : '正在核对所选录音…'
        progress.removeAttribute('value')
      } else if (job.phase === 'mix') {
        status.textContent = '正在混合第 ' + job.chapter + ' 章的声音…'
        progress.removeAttribute('value')
      } else if (job.phase === 'zip' || job.phase === 'encode') {
        status.textContent = job.phase === 'zip' ? '正在打包 ZIP…' : '正在转码…'
        progress.removeAttribute('value')
      } else {
        status.textContent =
          '第 ' +
          job.chapter +
          ' 章' +
          (job.total ? '　' + job.cue + ' / ' + job.total + ' 句' : '')
        progress.max = job.count
        progress.value = job.written + job.skipped + (job.total ? job.cue / job.total : 0)
      }
    } catch {
      // The export request reports the final outcome. Polling is informational only.
    }
  }
  const timer = setInterval(refresh, 400)
  try {
    return await call('exportChapters', options)
  } finally {
    clearInterval(timer)
    view.close()
  }
}

export async function openExporter({ book, flush, prefs, notify }) {
  if (!(await flush())) return
  const data = book()
  if (!data?.chapters?.length) return notify('请先打开一本书。')
  const count = data.chapters.length
  const available = await call('exportFormats')
  if (book()?.book.id !== data.book.id) return
  const p = panel(
    '按章导出',
    '<div class="exportSummary"><strong></strong><small></small></div>' +
      '<label>导出内容<select name="bundle"><option value="">自选章节</option><option value="book">全书有声书与字幕 · ZIP</option><option value="series">整个系列与字幕 · ZIP</option></select></label>' +
      '<div class="exportRanges lineup"><button type="button" data-range="current">仅本章</button><button type="button" data-range="rest">从本章起</button><button type="button" data-range="all">整本书</button><button type="button" class="exportChoose">勾选章节</button></div>' +
      '<div class="exportLimits"><label>起始章<input type="number" required min="1" name="first"></label><label>结束章<input type="number" required min="1" name="last"></label></div>' +
      '<button type="button" hidden class="exportSelection" title="按当前录音时长估算音频大小，未计入停顿、字幕和打包开销。点击修改所选章节。"></button>' +
      '<label>音频格式<select name="format"><option value="wav">WAV · 分章无损</option><option value="mp3">MP3 · 分章 96 kbps</option><option value="aac">AAC · 分章 M4A</option><option value="m4b">M4B · 自动分册并标记章节</option></select></label>' +
      '<label>采样率<select name="sampleRate"><option value="24000">24 kHz</option><option value="44100">44.1 kHz</option><option value="48000">48 kHz</option></select></label>' +
      '<label>停顿<select name="pace"><option value="script">沿用台本</option><option value="raw">原音</option><option value="compact">紧凑</option><option value="natural">自然</option><option value="relaxed">舒缓</option></select></label>' +
      '<label>按句统一响度<input type="checkbox" name="level"></label><label>字幕改用朗读稿或译稿<input type="checkbox" name="spoken"></label>' +
      '<div class="exportSwitches"><label><input type="checkbox" name="subtitles" checked>逐章原文字幕 · SRT</label><label><input type="checkbox" name="timeline">选中章节的逐句时间表 · CSV</label><label><input type="checkbox" name="zip">打包为 ZIP</label></div>' +
      '<p class="muted exportHint"></p>',
    '下一步',
  )
  p.el.classList.add('exportPanel')
  p.get('strong').textContent = data.book.title
  p.get('small').textContent = '共 ' + count + ' 章'
  const first = p.get('[name=first]')
  const last = p.get('[name=last]')
  const zip = p.get('[name=zip]')
  const rate = p.get('[name=sampleRate]')
  const format = p.get('[name=format]')
  const bundle = p.get('[name=bundle]')
  const choose = p.get('.exportChoose')
  const summary = p.get('.exportSelection')
  p.get('[name=level]').checked = !!prefs.levelVoice
  if (!data.book.series) bundle.querySelector('[value=series]').remove()
  format.value = available.mp3 ? 'mp3' : 'wav'
  rate.value = '48000'
  let zipOverride = false
  first.max = last.max = count
  const ranges = {
    current: [data.chapter, data.chapter],
    rest: [data.chapter, count],
    all: [1, count],
  }
  const quick = [...p.el.querySelectorAll('[data-range]')]
  let preferred = 'current'
  let selection
  const update = () => {
    const complete = !!bundle.value
    if (!complete && !zipOverride)
      zip.checked = selection
        ? selection.chapters.length > 1
        : Number(last.value) > Number(first.value)
    p.get('.exportRanges').hidden = p.get('.exportSwitches').hidden = complete
    p.get('.exportLimits').hidden = complete || !!selection
    summary.hidden = complete || !selection
    choose.setAttribute('aria-pressed', String(!!selection))
    if (selection) summary.textContent = exportEstimate(selection, format.value, Number(rate.value))
    const detail =
      format.value === 'm4b'
        ? '逐卷制作，超过 255 章或约 12 小时按章分册。'
        : format.value === 'mp3'
          ? '纯人声使用原音节奏并关闭统一响度时，同采样率的整章 MP3 可直接复用。'
          : ''
    if (complete) {
      p.get('.exportHint').textContent =
        (bundle.value === 'series'
          ? '系列「' + data.book.series + '」按卷序打包可见分卷。'
          : '打包整本书。') +
        (skipExtras(data.book, prefs) ? '跳过非正文。' : '包含非正文。') +
        detail +
        '章节必须全部录齐。压缩包含书籍资料、可用封面、SRT 字幕与章节起点表。建议预留两倍空间。'
      return
    }
    const start = Number(first.value),
      end = Number(last.value)
    const selected = [preferred, ...Object.keys(ranges)].find(
      (k) => ranges[k][0] === start && ranges[k][1] === end,
    )
    for (const b of quick)
      b.setAttribute('aria-pressed', String(!selection && b.dataset.range === selected))
    p.get('.exportHint').textContent =
      detail +
      (format.value === 'wav' ? '按所选节奏拼接当前录音。' : '需要转码时使用本机 FFmpeg。') +
      (selection ? '按目录顺序导出已勾选的章节。' : '') +
      (format.value === 'm4b'
        ? '所选章节须已配齐，请预留一册 WAV 的临时空间。'
        : '跳过缺句章节。') +
      '导出后可在文件夹查看或复制分享。不会调用配音服务或覆盖已有文件。' +
      (zip.checked ? '打包时需预留约两倍磁盘空间。' : '')
  }
  const setRange = ([a, b]) => {
    selection = null
    first.value = a
    last.value = b
    update()
  }
  choose.onclick = summary.onclick = async () => {
    p.error('')
    p.busy(true)
    try {
      const { chapters } = await call('bookOverview', { book: data.book.id })
      if (!p.el.open) return
      const initial =
        selection?.chapters ??
        chapters
          .filter((c) => c.number >= +first.value && c.number <= +last.value)
          .map((c) => c.number)
      pickChapters(chapters, initial, (result) => {
        selection = result
        first.value = result.chapters[0]
        last.value = result.chapters.at(-1)
        update()
      })
    } catch (error) {
      p.error(error.message)
    } finally {
      p.busy(false)
    }
  }
  for (const b of quick)
    b.onclick = () => {
      preferred = b.dataset.range
      setRange(ranges[preferred])
    }
  bundle.onchange = () => {
    first.value = !bundle.value && selection ? selection.chapters[0] : 1
    last.value = !bundle.value && selection ? selection.chapters.at(-1) : count
    update()
  }
  first.oninput = last.oninput = format.onchange = rate.onchange = update
  zip.onchange = () => {
    zipOverride = true
    update()
  }
  setRange(ranges.current)
  p.submit(async (values) => {
    if (+values.first > +values.last) throw new Error('结束章不能早于起始章。')
    const choice = await confirmExport(available)
    if (!choice) return false
    const result = await exportRange({
      ...choice,
      book: data.book.id,
      first: +values.first,
      last: +values.last,
      ...(!values.bundle && selection ? { chapters: selection.chapters } : {}),
      sampleRate: +values.sampleRate,
      format: values.format,
      bundle: values.bundle,
      skipExtras: skipExtras(data.book, prefs),
      pace: values.pace,
      level: !!values.level,
      spoken: !!values.spoken,
      subtitles: !!values.subtitles,
      timeline: !!values.timeline,
      zip: !!values.zip,
    })
    if (!result) return false
    p.close()
    report(result)
    return false
  })
}
