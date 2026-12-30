import { fishRateFields, fishRateEditor } from './services-fish-rates.mjs'
export const mimoPreset = 'mimo-v2.5-tts'
export const mimoDesign = mimoPreset + '-voicedesign'
export const mimoClone = mimoPreset + '-voiceclone'

export function readingSettings({ q, input, presets, resetFinder, status, hubModels }) {
  const box = q('.service-reading')
  box.innerHTML = [
    '<div class="service-pair"><label>MiMo 发声模式<select name="mimoMode"><option value="' +
      mimoPreset +
      '">预置音色</option><option value="' +
      mimoDesign +
      '">声音设计</option><option value="' +
      mimoClone +
      '">参考音克隆</option></select></label>',
    '<label>优先音色<select name="mimoFirst"></select></label>',
    '<label>Fish 音色来源<select name="fishMode"><option value="id">音色编号</option><option value="ref">参考音 · 免注册</option></select></label>',
    '<label>Fish 语音模型<select name="fishModel"></select></label></div>',
    '<label>说话风格<input name="direction" maxlength="1200" placeholder="自然朗读，吐字清楚"></label>',
    '<small class="reading-note"></small>',
    fishRateFields,
    '<label class="service-clear"><input type="checkbox" name="autoCast">为未绑定角色自动选声</label>',
    '<label class="service-clear"><input type="checkbox" name="autoDesign">为具名角色设计 Fish 私有音色</label>',
    '<div class="service-brief service-fish-auto" hidden>',
    '<div class="service-pair"><label>设计范围<select name="designRank"><option value="1">仅主角</option><option value="2">主角和配角</option><option value="3">全部具名角色</option></select></label>',
    '<label>每批设计上限<input name="designLimit" type="number" min="1" max="50" required disabled></label></div>',
    '<div class="service-pair"><label>设计样音（元／次）<input name="fishDesignPrice" type="number" min="0" max="1000000" step="any" required disabled></label>',
    '<label>保存私有音色（元／次）<input name="registerPrice" type="number" min="0" max="1000000" step="any" required disabled></label></div>',
    '<small>请按当前账号费率填写，免费填 0。每位角色分别确认设计、试听和保存。超限及范围外角色从公用音色库选声。</small></div>',
    '<label class="service-clear"><input type="checkbox" name="describe">由文字模型拟写缺少的主配角描述</label>',
    '<label class="service-clear"><input type="checkbox" name="hubPin">按角色固定旁白和主配角的样音</label>',
    '<label class="service-clear"><input type="checkbox" name="hubDirectory">从当前 Hub 音色库匹配独立参考音</label>',
    '<small class="reading-auto"></small>',
  ].join('')
  const rates = fishRateEditor(q, input, status)
  const first = input('mimoFirst')
  first.replaceChildren(...presets.mimo.voices.map((v) => new Option(v, v)))
  input('fishModel').replaceChildren(...presets.fish.models.map((id) => new Option(id, id)))
  const visible = (name, shown) => (input(name).closest('label').hidden = !shown)
  function designFields(enabled) {
    q('.service-fish-auto').hidden = !enabled
    for (const node of q('.service-fish-auto').querySelectorAll('input,select'))
      node.disabled = !enabled
  }
  function options() {
    const model = input('model').value
    const hub = input('protocol').value === 'hub'
    const custom = input('protocol').value === 'custom'
    const fish =
      input('protocol').value === 'fish' &&
      input('fishMode').value === 'id' &&
      input('autoCast').checked
    const design = fish && input('autoDesign').checked
    visible('autoDesign', fish)
    designFields(design)
    const canDescribe =
      custom ||
      design ||
      model === mimoDesign ||
      (hub && ['breeze-tts', 'omnivoice', 'qwen3_tts_voicedesign'].includes(model))
    const canPin = hub && ['breeze-tts', 'omnivoice', 'irodori_tts'].includes(model)
    const directory =
      hub && ['reference', 'single'].includes(hubModels.find((m) => m.id === model)?.type)
    visible('hubDirectory', directory && input('autoCast').checked)
    visible('describe', canDescribe && input('autoCast').checked)
    visible('hubPin', canPin && input('autoCast').checked)
    q('.reading-auto').textContent = !input('autoCast').checked
      ? ''
      : custom
        ? '按所填 ID 依次分配。模板可用 {{role}} 区分角色。仅使用 {{prompt}} 或 {{style}} 时可拟写并发送声音描述。逐句设置优先，生成描述及制样均需确认。'
        : directory && input('hubDirectory').checked
          ? '先确认查询音色库，再在本机按角色和别名、性别与说话风格匹配。仅选用有权用于该书的声音。'
          : canDescribe || canPin
            ? '新角色可按人物资料分配不同声线。私有录音不参与角色描述，发送资料与制样前会先确认。'
            : '优先使用配置内的不同声音。需要样音的服务，可在「独立制样」记住来源，缺少样音时逐人确认制样。已绑定和已有录音的角色保持不变。'
  }
  function use(protocol, config = {}, preserve = false) {
    const fish = protocol === 'fish',
      mimo = protocol === 'mimo'
    box.hidden = !fish && !mimo && protocol !== 'hub' && protocol !== 'custom'
    rates.use(fish ? config : null, preserve)
    if (box.hidden) return designFields(false)
    visible('mimoMode', mimo)
    visible('direction', mimo)
    visible('fishMode', fish)
    visible('fishModel', fish)
    visible('mimoFirst', mimo && config.model === mimoPreset)
    const model = config.model
    input('autoCast').checked = !!config.autoCast
    input('autoDesign').checked = fish && !!config.autoDesign
    input('designRank').value = config.designRank ?? 1
    input('designLimit').value = config.designLimit ?? 10
    input('fishDesignPrice').value = fish ? (config.designPrice ?? '') : ''
    input('registerPrice').value = fish ? (config.registerPrice ?? '') : ''
    input('describe').checked = !!config.describe
    input('hubPin').checked = !!config.hubPin
    input('hubDirectory').checked = config.hubDirectory ?? true
    let note = ''
    if (mimo) {
      const preset = model === mimoPreset
      const design = model === mimoDesign
      input('mimoMode').value = model
      input('model').value = model
      input('direction').value = config.direction || ''
      const voices =
        config.voices ||
        (preset ? presets.mimo.voices : [design ? '温润沉稳，吐字清晰，语速适中' : '参考音 1'])
      first.value = preset ? voices[0] : presets.mimo.voices[0]
      input('voices').value = voices.join(design ? '\n' : ', ')
      q('.service-voice-label').textContent = preset
        ? '可选预置音色'
        : design
          ? '各音色的声音描述，每行一条'
          : '本机音色别名，多个用逗号或换行分隔'
      note = preset
        ? '支持四种中文和四种英文预置音色。'
        : design
          ? '每次合成发送声音描述和朗读稿，音色可能有变化。可在「独立制样」生成固定样音供其他配置使用。'
          : '先保存，在「独立制样」绑定获授权的 2 至 20 秒 WAV。随朗读稿发送样音，不创建私有音色。'
    } else if (fish) {
      const inline = config.fishInline === true
      input('fishMode').value = inline ? 'ref' : 'id'
      input('model').readOnly = true
      input('fishModel').value = input('model').value = model
      input('voices').required = inline
      input('voices').value = (config.voices || (inline ? ['参考音 1'] : [])).join(', ')
      q('.service-voice-label').textContent = inline
        ? '本机音色别名，多个用逗号或换行分隔'
        : '音色 ID（可选）· 首个用于旁白，多个用逗号或换行分隔'
      resetFinder(inline ? '' : 'fish')
      q('.service-fish-actions').hidden = inline
      note = inline
        ? '连接时仅核对合成权限。保存后在「独立制样」绑定有权使用的 WAV 与逐字原文。合成时提交样音和原文，不注册私有音色。'
        : '留空时先查中文旁白，再查中文和全部公用音色。连接时核对密钥权限，不合成样句。'
      note += model.endsWith('-free')
        ? '免费试用可能存在用量限制。'
        : '请按当前模型实际费率填写每万字节价格。'
    }
    q('.reading-note').textContent = note
    q('.reading-note').hidden = !note
    options()
  }
  function switchMode() {
    const protocol = input('protocol').value
    const fish = protocol === 'fish'
    const model = fish ? input('fishModel').value : input('mimoMode').value
    use(
      protocol,
      {
        model,
        fishInline: input('fishMode').value === 'ref',
        direction: input('direction').value,
        autoCast: input('autoCast').checked,
        describe: input('describe').checked,
        ...(fish
          ? {
              designPrice: input('fishDesignPrice').value,
              registerPrice: input('registerPrice').value,
              designRank: input('designRank').value,
              designLimit: input('designLimit').value,
            }
          : {}),
      },
      fish,
    )
    if (!fish) input('price').value = ''
    status('已切换模式，请核对音色和单价。保存后生效。')
  }
  input('fishMode').onchange = input('mimoMode').onchange = switchMode
  input('fishModel').onchange = () => {
    input('model').value = input('fishModel').value
    rates.switch(input('model').value)
    if (input('model').value.endsWith('-free')) input('autoDesign').checked = false
    options()
    status('请确认当前模型的单价与可用音色。')
  }
  first.onchange = () => {
    const rest = input('voices')
      .value.split(/[,，\n]/)
      .map((s) => s.trim())
      .filter((v) => v && v !== first.value)
    input('voices').value = [first.value, ...rest].join(', ')
  }
  input('autoCast').onchange =
    input('autoDesign').onchange =
    input('hubDirectory').onchange =
      options
  input('hubModel').addEventListener('change', options)
  return {
    use,
    fishQuote: rates.quote,
    fields: () => ({
      ...(input('protocol').value === 'fish' ? rates.fields() : {}),
      autoCast: input('autoCast').checked,
      hubPin: input('hubPin').checked,
      hubDirectory: input('hubDirectory').checked,
      describe: input('describe').checked,
      direction: input('direction').value.trim(),
      fishInline: input('fishMode').value === 'ref',
      ...(q('.service-fish-auto').hidden
        ? {}
        : {
            autoDesign: true,
            designRank: Number(input('designRank').value),
            designLimit: input('designLimit').valueAsNumber,
            designPrice: input('fishDesignPrice').valueAsNumber,
            registerPrice: input('registerPrice').valueAsNumber,
          }),
    }),
  }
}
