const protocols = { hub: 'AudioCppHub', fish: 'Fish 免费', mimo: 'MiMo 声音设计' }
const locale = {
  Chinese: 'zh',
  English: 'en',
  Japanese: 'ja',
  Korean: 'ko',
  French: 'fr',
  German: 'de',
  Spanish: 'es',
  Russian: 'ru',
}
export const helperSources = (state) =>
  state.routes.filter((r) => Object.hasOwn(protocols, r.protocol))
export function sampleHelper({ dialog, call, ask, state, language }) {
  const { el, q, status, perform } = dialog('新增制样配置')
  const sources = helperSources(state)
  q('section').innerHTML = [
    '<small>从已保存的服务另建一份常用配置，生成固定样句。当前朗读配置、参考音和角色绑定保持不变。</small>',
    '<label>沿用服务与鉴权<select name="provider"></select></label>',
    '<small class="helper-info"></small>',
    '<button class="helper-fetch"></button>',
    '<div class="service-brief helper-results" hidden><label>Fish 公共音色<select name="catalogue"></select></label><div class="service-pair"><button class="helper-append">加入此音色</button><button class="helper-next">下一页</button></div></div>',
    '<label>制样模型<select name="model"></select></label>',
    '<label hidden>有权使用的 Fish 音色 ID<textarea name="voices" maxlength="6000" rows="4" placeholder="每行一个，或用逗号分隔"></textarea></label>',
    '<div class="service-pair"><label>每万字（元）<input type="number" name="price" min="0" max="1000000" step="any" required placeholder="免费填 0"></label><label>常用配置名称<input type="text" name="name" maxlength="40" autocomplete="off"></label></div>',
  ].join('')
  q('footer').innerHTML =
    '<button class="helper-cancel">取消</button><button class="service-primary">另存为常用配置</button>'
  const field = (name) => q('[name=' + name + ']')
  const provider = field('provider'),
    model = field('model'),
    catalogue = field('catalogue'),
    price = field('price'),
    voices = field('voices'),
    fetch = q('.helper-fetch')
  provider.replaceChildren(
    ...sources.map((r) => new Option([r.label, protocols[r.protocol], r.host].join(' · '), r.id)),
  )
  const route = () => sources.find((v) => v.id === provider.value)
  const params = () => ({
    profileId: provider.value,
    protocol: route().protocol,
    routeScope: route().scope,
    revision: state.revision,
    confirmed: true,
  })
  let cursor = '',
    result
  const close = () => {
    if (!el.hasAttribute('aria-busy')) el.close()
  }
  q('header button').onclick = q('.helper-cancel').onclick = close
  el.addEventListener('cancel', (event) => {
    if (el.hasAttribute('aria-busy')) event.preventDefault()
  })
  model.onchange = () => {
    field('name').value = model.value
      ? ('制样 · ' + model.selectedOptions[0].textContent).slice(0, 40)
      : ''
    q('.service-primary').disabled = !model.value
  }
  provider.onchange = () => {
    const r = route(),
      fish = r.protocol === 'fish',
      hub = r.protocol === 'hub'
    fetch.hidden = !fish && !hub
    fetch.textContent = hub ? '查询就绪的制样模型' : '查询当前语言的公共音色'
    q('.helper-info').textContent = hub
      ? '只列出此 Hub 已就绪的设计或预置模型，按推荐顺序排列。Irodori 仅使用日语样句。' +
        (r.plain ? '当前连接为明文 HTTP。' : '')
      : fish
        ? '仅使用免费模型。可直接填写已获授权的音色 ID，或从公共库逐个选择。免费额度与使用权限由服务商决定。'
        : '沿用此账户的 MiMo 密钥，单独填写声音设计模型的本地估算费率。不会使用朗读指令和克隆样音。'
    cursor = ''
    q('.helper-results').hidden = true
    voices.closest('label').hidden = !fish
    voices.value = ''
    price.readOnly = fish
    price.value = fish ? '0' : ''
    const options = hub
      ? []
      : fish
        ? ['s3-pro-free', 's2.1-pro-free']
        : ['mimo-v2.5-tts-voicedesign']
    model.replaceChildren(...options.map((v) => new Option(v, v)))
    model.onchange()
    status('只在你点击查询后联系所选服务。')
  }
  async function query(next) {
    const r = route(),
      hub = r.protocol === 'hub'
    if (
      !(await ask(
        hub ? '查询 Hub 的就绪模型？' : '读取 Fish 公共音色？',
        '将访问 ' +
          r.host +
          (hub ? ' 的实例目录。' : ' 的公共音色列表，仅发送语言与页码并使用已保存的密钥。') +
          '不会提交书稿或制作音频。' +
          (r.plain ? '使用明文 HTTP。' : ''),
        '确认查询',
      ))
    )
      return
    const data = await call('sampleCatalogue', {
      ...params(),
      language: locale[language],
      cursor: next ? cursor : '',
    })
    if (hub) {
      model.replaceChildren(
        ...data.map((id) => new Option(state.hubModels.find((m) => m.id === id)?.title || id, id)),
      )
      model.onchange()
      status(
        data.length
          ? '已匹配 ' + data.length + ' 个可用模型，可另选其他就绪模型。'
          : '没有就绪的制样模型，请先启动 Hub 对应实例。',
        !data.length,
      )
      return
    }
    cursor = data.next
    const gender = { male: '男声', female: '女声', neutral: '未标注' }
    catalogue.replaceChildren(
      ...data.voices.map(
        (v) => new Option([v.name, gender[v.gender], v.id.slice(-6)].join(' · '), v.id),
      ),
    )
    q('.helper-next').disabled = !cursor
    q('.helper-append').disabled = !catalogue.value
    q('.helper-results').hidden = !catalogue.value && !cursor
    status('本页 ' + data.voices.length + ' 个可用音色。请确认授权后加入列表。')
  }
  fetch.onclick = perform(() => query(false))
  q('.helper-next').onclick = perform(() => query(true))
  const voiceIds = () => [
    ...new Set(
      voices.value
        .toLowerCase()
        .split(/[，,\n]/)
        .map((v) => v.trim())
        .filter(Boolean),
    ),
  ]
  q('.helper-append').onclick = () => {
    voices.value = [...new Set([...voiceIds(), catalogue.value])].join('\n')
    status('已选 ' + voiceIds().length + ' 个音色。')
  }
  q('.service-primary').onclick = perform(async () => {
    if (!price.reportValidity()) return
    const name = field('name').value.trim(),
      r = route()
    if (!name || !model.value) throw new Error('请先选择模型并填写常用配置名称。')
    const fish = r.protocol === 'fish'
    if (fish && !voiceIds().length) throw new Error('请先选择或输入有权使用的音色。')
    if (
      !(await ask(
        '另存「' + name + '」？',
        (fish ? '请确认有权使用所选声音。' : '') +
          '将使用 ' +
          r.host +
          ' 的 ' +
          model.value +
          '，' +
          (r.protocol === 'hub' ? '仅沿用目标地址。' : '沿用同一接口的加密密钥或本机关联。') +
          '本次不请求服务。常用配置也可用于朗读，可在「常用配置与费率」移除。',
        '确认另存',
      ))
    )
      return
    result = await call('sampleHelperSave', {
      ...params(),
      model: model.value,
      name,
      price: price.valueAsNumber,
      ...(fish ? { voices: voiceIds() } : {}),
    })
    el.close()
  })
  return new Promise((resolve) => {
    el.addEventListener('close', () => resolve(result), { once: true })
    provider.onchange()
    el.showModal()
  })
}
