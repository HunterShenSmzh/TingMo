import { readRecording } from './services-reference.mjs'

export function sampleShelf({ dialog, call, state, ask, paint, ticket }) {
  const { el, q, status, perform } = dialog(ticket ? '把这段样音存到本机' : '本机样音架')
  el.classList.add('service-shelf')
  q('section').innerHTML = [
    '<small>本书库内跨书复用。录音和逐字稿在本机加密保存，名称留在本机列表。请仅使用有权保存、克隆和跨服务使用的声音。</small>',
    '<div class="service-brief shelf-picker">',
    '<label>已存样音<select name="selection"></select></label>',
    '<div class="service-pair"><button class="shelf-preview">载入并试听</button><button class="shelf-delete">从样音架移除</button></div>',
    '<div class="service-pair"><label>名称<input maxlength="40" name="rename" autocomplete="off"></label><button class="shelf-rename">更名</button></div>',
    '<audio controls aria-label="试听本机样音" hidden></audio><small class="shelf-words"></small>',
    '</div>',
    '<details class="sample-hub shelf-add"><summary>导入本机录音</summary>',
    '<small>支持 2 至 20 秒的 WAV、MP3、FLAC 和 M4A，最多 32 MiB。仅保留本机转换的单声道录音。</small>',
    '<input type="file" name="file" accept=".wav,.mp3,.flac,.m4a" hidden>',
    '<button class="shelf-choose">选择录音</button><audio controls aria-label="试听待导入录音" hidden></audio>',
    '<label>准确逐字稿<textarea maxlength="400" name="transcript" rows="2" placeholder="Fish 即时克隆和部分模型需要逐字稿"></textarea></label>',
    '</details>',
    '<label class="shelf-name">样音名称<input maxlength="40" name="name" autocomplete="off" placeholder="例如，温暖平缓的旁白"></label>',
    '<button class="shelf-import">确认并存入样音架</button>',
  ].join('')
  q('footer').innerHTML =
    '<button class="shelf-cancel">关闭</button><button class="service-primary">用作候选样音</button>'
  const add = q('.shelf-add'),
    input = q('[name=file]'),
    list = q('[name=selection]'),
    rename = q('[name=rename]'),
    use = q('.service-primary')
  const current = q('.shelf-picker audio'),
    incoming = q('.shelf-add audio')
  let bytes, result
  function reset(el) {
    el.pause()
    if (el.src) URL.revokeObjectURL(el.src)
    el.removeAttribute('src')
    el.hidden = true
  }
  function listen(el, data) {
    reset(el)
    current.pause()
    incoming.pause()
    el.src = URL.createObjectURL(new Blob([data], { type: 'audio/wav' }))
    el.hidden = false
  }
  current.onplay = () => incoming.pause()
  incoming.onplay = () => current.pause()
  const close = () => {
    if (!el.hasAttribute('aria-busy')) el.close()
  }
  q('header button').onclick = q('.shelf-cancel').onclick = close
  el.addEventListener('cancel', (event) => {
    if (el.hasAttribute('aria-busy')) event.preventDefault()
  })
  const selected = () => state.sampleShelf.find((v) => v.id === list.value)
  const params = () => ({ id: list.value, name: selected()?.name, revision: state.revision })
  const refreshInput = () => {
    const show = !!ticket || add.open
    q('.shelf-name').hidden = q('.shelf-import').hidden = !show
    q('.shelf-import').disabled = !state.secure || (!ticket && !bytes)
  }
  const refreshList = (name) => {
    reset(current)
    const items = state.sampleShelf || []
    list.replaceChildren(
      ...items.map(
        (v) =>
          new Option(
            v.name +
              ' · ' +
              (v.duration / 1000).toFixed(1) +
              ' 秒' +
              (v.transcript ? ' · 有逐字稿' : ''),
            v.id,
          ),
      ),
    )
    if (name) list.value = items.find((v) => v.name === name)?.id || items[0]?.id || ''
    q('.shelf-picker').hidden = !!ticket || !items.length
    add.hidden = use.hidden = !!ticket
    use.disabled = !items.length
    if (!items.length && !ticket) add.open = true
    list.onchange()
    refreshInput()
    status(
      ticket
        ? '将在本机保存候选录音和对应样句。'
        : items.length + ' / 150 · 复用本机录音不产生制样费，绑定或注册会单独确认。',
    )
  }
  list.onchange = () => {
    reset(current)
    rename.value = selected()?.name || ''
    q('.shelf-words').textContent = ''
  }
  add.ontoggle = refreshInput
  q('.shelf-choose').onclick = () => input.click()
  input.onchange = perform(async () => {
    const file = input.files[0]
    input.value = ''
    if (!file) return
    bytes = null
    reset(incoming)
    q('[name=transcript]').value = ''
    refreshInput()
    if (!/\.(wav|mp3|m4a|flac)$/i.test(file.name) || file.size > 32 * 1024 * 1024)
      throw new Error('请选择 32 MiB 以内的 WAV、MP3、FLAC 或 M4A。')
    const data = new Uint8Array(await readRecording(file, new OfflineAudioContext(1, 1, 24000)))
    const length = (data.byteLength - 44) / 48000
    if (length < 2 || length > 20) throw new Error('请先将录音编辑至 2 至 20 秒。')
    bytes = data
    listen(incoming, bytes)
    refreshInput()
    status('已载入 ' + length.toFixed(1) + ' 秒录音，请试听后填写名称和对应原文。')
  })
  const update = async (op, p) => {
    state = await call(op, { ...p, revision: state.revision, confirmed: true })
    paint(state)
  }
  q('.shelf-import').onclick = perform(async () => {
    const name = q('[name=name]').value.trim()
    if (!name) throw new Error('请先填写样音名称。')
    if (
      !(await ask(
        '保存「' + name + '」？',
        '请确认有权保存、克隆和跨服务复用这份录音。录音与逐字稿将在本机加密保存，本次不会上传。',
        '确认有权并保存',
      ))
    )
      return
    if (ticket) {
      await update('sampleShelfSave', { ticket, name })
      el.close()
      return
    }
    await update('sampleShelfImport', { bytes, text: q('[name=transcript]').value, name })
    reset(incoming)
    bytes = null
    q('[name=name]').value = q('[name=transcript]').value = ''
    add.open = false
    refreshList(name)
    status('已存入本机样音架。选择「用作候选样音」后可绑定到不同服务。')
  })
  q('.shelf-preview').onclick = perform(async () => {
    const sample = await call('sampleShelfRead', params())
    listen(current, sample.bytes)
    q('.shelf-words').textContent = sample.text || '没有逐字稿'
  })
  q('.shelf-rename').onclick = perform(async () => {
    const newName = rename.value.trim()
    if (!newName) throw new Error('请填写名称。')
    await update('sampleShelfRename', { ...params(), newName })
    refreshList(newName)
    status('已更新名称。已有的服务绑定保持不变。')
  })
  q('.shelf-delete').onclick = perform(async () => {
    const p = params()
    if (
      !(await ask(
        '从样音架移除「' + p.name + '」？',
        '将删除这一条本机加密录音和逐字稿。已绑定的副本、已制作的音频及云端音色保持不变。',
        '确认移除',
      ))
    )
      return
    await update('sampleShelfDelete', p)
    refreshList()
  })
  use.onclick = perform(async () => {
    result = await call('sampleShelfPick', params())
    el.close()
  })
  return new Promise((resolve) => {
    el.addEventListener(
      'close',
      () => {
        reset(incoming)
        reset(current)
        bytes = null
        resolve({ state, result })
      },
      { once: true },
    )
    refreshList()
    el.showModal()
  })
}
