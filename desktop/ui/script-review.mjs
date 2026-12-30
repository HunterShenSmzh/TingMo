import { panel, textButton } from './dialog.mjs'

export const resetSelection = (rows, selected) => {
  const plan = { chapters: [], lines: 0, recorded: 0, flags: 0 }
  for (const row of rows)
    if (selected.has(row.chapter)) {
      plan.chapters.push(row.chapter)
      for (const name of ['lines', 'recorded', 'flags']) plan[name] += row[name]
    }
  return plan
}
export function summarizeChapters(values) {
  const ids = [...new Set(values)].sort((a, b) => a - b),
    ranges = []
  for (let i = 0; i < ids.length; i++) {
    const start = ids[i]
    while (ids[i + 1] === ids[i] + 1) i++
    ranges.push(start === ids[i] ? String(start) : start + '–' + ids[i])
  }
  return ranges.join('、')
}
export function resetWarning(plan) {
  const range = summarizeChapters(plan.chapters)
  return (
    '第 ' +
    (range.length > 90 ? range.slice(0, 90) + '…' : range) +
    ' 章，共 ' +
    plan.chapters.length +
    ' 章、' +
    plan.lines +
    ' 句。将清除所选台本、' +
    plan.recorded +
    ' 条录音关联、' +
    plan.previous +
    ' 条上一版关联、' +
    plan.flags +
    ' 条标错和 ' +
    plan.jumps +
    ' 条跳转记录。本书原文、书签和阅读进度保留。此操作无法撤销。'
  )
}

export function reviewTools({
  call,
  book,
  guard,
  ask,
  notify,
  flush,
  playback,
  canChange,
  reload,
  edit,
  jump,
}) {
  const entry = document.querySelector('.scriptDesk')
  const button = textButton('疑点与重置', guard(open))
  button.className = 'reviewDesk'
  entry.after(button)
  async function allowed(id, chapters, action) {
    if (book()?.book.id !== id) throw Error('书籍已切换，请重新打开。')
    if (!(await flush())) return false
    return canChange(id, chapters, action)
  }
  async function rename(data, role) {
    if (!data || !(await flush())) return false
    const id = data.book.id
    const { roles } = await call('roles', { book: id })
    if (!roles.length) throw Error('尚未建立台本。')
    if (book()?.book.id !== id) return false
    const d = panel(
      '本书角色更名与合并',
      '<p class="muted">修改本书所有已建立台本中完全同名的说话人。合并时优先使用目标角色的音色与资料。其他卷和系列共用档案不会改名。</p>' +
        '<label>原角色<select name="from"></select></label>' +
        '<label>改为<input name="to" required maxlength="64" list="roleTargets" placeholder="输入新名或选择已有角色"></label><datalist id="roleTargets"></datalist>' +
        '<p class="renameSummary muted" role="status"></p><p class="muted">已有录音可以继续听。需要更换声音时，另行确认重配。本次不会调用合成。</p>',
      '预览并确认',
    )
    d.el.classList.add('renameRoles')
    const from = d.get('[name=from]'),
      to = d.get('[name=to]')
    for (const item of roles) {
      from.add(new Option(item.role + ' · ' + item.count + ' 句', item.role))
      d.get('#roleTargets').append(new Option(item.role, item.role))
    }
    if (roles.some((item) => item.role === role)) from.value = role
    const describe = () => {
      const source = roles.find((item) => item.role === from.value)
      const target = roles.find((item) => item.role === to.value.trim())
      d.get('.renameSummary').textContent =
        '涉及 ' +
        source.count +
        ' 句' +
        (target && target.role !== source.role ? '，目标角色已有 ' + target.count + ' 句。' : '。')
    }
    from.onchange = to.oninput = describe
    describe()
    d.submit(async (form) => {
      const changes = { book: id, from: form.from, to: form.to.trim() }
      const plan = await call('scriptReview', { action: 'planRename', ...changes })
      if (!(await allowed(id, plan.chapters, 'rename'))) return false
      const message =
        '将「' +
        changes.from +
        '」的 ' +
        plan.lines +
        ' 句改为「' +
        changes.to +
        '」，涉及 ' +
        plan.chapters.length +
        ' 章，保留 ' +
        plan.recorded +
        ' 条已有录音。' +
        (plan.merge
          ? '已有目标档案和选声优先，原角色的独立档案将合并。'
          : '本卷独立档案随角色更名。') +
        '受影响台词将重新待核对。'
      if (
        !(await ask(
          plan.merge ? '合并本书角色？' : '修改本书角色名？',
          message,
          plan.merge ? '确认合并' : '确认更名',
        ))
      )
        return false
      if (!(await allowed(id, plan.chapters, 'rename'))) return false
      await call('scriptReview', {
        action: 'rename',
        ...changes,
        revision: plan.revision,
        confirm: true,
      })
      await reload(id, plan.chapters, 'rename')
      notify('已更新 ' + plan.lines + ' 句，已有录音保留。')
    })
    return true
  }

  async function reset(data, closeParent) {
    const id = data.book.id
    const { chapters } = await call('scriptReview', { action: 'chapters', book: id })
    if (!chapters.length) throw Error('没有可重置的台本。')
    const d = panel(
      '选择要重置的章节',
      '<p class="muted">移除已生成的台本、人工修订、配音关联、核对与标错、跳转及相关听书定位。再次打开这些章节会按原文重新切句。重置不会产生合成费用。</p>' +
        '<div class="lineup resetTools"><input class="resetSearch" type="search" aria-label="筛选台本章节" maxlength="120" placeholder="章名或章号"><button type="button" class="resetVisible">全选匹配</button><button type="button" class="resetClear">清空</button></div>' +
        '<div class="resetChapters"></div><div class="lineup reviewPages"><button type="button" class="resetBefore">上一组</button><small class="muted resetPage"></small><button type="button" class="resetAfter">下一组</button></div>' +
        '<p class="resetSummary" role="status"></p><p class="muted">原文、阅读进度和书签保留。不会删除磁盘上的共享录音文件。请先备份需要保留的内容。</p>',
      '预览并确认',
    )
    d.el.classList.add('resetScript')
    const q = d.get,
      selection = new Set()
    if (chapters.some((row) => row.chapter === data.chapter)) selection.add(data.chapter)
    let index = 0,
      matches = chapters
    function totals() {
      const plan = resetSelection(chapters, selection)
      q('.submit').disabled = !plan.chapters.length
      q('.resetSummary').textContent =
        '已选 ' +
        plan.chapters.length +
        ' 章 · ' +
        plan.lines +
        ' 句 · ' +
        plan.recorded +
        ' 条录音 · ' +
        plan.flags +
        ' 条标错'
      q('.resetVisible').disabled = !matches.length
      q('.resetVisible').textContent =
        matches.length && matches.every((row) => selection.has(row.chapter))
          ? '取消匹配'
          : '全选匹配'
    }
    function paint(page) {
      index = page
      const list = q('.resetChapters')
      list.replaceChildren()
      for (const row of matches.slice(index, index + 100)) {
        const label = document.createElement('label'),
          input = document.createElement('input'),
          name = document.createElement('span'),
          meta = document.createElement('small')
        input.type = 'checkbox'
        input.value = row.chapter
        input.checked = selection.has(row.chapter)
        input.onchange = () => {
          if (input.checked) selection.add(row.chapter)
          else selection.delete(row.chapter)
          totals()
        }
        name.textContent = row.chapter + '　' + row.title
        meta.textContent = row.lines + ' 句 · ' + row.recorded + ' 录音'
        label.append(input, name, meta)
        list.append(label)
      }
      q('.resetBefore').disabled = !index
      q('.resetAfter').disabled = index + 100 >= matches.length
      q('.resetPage').textContent = matches.length
        ? index + 1 + ' – ' + Math.min(index + 100, matches.length) + ' / ' + matches.length
        : '没有匹配的章节'
      list.scrollTop = 0
      totals()
    }
    q('.resetSearch').oninput = (e) => {
      const word = e.target.value.trim().toLocaleLowerCase()
      matches = chapters.filter(
        (c) => String(c.chapter) === word || c.title.toLocaleLowerCase().includes(word),
      )
      paint(0)
    }
    q('.resetVisible').onclick = () => {
      const clear = matches.every((row) => selection.has(row.chapter))
      for (const row of matches)
        if (clear) selection.delete(row.chapter)
        else selection.add(row.chapter)
      paint(index)
    }
    q('.resetClear').onclick = () => {
      selection.clear()
      paint(index)
    }
    q('.resetBefore').onclick = () => paint(index - 100)
    q('.resetAfter').onclick = () => paint(index + 100)
    paint(
      Math.max(
        0,
        Math.floor(chapters.findIndex((row) => row.chapter === data.chapter) / 100) * 100,
      ),
    )
    d.submit(async () => {
      const selected = resetSelection(chapters, selection)
      if (!selected.lines) throw Error('请选择至少一章。')
      if (!(await allowed(id, selected.chapters, 'reset'))) return false
      const plan = await call('scriptReview', {
        action: 'planReset',
        book: id,
        chapters: selected.chapters,
      })
      if (!(await ask('确认重置台本？', resetWarning(plan), '重置所选章节'))) return false
      if (!(await allowed(id, selected.chapters, 'reset'))) return false
      await call('scriptReview', {
        action: 'reset',
        book: id,
        chapters: plan.chapters,
        revision: plan.revision,
        confirm: true,
      })
      closeParent()
      await reload(id, plan.chapters, 'reset')
      notify('已重置 ' + plan.chapters.length + ' 章，原文和书签保留。')
    })
  }

  async function open() {
    const current = book()
    if (!current || !(await flush())) return
    playback.stop()
    const id = current.book.id
    const d = panel(
      '建议核对',
      '<div class="lineup reviewButtons"><button class="reviewRename" type="button">角色更名与合并</button><button class="reviewReset" type="button">重置台本</button></div>' +
        '<p class="muted">本地检查不调用模型。核对不修改台词或配音，台本或疑点变化后重新判断。核对随听标错会移除该标记。</p>' +
        '<div class="lineup reviewFilters"><input type="search" maxlength="256" class="reviewQuery" placeholder="台词、角色、章名或原因" aria-label="检索疑点">' +
        '<select class="reviewScope" aria-label="疑点范围"><option value="all">全部待核对</option><option value="speaker">人物</option><option value="split">切分</option><option value="speech">读音与时长</option><option value="mood">语气</option><option value="flagged">随听标错</option><option value="checked">已核对</option><option value="script">全部台词</option></select><button type="button" class="reviewFind">查找</button></div>' +
        '<p class="roleCollisions" hidden></p><div class="issueList"></div>' +
        '<div class="lineup reviewPages"><button type="button" class="issuesPrev">上一页</button><small class="muted issueCount" role="status"></small><button type="button" class="issuesNext">下一页</button></div>',
      '',
    )
    d.el.classList.add('scriptReview')
    const q = d.get,
      scope = q('.reviewScope'),
      query = q('.reviewQuery')
    let cursor = 0,
      ticket = 0
    const load = guard(async (start = 0) => {
      const version = ++ticket
      const list = q('.issueList')
      q('.issueCount').textContent = '正在检查本地台本…'
      q('.issuesPrev').disabled = q('.issuesNext').disabled = true
      list.inert = true
      let result
      try {
        result = await call('scriptReview', {
          action: 'issues',
          book: id,
          category: scope.value,
          query: query.value.trim(),
          start,
        })
      } finally {
        if (ticket === version) list.inert = false
      }
      if (!d.el.open || version !== ticket) return
      if (!result.lines.length && start) return load(Math.max(0, start - 60))
      cursor = start
      const warnings = q('.roleCollisions')
      warnings.hidden = !result.collisions.length
      warnings.textContent = result.collisions.join('\n')
      list.replaceChildren()
      for (const line of result.lines) {
        const row = document.createElement('article')
        const info = document.createElement('div'),
          reason = document.createElement('small'),
          text = document.createElement('span')
        const label = document.createElement('strong')
        label.textContent = '第 ' + line.chapter + ' 章 · 第 ' + line.id + ' 句　' + line.role
        reason.textContent =
          (line.reviewed
            ? '已核对' + (line.issue ? ' · ' + line.issue : '')
            : line.issue || '暂未发现疑点') + (line.note ? ' · ' + line.note : '')
        text.textContent = line.text || '（静音注释）'
        info.append(label, reason, text)
        if (line.speech && line.speech !== line.text) {
          const read = document.createElement('span')
          read.className = 'muted'
          read.textContent = '朗读稿　' + line.speech
          info.append(read)
        }
        const tools = document.createElement('div')
        tools.className = 'lineup'
        const check = textButton(
          line.reviewed ? '撤销核对' : line.flagged ? '核对并清除标错' : '已核对',
          guard(async () => {
            if (!(await allowed(id, [line.chapter], 'check'))) return
            row.inert = true
            try {
              await call('scriptReview', {
                action: 'check',
                book: id,
                chapter: line.chapter,
                id: line.id,
                signature: line.signature,
                flagTime: line.flagTime,
                reviewed: !line.reviewed,
              })
              await reload(id, [line.chapter], 'check')
              await load(cursor)
            } finally {
              row.inert = false
            }
          }),
        )
        check.className = 'reviewCheck'
        tools.append(
          textButton(
            '定位',
            guard(async () => {
              d.close()
              await jump(current.book, line)
            }),
          ),
          textButton(
            '修订',
            guard(() => edit(line, () => load(cursor))),
          ),
          check,
        )
        row.append(info, tools)
        list.append(row)
      }
      if (!result.lines.length) list.textContent = '当前范围内没有匹配的台词。'
      q('.issueCount').textContent = result.lines.length
        ? start + 1 + ' – ' + (start + result.lines.length) + (result.more ? ' · 还有更多' : '')
        : '0 条'
      q('.issuesPrev').disabled = !start
      q('.issuesNext').disabled = !result.more
      list.scrollTop = 0
    })
    q('.reviewFind').onclick = scope.onchange = () => load(0)
    query.onkeydown = (e) => {
      if (e.key === 'Enter' && !e.isComposing) {
        e.preventDefault()
        load(0)
      }
    }
    q('.issuesPrev').onclick = () => load(cursor - 60)
    q('.issuesNext').onclick = () => load(cursor + 60)
    q('.reviewRename').onclick = guard(async () => {
      if (await rename(book())) d.close()
    })
    q('.reviewReset').onclick = guard(() => reset(book(), d.close))
    await load()
  }
  return { open, rename }
}
