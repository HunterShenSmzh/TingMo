const options =
  '<option value="design">专属设计</option><option value="public">公用音色</option><option value="manual">手动选择</option>'

export function voicePolicyDialog({ state, dialog, call, paint, notify, yuan }) {
  const { el, q, status, perform } = dialog('MOSS 角色选声')
  const policy = state.voicePolicy
  const field = (name) => q('[name=' + name + ']')
  q('section').innerHTML = [
    '<label>未绑定的角色<select name="mode"><option value="off">不启用 · 沿用原有朗读设置</option><option value="public">自动匹配公用音色</option><option value="design">按角色等级设计声音</option><option value="manual">全部由我手动选声</option></select></label>',
    '<small>仅作用于 MOSS 多角色制作。保留手动选声、系列继承和已有录音。公用音色在本机匹配，同一声音不会分配给两个新角色。</small>',
    '<div class="service-design-options">',
    '<div class="service-pair"><label>旁白<select name="narrator">' +
      options +
      '</select></label><label>主角<select disabled><option>专属设计</option></select></label></div>',
    '<div class="service-pair"><label>配角<select name="support">' +
      options +
      '</select></label><label>客串<select name="guest">' +
      options +
      '</select></label></div>',
    '<small>以档案等级为准。未指定时，本批累计发言 5 句起视作主角，2 至 4 句为配角，1 句为客串。</small>',
    '<div class="service-pair"><label>每批创建上限<input name="limit" type="number" min="1" max="50" step="1" required></label><label>达到上限时<select name="overflow"><option value="pause">暂停并提醒</option><option value="public">其余改用公用音色</option></select></label></div>',
    '<label class="service-clear"><input type="checkbox" name="ai">缺少描述时，先用文字模型拟写</label>',
    '<div class="service-meter"><b></b><span></span></div>',
    '</div>',
    '<label>拟写偏好<textarea maxlength="400" name="direction" rows="2" placeholder="如旁白自然沉稳，人物对白口语化"></textarea></label>',
    '<small>手动拟写和自动拟写均使用该偏好。拟写前确认资料范围，设计前可编辑描述。仅向 MOSS 提交声音描述与中性样句，创建的音色归当前服务账号。</small>',
  ].join('')
  q('footer').innerHTML = '<button class="service-primary">保存选声设置</button>'
  for (const key of ['mode', 'narrator', 'support', 'guest', 'limit', 'overflow', 'direction'])
    field(key).value = policy[key]
  field('ai').checked = policy.ai
  function update() {
    q('.service-design-options').hidden = field('mode').value !== 'design'
    const n = field('limit').valueAsNumber
    const price = state.speech?.designPrice ?? 0.2
    const registerPrice =
      state.speech?.protocol === 'moss' && state.sampleSources?.suggest
        ? state.sampleSources.registerPrice
        : undefined
    const external = Number.isFinite(registerPrice)
    field('ai').closest('label').hidden = external
    q('.service-meter b').textContent = field('limit').validity.valid
      ? external
        ? '本批注册费预计最多 ' + yuan((Math.ceil(registerPrice * 1e6) * n) / 1e6)
        : '本批设计费预计最多 ' + yuan((Math.ceil(80 * price * 100) * n) / 1e6)
      : '每批最多可创建 50 个音色'
    q('.service-meter span').textContent = external
      ? '按每次注册 ' + yuan(registerPrice) + ' 预估。单独确认来源制样费与上传权限，正式合成另计。'
      : '按每次至多 80 字、每万字 ' + yuan(price) + ' 预估。文字模型和正式合成另计。'
    status(
      state.speech?.protocol === 'moss' && !state.speech.disabled
        ? '在「独立制样」可为专属角色选择其他来源。上传和创建前会单独确认。'
        : '当前未启用 MOSS，可先保存选声设置。',
    )
  }
  field('mode').onchange = field('limit').oninput = update
  update()
  q('.service-primary').onclick = perform(async () => {
    if (!field('limit').reportValidity()) return
    const config = { ai: field('ai').checked, limit: field('limit').valueAsNumber }
    for (const key of ['mode', 'narrator', 'support', 'guest', 'overflow', 'direction'])
      config[key] = field(key).value.trim()
    paint(await call('voicePolicy', { config, revision: state.revision }))
    el.close()
    notify('已保存角色选声设置')
  })
  el.showModal()
}

export function reviewDesigns(dialog, { batch, cost, yuan, policy, created, automatic, account }) {
  const { el, q, status } = dialog('核对专属声音')
  q('section').innerHTML = '<div class="service-meter"><b></b><span></span></div>'
  q('.service-meter b').textContent = '本组 ' + batch.length + ' 个声音 · 预计 ' + yuan(cost)
  q('.service-meter span').textContent =
    (account ? '使用「' + account + '」中的 MOSS 账号。' : '') +
    (automatic ? '请核对自动识别的角色。' : '') +
    '本批已创建 ' +
    created +
    ' 个，上限 ' +
    policy.limit +
    ' 个。每个角色会向 MOSS 发送以下描述和中性样句，生成并保存私有音色。此操作可能产生费用。'
  const inputs = batch.map(({ actor, brief, sample, context }) => {
    const box = document.createElement('div')
    box.className = 'service-brief'
    box.innerHTML =
      '<label><span></span><textarea maxlength="400" rows="3" required placeholder="请填写声线、音区和说话节奏"></textarea></label><small></small>'
    box.querySelector('span').textContent = actor.role + ' · ' + context.part
    box.querySelector('small').textContent = '中性样句 · ' + sample
    const input = box.querySelector('textarea')
    input.value = brief
    q('section').append(box)
    return input
  })
  q('footer').innerHTML =
    '<button class="service-review-pause">暂停制作</button><button class="service-primary">同意创建并绑定</button>'
  status('请勿写入个人信息、书中原文或真人模仿要求。创建后会自动绑定到相应角色。')
  return new Promise((resolve) => {
    let confirmed = false
    q('.service-review-pause').onclick = () => el.close()
    q('.service-primary').onclick = () => {
      for (const input of inputs) {
        if (
          !input.value.trim() ||
          input.value.length > 400 ||
          /[\p{Cc}]|:\/\/|sk-|bearer\s/iu.test(input.value)
        ) {
          input.focus()
          status('请将每份声音描述整理为 1 至 400 字的单段文字，勿加入网址或凭据。', true)
          return
        }
      }
      inputs.forEach((input, i) => (batch[i].brief = input.value.trim()))
      confirmed = true
      el.close()
    }
    el.addEventListener('close', () => resolve(confirmed), { once: true })
    el.showModal()
  })
}

export function reviewSampleVoice(
  dialog,
  { role, bytes, brief, sample, cost, yuan, moss = false, account },
) {
  const { el, q, status } = dialog((bytes ? '核对样音' : '核对声音描述') + ' · ' + role)
  q('section').innerHTML =
    '<div class="service-meter"><b></b><span></span></div><div class="service-brief"></div>'
  q('.service-meter b').textContent =
    (bytes ? '保存私有音色' : '设计一条样音') + ' · 预计 ' + yuan(cost)
  q('.service-meter span').textContent =
    (account ? '使用「' + account + '」配置。' : '') +
    (moss
      ? '将上传这条样音到 MOSS，在当前账号注册私有音色并绑定到此角色。可能占用账号名额，实际费用以服务商账单为准。'
      : bytes
        ? '确认后会把这条样音和签名提交给 Fish，保存为此账号的私有音色。保存后可在制作中选用。'
        : '确认后会向 Fish 发送声音描述、中性样句和语种。样音将加密保存在本机，保存到私有音色库需另行确认。')
  let url, audio, input
  if (bytes) {
    audio = document.createElement('audio')
    audio.controls = true
    url = URL.createObjectURL(new Blob([bytes], { type: 'audio/wav' }))
    audio.src = url
    q('.service-brief').append(audio)
    if (moss) {
      const rights = document.createElement('label')
      rights.className = 'service-toggle'
      rights.innerHTML = '<input name="rights" type="checkbox">我有权将此声音上传并注册为私有音色'
      q('.service-brief').append(rights)
    }
    status(
      moss
        ? '暂停后加密暂存在本机。确认注册完成或主动丢弃后，移除本机待审样音。'
        : '暂停后可继续核对已有样音，同一角色无需重复设计。',
    )
  } else {
    q('.service-brief').innerHTML =
      '<label>声音描述<textarea rows="4" maxlength="400" required></textarea></label><small></small>'
    input = q('textarea')
    input.value = brief
    q('.service-brief small').textContent = '中性样句 · ' + sample
    status('请勿写入个人信息、书中原文或真人模仿要求。')
  }
  q('footer').innerHTML =
    (moss ? '<button class="service-discard">丢弃样音</button>' : '') +
    '<button class="service-review-pause">暂停制作</button><button class="service-primary"></button>'
  q('.service-primary').textContent = moss
    ? '确认上传并注册'
    : bytes
      ? '同意保存私有音色'
      : '同意生成样音'
  return new Promise((resolve) => {
    let result = false
    if (moss) {
      q('.service-primary').disabled = true
      q('[name=rights]').onchange = () =>
        (q('.service-primary').disabled = !q('[name=rights]').checked)
      q('.service-discard').onclick = () => {
        result = 'discard'
        el.close()
      }
    }
    q('.service-review-pause').onclick = () => el.close()
    q('.service-primary').onclick = () => {
      if (moss && !q('[name=rights]').checked) return
      if (
        input &&
        (!input.value.trim() ||
          input.value.length > 400 ||
          /[\p{Cc}]|:\/\/|sk-|bearer\s/iu.test(input.value))
      ) {
        input.focus()
        status('请填写 1 至 400 字的单段声音描述，勿加入网址或凭据。', true)
        return
      }
      result = input ? input.value.trim() : true
      el.close()
    }
    el.addEventListener(
      'close',
      () => {
        if (audio) {
          audio.pause()
          URL.revokeObjectURL(url)
        }
        resolve(result)
      },
      { once: true },
    )
    el.showModal()
  })
}

export function reviewHubVoices(dialog, { rows, host, group = false, plain = false }) {
  const { el, q, status } = dialog(group ? '核对本组免费样音' : '核对 Hub 音色')
  el.classList.add('service-voice-review')
  q('section').innerHTML = '<div class="service-meter"><b></b><span></span></div>'
  q('.service-meter b').textContent = host + ' · ' + rows.length + ' 个角色'
  q('.service-meter span').textContent = group
    ? '制样只提交固定样句与匿名参数。录音会加密保存在本机，之后随对应角色的朗读稿提交至 ' +
      host +
      '。此步不注册音色，不制作正文。' +
      (plain || rows.some((r) => r.plain) ? '涉及明文 HTTP 接口。' : '')
    : '请确认有权将所选样音用于本书。确认后再次核对音色库，在本机加密保存新选的音色编号和所需原文。'
  for (const {
    role,
    voice,
    existing,
    targetVoice,
    attributes,
    language,
    backup,
    model,
    host: origin,
  } of rows) {
    const item = document.createElement('div')
    item.className = 'service-brief'
    item.innerHTML = '<b></b><small></small>'
    item.querySelector('b').textContent = group ? role + ' → ' + targetVoice.slice(5) : role
    item.querySelector('small').textContent = group
      ? (backup ? '备用 · ' : '') +
        [origin, model, language, voice.slice(5), ...Object.values(attributes || {})].join(' · ')
      : (existing ? '已有绑定 · ' : '音色库 · ') + voice
    q('section').append(item)
  }
  if (group) {
    const consent = document.createElement('label')
    consent.className = 'service-toggle'
    consent.innerHTML =
      '<input type="checkbox">我已确认本组声音的使用、克隆与跨服务授权，且所列来源可免费使用'
    q('section').append(consent)
  }
  status(
    group
      ? '仅本组有效，估算为零。实际以服务商账单为准。任一失败将暂停，不自动重试或换源。'
      : '如需更换，请先暂停制作，再到角色档案手动选声。',
  )
  q('footer').innerHTML =
    '<button class="service-review-pause">暂停制作</button>' +
    (group
      ? '<button class="service-single">逐人确认</button><button class="service-primary" disabled>仅本组补齐并绑定</button>'
      : '<button class="service-primary">确认有权使用并绑定</button>')
  return new Promise((resolve) => {
    let approved = false
    q('.service-review-pause').onclick = () => el.close()
    if (group) {
      q('.service-toggle input').onchange = () => {
        q('.service-primary').disabled = !q('.service-toggle input').checked
      }
      q('.service-single').onclick = () => {
        approved = 'single'
        el.close()
      }
    }
    q('.service-primary').onclick = () => {
      if (group && !q('.service-toggle input').checked) return
      approved = true
      el.close()
    }
    el.addEventListener('close', () => resolve(approved), { once: true })
    el.showModal()
  })
}
