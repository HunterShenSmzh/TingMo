import { panel, textButton } from './dialog.mjs'
import { textEncodings } from './library-encodings.mjs'

const call = (book, action, extra = {}) =>
  window.tingmo.call('textTools', { book: book.id, chapter: book.chapter || 1, action, ...extra })
const stages = [
  ['章节标题', 8, 'title'],
  ['屏幕显示', 1, 'display'],
  ['模型标记', 2, 'analysis'],
  ['语音稿', 4, 'voice'],
]
const flagNames = (flags) =>
  stages
    .filter(([, bit]) => flags & bit)
    .map(([name]) => name)
    .join('、')
function action(p, fn) {
  return async () => {
    p.busy(true)
    p.error('')
    try {
      await fn()
    } catch (e) {
      p.error(e.message || '操作未完成。')
    } finally {
      p.busy(false)
    }
  }
}
export function ruleSeed(text = '') {
  return {
    pattern: text.slice(0, 160).replace(/[\uD800-\uDBFF]$/, ''),
    replacement: '',
    flags: 1 | 2 | 4,
  }
}
function editRule(initial, done, seed) {
  const p = panel(
    initial ? '编辑净化规则' : '新增净化规则',
    '<label>匹配内容<textarea name="pattern" rows="2" maxlength="160" required placeholder="广告文字或表达式"></textarea></label>' +
      '<label>替换为<input name="replacement" maxlength="160" placeholder="留空即移除"></label>' +
      '<label>使用受限正则<input type="checkbox" name="regex"></label>' +
      '<p class="muted">按匹配顺序替换。正则可用 $1 至 $9 引用捕获组，禁止匹配空文本，不支持环视或表达式中的反向引用。</p>' +
      '<div class="ruleStages"></div><label>启用此规则<input type="checkbox" name="enabled"></label>',
    '加入列表',
  )
  const rule = initial || ruleSeed(seed)
  for (const key of ['pattern', 'replacement']) p.get('[name=' + key + ']').value = rule[key]
  p.get('[name=regex]').checked = !!(rule.flags & 16)
  p.get('[name=enabled]').checked = !(rule.flags & 32)
  for (const [name, bit] of stages) {
    const label = document.createElement('label')
    const input = document.createElement('input')
    input.type = 'checkbox'
    input.name = 'stage' + bit
    input.checked = !!(rule.flags & bit)
    label.append(name, input)
    p.get('.ruleStages').append(label)
  }
  p.submit((values) => {
    const flags = stages.reduce((sum, [, bit]) => (values['stage' + bit] ? sum | bit : sum), 0)
    if (!flags || !values.pattern.trim()) throw Error('请输入匹配内容并勾选作用范围。')
    done({
      pattern: values.pattern,
      replacement: values.replacement,
      flags: flags | (values.regex ? 16 : 0) | (values.enabled ? 0 : 32),
    })
  })
}
export async function rulePanel(book, { notify, canUpdateBook, refresh, selectedText }) {
  const globalOnly = book.id === 0
  const plan = await call(book, 'list')
  const p = panel(
    globalOnly ? '全局净化规则' : '净化规则',
    '<p class="muted ruleBook"></p><label>本书启用净化<input name="enabled" type="checkbox"></label>' +
      '<div class="themeActions"><button type="button" data-rule-scope="local">本书</button><button type="button" data-rule-scope="global">全局</button><button type="button" class="ruleAdd">新增规则</button></div>' +
      '<div class="ruleList"></div><p class="muted">先处理全局，再处理本书。原文和搜索位置保持不变。语音规则按句生效，手写朗读稿优先，已有录音需主动重配。</p>' +
      '<div class="themeActions"><label>预览章节<input name="chapter" type="number" min="1"></label><button type="button" class="rulePreview">预览本章</button></div>' +
      '<div class="ruleExamples" hidden></div>',
    '保存规则',
  )
  p.el.classList.add('rulePanel')
  const q = p.get,
    output = q('.ruleExamples'),
    chapter = q('[name=chapter]')
  q('.ruleBook').textContent = globalOnly
    ? '用于本机已启用净化的书籍。'
    : '《' + book.title + '》 · 全 ' + book.count + ' 章'
  let sample
  if (globalOnly) {
    q('[data-rule-scope=local]').hidden = true
    q('[name=enabled]').closest('label').hidden = true
    chapter.closest('label').hidden = true
    const label = document.createElement('label')
    label.textContent = '试验文字'
    sample = document.createElement('textarea')
    sample.name = 'sample'
    sample.rows = 3
    sample.maxLength = 2000
    sample.placeholder = '可粘贴标题和正文，首行也用于预览标题规则。文字不会保存。'
    sample.oninput = () => {
      output.hidden = true
    }
    label.append(sample)
    chapter.closest('.themeActions').before(label)
    q('.rulePreview').textContent = '预览效果'
  }
  q('[name=enabled]').checked = plan.enabled
  q('[name=enabled]').onchange = (e) => {
    plan.enabled = e.target.checked
    output.hidden = true
  }
  chapter.max = globalOnly ? 1 : book.count
  chapter.value = book.chapter || 1
  chapter.oninput = () => {
    output.hidden = true
  }
  let scope = globalOnly ? 'global' : 'local'
  for (const b of p.el.querySelectorAll('[data-rule-scope]'))
    b.onclick = () => {
      scope = b.dataset.ruleScope
      draw()
    }
  function draw() {
    output.hidden = true
    for (const b of p.el.querySelectorAll('[data-rule-scope]')) {
      const name = b.dataset.ruleScope
      b.textContent = (name === 'local' ? '本书' : '全局') + ' · ' + plan[name].length
      b.setAttribute('aria-pressed', name === scope)
    }
    const rows = plan[scope]
    const list = q('.ruleList')
    list.replaceChildren()
    if (!rows.length)
      list.textContent = scope === 'global' ? '尚未设置全局规则。' : '本书暂无独立规则。'
    rows.forEach((rule, index) => {
      const el = document.createElement('div')
      const title = textButton(rule.pattern + ' → ' + (rule.replacement || '移除'), () =>
        editRule(rule, (value) => {
          rows[index] = value
          draw()
        }),
      )
      const detail = document.createElement('small')
      detail.textContent = (rule.flags & 16 ? '正则 · ' : '') + flagNames(rule.flags)
      title.append(detail)
      title.className = 'ruleEdit'
      const toggle = textButton(rule.flags & 32 ? '启用' : '停用', () => {
        rule.flags ^= 32
        draw()
      })
      el.append(title, toggle)
      for (const delta of [-1, 1]) {
        const move = textButton(delta === 1 ? '↓' : '↑', () => {
          rows.splice(index, 1)
          rows.splice(index + delta, 0, rule)
          draw()
        })
        move.disabled = index + delta < 0 || index + delta >= rows.length
        move.setAttribute('aria-label', (delta === 1 ? '下移' : '上移') + rule.pattern)
        el.append(move)
      }
      el.append(
        textButton('移除', () => {
          rows.splice(index, 1)
          draw()
        }),
      )
      list.append(el)
    })
  }
  function addRule(seed) {
    if (plan[scope].length >= 100) return p.error('每个范围最多 100 条规则。')
    const rows = plan[scope]
    editRule(
      null,
      (rule) => {
        rows.push(rule)
        draw()
      },
      seed,
    )
  }
  q('.ruleAdd').onclick = () => addRule()
  function payload() {
    if (globalOnly) return { ...plan, sample: sample.value }
    if (!chapter.checkValidity() || !Number.isInteger(chapter.valueAsNumber))
      throw Error('请填写有效的章节编号。')
    return { ...plan, chapter: chapter.valueAsNumber }
  }
  q('.rulePreview').onclick = action(p, async () => {
    const result = await call(book, 'preview', payload())
    output.replaceChildren()
    for (const [name, , key] of [['原文', 0, 'raw'], ...stages]) {
      const text = document.createElement('p'),
        label = document.createElement('strong')
      label.textContent = name
      text.textContent =
        key === 'title'
          ? result.rawTitle + ' → ' + (result.title || result.rawTitle)
          : result[key] || '（空）'
      output.append(label, text)
    }
    output.hidden = false
    output.scrollIntoView({ block: 'nearest' })
  })
  p.submit(async () => {
    if (canUpdateBook && !(await canUpdateBook(book.id))) {
      p.error('请先停止播放和制作，保存当前编辑。')
      return false
    }
    await call(book, 'save', payload())
    p.close()
    await refresh(book.id)
    notify('规则已保存，原文和已有录音未更改。')
  })
  draw()
  if (selectedText) addRule(selectedText)
}

export function refinePanel(book, { notify, refresh }) {
  const p = panel(
    '重新分章',
    '<p class="muted">识别整行章名，预览后另存为新书。原书的目录、进度、台本和录音保持原样。新书不复制已有录音。</p>' +
      '<label>新书名<input name="title" required maxlength="160"></label><label>文本编码<select name="encoding"></select></label>' +
      '<label>整行表达式<input name="pattern" maxlength="160" placeholder="留空使用自动识别"></label>' +
      '<div class="themeActions"><button type="button" class="refineSample">填入章名示例</button><button type="button" class="refinePreview">预览目录</button></div>' +
      '<p role="status" class="refineSummary"></p><div class="refineExamples"></div>',
    '另存为新书',
  )
  p.el.classList.add('rulePanel', 'refinePanel')
  const q = p.get,
    encoding = q('[name=encoding]'),
    pattern = q('[name=pattern]')
  q('[name=title]').value = Array.from(book.title).slice(0, 76).join('') + ' · 重排'
  for (const value of textEncodings) encoding.add(new Option(value, value))
  if (book.format.includes('粘贴')) encoding.disabled = true
  let token
  const reset = () => {
    token = null
    q('.submit').disabled = true
    q('.refineSummary').textContent = ''
    q('.refineExamples').replaceChildren()
  }
  reset()
  p.get('form').oninput = reset
  q('.refineSample').onclick = () => {
    pattern.value = '^第[零〇一二三四五六七八九十百千万两0-9]+[章回卷节].*$'
    reset()
  }
  const payload = () => ({
    title: q('[name=title]').value.trim(),
    encoding: encoding.value,
    pattern: pattern.value,
  })
  q('.refinePreview').onclick = action(p, async () => {
    reset()
    q('.refineSummary').textContent = '正在核对原文和新目录…'
    const result = await call(book, 'refine', payload())
    q('.refineSummary').textContent =
      result.format +
      ' · 共 ' +
      result.count +
      ' 章' +
      (result.count > 80 ? '，预览前 80 章' : '') +
      (!result.original ? ' · 旧版未保留源文件，按现有章节还原。' : '') +
      (result.existing ? ' · 相同内容已在书架，无需重复另存。' : '')
    for (const row of result.entries) {
      const el = document.createElement('details')
      const title = document.createElement('summary')
      title.textContent = row.title + ' · ' + row.length + ' 字'
      const sample = document.createElement('p')
      sample.textContent = row.sample
      el.append(title, sample)
      q('.refineExamples').append(el)
    }
    token = result.token
    q('.submit').disabled = !!result.existing
  })
  p.submit(async () => {
    if (!token) throw Error('请先预览新目录。')
    const result = await call(book, 'refine', { ...payload(), token, save: true })
    await refresh(result.id)
    notify('已另存为新书 · 共 ' + result.count + ' 章')
  })
}
