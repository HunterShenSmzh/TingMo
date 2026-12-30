// Match the mobile client's local reference rates. The user confirms the
// exchange rate and can override each product before copying either price.
const rates = Object.freeze({
  's3-pro-free': 0,
  's2.1-pro-free': 0,
  's3-pro': 15,
  'drama-3': 50,
  's2.1-pro': 15,
  's2-pro': 15,
  'voice-design-1': 0.01,
})
const design = 'voice-design-1'
const bounded = (n) => Number.isFinite(n) && n >= 0 && n <= 1000000
export function fishRates(raw) {
  if (
    !raw ||
    typeof raw !== 'object' ||
    !(raw.exchange > 0) ||
    !bounded(raw.exchange) ||
    !raw.usd ||
    typeof raw.usd !== 'object' ||
    Array.isArray(raw.usd)
  )
    throw Error('请填写有效的美元兑人民币汇率。')
  const usd = {}
  for (const [key, value] of Object.entries(raw.usd)) {
    if (!Object.hasOwn(rates, key) || !bounded(value)) throw Error('请核对 Fish 模型与美元单价。')
    usd[key] = value
  }
  return { exchange: raw.exchange, usd }
}
export function convertFish(model, settings) {
  if (!Object.hasOwn(rates, model) || model === design) throw Error('请选择 Fish 朗读模型。')
  const { exchange, usd } = fishRates(settings)
  const amount = (id, per) => {
    const n = Number((((usd[id] ?? rates[id]) * exchange) / per).toPrecision(14))
    if (!bounded(n)) throw Error('折算后单价超出范围，请核对汇率和金额。')
    return n
  }
  return { price: amount(model, 100), designPrice: amount(design, 1) }
}

export const fishRateFields = [
  '<details class="fish-rates" hidden><summary>按美元费率折算</summary>',
  '<small>参考单价来自应用内置费率，可能与账号报价不同。请核对后填写汇率。不会联网取价。</small>',
  '<label>1 美元折合人民币（元）<input inputmode="decimal" name="fishExchange" placeholder="请手动填写"></label>',
  '<div class="service-pair">',
  '<label>每百万 UTF-8 字节（美元）<input inputmode="decimal" name="fishUsd"></label>',
  '<label>声音设计（美元／次）<input inputmode="decimal" name="fishDesignUsd"></label>',
  '</div><small class="fish-conversion"></small>',
  '<div class="service-pair"><button type="button" class="fish-use-price">填入朗读单价</button>',
  '<button type="button" class="fish-use-design">填入设计单价</button></div>',
  '<small>只替换点击的那项人民币单价。折算参数随服务保存，私有音色保存费请另填。</small></details>',
].join('')

export function fishRateEditor(q, input, status) {
  const number = (key) => {
    const value = input(key).value.trim()
    if (!/^(?:\d+(?:\.\d*)?|\.\d+)$/.test(value)) throw Error('请用数字填写汇率和两项美元单价。')
    return Number(value)
  }
  let model, stored
  const manual = new Map()
  function draft() {
    return fishRates({
      exchange: number('fishExchange'),
      usd: { ...stored?.usd, [model]: number('fishUsd'), [design]: number('fishDesignUsd') },
    })
  }
  function preview() {
    let valid = false
    const hint = q('.fish-conversion')
    try {
      const { price, designPrice } = convertFish(model, draft())
      hint.textContent =
        model + ' · 每万字节 ' + price + ' 元，声音设计每次 ' + designPrice + ' 元。'
      valid = true
    } catch (error) {
      hint.textContent = error.message
    }
    q('.fish-use-price').disabled = q('.fish-use-design').disabled = !valid
  }
  function apply(kind) {
    try {
      const settings = draft()
      const quote = convertFish(model, settings)
      const speech = kind === 'price'
      const field = input(speech ? 'price' : 'fishDesignPrice')
      field.value = speech ? quote.price : quote.designPrice
      field.dispatchEvent(new Event('input', { bubbles: true }))
      stored = settings
      status('已填入' + (speech ? '朗读' : '声音设计') + '单价，保存配置后生效。')
    } catch (error) {
      status(error.message, true)
    }
  }
  const show = () => {
    input('fishUsd').value = stored?.usd[model] ?? rates[model]
    input('fishDesignUsd').value = stored?.usd[design] ?? rates[design]
    input('fishExchange').value = stored?.exchange ?? ''
    preview()
  }
  for (const key of ['fishUsd', 'fishDesignUsd', 'fishExchange']) input(key).oninput = preview
  q('.fish-use-price').onclick = () => apply('price')
  q('.fish-use-design').onclick = () => apply('design')
  return {
    use(config, preserve = false) {
      q('.fish-rates').hidden = !config
      if (!config) return
      if (!preserve) {
        manual.clear()
        model = config.model
        stored = config.fishRates
        show()
      }
    },
    switch(next) {
      manual.set(model, input('price').value)
      model = next
      input('price').value = manual.get(model) ?? (model.endsWith('-free') ? '0' : '')
      show()
    },
    fields: () => (stored ? { fishRates: stored } : {}),
    quote() {
      const designPrice = input('fishDesignPrice').valueAsNumber
      const registerPrice = input('registerPrice').valueAsNumber
      return {
        designPrice: bounded(designPrice) ? designPrice : undefined,
        registerPrice: bounded(registerPrice) ? registerPrice : undefined,
      }
    },
  }
}
