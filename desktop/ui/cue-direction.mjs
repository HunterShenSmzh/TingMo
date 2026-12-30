import { languages } from './batch-plan.mjs'
import { textButton } from './dialog.mjs'

export const directionFields = `
<details class="cueDirection">
  <summary>注音、句中停顿与语速</summary>
  <div class="lineup">
    <label>语种<select name="lineLanguage"></select></label>
    <label>语速<select name="lineRate"></select></label>
  </div>
  <p class="muted">在下方最终朗读稿中选词注音，或将光标放在两字之间插入停顿。实际支持取决于所选引擎。</p>
  <textarea class="directText" aria-label="最终朗读稿" rows="3" readonly></textarea>
  <div class="lineup">
    <input aria-label="拼音" class="directPinyin" maxlength="128" placeholder="拼音，如 chong2 qing4">
    <button type="button" class="directWord">添加注音</button>
    <select aria-label="句中停顿秒数" class="directDuration"></select>
    <button type="button" class="directGap">加停顿</button>
  </div>
  <div class="directionChips"></div>
  <small role="status" class="directionStatus"></small>
</details>`

export function pronunciation(text, start, end, value) {
  const word = text.slice(start, end).trim()
  const pinyin = value.toLowerCase().replaceAll('ü', 'v').trim().replace(/\s+/g, ' ')
  if (
    !word ||
    word.length > 32 ||
    !/^([a-z]+[0-5]?)( [a-z]+[0-5]?)*$/.test(pinyin) ||
    pinyin.length > 128
  )
    throw Error('请选中要注音的词，按字填写拼音并用空格分开。')
  return { word, pinyin }
}

export function insertPause(text, offset, ms) {
  if (
    !Number.isInteger(offset) ||
    offset <= 0 ||
    offset >= text.length ||
    /[\uDC00-\uDFFF]/.test(text[offset]) ||
    ms < 100 ||
    ms > 900 ||
    ms % 100 !== 0
  )
    throw Error('请在朗读稿中点击要停顿的字间位置。')
  return { offset, ms }
}

export function cueDirection(draft, item) {
  const get = draft.get
  const control = get('.directText'),
    lang = get('[name=lineLanguage]'),
    rate = get('[name=lineRate]')
  const duration = get('.directDuration'),
    pinyin = get('.directPinyin'),
    note = get('.directionStatus')
  const saved = item.delivery || {}
  const gaps = new Map(),
    words = new Map()
  for (const [key, label] of Object.entries(languages))
    lang.add(new Option(key ? label : '自动', key))
  lang.value = saved.language || ''
  for (let i = 80; i <= 120; i++)
    if (i % 5 === 0 || i === saved.lineRate) rate.add(new Option(i + '%', String(i)))
  rate.value = String(saved.lineRate || 100)
  for (let i = 1; i < 10; i++) duration.add(new Option(i / 10 + ' 秒', String(i * 100)))
  duration.value = '300'
  for (const { offset, ms } of saved.pauses || []) gaps.set(offset, ms)
  for (const { word, pinyin } of saved.readings || []) words.set(word, pinyin)
  let previous = saved.text,
    text = ''
  function show() {
    const entries = []
    for (const [word, value] of words)
      entries.push(
        textButton(word + ' · ' + value + ' ×', () => {
          words.delete(word)
          show()
        }),
      )
    for (const [at, ms] of [...gaps].sort((a, b) => a[0] - b[0]))
      entries.push(
        textButton(
          '…' + Array.from(text.slice(0, at)).slice(-5).join('') + ' · ' + ms / 1000 + ' 秒 ×',
          () => {
            gaps.delete(at)
            show()
          },
        ),
      )
    get('.directionChips').replaceChildren(...entries)
  }
  function refresh(value) {
    text = value
    if (previous !== undefined && previous !== value && (gaps.size || words.size)) {
      gaps.clear()
      words.clear()
      note.textContent = '最终朗读稿已变更，请重新标注注音和停顿。'
    }
    previous = value
    if (control.value !== text) control.value = text
    show()
  }
  const action = (fn) => () => {
    try {
      note.textContent = ''
      fn()
      show()
    } catch (e) {
      note.textContent = e.message
    }
  }
  get('.directWord').onclick = action(() => {
    const row = pronunciation(text, control.selectionStart, control.selectionEnd, pinyin.value)
    if (words.size >= 10 && !words.has(row.word)) throw Error('每句最多 10 个注音。')
    words.set(row.word, row.pinyin)
    pinyin.value = ''
  })
  get('.directGap').onclick = action(() => {
    const row = insertPause(text, control.selectionEnd, Number(duration.value))
    if (gaps.size >= 32 && !gaps.has(row.offset)) throw Error('每句最多 32 处句中停顿。')
    gaps.set(row.offset, row.ms)
  })
  return {
    refresh,
    values() {
      const result = { language: lang.value }
      if (rate.value !== '100') result.lineRate = Number(rate.value)
      if (words.size || gaps.size) {
        result.text = text
        result.readings = [...words].map(([word, pinyin]) => ({ word, pinyin }))
        result.pauses = [...gaps]
          .sort((a, b) => a[0] - b[0])
          .map(([offset, ms]) => ({ offset, ms }))
      }
      return result
    },
  }
}
