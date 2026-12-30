import { readRecording } from './services-reference.mjs'
import { sampleShelf } from './services-shelf.mjs'
import { helperSources, sampleHelper } from './services-sample-tools.mjs'

const languages = {
  Chinese: '中文',
  English: '英语',
  Japanese: '日语',
  Korean: '韩语',
  French: '法语',
  German: '德语',
  Spanish: '西班牙语',
  Russian: '俄语',
}
export function sourcesFor(routes) {
  return routes.filter(
    (r) =>
      !r.requiresReference &&
      r.voices.some((v) => !r.references.includes(v)) &&
      (r.protocol !== 'custom' || (r.price === 0 && r.metering !== 'NONE')) &&
      (r.protocol !== 'fish' || (r.price === 0 && r.model.endsWith('-free'))),
  )
}
const localVoices = (call, state) =>
  call('sampleLocal', { revision: state.revision }).catch(() => null)
export async function chooseBackup(dialog, { state, role, reason, call }) {
  const local = await localVoices(call, state)
  const sources = sourcesFor([...state.routes, ...(state.sampleDesigns || [])]).filter((r) => r.id)
  if (local) sources.push(local)
  if (!sources.length) throw new Error(reason)
  const { el, q, status } = dialog('选择备用制样来源 · ' + role)
  q('section').innerHTML = [
    '<div class="service-meter"><b>首选服务未返回可用样音</b><span></span></div>',
    '<label>备用来源<select name="alternate"></select></label><label>可用音色<select name="alternateVoice"></select></label>',
    '<small>已提交的制样可能产生费用。本次仅为当前角色选择一次备用服务，下一步核对费用和目标。</small>',
  ].join('')
  q('.service-meter span').textContent = reason
  const route = q('[name=alternate]'),
    voice = q('[name=alternateVoice]')
  route.replaceChildren(
    ...sources.map((r) => new Option([r.label, r.model, r.host].join(' · '), r.id)),
  )
  const selected = () => sources.find((r) => r.id === route.value)
  route.onchange = () => {
    const r = selected()
    voice.replaceChildren(
      ...r.voices.filter((v) => !r.references.includes(v)).map((v) => new Option(v.slice(5), v)),
    )
  }
  route.onchange()
  status('只发送中性样句和所选服务的合成参数。此步骤不会发出请求。')
  q('footer').innerHTML =
    '<button class="sample-cancel">暂停制作</button><button class="service-primary">核对制样费用</button>'
  return new Promise((resolve) => {
    let result
    q('.sample-cancel').onclick = () => el.close()
    q('.service-primary').onclick = () => {
      result = { profileId: route.value, voice: voice.value, routeScope: selected().scope }
      el.close()
    }
    el.addEventListener('close', () => resolve(result), { once: true })
    el.showModal()
  })
}

// A failed primary can already have incurred a charge. A saved preference is
// never permission to contact another service. Re-quote before each attempt.
export async function makeSample(
  { call, ask, yuan, status },
  primary,
  fallback,
  replacing = false,
) {
  const run = async (p, backup) => {
    const plan = await call('samplePlan', p)
    const allowed = await ask(
      plan.local
        ? backup
          ? '改用 Windows 系统音色？'
          : '用 Windows 系统音色制样？'
        : backup
          ? '改用备用制样服务？'
          : '向 ' + plan.host + ' 发送中性样句？',
      plan.local
        ? (backup ? '首选服务未返回可用样音，可能已计费。' : '') +
            '使用本机的「' +
            plan.voice.slice(5) +
            '」朗读中性样句，不上传内容，不产生在线费用。请确认此音色支持所选语言，并且你有权使用它。' +
            (replacing ? '将替换当前候选。' : '')
        : (backup
            ? '首选服务未返回可用样音，可能已计费。备用服务 ' +
              plan.host +
              ' 将收到同一条中性样句。'
            : '') +
            '使用 ' +
            plan.model +
            ' 的「' +
            plan.voice.slice(5) +
            '」，本次预估 ' +
            yuan(plan.cost) +
            '，实际以服务商账单为准。' +
            (plan.sampleDesign ? '按声音设计费率计费，仅生成样音，不注册音色。' : '') +
            (plan.plain ? '当前使用明文 HTTP。' : '') +
            (replacing ? '将替换当前候选。' : ''),
      backup ? '另行确认并制样' : '确认制样',
    )
    if (!allowed) return null
    status(backup ? '正在用备用服务制样…' : '正在制样…')
    return call('sampleMake', { ...p, confirmed: true, fallbackConfirmed: backup })
  }
  try {
    return await run(primary, false)
  } catch (error) {
    if (!fallback || /已记录 Hub 任务|继续取回/.test(error.message)) throw error
    const { voice, profileId, routeScope } = primary
    status(error.message, true)
    const result = await run({ ...fallback, fallbackOf: { voice, profileId, routeScope } }, true)
    if (!result) status(error.message + ' 已取消备用制样。', true)
    return result
  }
}

export async function sampleDialog({
  dialog,
  call,
  state,
  ask,
  yuan,
  paint,
  refresh,
  openSampleStudio,
  preset,
}) {
  const local = await localVoices(call, state)
  const { el, q, status, perform } = dialog('独立制样')
  el.classList.add('service-samples')
  q('section').innerHTML = [
    '<div class="sample-heading"><h3>样音来源</h3><button class="sample-helper-open">新增制样配置</button><button class="sample-shelf-open"></button></div>',
    '<small>可从样音架复用本机录音，或用固定样句生成新声音。制样时不会发送书稿和角色资料。</small>',
    '<div class="service-pair"><label>制样服务<select name="source"></select></label><label>来源音色<select name="sourceVoice"></select></label></div>',
    '<details class="sample-options"><summary>自动选声与备用来源</summary>',
    '<div class="service-pair"><label>备用制样服务<select name="fallback"></select></label><label>备用音色<select name="fallbackVoice"></select></label></div>',
    '<label class="service-toggle"><input name="suggest" type="checkbox">角色自动选声缺少样音时，建议使用这些来源</label><small class="sample-choice"></small>',
    '<label class="service-toggle" hidden><input name="discover" type="checkbox">逐人查询首选来源，按语言匹配就绪模型或 Fish 公共音色</label>',
    '<small class="sample-discovery" hidden></small>',
    '<label class="service-toggle" hidden><input name="batch" type="checkbox">在制作时分组核对零单价样音，每组最多 8 位角色</label>',
    '<label hidden>MOSS 私有音色每次注册（元）<input type="number" step="any" min="0" max="1000000" name="registration" placeholder="按账号实际价格填写，免费填 0"></label>',
    '<div class="service-pair"><button class="sample-remember">记住来源</button><button class="sample-forget">清除偏好</button></div></details>',
    '<div class="service-pair"><label>样音语言<select name="language"></select></label><label>用途<select name="purpose"><option value="narrator">旁白</option><option value="dialogue">对白</option></select></label></div>',
    '<div class="service-meter"><b></b><span></span></div>',
    '<button class="sample-generate">确认费用并制样</button>',
    '<small>仅列出无需参考音的服务。Fish 限免费模型，自定义制样接口的单价须为 0。有效样音为 2 至 20 秒，候选在本机保留 10 分钟。</small>',
    '<audio class="sample-player" controls aria-label="试听新样音" hidden></audio>',
    '<small class="sample-words" hidden></small><button class="sample-shelf-save" hidden>把这段样音存入本机样音架</button>',
    '<div class="sample-studio service-brief" hidden><small>仅载入本地候选。请核对来源音色的使用授权。上传、计费与私有音色创建将在下一步单独确认。</small><button></button></div>',
    '<h3>用于朗读</h3>',
    '<small class="sample-help"></small>',
    '<div class="sample-targets"><div class="service-pair"><label>目标服务<select name="target"></select></label><label>目标音色<select name="targetVoice"></select></label></div>',
    '<label class="service-clear" hidden><input type="checkbox" name="emotion">用作整个 Index 配置的情绪参考音</label>',
    '<small class="sample-binding"></small>',
    '<div class="sample-narrator" hidden><div><b>跨书旁白</b><small></small></div><button></button></div>',
    '<details class="sample-hub"><summary>改用本机录音或 Hub 音色库</summary>',
    '<small>请只选择有权使用的声音。仅处理本机 2 至 20 秒的 WAV，音色库则只保存音色编号和所需原文。</small>',
    '<label>参考音逐字原文<input name="transcript" maxlength="400" autocomplete="off"></label>',
    '<div class="service-pair"><button class="sample-pick">选择本机 WAV</button><button class="sample-list">读取 Hub 音色库</button></div>',
    '<input type="file" name="recording" hidden accept=".wav,audio/wav">',
    '<div class="service-pair sample-library" hidden><label>服务器音色<select name="library"></select></label><button class="sample-voice">载入并试听</button></div>',
    '</details>',
    '<div class="service-pair"><button class="sample-play">听已绑定样音</button><button class="sample-detach">解除绑定</button></div>',
    '<audio class="sample-existing" controls aria-label="试听已绑定样音" hidden></audio></div>',
  ].join('')
  q('footer').innerHTML =
    '<button class="sample-done">完成</button><button class="service-primary">绑定新样音</button>'
  const field = (name) => q('[name=' + name + ']')
  const generate = q('.sample-generate'),
    attach = q('.service-primary'),
    existing = q('.sample-existing'),
    player = q('.sample-player')
  const close = () => {
    if (!el.hasAttribute('aria-busy')) el.close()
  }
  q('.sample-done').onclick = q('header button').onclick = close
  el.addEventListener('cancel', (e) => {
    if (el.hasAttribute('aria-busy')) e.preventDefault()
  })
  let ticket,
    pinned = false,
    remote = false,
    library = [],
    serial = 0
  function release(audio) {
    audio.pause()
    if (audio.src) URL.revokeObjectURL(audio.src)
    audio.removeAttribute('src')
    audio.hidden = true
  }
  function preview(media, bytes) {
    player.pause()
    existing.pause()
    release(media)
    media.src = URL.createObjectURL(new Blob([bytes], { type: 'audio/wav' }))
    media.hidden = false
    media.scrollIntoView({ block: 'nearest' })
  }
  player.onplay = () => existing.pause()
  existing.onplay = () => player.pause()
  function clear() {
    if (ticket) call('sampleDiscard', { ticket }).catch(() => {})
    ticket = null
    pinned = remote = false
    release(player)
    q('.sample-studio').hidden = true
    q('.sample-words').hidden = q('.sample-shelf-save').hidden = true
    attach.disabled = true
  }
  q('.sample-studio button').onclick = perform(async () => {
    player.pause()
    existing.pause()
    await openSampleStudio({ revision: state.revision, ticket, protocol: state.speech.protocol })
    el.close()
  })
  el.addEventListener(
    'close',
    () => {
      clear()
      release(existing)
    },
    { once: true },
  )
  const routes = () => [
    ...state.routes,
    ...(state.sampleDesigns || []),
    ...(local ? [local] : []),
    ...(state.samplePublic || []),
  ]
  function choices(input, values) {
    const selected = input.value
    input.replaceChildren(...values.map(([id, label]) => new Option(label, id)))
    if (values.some(([id]) => id === selected)) input.value = selected
    input.disabled = !values.length
  }
  const selected = (name) =>
    field(name).selectedIndex >= 0 ? routes().find((p) => p.id === field(name).value) : null
  function voices(name) {
    const route = selected(name)
    choices(
      field(name + 'Voice'),
      (route?.voices || [])
        .filter((v) => name === 'target' || !route.references.includes(v))
        .map((v) => [v, v.slice(5)]),
    )
  }
  const source = (name = 'source') => ({
    revision: state.revision,
    profileId: field(name).value,
    routeScope: selected(name)?.scope,
    voice: field(name + 'Voice').value,
    language: field('language').value,
    narrator: field('purpose').value === 'narrator',
  })
  const fallback = () => (selected('fallback') ? source('fallback') : null)
  const target = () => ({
    revision: state.revision,
    targetId: field('target').value,
    targetVoice: field('targetVoice').value,
    emotion: field('emotion').checked,
  })
  function binding() {
    release(existing)
    const route = selected('target')
    field('emotion').closest('label').hidden = !route?.acceptsEmotion
    if (!route?.acceptsEmotion) field('emotion').checked = false
    const emotion = field('emotion').checked
    field('targetVoice').disabled = emotion || !route
    const bound = emotion
      ? route?.hasEmotion
      : route?.references.includes(field('targetVoice').value)
    q('.sample-targets').hidden = !route
    q('.sample-help').textContent = emotion
      ? '情绪样音会覆盖所有角色的逐句语气，每次合成还需绑定声音样音。情绪样音、向量和文本只能选一种。'
      : route
        ? '同一配置中，共用此音色的角色会一起换声。若只想改变旁白，请先为旁白单独选一个音色。'
        : '请先保存支持参考音的 Hub、MiMo 克隆、Fish 免注册或含 {{reference_audio}} 字段的自定义模板。'
    const hub = route?.protocol === 'hub'
    q('.sample-hub').hidden = !['hub', 'mimo', 'fish'].includes(route?.protocol)
    q('.sample-hub summary').textContent = hub ? '改用本机录音或 Hub 音色库' : '改用本机参考录音'
    q('.sample-hub small').textContent = hub
      ? '请选择有权使用的 2 至 20 秒本机 WAV，或从服务端选声并保存编号和原文。'
      : '请只选择有权用于克隆的 2 至 20 秒 WAV，合成时会向服务商提交参考录音，不注册私有音色。'
    q('.sample-list').hidden = !hub
    const model = hub
      ? state.hubModels.find((m) => m.id === route?.model)
      : { acceptsText: route?.protocol === 'fish', needsText: route?.protocol === 'fish' }
    field('transcript').closest('label').hidden = !model?.acceptsText
    field('transcript').placeholder = model?.needsText ? '本模型必填' : '可选，建议填写'
    q('.sample-binding').textContent = route
      ? route.host +
        (route.plain ? ' · 明文 HTTP' : '') +
        ' · ' +
        (bound ? '已有加密绑定' : '尚未绑定样音')
      : ''
    q('.sample-play').disabled = q('.sample-detach').disabled = !bound
    const narrator = route?.narratorVoice
    const active = narrator && narrator === field('targetVoice').value
    q('.sample-narrator').hidden = !route || emotion
    q('.sample-narrator small').textContent =
      (narrator ? '已指定「' + narrator.slice(5) + '」。' : '尚未指定。') +
      (bound ? '手动选声和单音色模式优先。' : '请先绑定旁白专用的样音。')
    q('.sample-narrator button').textContent = active
      ? '清除指定'
      : narrator
        ? '改用此音色'
        : '设为跨书旁白'
    q('.sample-narrator button').disabled = !bound
    attach.disabled = !ticket || !route || !state.secure
  }
  async function quote() {
    const id = ++serial
    generate.disabled = true
    clear()
    const route = selected('source')
    q('.service-meter b').textContent = route ? '正在本机估算…' : '尚无符合条件的制样服务'
    q('.service-meter span').textContent = route
      ? ''
      : '请先保存在线语音配置或将一个制样服务存为常用。'
    if (!route) return
    if (route.publicOnly) {
      q('.service-meter b').textContent = '制作时逐人查询公共音色'
      q('.service-meter span').textContent =
        '请在上方记住来源。每位角色分别确认查询、授权和制样，不需要预填音色编号。'
      q('.sample-options').open = true
      return
    }
    try {
      const p = source()
      const plan = await call('samplePlan', p)
      const secondary = fallback()
      const backup = secondary ? await call('samplePlan', { ...secondary, fallbackOf: p }) : null
      if (id !== serial || !el.open) return
      q('.service-meter b').textContent =
        plan.host +
        ' · ' +
        plan.model +
        ' · 本次约 ' +
        yuan(plan.cost) +
        (backup ? ' · 备用 ' + backup.host + ' 另计约 ' + yuan(backup.cost) : '')
      q('.service-meter span').textContent = plan.text
      generate.disabled = false
      status(
        '今日已预估 ' +
          yuan(state.usage.spend) +
          '，限额' +
          (state.limit ? yuan(state.limit) : '不限') +
          '。',
      )
    } catch (e) {
      if (id === serial) status(e.message, true)
    }
  }
  choices(field('language'), Object.entries(languages))
  const routeOption = (r) => [
    r.id,
    r.protocol === 'system'
      ? '本机 · Windows 系统语音'
      : r.label + ' · ' + r.model + ' · ' + r.host,
  ]
  let sources = sourcesFor(routes())
  choices(field('source'), sources.map(routeOption))
  function backupOptions() {
    choices(field('fallback'), [
      ['-', '不使用备用服务'],
      ...sources.filter((r) => !r.publicOnly && r.id !== field('source').value).map(routeOption),
    ])
    field('fallback').value = '-'
    voices('fallback')
  }
  choices(
    field('target'),
    routes()
      .filter((r) => r.acceptsReference || r.requiresReference)
      .map(routeOption),
  )
  const mossRegistration = state.speech?.protocol === 'moss' && state.voicePolicy?.mode === 'design'
  function batchOptions() {
    const route = selected('source')
    const only = !!route?.publicOnly
    field('suggest').disabled = field('discover').disabled = only
    if (only) field('suggest').checked = field('discover').checked = true
    field('registration').closest('label').hidden = !mossRegistration || !field('suggest').checked
    const canQuery =
      only || (field('suggest').checked && route && state.sampleSearchRoutes?.includes(route.id))
    field('discover').closest('label').hidden = !canQuery
    if (!canQuery) field('discover').checked = false
    q('.sample-discovery').hidden = !field('discover').checked
    q('.sample-discovery').textContent =
      route?.protocol === 'hub'
        ? '先确认查询此 Hub 的就绪实例。优先所选模型，不可用时提议同一服务器上的其他模型。日语模型只用于日语。'
        : '先确认按语言查询 Fish 公共音色，在本机按角色匹配。请核对声音授权，逐次确认后才会制样。'
    const enabled =
      field('suggest').checked &&
      !field('discover').checked &&
      !mossRegistration &&
      selected('source') &&
      [selected('source'), selected('fallback')].every(
        (r) => !r || r.protocol === 'system' || state.sampleBatchRoutes?.includes(r.id),
      )
    field('batch').closest('label').hidden = !enabled
    if (!enabled) field('batch').checked = false
  }
  field('discover').onchange = batchOptions
  field('suggest').onchange = () => {
    field('registration').closest('label').hidden = !mossRegistration || !field('suggest').checked
    batchOptions()
  }
  function preferred() {
    const choice = state.sampleSources
    const canSuggest =
      mossRegistration ||
      (state.speech?.autoCast && state.speech?.requiresReference && !state.speech?.hubDirectory)
    field('suggest').closest('label').hidden = !canSuggest
    field('suggest').checked = !!(canSuggest && choice?.suggest)
    field('registration').value = choice?.registerPrice ?? ''
    field('suggest').onchange()
    const missing = [choice?.primary, choice?.fallback].some(
      (v) => v && !sources.some((r) => r.id === v.profileId && r.voices.includes(v.voice)),
    )
    q('.sample-choice').textContent =
      choice?.unavailable || missing
        ? '上次选择的来源或音色已变化，请重新选择。'
        : '按当前朗读服务记住来源。' +
          (mossRegistration
            ? 'MOSS 专属角色可选择其他协议或本机制样。生成后加密暂存，逐人试听并确认注册。'
            : canSuggest
              ? '优先复用已有样音。Windows、零价 Hub、免费 Fish 和免费自定义服务可分组核对。'
              : '') +
          '备用服务须另行确认费用与去向。记住来源不会保存调用授权。'
    q('.sample-forget').disabled = !choice
    q('.sample-remember').disabled = !sources.length
    if (choice?.primary && !missing) field('source').value = choice.primary.profileId
    voices('source')
    if (choice?.primary && !missing) field('sourceVoice').value = choice.primary.voice
    backupOptions()
    if (choice?.fallback && !missing) {
      field('fallback').value = choice.fallback.profileId
      voices('fallback')
      field('fallbackVoice').value = choice.fallback.voice
    }
    field('batch').checked = !!choice?.batch
    field('discover').checked = !!choice?.discover
    batchOptions()
    q('.sample-options summary').textContent =
      '自动选声与备用来源' +
      (choice?.unavailable
        ? ' · 待检查'
        : choice?.batch
          ? ' · 逐批核对'
          : choice?.suggest
            ? ' · 逐人核对'
            : choice
              ? ' · 已记住'
              : '')
    if (choice?.unavailable) q('.sample-options').open = true
  }
  preferred()
  if (preset) {
    const route = routes().find(
      (v) => v.id === (preset.profileId || '') && (v.requiresReference || v.acceptsReference),
    )
    if (route && route.voices.includes(preset.voice)) field('target').value = route.id
    else if (preset.voice) {
      el.remove()
      throw new Error('此音色不可绑定样音，请重新检查服务及音色。')
    }
  }
  voices('target')
  if (preset?.voice) field('targetVoice').value = preset.voice
  binding()
  field('source').onchange = () => {
    field('discover').checked = false
    voices('source')
    backupOptions()
    batchOptions()
    quote()
  }
  q('.sample-helper-open').hidden = !helperSources(state).length
  q('.sample-helper-open').onclick = perform(async () => {
    player.pause()
    existing.pause()
    if (
      ticket &&
      !(await ask(
        '新增制样配置？',
        '保存后切换到新的制样来源，当前候选会清除。请先存入样音架以备复用。',
        '继续',
      ))
    )
      return
    const next = await sampleHelper({ dialog, call, ask, state, language: field('language').value })
    if (!next) return
    state = next
    paint(next)
    sources = sourcesFor(routes())
    choices(field('source'), sources.map(routeOption))
    field('source').value = state.profiles.at(-1).id
    choices(
      field('target'),
      routes()
        .filter((r) => r.acceptsReference || r.requiresReference)
        .map(routeOption),
    )
    voices('target')
    binding()
    field('source').onchange()
  })
  field('fallback').onchange = () => {
    voices('fallback')
    batchOptions()
    quote()
  }
  field('fallbackVoice').onchange = quote
  for (const forget of [false, true])
    q(forget ? '.sample-forget' : '.sample-remember').onclick = perform(async () => {
      state = await call('sampleSources', {
        revision: state.revision,
        clear: forget,
        primary: source(),
        fallback: fallback(),
        suggest: field('suggest').checked,
        discover: field('discover').checked,
        batch: field('batch').checked,
        registerPrice: field('registration').valueAsNumber,
      })
      paint(state)
      preferred()
      await quote()
      status(forget ? '已清除来源偏好。' : '已在本机记住制样来源，未发出请求。')
    })
  field('sourceVoice').onchange = field('language').onchange = field('purpose').onchange = quote
  field('target').onchange = () => {
    field('emotion').checked = false
    voices('target')
    field('targetVoice').onchange()
  }
  field('emotion').onchange = field('targetVoice').onchange = () => {
    if (pinned) clear()
    field('transcript').value = ''
    library = []
    q('.sample-library').hidden = true
    binding()
  }
  field('transcript').oninput = () => {
    if (pinned) clear()
  }
  function hubCandidate(result, server) {
    clear()
    ticket = result.ticket
    pinned = true
    remote = server
    preview(player, result.bytes)
    binding()
    status('候选已载入，请试听并确认绑定。')
  }
  q('.sample-pick').onclick = () => field('recording').click()
  field('recording').onchange = perform(async () => {
    const file = field('recording').files[0]
    field('recording').value = ''
    if (!file) return
    if (!/\.wav$/i.test(file.name) || file.size > 32 * 1024 * 1024)
      throw new Error('请选择 32 MiB 以内的 WAV。')
    if (
      !(await ask(
        '使用本机参考音？',
        '请确认你有权使用此录音。先在本机转换和试听，绑定后使用该音色合成时才会上传。',
        '确认有权使用',
      ))
    )
      return
    const bytes = new Uint8Array(await readRecording(file, new OfflineAudioContext(1, 1, 24000)))
    hubCandidate(
      await call('sampleImport', {
        ...target(),
        bytes,
        text: field('transcript').value,
        confirmed: true,
      }),
      false,
    )
  })
  q('.sample-list').onclick = perform(async () => {
    library = await call('sampleVoices', target())
    choices(
      field('library'),
      library.map((v) => [v.id, v.name + ' · ' + v.id]),
    )
    q('.sample-library').hidden = !library.length
    field('library').onchange()
    status(library.length ? '已读取音色。请核对逐字原文。' : '该服务没有可用音色。')
  })
  field('library').onchange = () => {
    if (pinned) clear()
    field('transcript').value = library.find((v) => v.id === field('library').value)?.text || ''
  }
  q('.sample-voice').onclick = perform(async () => {
    hubCandidate(
      await call('sampleVoice', {
        ...target(),
        vid: field('library').value,
        text: field('transcript').value,
      }),
      true,
    )
  })
  const count = () => {
    q('.sample-shelf-open').textContent = '本机样音架 · ' + (state.sampleShelf?.length || 0)
  }
  count()
  function loadCandidate(result, fromShelf) {
    clear()
    ticket = result.ticket
    preview(player, result.bytes)
    q('.sample-shelf-save').hidden = fromShelf || !state.secure
    q('.sample-words').textContent =
      (fromShelf ? '本机样音 · ' : '制样结果 · ') + (result.text || '没有逐字稿')
    q('.sample-words').hidden = false
    const speech = state.speech
    if (
      openSampleStudio &&
      speech?.hasKey &&
      (speech.protocol === 'moss' || (speech.protocol === 'fish' && !speech.fishInline))
    ) {
      q('.sample-studio button').textContent =
        speech.protocol === 'moss' ? '用这段样音打开 MOSS 注册' : '用这段样音打开 Fish 克隆'
      q('.sample-studio').hidden = false
    }
    binding()
    status(state.secure ? '已载入，可试听后选择目标并绑定。' : '系统密钥保护不可用，本次仅可试听。')
  }
  for (const save of [true, false]) {
    q(save ? '.sample-shelf-save' : '.sample-shelf-open').onclick = perform(async () => {
      player.pause()
      existing.pause()
      const before = state.sampleShelf?.length || 0
      const next = await sampleShelf({
        dialog,
        call,
        state,
        ask,
        paint,
        ticket: save ? ticket : undefined,
      })
      state = next.state
      count()
      if (next.result) loadCandidate(next.result, true)
      else if (save && state.sampleShelf.length > before) {
        q('.sample-shelf-save').hidden = true
        status('已存入样音架，可跨书复用。')
      }
    })
  }
  generate.onclick = perform(async () => {
    player.pause()
    existing.pause()
    try {
      const result = await makeSample({ call, ask, yuan, status }, source(), fallback(), !!ticket)
      if (!result) {
        if (!q('[role=status]').classList.contains('service-error')) status('已取消制样。')
        return
      }
      loadCandidate(result, false)
    } finally {
      state = await refresh()
    }
  })
  q('.sample-play').onclick = perform(async () => {
    const saved = await call('sampleRead', target())
    preview(existing, saved.bytes)
    status('已载入当前绑定的样音。')
  })
  q('.sample-narrator button').onclick = perform(async () => {
    const route = selected('target')
    const p = target()
    const clearNarrator = p.targetVoice === route.narratorVoice
    if (
      !(await ask(
        clearNarrator
          ? '清除这份配置的跨书旁白？'
          : '用「' + p.targetVoice.slice(5) + '」作为跨书旁白？',
        clearNarrator
          ? '未单独选声的旁白将恢复默认选声规则。样音绑定和已有录音保留。'
          : '「' +
              route.label +
              '」作为当前服务时，所有书中未单独选声的旁白将使用这个已绑定的音色。手动选声、单音色模式和旧录音保持不变。以后合成时会向 ' +
              route.host +
              ' 发送朗读稿和对应参考音或音色编号，按服务费率计费。本次只在本机保存。' +
              (route.plain ? '此服务使用明文 HTTP。' : '') +
              (ticket ? '当前未绑定的候选将清除。' : ''),
        clearNarrator ? '清除指定' : '确认指定',
      ))
    )
      return
    state = await call('sampleNarrator', {
      ...p,
      routeScope: route.scope,
      confirmed: true,
      clear: clearNarrator,
    })
    paint(state)
    clear()
    binding()
    status(
      clearNarrator
        ? '已清除跨书旁白，样音仍保留。'
        : '已指定跨书旁白。更换或解绑这份样音后需重新指定。',
    )
  })
  for (const save of [true, false]) {
    const button = save ? attach : q('.sample-detach')
    button.onclick = perform(async () => {
      const p = target(),
        route = selected('target')
      const label = p.emotion
        ? '此 Index 配置的全部角色情绪'
        : field('targetVoice').selectedOptions[0].textContent
      const removesNarrator = !p.emotion && route.narratorVoice === p.targetVoice
      if (
        !(await ask(
          save ? '绑定到「' + label + '」？' : '解除「' + label + '」的样音绑定？',
          save
            ? (remote
                ? '请确认有权使用此音色。将替换原绑定并加密保存音色编号和原文。使用该音色时，将把音色编号和所需原文随朗读稿发送至 '
                : '请确认有权使用此音色。样音将加密保存在本机并替换原绑定。使用该音色时，将把样音和所需原文随朗读稿发送至 ') +
                route.host +
                (route.plain ? '，使用明文 HTTP' : '') +
                '。本次绑定不上传。' +
                (p.emotion ? '' : '共用这一音色的角色都将使用新样音。') +
                (removesNarrator ? '跨书旁白将清除，请核对后重新指定。' : '')
            : (p.emotion ? '将恢复台本逐句情绪。' : '必须使用参考音的模型需重新绑定才能合成。') +
                '没有其他配置使用的这份本机样音将一并移除。' +
                (removesNarrator ? '跨书旁白将一并清除。' : ''),
          save ? '同意并绑定' : '解除绑定',
        ))
      )
        return
      state = await call(save ? 'sampleAttach' : 'sampleDetach', { ...p, ticket, confirmed: true })
      paint(state)
      clear()
      binding()
      status(save ? '已绑定。' : '已解除绑定。')
    })
  }
  el.showModal()
  quote()
  if (preset)
    return new Promise((resolve) =>
      el.addEventListener('close', () => resolve(state), { once: true }),
    )
}
