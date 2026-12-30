// Mirrors the mobile tingmo-reader/1 interchange format. Only presentation fields cross devices.
export const themeFormat = 'tingmo-reader/1'
export const maxThemeBytes = 192 * 1024
export const papers = [
  ['米白', '#F7F2E6', '#342F29'],
  ['松绿', '#DCE9D8', '#233B30'],
  ['晴蓝', '#E0ECF6', '#293744'],
  ['淡粉', '#F4E5E1', '#452E31'],
  ['墨水屏', '#FFFFFF', '#101010'],
  ['夜读', '#151918', '#B4BCB7'],
  ['纯黑', '#000000', '#979797'],
]
export const fontKeys = ['system', 'serif', 'sans', 'mono', 'local']
export const faces = [
  'system-ui,sans-serif',
  '"Source Han Serif SC","Songti SC","SimSun",serif',
  '"Microsoft YaHei","PingFang SC",sans-serif',
  '"Cascadia Mono",Consolas,monospace',
  '"TingMoLocal",system-ui,sans-serif',
]
export const fieldSpec = {
  size: [12, 44, 21],
  weight: [0, 2, 0],
  font: [0, 4, 0],
  letter: [-5, 30, 1],
  line: [0, 32, 9],
  paragraph: [0, 40, 9],
  indent: [0, 4, 2],
  justify: true,
  bottomAlign: false,
  underline: false,
  title: [0, 2, 0],
  titleSize: [0, 16, 5],
  aboveTitle: [0, 56, 12],
  belowTitle: [0, 56, 20],
  left: [0, 68, 22],
  right: [0, 68, 22],
  top: [0, 72, 10],
  bottom: [0, 72, 10],
  turn: [0, 4, 0],
  split: false,
  transform: [0, 2, 0],
  theme: [0, 6, 0],
  image: false,
  opacity: [5, 100, 22],
}
for (const label of ['top', 'bottom']) {
  fieldSpec['show' + label] = true
  fieldSpec['line' + label] = false
  fieldSpec['margin' + label] = [0, 64, 22]
  fieldSpec['space' + label] = [0, 18, 8]
  for (const [i, choice] of (label === 'top' ? [2, 0, 3] : [6, 5, 4]).entries())
    fieldSpec[label + i] = [0, 7, choice]
}
export function defaultProfile(index = 0) {
  const [name, paper, ink] = papers[index]
  const display = Object.fromEntries(
    Object.entries(fieldSpec).map(([k, s]) => [k, typeof s === 'boolean' ? s : s[2]]),
  )
  return { name, paper, ink, display: { ...display, theme: index } }
}
const within = (v, spec) =>
  typeof spec === 'boolean'
    ? typeof v === 'boolean'
    : Number.isInteger(v) && v >= spec[0] && v <= spec[1]
const color = (v) => typeof v === 'string' && /^#[0-9a-f]{6}$/i.test(v)
const object = (v, size) =>
  v !== null && typeof v === 'object' && !Array.isArray(v) && Object.keys(v).length === size
export function checkProfile(profile) {
  if (
    !object(profile, 4) ||
    typeof profile.name !== 'string' ||
    !profile.name ||
    profile.name.length > 36 ||
    profile.name !== profile.name.trim() ||
    /[\p{Cc}\\/:*?"<>|]/u.test(profile.name)
  )
    throw Error('请使用 1 至 36 个字符的主题名，避开文件名特殊符号。')
  if (
    !color(profile.ink) ||
    !color(profile.paper) ||
    profile.ink.toLowerCase() === profile.paper.toLowerCase()
  )
    throw Error('请选择不同的纸张和文字颜色。')
  if (!object(profile.display, Object.keys(fieldSpec).length)) throw Error('主题排版字段不匹配。')
  const display = {}
  for (const [key, range] of Object.entries(fieldSpec)) {
    const v = profile.display[key]
    if (!within(v, range)) throw Error('主题排版参数 ' + key + ' 超出范围。')
    display[key] = v
  }
  return {
    name: profile.name,
    paper: profile.paper.toUpperCase(),
    ink: profile.ink.toUpperCase(),
    display,
  }
}
export function checkProfiles(themes) {
  if (!Array.isArray(themes) || themes.length > 40) throw Error('最多保存 40 套阅读主题。')
  const list = themes.map(checkProfile)
  if (new Set(list.map((t) => t.name)).size !== list.length) throw Error('主题名称重复，请先改名。')
  return list
}
export function decodeThemes(raw) {
  if (typeof raw !== 'string' || new TextEncoder().encode(raw).length > maxThemeBytes)
    throw Error('请选择不大于 192 KB 的主题文件。')
  let root
  try {
    root = JSON.parse(raw.replace(/^\ufeff/, ''))
  } catch {
    throw Error('主题文件格式错误，请检查 JSON。')
  }
  if (!object(root, 2) || root.format !== themeFormat) throw Error('请选择听墨阅读主题 JSON。')
  const themes = checkProfiles(root.themes)
  if (!themes.length) throw Error('文件中没有主题。')
  return themes
}
export function encodeThemes(themes) {
  const checked = checkProfiles(themes)
  if (!checked.length) throw Error('请先保存一套阅读主题。')
  const text = JSON.stringify({ format: themeFormat, themes: checked }, null, 2)
  if (new TextEncoder().encode(text).length > maxThemeBytes) throw Error('主题文件超过 192 KB。')
  return text
}
export function mergeThemes(existing, incoming) {
  const list = checkProfiles(existing)
  for (const theme of checkProfiles(incoming)) {
    if (list.some((t) => JSON.stringify(t) === JSON.stringify(theme))) continue
    let name = theme.name,
      n = 1
    while (list.some((t) => t.name === name)) {
      const suffix = ' (' + ++n + ')'
      name =
        theme.name
          .slice(0, 36 - suffix.length)
          .replace(/[\uD800-\uDBFF]$/u, '')
          .trimEnd() + suffix
    }
    list.push({ ...theme, name })
  }
  return checkProfiles(list)
}
export const clamp = (v, min, max) => Math.min(max, Math.max(min, v))
export const darkPaper = (paper) =>
  [0.2126, 0.7152, 0.0722].reduce(
    (total, w, i) => total + w * parseInt(paper.slice(1 + 2 * i, 3 + 2 * i), 16),
    0,
  ) < 136
export const weightOf = (display) => [400, 700, 300][display.weight]
export const lineHeight = (display) => display.size * 1.25 + display.line
export const lineUnits = (size, leading) => clamp(Math.round((leading - 1.25) * size), 0, 32)
export function currentSlot(prefs, dark) {
  const night = prefs.readerMode === 'night' || (prefs.readerMode !== 'day' && dark)
  return night
    ? within(prefs.readerNight, [5, 6])
      ? prefs.readerNight
      : 5
    : within(prefs.readerDay, [0, 4])
      ? prefs.readerDay
      : 0
}
export function appearanceMode(prefs) {
  if (prefs.readerMode === 'day' || prefs.readerMode === 'night') return prefs.readerMode
  return prefs.theme === 'light' ? 'day' : prefs.theme === 'dark' ? 'night' : 'auto'
}
export function sharedAppearance(mode) {
  return {
    theme: mode === 'night' ? 'dark' : mode === 'day' ? 'light' : 'system',
    readerMode: 'auto',
    paper: 'default',
  }
}
export function activeProfile(prefs, dark, which) {
  const classic =
    which == null
      ? {
          ivory: [0, '#F8EEDC', '#41372E'],
          mist: [1, '#E2EEE7', '#243D33'],
          night: [5, '#172338', '#D8E2FE'],
        }[prefs.paper]
      : null
  const slot = Array.isArray(classic) ? classic[0] : (which ?? currentSlot(prefs, dark))
  const result = defaultProfile(slot)
  const style = prefs.readerStyle || {}
  let saved
  try {
    if (style.slots?.[slot]) saved = checkProfile(style.slots[slot])
  } catch {}
  if (saved) Object.assign(result, saved)
  if (Array.isArray(classic)) {
    result.paper = classic[1]
    result.ink = classic[2]
  }
  const display = result.display
  // Preserve the original desktop layout until a theme is chosen.
  if (!saved)
    Object.assign(display, {
      title: 1,
      aboveTitle: 24,
      belowTitle: 8,
      left: 0,
      right: 0,
      top: 0,
      bottom: 0,
      indent: 0,
      paragraph: 0,
      letter: 3,
      showtop: false,
      showbottom: false,
      justify: false,
    })
  if (style.shared !== false && style.common) {
    for (const [key, spec] of Object.entries(fieldSpec))
      if (key !== 'theme' && key !== 'image' && within(style.common[key], spec))
        display[key] = style.common[key]
  }
  const quick = style.quick
  const replace = (k) => !saved || style.shared !== false || prefs[k] !== quick?.[k]
  if (replace('size') && within(prefs.size, fieldSpec.size)) display.size = prefs.size
  if (replace('font') && fontKeys.includes(prefs.font)) display.font = fontKeys.indexOf(prefs.font)
  if ((!saved || prefs.leading !== quick?.leading) && Number.isFinite(prefs.leading))
    display.line = lineUnits(display.size, prefs.leading)
  display.turn = prefs.flow === 'scrolled' ? 3 : display.turn === 3 ? 2 : display.turn
  display.theme = slot
  return result
}
export function applyStyle(
  prefs,
  theme,
  { shared, mode, speaker, fontId, paperId, day, night, slots },
) {
  const current = checkProfile(theme)
  const d = current.display
  const quick = {
    size: d.size,
    font: fontKeys[d.font],
    leading: Math.round((lineHeight(d) / d.size) * 100) / 100,
  }
  return {
    ...quick,
    readerDay: day,
    readerNight: night,
    ...sharedAppearance(mode),
    readerSpeaker: speaker,
    readerAssetFont: fontId,
    readerAssetPaper: paperId,
    readerStyle: { shared, common: d, quick, slots: { ...slots, [d.theme]: current } },
    flow: d.turn === 3 ? 'scrolled' : 'paginated',
  }
}
