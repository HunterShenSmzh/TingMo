import { panel, textButton } from './dialog.mjs'

export function listeningJournal(saveListening) {
  let last
  function store(position, history) {
    // A close immediately after pausing should not consume a second history slot.
    if (
      history &&
      last &&
      ['book', 'chapter', 'id', 'version', 'ms'].every((key) => position[key] === last[key])
    )
      history = false
    if (history) last = position
    saveListening({ ...position, history })
  }
  function remember(active, history = false) {
    if (!active?.position || !active.started) return
    const ms = Math.round(active.media.currentTime * 1000)
    // A pause during loading defers the initial play() until the user resumes.
    // Keep the jump on the audio object, independent of which play() succeeds.
    store({ ...active.position, ms }, history || active.needsHistory === true)
    active.needsHistory = false
    active.saved = Date.now()
  }
  function forget(book) {
    if (last?.book === book) last = undefined
  }
  return { store, remember, forget }
}

export function playerLog({ call, book, jumpPoint, onFlags, onHistoryChanged, ask, guard, flush }) {
  async function history() {
    const data = book()
    if (!data || !(await flush()) || data !== book()) return
    const id = data.book.id
    const view = panel(
      '收听记录',
      `
      <div class="pointTabs"><button type="button" class="pointHistory">播放历史</button><button type="button" class="pointFlags">随听标错</button></div>
      <p class="muted pointHint"></p>
      <div class="pointList"></div>
      <button class="pointClear" type="button" hidden>清空本书播放历史</button>`,
      '',
    )
    view.el.classList.add('listeningLog')
    const get = view.get
    let revision = 0
    const update = (flags) =>
      guard(async () => {
        const ticket = ++revision
        get('.pointHistory').setAttribute('aria-pressed', !flags)
        get('.pointFlags').setAttribute('aria-pressed', flags)
        const root = get('.pointList')
        root.textContent = '正在读取…'
        const clear = get('.pointClear')
        clear.hidden = true
        const { points } = await call('usageStats', { action: 'listeningPoints', book: id, flags })
        if (!view.el.open || ticket !== revision) return
        root.replaceChildren()
        get('.pointHint').textContent = flags
          ? '点击台词打开修订，核对后可移除标记。'
          : '保留最近 30 个收听位置。点击继续收听，录音版本有变时从句首开始。'
        if (!points.length)
          root.textContent = flags ? '本书还没有标错的台词。' : '本书还没有播放历史。'
        const remove = async (point, all = false) => {
          if (flags) {
            const result = await call('flagCue', {
              book: id,
              chapter: point.chapter,
              id: point.id,
              enabled: false,
            })
            if (book()?.book.id === id) {
              book().flags = result.flags
              onFlags?.()
            }
          } else {
            if (
              !(await ask(
                all ? '清空本书播放历史？' : '移除这条播放记录？',
                '保留书籍、录音及当前收听进度。',
                all ? '清空历史' : '移除',
              ))
            )
              return
            await call('usageStats', { action: 'removePoint', book: id, seq: point.seq, all })
            onHistoryChanged(id)
          }
          await update(flags)()
        }
        clear.hidden = flags || !points.length
        clear.onclick = guard(() => remove(points[0], true))
        for (const point of points) {
          const line = document.createElement('div')
          const jump = textButton(
            '',
            guard(async () => {
              if (book()?.book.id !== id) throw new Error('书籍已切换，请重新打开记录。')
              view.close()
              await jumpPoint(point, flags)
            }),
          )
          const label = document.createElement('small')
          const labelText = flags ? point.note : (point.ms / 1000).toFixed(1) + ' 秒'
          label.textContent = [
            data.chapters[point.chapter - 1]?.title,
            '第 ' + point.id + ' 句',
            labelText,
          ]
            .filter(Boolean)
            .join(' · ')
          const body = document.createElement('span')
          body.textContent = point.text
          jump.append(label, body)
          jump.title = new Date(point.updated).toLocaleString()
          const button = textButton(
            flags ? '✓' : '×',
            guard(() => remove(point)),
          )
          button.title = flags ? '移除标错' : '移除记录'
          button.setAttribute('aria-label', button.title)
          line.append(jump, button)
          root.append(line)
        }
      })
    get('.pointHistory').onclick = update(false)
    get('.pointFlags').onclick = update(true)
    await update(false)()
  }
  async function jump() {
    const data = book()
    if (!data) return
    const view = panel(
      '跳转收听',
      `
      <label>章节<input name="chapter" type="number" min="1" required/></label>
      <label>句子序号<input name="line" type="number" min="1" required/></label>
      <label>句内秒数<input name="seconds" type="number" min="0" max="86400" step="0.001" value="0" required/></label>
      <p class="jumpHint muted"></p>
      <p class="jumpLine"></p>`,
      '跳转并播放',
    )
    view.el.classList.add('listeningJump')
    const chapter = view.get('[name=chapter]'),
      line = view.get('[name=line]'),
      seconds = view.get('[name=seconds]')
    chapter.max = data.chapters.length
    chapter.value = data.chapter
    line.value = 1
    let section = data,
      version = 0
    function show() {
      line.max = section.cues.length
      view.get('.jumpHint').textContent =
        data.chapters[section.chapter - 1].title + ' · 共 ' + section.cues.length + ' 句'
      view.get('.jumpLine').textContent = section.cues[line.valueAsNumber - 1]?.text || ''
    }
    async function lookup() {
      const number = chapter.valueAsNumber
      const ticket = ++version
      if (!chapter.validity.valid) return
      const found =
        number === data.chapter
          ? data
          : await call('open', {
              book: data.book.id,
              chapter: number,
              mode: 'peek',
              readOnly: true,
              compact: true,
            })
      if (ticket !== version || !view.el.open) return
      section = found
      show()
    }
    chapter.oninput = () => {
      line.value = 1
      line.removeAttribute('max')
      view.get('.jumpLine').textContent = ''
      view.get('.jumpHint').textContent = '共 ' + data.chapters.length + ' 章'
      version++
    }
    chapter.onchange = guard(lookup)
    line.oninput = () => {
      if (section.chapter === chapter.valueAsNumber) show()
    }
    show()
    view.submit(async () => {
      if (section.chapter !== chapter.valueAsNumber) await lookup()
      if (book()?.book.id !== data.book.id || section.chapter !== chapter.valueAsNumber)
        throw new Error('书籍或章节已变化，请重新选择。')
      const cue = section.cues[line.valueAsNumber - 1]
      if (!cue) throw new Error('请填写有效的句子序号。')
      const ms = Math.round(seconds.valueAsNumber * 1000)
      if (cue.durationMs && ms >= cue.durationMs)
        throw new Error(
          '本句时长约 ' + (cue.durationMs / 1000).toFixed(2) + ' 秒，请调小句内秒数。',
        )
      view.close()
      await guard(() =>
        jumpPoint(
          {
            book: data.book.id,
            chapter: section.chapter,
            id: cue.id,
            ms,
            offset: cue.start,
            version: cue.current,
          },
          false,
        ),
      )()
    })
  }
  return { history, jump }
}
