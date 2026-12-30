import { outlinePlan, outlineChapter, excerpt, recheck, markBatch } from './script-context.mjs'
import { languages, translatedEdit, translationPlan, checkLanguages } from './translation-draft.mjs'
import { suggestedEdit, markSummary } from './script-hints.mjs'
import { carrySoundMarks } from './services-sound.mjs'
// Script hints cannot identify a language conclusively. Names, for instance,
// can be shared between languages. Keep these rows editable for manual review.
function languageHint({ target, speech }) {
  if (!target || !/\p{L}/u.test(speech)) return ''
  if (target === 'Japanese')
    return /[\p{Script=Hiragana}\p{Script=Katakana}]/u.test(speech) ? '' : '未检测到假名'
  if (target === 'Chinese')
    return /\p{Script=Han}/u.test(speech) &&
      !/[\p{Script=Hiragana}\p{Script=Katakana}]/u.test(speech)
      ? ''
      : '疑似非中文译文'
  if (target === 'Korean') return /\p{Script=Hangul}/u.test(speech) ? '' : '未检测到韩文'
  if (target === 'Russian') return /\p{Script=Cyrillic}/u.test(speech) ? '' : '未检测到西里尔字母'
  if (!/\p{Script=Latin}/u.test(speech)) return '未检测到拉丁字母'
  const other =
    speech.match(
      /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}\p{Script=Cyrillic}]/gu,
    )?.length || 0
  const latin = speech.match(/\p{Script=Latin}/gu).length
  return other >= 3 && other > latin ? '疑似语种不符' : ''
}

const trackNames = {
  rain: '雨夜',
  window_rain: '窗外雨声',
  sea: '海浪',
  wind: '风声',
  forest: '林间',
  night: '夜虫',
  env_thunder: '远雷',
  env_falls: '飞瀑',
  env_frogs: '池塘蛙声',
  env_leaves: '树叶沙沙',
  env_hearth: '壁炉炉火',
  env_clock: '摆钟滴答',
  env_rail: '绿皮火车',
  env_fountain: '喷泉水声',
  calm: '静谧',
  tense: '悬念',
  tender: '温情',
  none: '停止',
}
function trackLabel(mark) {
  if (!mark) return ''
  return [
    mark.scene && '环境音 · ' + (trackNames[mark.scene] || '切换'),
    mark.score && '配乐 · ' + (trackNames[mark.score] || '切换'),
  ]
    .filter(Boolean)
    .join(' · ')
}

export function reviewChanges(original, suggestions, translating, marks = new Map()) {
  const changed = []
  for (const entry of suggestions) {
    const cue = original.get(entry.id)
    const hint = translating ? languageHint(entry) : ''
    if (
      translating
        ? hint || cue.text !== entry.speech || !!entry.target
        : cue.role !== entry.role ||
          cue.mood !== entry.mood ||
          markSummary(cue, entry) ||
          trackLabel(marks.get(entry.id))
    )
      changed.push({ ...entry, hint, selected: !cue.checked && !hint })
  }
  return changed
}

export function reviewEdits(original, cues, changed, translating) {
  const current = new Map(cues.map((c) => [c.id, c]))
  const selected = changed
    .filter((c) => c.selected)
    .map((row) => {
      const { id, speech } = row
      const before = original.get(id)
      const after = current.get(id)
      if (
        !after ||
        JSON.stringify(before.delivery) !== JSON.stringify(after.delivery) ||
        ['text', 'role', 'mood', 'speech', 'checked', 'pause', 'current', 'pendingVersion'].some(
          (field) => before[field] !== after[field],
        )
      )
        throw new Error('台词已更改，请重新处理。')
      return translating ? { id, speech: speech.trim() } : suggestedEdit(after, row)
    })
  if (translating && selected.reduce((n, c) => n + c.speech.length, 0) > 250000)
    throw new Error('本次译文过长，请减少勾选的台词。')
  return selected
}

// Keep the complete proposal in memory until the user applies a selection.
// Changing an AI suggestion never changes the original cue or source text.
export function roleReview({
  data,
  state,
  book,
  applyRoles,
  refresh,
  call,
  dialog,
  yuan,
  notify,
  getContext,
  completedScene,
}) {
  const { el, q, status, perform } = dialog('AI 台本')
  const host = new URL(state.chat.url).host
  const { revision } = state
  const cues = data.cues.map(
    ({
      id,
      text,
      voiceText,
      analysisText,
      translationText,
      translationKey,
      translationBlocked,
      role,
      mood,
      checked,
      speech,
      pause,
      delivery,
      current,
      pendingVersion,
    }) => ({
      pause,
      delivery,
      current,
      pendingVersion,
      voiceText,
      analysisText,
      translationText,
      translationKey,
      translationBlocked,
      id,
      text,
      role,
      mood,
      checked,
      speech,
    }),
  )
  const original = new Map(cues.map((c) => [c.id, c]))
  let serial = 0,
    pending,
    stopped = false
  el.classList.add('service-review')
  q('section').innerHTML = [
    '<div class="service-mode"><button data-mode="roles" aria-pressed="true">识别角色</button><button data-mode="translate" aria-pressed="false">翻译朗读稿</button></div>',
    '<h3></h3><div class="service-pair"><label>起始句<input name="first" type="number" min="1" value="1"></label><label>结束句<input name="last" type="number" min="1"></label></div>',
    '<div class="service-pair service-targets" hidden><label>旁白语言<select name="narrator"></select></label><label>对白语言<select name="dialogue"></select></label></div>',
    '<label class="service-toggle service-legacy" hidden><input type="checkbox" name="refreshLegacy">本次重译未核验的旧译稿（另计费用）</label>',
    '<div class="service-meter"><b></b><span></span></div>',
    '<small class="service-target"></small>',
    '<small class="service-hint"></small>',
  ].join('')
  q('h3').textContent = data.chapters[data.chapter - 1].title
  q('footer').innerHTML =
    '<button class="service-trial">仅试前 10 句</button><button class="service-primary">开始识别</button>'
  let translating = false
  const first = q('[name=first]'),
    last = q('[name=last]')
  first.max = last.max = cues.length
  last.value = Math.min(8500, cues.length)
  const run = q('.service-primary')
  const refreshLegacy = q('[name=refreshLegacy]')
  refreshLegacy.onchange = plan
  const narrator = q('[name=narrator]'),
    dialogue = q('[name=dialogue]')
  for (const select of [narrator, dialogue]) {
    for (const [value, label] of Object.entries(languages)) select.add(new Option(label, value))
    select.onchange = plan
  }
  for (const button of el.querySelectorAll('.service-mode button'))
    button.onclick = () => {
      translating = button.dataset.mode === 'translate'
      q('[data-mode=roles]').setAttribute('aria-pressed', !translating)
      q('[data-mode=translate]').setAttribute('aria-pressed', translating)
      plan()
    }

  async function plan() {
    const id = ++serial
    run.disabled = true
    status('')
    q('.service-targets').hidden = !translating
    q('.service-legacy').hidden = !translating
    run.textContent = translating ? '开始翻译' : '开始识别'
    q('.service-target').textContent =
      '点击「' +
      run.textContent +
      '」后，将待处理台词的原文、编号与角色名发送到 ' +
      host +
      '（' +
      state.chat.model +
      '）。' +
      (getContext ? '一并发送相关角色档案、导演偏好、术语及前文。长章先生成提要。' : '')
    q('.service-hint').textContent =
      (translating
        ? '缺稿及说话人、语种或净化后原文有变化的句子会翻译。默认沿用未核验的同语种旧译稿。跳过手写稿、已核对和已录句。手动修改建议后按手写稿保留。'
        : '识别后可逐句修改建议，再选择要应用的台词。') +
      '已核对的句子默认不选。已有录音需重配才会更新。'
    q('.service-meter b').textContent = '正在估算用量…'
    q('.service-meter span').textContent = ''
    const a = first.valueAsNumber,
      b = last.valueAsNumber
    if (
      !Number.isInteger(a) ||
      !Number.isInteger(b) ||
      a < 1 ||
      a > b ||
      b > cues.length ||
      b - a >= 8500
    ) {
      q('.service-meter b').textContent = '范围无效'
      q('.service-meter span').textContent = '请选择本章内连续的 1 至 8500 句。'
      return
    }
    const targets = translating ? { narrator: narrator.value, dialogue: dialogue.value } : undefined
    if (translating && !targets.narrator && !targets.dialogue) {
      q('.service-meter b').textContent = '请选择旁白或对白的目标语言'
      q('.service-meter span').textContent = '可以只翻译一种，也可分别设置两种语言。'
      return
    }
    let lines = cues
      .slice(a - 1, b)
      .filter((c) => (c.analysisText ?? c.text)?.trim())
      .map(({ id, text, analysisText, role }) => ({ id, text: analysisText ?? text, role }))
    if (translating) {
      try {
        checkLanguages(data, targets)
        lines = translationPlan(
          { ...data, cues: cues.slice(a - 1, b) },
          targets,
          refreshLegacy.checked,
        ).requests
      } catch (error) {
        q('.service-meter b').textContent = error.message
        return
      }
    }
    if (!lines.length) {
      q('.service-meter b').textContent = '没有需要翻译的台词。如需复用旧译稿，请使用批量制作。'
      return
    }
    try {
      const context = await getContext?.(data)
      const outline = translating ? null : await outlinePlan(lines, revision, call, context)
      const {
        sizes,
        cost: amount,
        ids,
      } = await call(translating ? 'planTranslation' : 'plan', {
        context,
        revision,
        cues: lines,
        targets,
      })
      if (!el.open || id !== serial) return
      const valid = ids ? new Set(ids) : null
      const cost = amount + (outline?.cost || 0)
      pending = {
        lines: valid ? lines.filter((c) => valid.has(c.id)) : lines,
        sizes,
        targets,
        context,
        outline,
      }
      if (!pending.lines.length) {
        q('.service-meter b').textContent = '当前范围没有符合条件的台词'
        return
      }
      q('.service-meter b').textContent =
        pending.lines.length +
        ' 句 · ' +
        sizes.length +
        ' 批 · ' +
        (cost ? '预计预留 ' + yuan(cost) : '按 0 元估算') +
        (outline ? '，含通读提要' : '') +
        (!translating && (context?.soundHints?.scene || context?.soundHints?.score)
          ? '，随本次识别标记场景'
          : '') +
        (!translating ? '。空标注可重试一次，标注截断时缩小批次，最多重试三次，另计用量。' : '') +
        (!translating && context?.autoReview ? '疑问对话每批最多追加一次付费复核。' : '')
      q('.service-meter span').textContent =
        '今日已预估 ' +
        yuan(state.usage.spend) +
        '，上限' +
        (state.limit ? yuan(state.limit) : '不限') +
        '。实际用量返回后校正。'
      if (!cost) status('当前单价为 0，服务商仍可能收费。')
      else if (state.limit && cost + state.usage.spend > state.limit)
        status('预计超过今日限额。建议缩小范围，达到限额时会暂停。')
      run.disabled = false
    } catch (e) {
      if (id === serial) status(e.message, true)
    }
  }

  function review(suggestions, failure, marks) {
    const proposals = new Map(suggestions.map((c) => [c.id, c]))
    const changed = reviewChanges(original, suggestions, translating, marks)
    const flagged = changed.filter((c) => c.hint).length
    q('section').innerHTML = '<h3></h3><div class="service-list"></div>'
    q('h3').textContent =
      (translating ? '已翻译 ' : '已识别 ') +
      suggestions.length +
      ' 句，建议修改 ' +
      changed.length +
      ' 句' +
      (flagged ? ' · ' + flagged + ' 句待核对语种' : '')
    q('footer').innerHTML =
      '<button class="service-current">全选本页</button><button class="service-prev">上一页</button><span></span><button class="service-next">下一页</button><button class="service-primary"></button>'
    const action = q('.service-primary')
    if (!changed.length) {
      q('footer').innerHTML = '<button>完成</button>'
      q('footer button').onclick = () => el.close()
      status(failure || '处理后的台词与当前台本一致。', !!failure)
      return
    }
    let page = 0
    const pageSize = 30
    const pages = Math.ceil(changed.length / pageSize)
    const shown = () => changed.slice(page * pageSize, (page + 1) * pageSize)
    function count() {
      const selected = changed.filter((c) => c.selected)
      action.textContent = '应用 ' + selected.length + ' 句'
      action.disabled =
        !selected.length || selected.some((c) => !(translating ? c.speech : c.role).trim())
      q('.service-current').textContent = shown().every((c) => c.selected) ? '取消本页' : '全选本页'
    }
    function draw() {
      const container = q('.service-list')
      const frag = document.createDocumentFragment()
      for (const item of shown()) {
        const cue = original.get(item.id)
        const row = document.createElement('div')
        row.className = 'service-change'
        if (translating) {
          row.classList.add('service-dub')
          row.innerHTML =
            '<input type="checkbox"><div><small></small><span></span><textarea rows="2" maxlength="1000"></textarea><small class="service-note"></small></div>'
          const checkbox = row.querySelector('input'),
            words = row.querySelector('textarea')
          if (item.hint)
            row.querySelector('.service-note').textContent = '初稿' + item.hint + '，请核对后勾选。'
          checkbox.setAttribute('aria-label', '第 ' + item.id + ' 句应用译稿')
          words.setAttribute('aria-label', '第 ' + item.id + ' 句译稿')
          checkbox.checked = item.selected
          words.value = item.speech
          checkbox.onchange = () => {
            item.selected = checkbox.checked
            count()
          }
          words.oninput = () => {
            item.speech = words.value
            count()
          }
          row.querySelector('small').textContent =
            '第 ' +
            cue.id +
            ' 句 · ' +
            cue.role +
            ' · ' +
            languages[item.target] +
            (cue.checked ? ' · 已核对' : '')
          row.querySelector('span').textContent = cue.text
          frag.append(row)
          continue
        }
        row.innerHTML =
          '<input type="checkbox"><div><small></small><span></span></div><input maxlength="64"><select></select>'
        const [checkbox, role] = row.querySelectorAll('input')
        const mood = row.querySelector('select')
        checkbox.checked = item.selected
        role.value = item.role
        for (const name of [
          '自然',
          '低语',
          '疑问',
          '温柔',
          '紧张',
          '平静',
          '喜悦',
          '愤怒',
          '悲伤',
          '恐惧',
          '惊讶',
        ])
          mood.add(new Option(name, name))
        mood.value = item.mood
        for (const [field, caption] of [
          [checkbox, '应用修改'],
          [role, '角色'],
          [mood, '情绪'],
        ])
          field.setAttribute('aria-label', '第 ' + item.id + ' 句' + caption)
        checkbox.onchange = () => {
          item.selected = checkbox.checked
          count()
        }
        role.oninput = () => {
          item.role = role.value
          count()
        }
        mood.onchange = () => {
          item.mood = mood.value
        }
        row.querySelector('small').textContent = [
          '第 ' + cue.id + ' 句',
          cue.role,
          cue.mood,
          cue.checked && '已核对',
          markSummary(cue, item),
          trackLabel(marks.get(item.id)),
        ]
          .filter(Boolean)
          .join(' · ')
        row.querySelector('span').textContent = cue.text
        frag.append(row)
      }
      container.replaceChildren(frag)
      container.scrollTop = 0
      q('footer span').textContent = page + 1 + ' / ' + pages
      q('.service-prev').disabled = !page
      q('.service-next').disabled = page + 1 >= pages
      count()
    }
    q('.service-prev').onclick = () => {
      page--
      draw()
    }
    q('.service-next').onclick = () => {
      page++
      draw()
    }
    q('.service-current').onclick = () => {
      const select = !shown().every((c) => c.selected)
      for (const c of shown()) c.selected = select
      draw()
    }
    action.onclick = perform(async () => {
      if (book() !== data) throw new Error('章节已更改，请重新处理。')
      const selected = reviewEdits(original, data.cues, changed, translating)
      if (translating) {
        for (const row of selected) {
          const proposal = proposals.get(row.id)
          Object.assign(
            row,
            translatedEdit(original.get(row.id), proposal.target, proposal.speech, row.speech),
          )
        }
      }
      const soundMarks = selected
        .map(({ id, role }) => {
          const mark = marks.get(id)
          if (role !== '旁白' && (mark?.scene || mark?.score)) return null
          return mark
        })
        .filter(Boolean)
      await applyRoles(selected, data, soundMarks)
      el.close()
      notify(
        '已更新 ' +
          selected.length +
          (translating
            ? ' 句译稿，原文和录音已保留。'
            : soundMarks.length
              ? ' 句台本与场景，原有录音已保留。'
              : ' 句角色与情绪，原有录音已保留。'),
      )
    })
    status(
      failure ||
        (flagged
          ? '可直接修改译稿。已核对或语种待确认的台词默认不选。'
          : '可在下方直接修改建议。已核对的台词默认保留。'),
      !!failure,
    )
    draw()
  }

  async function analyze() {
    const { lines, sizes, targets, context: initial, outline } = pending
    const results = []
    const marks = new Map()
    let failure
    q('section').inert = true
    q('footer').innerHTML = '<button>本批结束后停止</button>'
    q('footer button').onclick = () => {
      stopped = true
      q('footer button').disabled = true
      status('正在等待当前批次返回…')
    }
    try {
      const invoke = (op, cues, context) =>
        !el.open || stopped
          ? null
          : call(op, { revision, cues, context, targets, book: data.book?.id })
      if (outline) status('正在通读本章并梳理出场人物…')
      let context = await outlineChapter({ lines, plan: outline, context: initial, invoke })
      const page = {}
      let event
      for (const [i, size] of sizes.entries()) {
        if (!el.open || stopped) break
        let cues = lines.slice(results.length, results.length + size)
        status(
          (translating ? '正在翻译第 ' : '正在识别第 ') +
            (i + 1) +
            ' / ' +
            sizes.length +
            ' 批，已完成 ' +
            results.length +
            ' 句…',
        )
        let rows = translating
          ? await invoke('translate', cues, context)
          : await markBatch({
              lines,
              start: results.length,
              size,
              context,
              invoke,
              notify: status,
              page,
            })
        if (!rows) break
        if (!rows.length || rows.length > size) throw Error('台词编号、数量不匹配，该批次未应用。')
        if (!translating && rows.length < size) {
          sizes.splice(i + 1, 0, size - rows.length)
          cues = cues.slice(0, rows.length)
        }
        event = rows[0]?.event || event
        const batchMarks = rows[0]?.soundMarks
        if (!translating && context?.autoReview && !stopped) {
          rows =
            (await recheck({
              lines: cues,
              results: rows,
              context,
              run: (lines, ctx) => invoke('analyze', lines, ctx),
            })) || rows
        }
        if (!translating) context = carrySoundMarks(context, rows, marks, batchMarks)
        results.push(...rows)
        if (context)
          context = {
            ...context,
            history: excerpt([
              ...(context.history || []),
              ...cues.map((c, i) => ({ ...c, ...rows[i] })),
            ]),
          }
      }
      if (
        !stopped &&
        !translating &&
        el.open &&
        results.length === lines.length &&
        lines.length === cues.filter((c) => (c.analysisText ?? c.text)?.trim()).length
      )
        await completedScene?.(data, context?.summary || event)
    } catch (e) {
      failure = e.message
    } finally {
      q('section').inert = false
      if (el.open)
        review(results, failure || (stopped ? '已停止。请核对已完成的台词。' : ''), marks)
      await refresh().catch((e) => notify(e.message))
    }
  }

  first.oninput = last.oninput = plan
  q('.service-trial').onclick = () => {
    first.value = 1
    last.value = Math.min(10, cues.length)
    plan()
  }
  run.onclick = analyze
  el.showModal()
  plan()
}
