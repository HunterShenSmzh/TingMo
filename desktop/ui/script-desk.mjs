import { panel, textButton } from './dialog.mjs'
import { cueDirection, directionFields } from './cue-direction.mjs'
import {
  draftOf,
  speechLabel,
  manualDelivery,
  languages,
  editFields,
} from './translation-draft.mjs'

export { editFields }
export function pageRequest(book, query, filter, start) {
  return { book, query: query.trim(), filter, start: Math.max(0, start) }
}

export function proofreading({
  call,
  prefs,
  book,
  playback,
  update,
  guard,
  ask,
  flush,
  jump,
  getSpeech,
  jobs,
}) {
  async function open(target, after) {
    const current = book()
    if (!current || !(await flush())) return
    playback.stop()
    const id = current.book.id
    const p = panel(
      '全书校对',
      `<p class="muted proofName"></p>
      <div class="lineup"><input type="search" class="proofQuery" maxlength="256" aria-label="查找原文、朗读稿、角色或标错备注" placeholder="检索原文、朗读稿、角色或标错备注">
      <select class="proofFilter" aria-label="校对范围"><option value="all">全部台本</option><option value="flagged">随听标错</option><option value="pending">未核对</option><option value="missing">缺录音</option><option value="outdated">修订待重配</option><option value="recorded">已录音</option><option value="previous">有上一版</option><option value="revised">已改朗读稿</option></select></div>
      <div class="proofResults"></div>
      <div class="lineup"><button class="proofPrev" type="button">上一页</button><small class="muted proofPage" aria-live="polite"></small><button class="proofNext" type="button">下一页</button></div>
      <p class="muted">仅检索已建立台本的章节。打开台词可对比两版录音，重配成功后才会保存新稿。</p>`,
      '',
    )
    p.el.classList.add('proofing')
    p.get('.proofName').textContent = current.book.title
    const results = p.get('.proofResults')
    let generation = 0,
      timer
    const search = p.get('.proofQuery'),
      filter = p.get('.proofFilter')
    p.el.addEventListener('close', () => {
      clearTimeout(timer)
      generation++
    })
    const load = async (start = 0) => {
      const token = ++generation
      const response = await call('scriptPage', pageRequest(id, search.value, filter.value, start))
      if (token !== generation || !p.el.open) return
      if (!response.lines.length && start) return load(start - 60)
      const fragment = document.createDocumentFragment()
      for (const item of response.lines) {
        const row = document.createElement('article')
        const button = textButton(
          '',
          guard(() => edit(item, () => load(start))),
        )
        const detail = document.createElement('small')
        const role = document.createElement('b')
        role.textContent = item.role
        detail.append(
          '第 ' + item.chapter + ' 章 · 第 ' + item.id + ' 句　',
          role,
          '　' +
            (item.pending ? '待重配' : item.current ? '已录' : '待配') +
            (item.speech ? ' · ' + speechLabel(item) : '') +
            (item.checked ? ' · 已核对' : '') +
            (item.flagged ? ' · 标错' : ''),
        )
        if (item.flagged || item.pending) row.classList.add('proofWarning')
        button.className = 'proofLine'
        const text = document.createElement('span')
        text.textContent = item.speech || item.text || '（静音注释）'
        button.append(detail, text)
        row.append(
          button,
          textButton(
            '定位',
            guard(async () => {
              p.close()
              await jump(current.book, item)
            }),
          ),
        )
        row.lastElementChild.setAttribute(
          'aria-label',
          '定位到第 ' + item.chapter + ' 章第 ' + item.id + ' 句',
        )
        fragment.append(row)
      }
      results.replaceChildren(fragment)
      if (!response.lines.length) results.textContent = '没有符合条件的台词。'
      results.scrollTop = 0
      p.get('.proofPrev').disabled = !start
      p.get('.proofNext').disabled = !response.more
      p.get('.proofPrev').onclick = guard(() => load(start - 60))
      p.get('.proofNext').onclick = guard(() => load(start + 60))
      p.get('.proofPage').textContent =
        '第 ' + (1 + start / 60) + ' 页 · 本页 ' + response.lines.length + ' 句'
    }
    search.oninput = () => {
      clearTimeout(timer)
      generation++
      timer = setTimeout(
        guard(() => load()),
        240,
      )
    }
    filter.onchange = guard(() => load())
    search.focus()
    await load()
    if (target && typeof after === 'function')
      edit(target, async () => {
        await load()
        await after()
      })

    function edit(item, reload) {
      const scope = { book: id, chapter: item.chapter, id: item.id }
      const draft = panel(
        '第 ' + item.chapter + ' 章 · 第 ' + item.id + ' 句',
        `
        <p class="muted proofSource"></p><p class="proofNote"></p>
        <div class="lineup"><button type="button" class="playCurrent">听当前版</button><button type="button" class="playPrev">听上一版</button><button type="button" class="swapPrev">换回上一版</button></div>
        <audio controls hidden></audio>
        <label>说话人<input name="role" required maxlength="64"></label>
        <label>情绪<select name="mood"></select></label>
        <label>句后停顿（秒）<input name="pause" type="number" min="0" max="10" step="0.1" required></label>
        <label>朗读稿<textarea name="speech" maxlength="8500" rows="4" placeholder="留空使用原文"></textarea></label>
        <div class="lineup draftChoice">
          <small class="muted draftLabel"></small>
          <button type="button" class="draftAuto">采用译稿</button>
          <button type="button" class="draftManual">转为手写稿</button>
          <button type="button" class="draftSource">使用原文</button>
        </div>
        <details class="savedTranslation"><summary></summary><p class="muted"></p></details>
        ${directionFields}
        <label>标为已核对<input name="checked" type="checkbox"></label>
        <label>保存后移除标错<input name="unflag" type="checkbox"></label>
        <label>同时重配并保留上一版<input name="retake" type="checkbox"></label>
        <label>清除本句两版录音<input name="clearTake" type="checkbox"></label>
        <p class="muted proofRender"></p>`,
        '保存修订',
      )
      const get = draft.get
      draft.el.classList.add('proofEditor')
      const direction = cueDirection(draft, item)
      const field = (k) => get('[name=' + k + ']')
      const audio = get('audio')
      let url
      const stop = () => {
        audio.pause()
        if (url) URL.revokeObjectURL(url)
        url = null
      }
      draft.el.addEventListener('close', stop)
      const preview = async (op) => {
        stop()
        const result = await call(op, scope)
        if (!draft.el.open || !result) return
        url = URL.createObjectURL(new Blob([result.bytes], { type: 'audio/wav' }))
        audio.src = url
        audio.hidden = false
        await audio.play()
      }
      get('.playCurrent').disabled = !item.current
      get('.playPrev').disabled = get('.swapPrev').disabled = !item.previous
      get('.playCurrent').onclick = guard(() => preview('readCue'))
      get('.playPrev').onclick = guard(() => preview('previousCue'))
      get('.swapPrev').onclick = guard(async () => {
        if (
          !(await ask(
            '恢复上一版录音及保存时的台本？',
            '当前录音会成为上一版，未保存的本次修改将丢失。旧录音没有对应台本时，仅切换录音。',
            '恢复',
          ))
        )
          return
        draft.busy(true)
        try {
          const result = await call('restoreCue', {
            ...scope,
            expected: item.current,
            expectedScript: editFields(item),
          })
          update(scope, {
            ...result.script,
            pendingVersion: null,
            current: result.current,
            previous: result.previous,
            durationMs: result.durationMs,
          })
          draft.close()
          await reload()
        } finally {
          draft.busy(false)
        }
      })
      get('.proofSource').textContent = item.text
      get('.proofNote').textContent = item.flagged ? '标错 · ' + item.note : ''
      get('.proofNote').hidden = !item.flagged
      field('unflag').closest('label').hidden = !item.flagged
      for (const option of document.querySelectorAll('.emotion option'))
        field('mood').add(option.cloneNode(true))
      if (!Array.from(field('mood').options).some((o) => o.value === item.mood))
        field('mood').add(new Option(item.mood, item.mood))
      for (const k of ['role', 'speech', 'mood', 'pause']) field(k).value = item[k]
      const saved = draftOf(item)
      let use = saved?.use
      get('.savedTranslation').hidden = !saved
      if (saved) {
        get('.savedTranslation summary').textContent = '查看' + languages[saved.target] + '自动译稿'
        get('.savedTranslation p').textContent = saved.words
      }
      const selectDraft = (choice) => {
        use = choice
        if (choice !== 'manual') {
          field('speech').value = choice === 'auto' ? saved.words : ''
          field('lineLanguage').value = choice === 'auto' ? saved.target : saved.sourceLanguage
        }
        display()
      }
      get('.draftAuto').onclick = () => selectDraft('auto')
      get('.draftSource').onclick = () => selectDraft('source')
      get('.draftManual').onclick = () => selectDraft('manual')
      field('speech').oninput = () => {
        use = field('speech').value.trim() ? 'manual' : 'source'
        if (saved && use === 'source') field('lineLanguage').value = saved.sourceLanguage
      }
      field('checked').checked = item.checked
      field('clearTake').closest('label').hidden = !item.current
      field('clearTake').onchange = () => {
        field('retake').disabled = field('clearTake').checked
      }
      field('retake').onchange = () => {
        field('clearTake').disabled = field('retake').checked
      }
      const values = () => ({
        id: item.id,
        role: field('role').value.trim(),
        mood: field('mood').value,
        pause: field('pause').valueAsNumber,
        checked: field('checked').checked,
        speech: field('speech').value.trim(),
        delivery: manualDelivery(item, field('speech').value.trim(), direction.values(), use),
      })
      const source = { book: current.book, chapter: item.chapter, cues: [] }
      const display = () => {
        try {
          const next = { ...item, ...values() }
          get('.draftLabel').textContent = speechLabel(next)
          get('.draftAuto').hidden = !saved || use === 'auto'
          get('.draftSource').hidden = !saved || use === 'source'
          get('.draftManual').hidden = !saved || use !== 'auto'
          const s = getSpeech(next, source)
          direction.refresh(s.text || '')
          get('.proofRender').textContent = (s.voice || '静音') + ' · ' + (s.text || '无朗读内容')
        } catch (e) {
          get('.proofRender').textContent = e.message
        }
      }
      get('form').oninput = display
      display()
      draft.submit(async (v) => {
        stop()
        const next = values()
        if (!next.role) throw Error('请填写说话人。')
        const expectedScript = editFields(item)
        let changes = next
        if (v.retake) {
          const line = { ...item, ...next, current: null }
          const speech = getSpeech(line, source)
          if (!speech.voice && !speech.silent) throw Error('请先选声。')
          if (!(await jobs.authorize([line], source))) return false
          if (JSON.stringify(speech) !== JSON.stringify(getSpeech(line, source)))
            throw Error('服务或音色已变化，请重新确认。')
          const result = await call('retakeCue', {
            ...scope,
            speech,
            mp3: prefs.compressAudio,
            expected: item.current,
            expectedScript,
            draft: next,
          })
          changes = {
            ...next,
            pendingVersion: null,
            current: result.current,
            previous: result.previous,
            durationMs: result.durationMs,
          }
        } else {
          const clearTake = !!v.clearTake
          if (
            clearTake &&
            !(await ask('清除本句录音？', '当前和上一版都将移除，不能从本句恢复。', '清除'))
          )
            return false
          const delivery = next.delivery
          const before = item.delivery || { language: '' }
          const markPending =
            !!item.current &&
            !clearTake &&
            (item.pending ||
              ['role', 'mood', 'speech'].some((k) => item[k] !== next[k]) ||
              ['text', 'lineRate', 'language', 'readings', 'pauses'].some(
                (k) => JSON.stringify(before[k]) !== JSON.stringify(delivery[k]),
              ))
          await call('updateCue', {
            ...scope,
            ...next,
            expectedScript,
            expectedCurrent: item.current,
            clearTake,
            markPending,
          })
          if (markPending || clearTake)
            changes = {
              ...next,
              current: null,
              previous: clearTake ? null : item.previous,
              pendingVersion: markPending ? item.current : null,
              durationMs: null,
            }
        }
        update(scope, changes)
        if (v.unflag && item.flagged)
          update(scope, null, (await call('flagCue', { ...scope, enabled: false })).flags)
        await reload()
      })
    }
  }
  return { open }
}
