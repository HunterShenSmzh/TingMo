const languageNames = {
  auto: '自动',
  zh: '中文',
  en: '英语',
  ja: '日语',
  ko: '韩语',
  da: '丹麦语',
  yue: '粤语',
  'en-US': '美式英语',
  'da-DK': '丹麦语',
}
const describeInstance = (s) => [s.name, s.id, s.backend].filter(Boolean).join(' · ')
const readAddress = (url) => (/^[0-9.]+:\d+$/.test(url) ? 'http://' + url : url)

export function hubConfig({ input, q, models, call, revision, status, perform, openTools }) {
  const box = q('.service-hub')
  box.innerHTML = [
    '<div class="service-pair"><label>Hub 朗读模型<select name="hubModel"></select></label><label>实例编号或名称<input name="hubInstance" list="hub-ready" maxlength="128" placeholder="自动选首个就绪实例"></label></div>',
    '<datalist id="hub-ready"></datalist>',
    '<div class="service-pair"><button class="hub-refresh">刷新模型与实例</button><button class="hub-open-tools">音频工具</button></div>',
    '<small class="hub-hint"></small>',
    '<label>说话风格<input name="hubStyle" maxlength="400" placeholder="可选，用指令调整节奏和语气"></label>',
    '<details class="hub-parameters"><summary>合成参数</summary><small></small><label>模型参数 · JSON<textarea name="hubExtra" rows="3" maxlength="1200" spellcheck="false" placeholder="{}"></textarea></label></details>',
  ].join('')
  const select = input('hubModel')
  let catalog
  const current = () => models.find((m) => m.id === select.value)
  function choices() {
    const selected = select.value
    select.replaceChildren(
      ...models.map((model) => {
        const count = catalog?.instances.filter((s) => s.modelId === model.id).length
        const suffix = catalog
          ? count
            ? ' · ' + count + ' 就绪'
            : catalog.ids.includes(model.id)
              ? ' · 未就绪'
              : ' · 不在目录'
          : ''
        return new Option(model.title + suffix, model.id)
      }),
    )
    if (selected) select.value = selected
    instances()
  }
  function instances() {
    const ready = catalog?.instances.filter((s) => s.modelId === select.value) ?? []
    q('#hub-ready').replaceChildren(...ready.map((s) => new Option(describeInstance(s), s.id)))
  }
  function open(record = {}) {
    if (record.model) select.value = record.model
    const model = current()
    input('model').value = model.id
    input('voices').value = (record.voices || model.voices).join(', ')
    input('voices').readOnly = model.type === 'preset'
    q('.service-voice-label').textContent =
      model.type === 'preset'
        ? '模型内置音色'
        : model.type === 'prompt'
          ? '音色描述，多个用英文逗号或换行分隔'
          : '音色别名，多个用逗号或换行分隔'
    input('hubInstance').value = record.hubInstance || ''
    input('hubExtra').value = record.hubExtra || ''
    input('hubStyle').value = record.hubStyle || ''
    input('hubStyle').closest('label').hidden = model.id !== 'qwen3_tts_customvoice'
    q('.hub-parameters').hidden = !model.hint
    q('.hub-parameters small').textContent = model.hint
    q('.hub-hint').textContent =
      model.id +
      ' · ' +
      (model.acceptsReference
        ? (model.requiresReference ? '需要' : '可选') +
          '参考音，保存设置后在「独立制样」选择样音。' +
          (model.needsText ? '须提供逐字原文。' : '') +
          (model.id.startsWith('index_tts2') ? '也可为本配置绑定一条独立情绪参考音。' : '')
        : '使用模型内置选声，不接收参考音。')
    instances()
  }
  choices()
  select.onchange = () => open()
  input('url').addEventListener('input', () => {
    if (input('protocol').value !== 'hub') return
    catalog = null
    choices()
    input('hubInstance').value = ''
  })
  q('.hub-refresh').onclick = perform(async () => {
    status('正在获取模型目录和就绪实例…')
    catalog = await call('hubCatalog', { url: input('url').value.trim(), revision: revision() })
    choices()
    status(
      '目录共 ' +
        catalog.ids.length +
        ' 个模型，' +
        catalog.instances.length +
        ' 个就绪实例。点击实例编号可查看当前模型候选。',
    )
  })
  q('.hub-open-tools').onclick = () => openTools(input('url').value.trim())
  return {
    open,
    current,
    fields: () => ({
      hubInstance: input('hubInstance').value.trim(),
      hubStyle: input('hubStyle').value.trim(),
      hubExtra: input('hubExtra').value.trim(),
    }),
  }
}
async function wave(file) {
  if (!file) return
  if (!/\.wav$/i.test(file.name) || file.size < 44 || file.size > 32 * 1024 * 1024)
    throw new Error('请选择 32 MiB 以内的 WAV。')
  return new Uint8Array(await file.arrayBuffer())
}
function download(data, title, type) {
  const href = URL.createObjectURL(new Blob([data], { type }))
  const link = document.createElement('a')
  link.download = title
  link.href = href
  link.click()
  setTimeout(() => URL.revokeObjectURL(href), 60000)
}
const groupInfo = {
  识别: '把录音转为文字。选 Qwen3 ASR 可补充上下文。',
  对齐: '提供录音和逐字原文，计算时间戳。',
  分离: '分离人声与伴奏。完成后可按轨试听、导出。',
  换声: '使用获授权的参考音转换原音的音色。',
  音频生成: '用英文描述要生成的声音，时长默认 120 秒，可在高级参数调整。',
  'Vevo 2': '按所选路由提供原音、文本和参考音，可用路由取决于实例。',
}
export function hubTools({ dialog, state, call, ask, url }) {
  const { el, q, status, perform } = dialog('Hub 音频工具')
  el.classList.add('hub-tools')
  const field = (name) => q('[name=' + name + ']')
  const { revision, hubTools: models } = state
  q('section').innerHTML = [
    '<div class="hub-input">',
    '<div class="hub-groups" role="group" aria-label="任务类别"></div>',
    '<div class="service-pair"><label>工具<select name="tool"></select></label><label>语言<select name="lang"></select></label><label>处理方式<select name="route"></select></label></div>',
    '<small class="hub-info"></small>',
    '<div class="hub-destination"><label>Hub 地址<input maxlength="256" name="dest" placeholder="IP 和端口，或完整 HTTPS 地址" spellcheck="false"></label><button class="hub-discover">查找实例</button></div>',
    '<label>就绪实例<select name="instance"></select></label>',
    ...['原音', '参考音'].map(
      (title, i) =>
        '<div class="hub-file"><label>' +
        title +
        ' WAV<input type="file" name="' +
        (i ? 'reference' : 'source') +
        '" accept=".wav,audio/wav"></label><button disabled>移除</button><audio hidden controls aria-label="试听' +
        title +
        '"></audio></div>',
    ),
    '<small class="hub-files-hint">每份 WAV 最多 32 MiB，上传完整原文件，保留采样率、声道和文件内的元数据。</small>',
    '<label><span class="hub-text"></span><textarea name="text" rows="3" maxlength="65536"></textarea></label>',
    '<details class="hub-parameters"><summary>高级参数</summary><small></small><label>参数 · JSON<textarea name="extra" maxlength="1200" spellcheck="false" rows="2" placeholder="{}"></textarea></label></details>',
    '</div>',
    '<div class="service-meter hub-pending" hidden><b></b><span>停止等待不会取消服务器任务。可在一小时内于此窗口继续取回结果。</span></div>',
    '<div class="hub-output" hidden>',
    '<label>转写结果<textarea name="transcript" rows="5" readonly></textarea></label>',
    '<div class="service-pair"><button class="hub-copy">复制文本</button><button class="hub-txt">保存 TXT</button></div>',
    '<label>输出音轨<select name="track"></select></label>',
    '<audio class="hub-player" controls hidden aria-label="试听处理结果"></audio>',
    '<div class="service-pair"><button class="hub-listen">载入并试听</button><button class="hub-wav">保存 WAV</button></div>',
    '<details class="hub-meta"><summary>结果详情</summary><textarea name="meta" aria-label="结果 JSON" rows="7" readonly></textarea><button class="hub-json">保存 JSON</button></details>',
    '</div>',
  ].join('')
  q('footer').innerHTML =
    '<button class="hub-back">返回工具</button><button class="hub-pause">停止等待</button><button class="service-primary">确认任务</button>'
  const primary = q('.service-primary'),
    back = q('.hub-back'),
    pause = q('.hub-pause')
  let group = '识别',
    instances = [],
    ticket,
    timer,
    run = 0,
    busy = false,
    done = false,
    track
  const model = () => models.find((m) => m.id === field('tool').value)
  const media = q('.hub-player')
  const dest = field('dest')
  dest.value = readAddress(url || '')
  function release(audio) {
    audio.pause()
    if (audio.src) URL.revokeObjectURL(audio.src)
    audio.removeAttribute('src')
    audio.hidden = true
  }
  const recordings = Array.from(el.querySelectorAll('.hub-file'))
  const clearFiles = () =>
    recordings.forEach((row) => {
      row.querySelector('input').value = ''
      row.querySelector('button').disabled = true
      release(row.querySelector('audio'))
    })
  for (const row of recordings) {
    const picker = row.querySelector('input'),
      player = row.querySelector('audio'),
      remove = row.querySelector('button')
    picker.onchange = () => {
      release(player)
      const file = picker.files[0]
      remove.disabled = !file
      if (!file) return
      if (!/\.wav$/i.test(file.name) || file.size < 44 || file.size > 32 * 1024 * 1024) {
        picker.value = ''
        remove.disabled = true
        status('请选择 32 MiB 以内的 WAV。', true)
        return
      }
      player.src = URL.createObjectURL(file)
      player.hidden = false
    }
    remove.onclick = () => {
      picker.value = ''
      picker.onchange()
    }
  }
  el.addEventListener(
    'play',
    (e) =>
      el.querySelectorAll('audio').forEach((a) => {
        if (a !== e.target) a.pause()
      }),
    true,
  )
  function update() {
    q('.hub-input').hidden = !!ticket
    q('.hub-output').hidden = !done
    q('.hub-pending').hidden = !ticket || done
    primary.textContent = ticket ? '继续取回结果' : '确认任务'
    primary.disabled = !ticket && !field('instance').value
    primary.hidden = done || busy
    pause.hidden = !busy
    back.hidden = !ticket || busy
    back.textContent = done ? '返回工具' : '放弃取回'
  }
  function ready() {
    const list = instances.filter((s) => s.modelId === model().id)
    field('instance').replaceChildren(...list.map((s) => new Option(describeInstance(s), s.id)))
    if (!list.length)
      field('instance').add(
        new Option(instances.length ? '此模型暂无就绪实例' : '请先查找实例', ''),
      )
    field('instance').disabled = !list.length
    update()
  }
  function choose() {
    clearFiles()
    const m = model()
    q('.hub-info').textContent = groupInfo[group]
    field('lang').replaceChildren(...m.languages.map((v) => new Option(languageNames[v] || v, v)))
    field('lang').closest('label').hidden = !m.languages.length
    field('route').replaceChildren(
      ...Object.entries(m.routes || {}).map(([id, title]) => new Option(title, id)),
    )
    field('route').closest('label').hidden = !m.routes
    recordings[0].hidden = group === '音频生成'
    recordings[1].hidden = !['换声', 'Vevo 2'].includes(group)
    q('.hub-files-hint').hidden = group === '音频生成'
    field('text').value = ''
    const text =
      m.id === 'qwen3_asr'
        ? '识别上下文（可选）'
        : { 对齐: '逐字原文', 音频生成: '英文声音描述', 'Vevo 2': '任务文本（按所选路由填写）' }[
            group
          ]
    field('text').closest('label').hidden = !text
    q('.hub-text').textContent = text || ''
    q('.hub-parameters').hidden = !m.hint
    q('.hub-parameters small').textContent = m.hint
    field('extra').value = ''
    status('')
    ready()
  }
  for (const name of Object.keys(groupInfo)) {
    const button = document.createElement('button')
    button.textContent = name
    button.setAttribute('aria-pressed', String(name === group))
    button.onclick = () => {
      if (group === name && model()) return
      group = name
      for (const b of q('.hub-groups').children)
        b.setAttribute('aria-pressed', String(b === button))
      field('tool').replaceChildren(
        ...models.filter((m) => m.group === group).map((m) => new Option(m.title, m.id)),
      )
      choose()
    }
    q('.hub-groups').append(button)
  }
  q('.hub-groups button').click()
  field('tool').onchange = choose
  dest.oninput = () => {
    instances = []
    ready()
  }
  q('.hub-discover').onclick = perform(async () => {
    dest.oninput()
    status('正在查找就绪实例…')
    const { url } = await call('hubEndpoint', { revision, url: dest.value })
    dest.value = url
    instances = await call('hubInstances', { revision, url })
    ready()
    status(
      '共 ' +
        instances.length +
        ' 个就绪实例。' +
        (url.startsWith('http:') ? '当前使用明文 HTTP。' : ''),
    )
  })
  function resetTrack() {
    release(media)
    track = null
  }
  field('track').onchange = resetTrack
  function show(result) {
    done = true
    busy = false
    field('transcript').value = result.text
    field('transcript').closest('label').hidden = q('.hub-copy').parentElement.hidden = !result.text
    field('track').replaceChildren(
      ...result.tracks.map((label, id) => new Option(label, String(id))),
    )
    field('track').closest('label').hidden = q('.hub-wav').parentElement.hidden =
      !result.tracks.length
    field('meta').value = result.json
    q('.hub-meta').open = !result.tracks.length && !result.text
    update()
    status('已取回结果。请在关闭前保存需要的文件。')
  }
  async function receive(id) {
    try {
      const result = await call('hubPoll', { revision, ticket })
      if (id !== run || !el.open) return
      if (result.status === 'DONE') return show(result)
      if (['CANCELLED', 'FAILED'].includes(result.status)) {
        reset()
        return status(
          result.status === 'FAILED' ? 'Hub 任务失败，请核对实例和参数。' : '任务已被服务器取消。',
          true,
        )
      }
      status(result.status === 'QUEUED' ? '服务器排队中…' : '正在处理…')
      timer = setTimeout(() => receive(id), 1800)
    } catch (error) {
      if (id !== run || !el.open) return
      busy = false
      update()
      status(error.message, true)
    }
  }
  function reset() {
    ++run
    clearTimeout(timer)
    if (ticket) call('hubDrop', { ticket }).catch(() => {})
    ticket = null
    done = busy = false
    resetTrack()
    field('meta').value = field('transcript').value = ''
    status('')
    update()
  }
  pause.onclick = () => {
    ++run
    clearTimeout(timer)
    busy = false
    status('已停止等待，服务器可能仍在处理。')
    update()
  }
  back.onclick = perform(async () => {
    if (
      done ||
      (await ask(
        '放弃取回？',
        '已提交的任务仍可能在服务器上运行。关闭后可在服务器查看任务。',
        '放弃取回',
      ))
    )
      reset()
  })
  primary.onclick = perform(async () => {
    if (!ticket) {
      const { url } = await call('hubEndpoint', { url: dest.value, revision })
      const instance = field('instance').value
      if (!instance) throw new Error('请先查找并选择实例。')
      const m = model(),
        source = field('source').files[0],
        reference = field('reference').files[0],
        text = field('text').value.trim()
      const route = field('route').value
      if (
        !source &&
        group !== '音频生成' &&
        (!route ||
          /_s?vc$/.test(route) ||
          (/to_singing|style_conversion/.test(route) && route !== 'text_to_singing') ||
          !text)
      )
        throw new Error('请选择原音 WAV。')
      if (!reference && !recordings[1].hidden) throw new Error('请选择参考音 WAV。')
      if (
        !text &&
        (['对齐', '音频生成'].includes(group) ||
          ['zero_shot_tts', 'text_to_singing'].includes(route))
      )
        throw new Error('请填写任务文本。')
      const kinds = [
        source && '原音 WAV',
        reference && '参考音 WAV',
        text && '文本',
        '参数',
      ].filter(Boolean)
      el.querySelectorAll('audio').forEach((a) => a.pause())
      if (
        !(await ask(
          '发送到 ' + new URL(url).host + '？',
          m.title +
            ' · ' +
            instance +
            '。将发送' +
            kinds.join('、') +
            '。请确认你有权使用这些素材。服务器可能保留副本或收费，独立工具不计入书籍账单和每日限额。' +
            (url.startsWith('http:') ? '当前使用明文 HTTP。' : ''),
          '确认发送',
        ))
      )
        return
      status('正在核对实例并提交任务，请勿重复发送…')
      const task = await call('hubSubmit', {
        revision,
        url,
        instance,
        model: m.id,
        route,
        language: field('lang').value,
        extra: field('extra').value,
        text,
        source: await wave(source),
        reference: await wave(reference),
        confirmed: true,
      })
      ticket = task.ticket
      q('.hub-pending b').textContent = m.title + ' · ' + task.id
    }
    busy = true
    update()
    receive(++run)
  })
  async function loadTrack() {
    track ??= await call('hubTrack', { revision, ticket, index: field('track').selectedIndex })
    return track
  }
  q('.hub-listen').onclick = perform(async () => {
    const bytes = await loadTrack()
    if (!media.src) media.src = URL.createObjectURL(new Blob([bytes], { type: 'audio/wav' }))
    media.hidden = false
    await media.play()
  })
  q('.hub-wav').onclick = perform(async () =>
    download(
      await loadTrack(),
      model().id + '-' + (field('track').selectedIndex + 1) + '.wav',
      'audio/wav',
    ),
  )
  q('.hub-txt').onclick = () =>
    download(field('transcript').value, model().id + '.txt', 'text/plain')
  q('.hub-json').onclick = () =>
    download(field('meta').value, model().id + '.json', 'application/json')
  q('.hub-copy').onclick = perform(async () => {
    await navigator.clipboard.writeText(field('transcript').value)
    status('已复制文本。')
  })
  const close = async () => {
    if (el.hasAttribute('aria-busy')) return
    if (
      !ticket ||
      done ||
      (await ask('退出工具？', '本机将停止等待，服务器可能继续执行任务。', '退出'))
    )
      el.close()
  }
  q('header button').onclick = close
  el.addEventListener('cancel', (e) => {
    e.preventDefault()
    close()
  })
  el.addEventListener(
    'close',
    () => {
      reset()
      clearFiles()
    },
    { once: true },
  )
  el.showModal()
}
