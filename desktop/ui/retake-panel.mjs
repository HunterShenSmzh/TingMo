import { panel, textButton } from './dialog.mjs'
import {
  compatibleTake,
  matchingTakes,
  retakeChoices,
  selectTake,
  retakeOne,
} from './retake-plan.mjs'

const position = (choice) => {
  const { cue } = choice.lines[0]
  return (
    '第 ' +
    cue.chapter +
    ' 章 · ' +
    cue.id +
    (choice.link ? '–' + choice.lines.at(-1).cue.id : '') +
    ' 句'
  )
}
const cost = (n) => Number(n.toFixed(6)) + ' 元'
export function retakePanel({
  book,
  call,
  getSpeech,
  services,
  casting,
  guard,
  notify,
  prefs,
  canChange,
  edit,
  reload,
}) {
  return async () => {
    const current = book()
    if (!current || !(await canChange(current.book.id))) return
    const id = current.book.id
    const p = panel(
      '按句重配',
      `
    <p class="muted">仅列出已绑定音色、朗读服务和语言与原录音一致的多角色台词。成功后保留上一版。</p>
    <div class="lineup takeTools">
    <input type="search" placeholder="台词或角色" aria-label="查找重配台词">
    <select class="takeRoles" aria-label="选择角色"><option value="">全部角色</option></select>
    <input class="takeChapter" type="number" min="1" placeholder="章号" aria-label="按章号筛选">
    <label><input class="takeOnly" type="checkbox">仅变化</label></div>
    <div class="lineup takeTools"><button type="button" class="takeChanged">选中有变化的句子</button><button type="button" class="takeClear">清空</button>
    <span class="muted takePage"></span><button type="button" class="takeBack">上一页</button><button type="button" class="takeNext">下一页</button></div>
    <section class="takeRows"></section><p class="takeSummary" aria-live="polite"></p>
    <p class="muted takeHint">可手选整句连读修复句中停顿，勾选后会替换相应的单句选项。旧版缺少合成记录时请手选。</p>
   `,
      '核对清单',
    )
    p.el.classList.add('retakePanel')
    const q = p.get,
      rows = q('.takeRows'),
      summary = q('.takeSummary'),
      roles = q('.takeRoles'),
      chosen = new Map()
    let batchId,
      all = [],
      shown = [],
      first = 0,
      scanning = false
    const speechFor = (cue) => getSpeech(cue, { book: current.book, chapter: cue.chapter, batchId })
    const changes = () =>
      [...chosen.values()].sort(
        (a, b) =>
          a.lines[0].cue.chapter - b.lines[0].cue.chapter || a.lines[0].cue.id - b.lines[0].cue.id,
      )
    const count = () => {
      const lines = changes().flatMap((c) => c.lines.map((l) => l.speech))
      q('.submit').disabled = scanning || !lines.length
      try {
        const quote = services.estimate(lines)
        summary.textContent =
          '已选 ' +
          lines.length +
          ' 句 · 在线 ' +
          quote.characters +
          ' 字 · 预估 ' +
          cost(quote.cost)
      } catch (error) {
        summary.textContent = error.message
        q('.submit').disabled = true
      }
    }
    function draw() {
      const part = shown.slice(first, first + 30)
      q('.takeBack').disabled = !first
      q('.takeNext').disabled = first + 30 >= shown.length
      q('.takePage').textContent = shown.length
        ? first + 1 + '–' + (first + part.length) + ' / ' + shown.length
        : '0 条'
      rows.replaceChildren()
      if (!part.length)
        rows.textContent = all.length
          ? '没有匹配的句子。'
          : '没有可重配的多角色录音。可先在「音色」中绑定角色。'
      for (const choice of part) {
        const { cue, speech, known } = choice.lines[0]
        const row = document.createElement('article'),
          label = document.createElement('label'),
          box = document.createElement('input'),
          body = document.createElement('span'),
          detail = document.createElement('small')
        box.type = 'checkbox'
        box.checked = chosen.has(choice.key)
        box.onchange = () => {
          selectTake(chosen, choice, box.checked)
          for (const [i, entry] of part.entries())
            rows.children[i].querySelector('input').checked = chosen.has(entry.key)
          count()
        }
        row.classList.toggle('takeUpdated', choice.changed)
        detail.textContent = [
          position(choice),
          cue.role,
          speech.voice,
          choice.link ? '整句连读' : choice.changed ? '有变化' : known ? '未变化' : '旧录音 · 手选',
        ].join('　')
        body.textContent = choice.lines.map((l) => l.cue.text).join('')
        body.prepend(detail)
        const read = choice.lines.map((l) => l.speech.text).join('')
        if (read !== choice.lines.map((l) => l.cue.text).join('')) {
          const translation = document.createElement('small')
          translation.textContent = '将朗读　' + read
          body.append(translation)
        }
        label.append(box, body)
        row.append(label)
        if (!choice.link)
          row.append(
            textButton(
              cue.previous ? '对比两版' : '试听',
              guard(() => edit(cue, scan)),
            ),
          )
        rows.append(row)
      }
      rows.scrollTop = 0
      count()
    }
    function filter() {
      if (scanning) return
      shown = matchingTakes(
        all,
        q('[type=search]').value,
        roles.value,
        q('.takeChapter').value,
        q('.takeOnly').checked,
      )
      first = 0
      draw()
    }
    async function scan() {
      if (scanning || !p.el.open) return
      scanning = true
      chosen.clear()
      batchId = crypto.randomUUID()
      rows.replaceChildren()
      q('.submit').disabled = q('.takeChanged').disabled = true
      summary.textContent = '正在核对录音…'
      try {
        await services.refresh()
        const candidates = []
        let start = 0
        while (p.el.open) {
          const page = await call('scriptPage', { book: id, query: '', filter: 'takes', start })
          const lines = []
          for (const cue of page.lines) {
            const speech = speechFor(cue),
              actor = casting.resolve(current.book, cue.role)
            if (!compatibleTake(cue, speech, actor)) continue
            const policy = services.speechPolicy(speech.profileId)
            lines.push({ cue, speech, policy: speech.voice.startsWith('在线 · ') ? policy : {} })
          }
          const matches = lines.length
            ? await call('matchTakes', {
                rows: lines.map((row) => ({ input: row.cue.route.input, speech: row.speech })),
              })
            : []
          lines.forEach((line, i) => {
            line.known = matches[i] != null
            line.changed =
              line.cue.pending || matches[i] === false || line.cue.route.voice !== line.speech.voice
            candidates.push(line)
          })
          start += page.lines.length
          summary.textContent = '已核对 ' + start + ' 句…'
          if (!page.more || !page.lines.length) break
        }
        if (!p.el.open) return
        all = retakeChoices(candidates)
        const previous = roles.value
        const names = new Set(candidates.map((l) => l.cue.role))
        roles.replaceChildren(
          new Option('全部角色', ''),
          ...Array.from(names, (n) => new Option(n, n)),
        )
        if (names.has(previous)) roles.value = previous
      } catch (e) {
        p.error(e.message)
        all = []
      } finally {
        scanning = false
        q('.takeChanged').disabled = false
      }
      filter()
    }
    for (const node of p.el.querySelectorAll('.takeTools input,.takeTools select'))
      node.oninput = filter
    q('.takeChanged').onclick = () => {
      for (const entry of shown) if (entry.changed) chosen.set(entry.key, entry)
      // A newly selected single replaces any optional phrase covering it.
      for (const [key, entry] of chosen)
        if (entry.link && entry.lines.some(({ cue }) => chosen.has(cue.chapter + '/' + cue.id)))
          chosen.delete(key)
      draw()
    }
    q('.takeClear').onclick = () => {
      chosen.clear()
      draw()
    }
    q('.takeNext').onclick = () => {
      first += 30
      draw()
    }
    q('.takeBack').onclick = () => {
      first = Math.max(0, first - 30)
      draw()
    }
    p.submit(async () => {
      if (scanning || !chosen.size || !(await canChange(id))) return false
      const list = changes()
      const input = list.flatMap((choice) => choice.lines.map((l) => l.speech))
      await services.refresh()
      const quote = services.estimate(input)
      if (quote.limit && quote.used + quote.cost > quote.limit)
        throw Error('本次预估超过今日限额。')
      const review = panel(
        '确认重配 ' + input.length + ' 句？',
        '<p class="takeQuote"></p><div class="takeItems"></div><p class="muted">每条成功后再替换。停止后已完成的录音将保留。</p>',
        '开始重配',
      )
      review.get('.takeQuote').textContent = quote.host
        ? '向 ' +
          quote.host +
          ' 提交 ' +
          quote.characters +
          ' 字' +
          (quote.referenceHosts.length
            ? '，向 ' + quote.referenceHosts.join('、') + ' 提交绑定的样音'
            : '') +
          '，预估 ' +
          cost(quote.cost) +
          '。实际费用以服务商为准。'
        : '使用本机语音，不发送在线请求。'
      for (const choice of list) {
        const node = document.createElement('p')
        node.textContent =
          position(choice) +
          ' · ' +
          choice.lines[0].cue.role +
          ' · ' +
          choice.lines[0].speech.voice +
          (choice.link ? ' · 整句连读' : '') +
          '　' +
          choice.lines.map((line) => line.speech.text).join('')
        review.get('.takeItems').append(node)
      }
      let confirmed = false
      review.submit(() => {
        confirmed = true
      })
      await new Promise((done) => review.el.addEventListener('close', done, { once: true }))
      if (!confirmed || !(await canChange(id))) return false
      const progress = panel(
        '重配中',
        '<p role="status"></p><button type="button" class="stopRetake">完成当前条后停止</button>',
        '',
      )
      progress.get('header .dismiss').hidden = true
      let stopped = false,
        completed = 0,
        notice = ''
      const cancel = () => {
        stopped = true
        progress.get('button.stopRetake').disabled = true
        progress.get('button.stopRetake').textContent = '正在停止…'
      }
      progress.get('.stopRetake').onclick = cancel
      progress.el.oncancel = (e) => {
        e.preventDefault()
        cancel()
      }
      try {
        for (const choice of list) {
          if (stopped) break
          progress.get('p').textContent =
            position(choice) + '　已完成 ' + completed + ' / ' + input.length + ' 句'
          const result = await retakeOne(choice, {
            book: id,
            call,
            getSpeech: speechFor,
            mp3: prefs.compressAudio,
          })
          completed += choice.lines.length
          if (result.warning) notice = result.warning
          if (result.fallback) notice = '压缩失败，已保留 WAV。'
        }
      } catch (e) {
        notice = '已暂停 · ' + e.message
      } finally {
        progress.close()
        if (completed) await reload(id)
        await scan()
      }
      const state =
        (stopped ? '已停止，' : '') + '完成 ' + completed + ' / ' + input.length + ' 句。'
      if (notice) p.error(state + notice)
      else notify(state + '点击「对比两版」可试听或恢复。')
      return false
    })
    await scan()
  }
}
