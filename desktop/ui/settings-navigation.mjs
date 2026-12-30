import { icon } from './art.mjs'

// Only search the labels for available controls. Book names, voice catalogues,
// credentials, diagnosis output and past usage are never indexed.
const sections = [
  [
    'model',
    '模型与服务',
    'eq',
    'MOSS Fish DeepSeek MiMo Hub OpenAI 兼容 API 密钥 在线语音 同步 私有 公用 音色 额度 限额 账单 角色 费率 制样 请求超时 沉浸音效 声音混合 环境音 配乐 音乐 AI 编排',
    'violet',
  ],
  ['listen', '朗读与播放', 'phones', '朗读人 声音 连播 语速 音色', 'blue'],
  ['script', '台本与翻译', 'book', '剧本 复核 费用 上限 批量 导演 角色', 'rose'],
  ['look', '外观与动效', 'sun', '深色 浅色 封面 书架 黑暗 夜间', 'amber'],
  ['read', '阅读排版', 'book', '翻页 字体 背景 亮度 常亮 净化', 'mint'],
  ['audio', '音频与存储', 'audio', '录音 文件 MP3 WAV 压缩 采样率', 'violet'],
  ['tasks', '后台制作', 'history', '休眠 日志 任务 诊断', 'blue'],
  ['stats', '统计与用量', 'list', '阅读时长 用量 费用 模型 开销 清理 释放 压缩 账单', 'amber'],
  [
    'backup',
    '备份与迁移',
    'folder',
    '恢复 导入 导出 换机 手机 Android 安卓 密钥 服务配置 加密',
    'mint',
  ],
  ['privacy', '隐私保护', 'flag', 'Windows Hello 保护 锁 截图', 'rose'],
  ['about', '关于听墨', 'info', '版本 升级 软件更新 GitHub 仓库', 'slate'],
]

const normalized = (value) => value.normalize('NFKC').toLocaleLowerCase().trim()
const shortcuts = [
  ['.soundSetup', '沉浸音效 资源包 声音混合 环境音 配乐 音乐 AI 编排 音效缺口统计'],
  ['[data-service=speech]', 'moss tts fish 语音 声音 音色 公用 私有 同步 朗读人'],
  ['[data-service=chat]', 'deepseek 语言模型 标注 识别 翻译'],
  ['[data-service=budget]', '限额 额度 今日用量'],
  ['.service-policy-open', '角色 选声'],
  ['.service-profiles-open', '费率 常用配置'],
  ['.service-history-open', '账单 请求 明细'],
  ['.service-hub-open', 'hub'],
  ['.service-samples-open', '制样'],
  ['.restoreAndroid', '手机 android 安卓'],
  ['.restoreBackup', '恢复'],
  ['.makeBackup', '备份'],
  ['.changeLocation', '数据存放位置 迁移 路径 文件夹 目录 存储 磁盘 空间'],
  ['.statsClean', '清理 无引用'],
  ['.statsCompress', '压缩 mp3'],
  ['.globalRules', '净化'],
]
export function suggestedControls(query) {
  return query.trim()
    ? shortcuts.filter(([, tags]) => settingMatches(query, tags)).map(([selector]) => selector)
    : []
}
export function settingMatches(query, text) {
  const labels = normalized(text)
  return normalized(query)
    .split(/\s+/)
    .every((term) => labels.includes(term))
}

export function settingsNavigation(root, reduced) {
  const get = (s) => root.querySelector(s)
  const list = get('.prefs-grid')
  const search = get('.settingsSearch input')
  const nav = get('nav')
  const jump = get('.settingsJump')
  const empty = get('.settingsEmpty')
  const rules = get('.globalRules')
  if (rules) get('[data-category=read]').append(rules)
  let current = null,
    scheduled = false,
    target = null
  const rows = sections.map(([id, title, glyph, terms, tint]) => {
    const sheet = get('[data-category=' + id + ']')
    const button = document.createElement('button')
    const option = new Option(title, id)
    const labels = [...sheet.querySelectorAll(':scope > label, :scope > button')]
      .map((label) =>
        [...label.childNodes].map((c) => (c.nodeType === 3 ? c.textContent : '')).join(''),
      )
      .join(' ')
    sheet.id = 'setting-' + id
    sheet.setAttribute('aria-label', title)
    sheet.tabIndex = -1
    button.type = 'button'
    button.setAttribute('aria-controls', sheet.id)
    button.innerHTML = '<span class="navGlyph">' + icon(glyph, 15) + '</span>' + title
    button.dataset.tone = tint
    button.onclick = () => locate(id)
    nav.append(button)
    jump.add(option)
    list.append(sheet)
    const aliases = shortcuts
      .filter(([selector]) => sheet.querySelector(selector))
      .map(([, tags]) => tags)
      .join(' ')
    return { id, sheet, button, option, text: [title, terms, labels, aliases].join(' ') }
  })
  list.append(empty)
  function choose(row) {
    if (current === row) return
    current?.button.removeAttribute('aria-current')
    current = row
    if (!row) return
    row.button.setAttribute('aria-current', 'location')
    jump.value = row.id
    if (nav.clientHeight) row.button.scrollIntoView({ block: 'nearest' })
  }
  function locate(id) {
    const row = rows.find((r) => r.id === id && !r.sheet.hidden)
    if (!row) return
    const top =
      row.sheet.getBoundingClientRect().top - list.getBoundingClientRect().top + list.scrollTop
    row.sheet.focus({ preventScroll: true })
    const at = Math.max(0, Math.min(list.scrollHeight - list.clientHeight, top - 2))
    target = { row, at }
    list.scrollTo({ top: at, behavior: reduced() ? 'instant' : 'smooth' })
    choose(row)
  }
  function active() {
    scheduled = false
    if (root.hidden || !list.clientHeight) return
    if (target && !target.row.sheet.hidden && Math.abs(list.scrollTop - target.at) < 2) {
      choose(target.row)
      return
    }
    const visible = rows.filter((row) => !row.sheet.hidden)
    const edge = list.getBoundingClientRect().top + Math.min(105, list.clientHeight * 0.22)
    choose(
      list.scrollTop > 1 && Math.ceil(list.scrollTop + list.clientHeight) >= list.scrollHeight - 1
        ? visible.at(-1)
        : visible.findLast((row) => row.sheet.getBoundingClientRect().top <= edge) || visible[0],
    )
  }
  function refresh() {
    if (!scheduled) requestAnimationFrame(active)
    scheduled = true
  }
  function filter() {
    target = null
    for (const mark of root.querySelectorAll('.settingHit')) mark.classList.remove('settingHit')
    for (const selector of suggestedControls(search.value))
      get(selector)?.classList.add('settingHit')
    let count = 0
    for (const row of rows) {
      const show = settingMatches(search.value, row.text)
      row.button.hidden = row.sheet.hidden = row.option.hidden = !show
      if (show) count++
    }
    empty.hidden = !!count
    jump.disabled = !count
    list.scrollTop = 0
    active()
  }
  jump.onchange = () => locate(jump.value)
  search.addEventListener('input', filter)
  search.addEventListener('keydown', (e) => {
    if (e.isComposing) return
    if (e.key === 'Enter' && current) {
      e.preventDefault()
      const first = root.querySelector(
        '[data-category]:not([hidden]) .settingHit:not([hidden],:disabled)',
      )
      if (first) first.focus()
      else locate(current.id)
    }
    if (e.key === 'Escape') {
      e.preventDefault()
      search.value = ''
      filter()
    }
  })
  empty.querySelector('button').onclick = () => {
    search.value = ''
    filter()
    search.focus()
  }
  document.addEventListener('keydown', (e) => {
    if (
      !root.hidden &&
      !e.isComposing &&
      !document.querySelector('dialog[open]') &&
      (e.ctrlKey || e.metaKey) &&
      !e.shiftKey &&
      !e.altKey &&
      e.code === 'KeyF'
    ) {
      e.preventDefault()
      search.focus()
      search.select()
    }
  })
  list.addEventListener('scroll', refresh, { passive: true })
  for (const type of ['wheel', 'pointerdown', 'keydown'])
    list.addEventListener(
      type,
      () => {
        target = null
      },
      { passive: true },
    )
  new ResizeObserver(refresh).observe(list)
  new MutationObserver(() => {
    if (root.hidden && search.value) {
      search.value = ''
      filter()
    } else refresh()
  }).observe(root, { attributes: true, attributeFilter: ['hidden'] })
  choose(rows[0])
}
