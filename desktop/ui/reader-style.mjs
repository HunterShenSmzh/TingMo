import { panel, textButton } from './dialog.mjs'
import {
  activeProfile,
  appearanceMode,
  applyStyle,
  checkProfile,
  checkProfiles,
  currentSlot,
  defaultProfile,
  fieldSpec,
  fontKeys,
  mergeThemes,
  papers,
} from './reader-theme.mjs'
import { backgroundOf, fontOf, readerAsset } from './reader-layout.mjs'

const call = (name, params) => window.tingmo.call(name, params)
const fontNames = ['系统', '宋体', '黑体', '等宽', '本地字体']
const tipNames = ['空白', '书名', '章节', '时间', '电量', '页码', '全书进度', '本章字数']
const speakerChoices = [
  ['off', '隐藏'],
  ['roles', '仅人物'],
  ['all', '人物和旁白'],
]
export function installStylePanel({ prefs, guard, savePrefs, notify, onApplied }) {
  const q = (s) => document.querySelector(s)
  const quick = q('.type')
  const entry = textButton(
    '阅读样式',
    guard(() => {
      quick.hidden = true
      q('.font').setAttribute('aria-expanded', 'false')
      return open()
    }),
  )
  entry.className = 'readerStyleQuick'
  quick.append(entry)
  const fonts = q('[data-pref=font]')
  for (const i of [0, 3, 4]) fonts.add(new Option(fontNames[i], fontKeys[i]))
  const size = q('[data-pref=size]')
  size.min = '12'
  size.max = '44'
  q('[data-pref=paper] [value=default]').textContent = '使用阅读样式'
  const button = textButton('阅读样式与主题库', guard(open))
  button.className = 'readerStyleOpen'
  const row = document.createElement('label')
  const speakers = document.createElement('select')
  speakers.dataset.pref = 'readerSpeaker'
  for (const [value, name] of speakerChoices) speakers.add(new Option(name, value))
  row.append('标注说话人', speakers)
  fonts.closest('.sheet').append(row, button)

  async function open() {
    const dark = getComputedStyle(q('#tm-afterglow')).colorScheme === 'dark'
    const system = matchMedia('(prefers-color-scheme: dark)')
    let current = activeProfile(prefs, dark)
    let slot = current.display.theme,
      day = currentSlot({ ...prefs, readerMode: 'day' }, dark),
      night = currentSlot({ ...prefs, readerMode: 'night' }, dark)
    let mode = appearanceMode(prefs),
      shared = prefs.readerStyle?.shared !== false,
      speaker = prefs.readerSpeaker || 'off'
    if (slot !== currentSlot(prefs, dark)) {
      mode = slot < 5 ? 'day' : 'night'
      if (slot < 5) day = slot
      else night = slot
    }
    const slots = { ...prefs.readerStyle?.slots }
    let fontId = prefs.readerAssetFont || '',
      paperId = prefs.readerAssetPaper || '',
      imageURL,
      themes = []
    const p = panel(
      '阅读样式',
      '<div class="themePreview"><h3>第一章　山间来信</h3><p>一阵清风掠过松林，窗边的信笺微微颤动。</p><p>“今天出发吗？”她望向山脚的车站。</p></div>' +
        '<div class="themeTabBar"></div><section class="themeControls"></section><p role="status" class="themeStatus"></p>',
      '应用样式',
    )
    p.el.classList.add('readerStyle')
    const get = p.get,
      controls = get('.themeControls'),
      preview = get('.themePreview'),
      status = get('.themeStatus')
    let tab = 0
    const tabs = ['纸张', '文字', '边距与标题', '页眉页脚', '主题库']
    const action = (fn) => async () => {
      p.error('')
      p.busy(true)
      try {
        await fn()
      } catch (e) {
        p.error(e.message || '操作未完成。')
      } finally {
        p.busy(false)
      }
    }
    for (const [i, name] of tabs.entries()) {
      const b = textButton(name, () => {
        tab = i
        draw()
      })
      b.dataset.tab = i
      get('.themeTabBar').append(b)
    }
    function refresh() {
      const d = current.display
      preview.style.backgroundColor = current.paper
      preview.style.backgroundImage = backgroundOf(current, imageURL)
      preview.style.color = current.ink
      preview.style.font = fontOf(d)
      preview.style.letterSpacing = d.letter / 100 + 'em'
      preview.style.padding =
        d.top + 12 + 'px ' + (d.right + 14) + 'px ' + (d.bottom + 12) + 'px ' + (d.left + 14) + 'px'
      const heading = get('h3')
      heading.hidden = d.title === 2
      heading.style.fontSize = d.size + d.titleSize + 'px'
      heading.style.textAlign = d.title === 1 ? 'center' : 'left'
      heading.style.margin = d.aboveTitle + 'px 0 ' + d.belowTitle + 'px'
      for (const el of preview.querySelectorAll('p')) {
        el.style.textIndent = d.indent + 'em'
        el.style.marginBottom = d.paragraph + 'px'
        el.style.textDecoration = d.underline ? 'underline' : 'none'
        el.style.textAlign = d.justify ? 'justify' : 'start'
      }
      get('.submit').disabled = current.ink.toLowerCase() === current.paper.toLowerCase()
      if (get('.submit').disabled) p.error('请使用不同的纸张和文字颜色。')
      else p.error('')
    }
    function loadProfile(value, setMode = true) {
      slots[slot] = structuredClone(current)
      current = structuredClone(value)
      slot = current.display.theme
      if (slot < 5) day = slot
      else night = slot
      if (
        setMode &&
        slot !==
          currentSlot(
            { ...prefs, readerMode: mode, readerDay: day, readerNight: night },
            system.matches,
          )
      )
        mode = slot < 5 ? 'day' : 'night'
      draw()
    }
    function choose(index, setMode = true) {
      if (index === slot) return draw()
      const next = slots[index] ? checkProfile(slots[index]) : activeProfile(prefs, dark, index)
      if (shared) next.display = { ...current.display, theme: index, image: next.display.image }
      loadProfile(next, setMode)
    }
    function label(text, el) {
      const wrapper = document.createElement('label')
      wrapper.append(text, el)
      controls.append(wrapper)
    }
    function select(text, key, values, value, change) {
      const el = document.createElement('select')
      el.name = key
      for (const [i, option] of values.entries()) {
        const [id, title] = Array.isArray(option) ? option : [String(i), option]
        el.add(new Option(title, id))
      }
      el.value = value
      el.onchange = () => {
        change(el.value)
        refresh()
      }
      label(text, el)
    }
    function toggle(text, key, value, change) {
      const el = document.createElement('input')
      el.name = key
      el.type = 'checkbox'
      el.checked = value
      el.onchange = () => {
        change(el.checked)
        refresh()
      }
      label(text, el)
    }
    function adjust(text, key, values) {
      const d = current.display
      const set = (v) => {
        d[key] = v
      }
      if (values) return select(text, key, values, d[key], (v) => set(+v))
      if (typeof fieldSpec[key] === 'boolean') return toggle(text, key, d[key], set)
      const [min, max] = fieldSpec[key]
      const row = document.createElement('span'),
        slider = document.createElement('input'),
        out = document.createElement('output')
      row.className = 'readerRange'
      slider.name = key
      slider.type = 'range'
      slider.min = min
      slider.max = max
      slider.value = d[key]
      out.textContent = slider.value
      slider.oninput = () => {
        set(slider.valueAsNumber)
        out.textContent = slider.value
        refresh()
      }
      row.append(slider, out)
      label(text, row)
    }
    function buttons(...items) {
      const line = document.createElement('div')
      line.className = 'themeActions'
      for (const [text, fn, name] of items) {
        const b = textButton(text, fn)
        if (name) b.className = name
        line.append(b)
      }
      controls.append(line)
    }
    function hint(text) {
      const p = document.createElement('p')
      p.textContent = text
      p.className = 'muted'
      controls.append(p)
    }
    function pick(kind) {
      return action(async () => {
        const item = await readerAsset(kind, null, document, true)
        if (!item) return
        if (kind === 'font') {
          fontId = item.id
          current.display.font = 4
        } else {
          paperId = item.id
          imageURL = item.url
          current.display.image = true
        }
        draw()
        status.textContent = '已导入本地资源，点击「应用样式」开始使用。'
      })
    }
    function paperTab() {
      select(
        '全局日夜模式',
        'mode',
        [
          ['auto', '跟随系统'],
          ['day', '固定日间'],
          ['night', '固定夜间'],
        ],
        mode,
        (v) => {
          mode = v
          choose(
            currentSlot(
              { ...prefs, readerMode: mode, readerDay: day, readerNight: night },
              system.matches,
            ),
            false,
          )
        },
      )
      const swatches = document.createElement('div')
      swatches.className = 'paperChips'
      for (const [i, [name, paper, ink]] of papers.entries()) {
        const b = textButton(name, () => choose(i))
        b.dataset.paper = i
        b.setAttribute('aria-pressed', slot === i)
        b.style.background = slots[i]?.paper || paper
        b.style.color = slots[i]?.ink || ink
        swatches.append(b)
      }
      controls.append(swatches)
      for (const [key, name] of [
        ['paper', '纸张颜色'],
        ['ink', '文字颜色'],
      ]) {
        const el = document.createElement('input')
        el.name = key
        el.type = 'color'
        el.value = current[key]
        el.oninput = () => {
          current[key] = el.value
          refresh()
        }
        label(name, el)
      }
      toggle('所有纸张共用排版', 'shared', shared, (v) => {
        shared = v
      })
      buttons(
        ['导入背景图片', pick('paper')],
        [
          '恢复本纸张配色',
          () => {
            const original = defaultProfile(slot)
            current.paper = original.paper
            current.ink = original.ink
            current.display.image = false
            draw()
          },
        ],
      )
      if (paperId) {
        adjust('使用背景图片', 'image')
        adjust('图片不透明度 %', 'opacity')
      }
      hint('分别选择日间和夜间纸张，再选「随窗口明暗」即可自动切换。')
    }
    function fontTab() {
      adjust('字体', 'font', fontNames)
      adjust('字号', 'size')
      adjust('字重', 'weight', ['常规', '加粗', '细体'])
      adjust('字间距 %', 'letter')
      adjust('行间距', 'line')
      adjust('段间距', 'paragraph')
      adjust('首行缩进 · 字', 'indent')
      adjust('两端对齐', 'justify')
      adjust('文字下划线', 'underline')
      adjust('分页时底部对齐', 'bottomAlign')
      adjust('简繁转换 · 仅显示', 'transform', ['原文', '转简体', '转繁体'])
      select('标注说话人', 'speaker', speakerChoices, speaker, (v) => {
        speaker = v
      })
      adjust('翻页方式', 'turn', ['覆盖', '平移', '仿真', '上下滚动', '无动画'])
      buttons(['导入本地字体 · TTF / OTF / TTC', pick('font')])
      if (!fontId && current.display.font === 4) hint('尚未导入字体，将使用系统字体。')
    }
    function marginTab() {
      for (const [key, text] of [
        ['left', '左边距'],
        ['right', '右边距'],
        ['top', '上边距'],
        ['bottom', '下边距'],
      ])
        adjust(text, key)
      adjust('章节标题', 'title', ['靠左', '居中', '隐藏'])
      adjust('标题增大', 'titleSize')
      adjust('标题上间距', 'aboveTitle')
      adjust('标题下间距', 'belowTitle')
    }
    function tipsTab() {
      for (const [side, name] of [
        ['top', '页眉'],
        ['bottom', '页脚'],
      ]) {
        adjust('显示' + name, 'show' + side)
        for (const [i, label] of ['左', '中', '右'].entries())
          adjust(name + ' · ' + label, side + i, tipNames)
        adjust(name + '分隔线', 'line' + side)
        adjust('水平边距', 'margin' + side)
        adjust('垂直边距', 'space' + side)
      }
    }
    async function saveLibrary(list) {
      const validated = checkProfiles(list)
      await call('workState', { name: 'themes', data: { themes: validated } })
      themes = validated
      draw()
    }
    function libraryTab() {
      const input = document.createElement('input')
      input.name = 'name'
      input.maxLength = 36
      input.value = current.name
      input.required = true
      input.oninput = () => {
        current.name = input.value
      }
      label('主题名称', input)
      buttons(
        [
          '保存为新主题',
          action(async () => {
            const next = checkProfile({ ...current, name: input.value.trim() })
            await saveLibrary([...themes, next])
            status.textContent = '已保存到主题库。'
          }),
          'saveReaderTheme',
        ],
        [
          '导入 JSON',
          action(async () => {
            const incoming = await call('readerFiles', { action: 'readThemes' })
            if (!incoming) return
            const before = themes.length
            await saveLibrary(mergeThemes(themes, incoming))
            status.textContent = '新增 ' + (themes.length - before) + ' 套主题。'
          }),
          'importReaderThemes',
        ],
        [
          '导出主题库',
          action(async () => {
            const result = await call('readerFiles', { action: 'saveThemes', themes })
            if (result) status.textContent = '已导出 ' + result.count + ' 套主题。'
          }),
          'exportReaderThemes',
        ],
      )
      hint('与听墨手机版共用主题 JSON。仅交换配色和排版，字体和图片需单独导入。')
      for (const [index, item] of themes.entries()) {
        const row = document.createElement('div')
        row.className = 'themeLibraryItem'
        const chip = textButton(item.name, () => {
          loadProfile(item)
          status.textContent = '正在预览《' + item.name + '》，点击「应用样式」生效。'
        })
        chip.style.backgroundColor = item.paper
        chip.style.color = item.ink
        chip.className = 'themeRecall'
        const replace = textButton('更新', () => confirm('更新', item, index))
        const remove = textButton('移除', () => confirm('移除', item, index))
        row.append(chip, replace, remove)
        controls.append(row)
      }
      function confirm(verb, item, index) {
        const dialog = panel(verb + '主题？', '<p></p>', verb)
        dialog.get('p').textContent =
          verb === '移除'
            ? '从主题库移除《' + item.name + '》，已应用的阅读样式保持不变。'
            : '用当前预览替换《' + item.name + '》。'
        dialog.submit(async () => {
          const list = [...themes]
          if (verb === '移除') list.splice(index, 1)
          else list[index] = { ...current, name: input.value.trim() }
          await saveLibrary(list)
        })
      }
    }
    function draw() {
      status.textContent = ''
      controls.replaceChildren()
      for (const [i, b] of [...get('.themeTabBar').children].entries())
        b.setAttribute('aria-pressed', i === tab)
      ;[paperTab, fontTab, marginTab, tipsTab, libraryTab][tab]()
      refresh()
    }
    p.submit(async () => {
      if (current.ink.toLowerCase() === current.paper.toLowerCase())
        throw Error('请选择不同的纸张和文字颜色。')
      const next = applyStyle(
        prefs,
        { ...current, name: current.name.trim() || papers[slot][0] },
        { shared, mode, speaker, fontId, paperId, day, night, slots },
      )
      const before = structuredClone(prefs)
      Object.assign(prefs, next)
      try {
        await savePrefs()
      } catch (e) {
        Object.assign(prefs, before)
        throw e
      }
      await onApplied()
      notify('阅读样式已应用。')
    })
    draw()
    p.busy(true)
    try {
      const saved = await call('workState', { name: 'themes' })
      themes = checkProfiles(saved.themes || [])
      if (paperId) imageURL = (await readerAsset('paper', paperId, document))?.url
      if (fontId) await readerAsset('font', fontId, document)
      refresh()
    } catch (e) {
      p.error(e.message || '本地资源不可用。')
    } finally {
      p.busy(false)
    }
  }
}
