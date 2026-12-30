import { deepSeekPreset, billingBand, bandNames } from './services-rates.mjs'

export const rateFields = [
  '<div class="service-bands" hidden>',
  '<label class="service-toggle"><input type="checkbox" name="timePrices">按北京时间分时计价</label>',
  '<small></small><div class="service-pair">',
  '<label>低谷输入（元）<input name="offPrice" type="number" min="0" max="1000000" step="any" required></label>',
  '<label>低谷输出（元）<input name="offOutputPrice" type="number" min="0" max="1000000" step="any" required></label>',
  '<label>低谷命中（元）<input name="offCachedPrice" type="number" min="0" max="1000000" step="any" placeholder="沿用低谷输入单价"></label>',
  '</div><button class="service-set-defaults">填入手机端预设费率</button>',
  '</div>',
].join('')
const prices = ['price', 'outputPrice', 'cachedPrice']
const offName = (k) => 'off' + k[0].toUpperCase() + k.slice(1)
export function rateEditor(q, field) {
  let protocol, model, automatic
  const block = q('.service-bands')
  const enabled = field('timePrices')
  function show() {
    const visible = protocol === 'deepseek' && !!deepSeekPreset(model)
    block.hidden = !visible
    const showOff = visible && enabled.checked
    for (const k of prices) field(offName(k)).disabled = !showOff
    block.querySelector('.service-pair').hidden = !showOff
    const band = billingBand({ protocol, model, offPeak: showOff })
    block.querySelector('small').textContent = showOff
      ? '当前为' +
        bandNames[band] +
        '。以上输入、输出与命中为高峰单价，下方另填低谷单价，均为每百万 Token 人民币。工作日 9–12 时、14–18 时为高峰，周末及手机端收录的 2026、2027 年节假日按低谷计。其他年份的工作日高峰暂按高峰单价估算。请求前按较高金额预留。'
      : '使用统一费率。可启用分时计价，或填入听墨手机版预设。请按账户账单核对。'
  }
  function fill(p, base) {
    for (const key of prices) {
      if (base) field(key).value = p[key] ?? ''
      field(offName(key)).value = p.offPeak?.[key] ?? ''
    }
    enabled.checked = !!p.offPeak
    show()
  }
  for (const key of [...prices, ...prices.map(offName)])
    field(key).addEventListener('input', () => {
      automatic = false
    })
  enabled.onchange = () => {
    automatic = false
    show()
  }
  block.querySelector('button').onclick = () => {
    const preset = deepSeekPreset(model)
    if (protocol === 'deepseek' && preset) {
      automatic = true
      fill(preset, true)
    }
  }
  return {
    load(p, useDefaults = false) {
      protocol = p?.protocol
      model = p?.model
      automatic = !!(useDefaults && protocol === 'deepseek' && deepSeekPreset(model))
      fill(automatic ? deepSeekPreset(model) : p || {}, automatic)
    },
    changeModel(value) {
      if (value === model) return
      model = value
      if (automatic && deepSeekPreset(model)) fill(deepSeekPreset(model), true)
      else show()
    },
    read() {
      if (block.hidden || !enabled.checked) return null
      const result = {}
      for (const key of prices) {
        const input = field(offName(key))
        if (!input.checkValidity()) throw new Error('请核对低谷费率，免费填 0。')
        if (input.value !== '') result[key] = input.valueAsNumber
      }
      return result
    },
  }
}
