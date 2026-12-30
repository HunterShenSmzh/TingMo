import { darkPaper, faces, lineHeight, weightOf } from './reader-theme.mjs'
import { progressPoint } from './reader-navigation.mjs'

const cache = new Map()
const facesByDocument = new WeakMap()

export async function readerAsset(kind, id, doc, choose = false) {
  if (!choose && !id) return null
  let item = cache.get(kind)
  if (choose || item?.id !== id) {
    const result = await window.tingmo.call('readerFiles', {
      action: choose ? 'choose' : 'load',
      kind,
      id,
    })
    if (!result) return null
    item = { id: result.id, bytes: result.bytes }
    if (kind === 'paper')
      item.url = URL.createObjectURL(new Blob([result.bytes], { type: 'image/jpeg' }))
  }
  if (kind === 'font') {
    const existing = facesByDocument.get(doc)
    if (existing?.id !== item.id) {
      const loaded = await new doc.defaultView.FontFace('TingMoLocal', item.bytes).load()
      if (existing) doc.fonts.delete(existing.face)
      doc.fonts.add(loaded)
      facesByDocument.set(doc, { id: item.id, face: loaded })
    }
  }
  const previous = cache.get(kind)
  if (previous?.url && previous !== item) URL.revokeObjectURL(previous.url)
  cache.set(kind, item)
  return item
}

export function backgroundOf(profile, url) {
  if (!url || !profile.display.image) return 'none'
  const overlay =
    profile.paper +
    Math.round(255 * (1 - profile.display.opacity / 100))
      .toString(16)
      .padStart(2, '0')
  return 'linear-gradient(' + overlay + ',' + overlay + '),url("' + url + '")'
}
export const fontOf = (d) =>
  weightOf(d) + ' ' + d.size + 'px/' + lineHeight(d) + 'px ' + faces[d.font]

export function pageCSS(theme, height) {
  const { display: d, paper, ink } = theme
  const dark = darkPaper(paper)
  const line = lineHeight(d)
  const align =
    d.bottomAlign && d.turn !== 3 && height > 2 * line ? height / Math.floor(height / line) : line
  return (
    'html,body{margin:0;color-scheme:' +
    (dark ? 'dark' : 'light') +
    ';color:' +
    ink +
    ';background:' +
    paper +
    '}' +
    'article{white-space:pre-wrap;overflow-wrap:anywhere;line-break:strict;text-wrap:pretty;letter-spacing:' +
    d.letter / 100 +
    'em;font:' +
    fontOf(d) +
    ';line-height:' +
    align +
    'px;text-align:' +
    (d.justify ? 'justify' : 'start') +
    ';text-decoration:' +
    (d.underline ? 'underline' : 'none') +
    '}' +
    '.readerParagraph{text-indent:' +
    d.indent +
    'em}.readerParagraph+.readerParagraph{margin-top:' +
    d.paragraph +
    'px}' +
    '.speakerBadge{font:500 .62em/1.4 system-ui;vertical-align:.12em;user-select:none;letter-spacing:normal;white-space:nowrap}' +
    '.speakerBadge::before{content:attr(data-label);padding:.11em .35em;margin-right:.42em;border-radius:.42em;color:light-dark(hsl(var(--roleHue) 20% 39%),hsl(var(--roleHue) 23% 71%));background:hsl(var(--roleHue) 38% 54% / .085)}' +
    '::highlight(spoken){background:' +
    (dark ? '#604146' : '#ffe1c3') +
    ';color:' +
    (dark ? '#ffe9d4' : '#753514') +
    '}::highlight(found){background:#ffbb43;color:#362206;text-decoration:underline}'
  )
}

export function progressLabels(
  section,
  end,
  where,
  now,
  battery,
  index,
  length = progressPoint(section.body, section.body.length),
) {
  const point = index?.utf16
    ? progressPoint(section.body, end, true)
    : length === section.body.length
      ? end
      : progressPoint(section.body, end)
  const percent = index?.percent(section.chapter, point)
  return [
    '',
    section.book.title,
    section.chapters[section.chapter - 1]?.title || '',
    now,
    battery,
    where,
    Number.isFinite(percent) ? percent.toFixed(1) + '%' : '—',
    (index?.chars(section.chapter) ?? length).toLocaleString() + ' 字',
  ]
}
export function pageLayout(host, notify, metrics) {
  const root = host.closest('#tm-afterglow'),
    reader = host.closest('.reader'),
    heading = reader.querySelector('.chapterhead')
  const tips = ['top', 'bottom'].map((key) => {
    const el = document.createElement('div')
    el.className = 'readerTip readerTip-' + key
    el.innerHTML = '<span></span><span></span><span></span>'
    if (key === 'top') heading.before(el)
    else host.after(el)
    return { el, key }
  })
  let revision = 0,
    theme,
    scope,
    length,
    index,
    tick,
    battery,
    position = 0,
    where = ''
  const warnings = new Set()
  function progress(end = position, page = where) {
    if (!theme || !scope) return
    position = end
    where = page
    const d = theme.display
    if (!d.showtop && !d.showbottom) {
      for (const { el } of tips) el.hidden = true
      return
    }
    const time = new Date().toLocaleTimeString('zh-CN', {
      hour: '2-digit',
      minute: '2-digit',
      hour12: false,
    })
    const labels = progressLabels(
      scope,
      end,
      page,
      time,
      battery ? Math.round(battery.level * 100) + '%' : '—',
      index,
      length,
    )
    for (const { el, key } of tips) {
      el.hidden = !d['show' + key]
      if (el.hidden) continue
      el.classList.toggle('underlined', d['line' + key])
      el.style.padding = d['space' + key] + 'px ' + d['margin' + key] + 'px'
      for (let i = 0; i < 3; i++) el.children[i].textContent = labels[d[key + i]]
    }
  }
  function apply(profile, section) {
    theme = profile
    if (scope !== section) {
      position = 0
      where = ''
      index = null
      length =
        section.chapters[section.chapter - 1]?.units ??
        progressPoint(section.body, section.body.length)
    }
    scope = section
    const { display: d, paper, ink } = theme
    root.dataset.paper = 'custom'
    root.style.setProperty('--paper', paper)
    reader.style.color = ink
    reader.style.colorScheme = darkPaper(paper) ? 'dark' : 'light'
    heading.hidden = d.title === 2
    heading.classList.toggle('leftTitle', d.title === 0)
    heading.classList.toggle('standardTitle', d.aboveTitle === 24 && d.belowTitle === 8)
    heading.style.textAlign = d.title === 0 ? 'left' : 'center'
    heading.style.padding =
      d.aboveTitle + 'px ' + (12 + d.right) + 'px ' + d.belowTitle + 'px ' + (12 + d.left) + 'px'
    heading.querySelector('h2').style.fontSize = d.size + d.titleSize + 'px'
    host.style.padding = d.top + 'px ' + d.right + 'px ' + d.bottom + 'px ' + d.left + 'px'
    progress()
    clearInterval(tick)
    const fields = tips.flatMap(({ key }) => [0, 1, 2].map((i) => d['show' + key] && d[key + i]))
    if (fields.includes(6) && !index) {
      metrics(section).then((summary) => {
        if (scope !== section || !summary) return
        index = summary
        progress()
      })
    }
    if (fields.includes(3) || fields.includes(4)) tick = setInterval(() => progress(), 15000)
    if (fields.includes(4) && !battery && navigator.getBattery)
      navigator
        .getBattery()
        .then((b) => {
          battery = b
          progress()
        })
        .catch(() => {})
  }
  async function assets(doc, prefs) {
    const token = ++revision
    const d = theme.display
    const allowed = () => revision === token && doc.defaultView
    if (!d.image || !prefs.readerAssetPaper) {
      doc.documentElement.style.removeProperty('background-image')
      doc.body.style.removeProperty('background-color')
    }
    for (const [kind, id] of [
      ['font', d.font === 4 && prefs.readerAssetFont],
      ['paper', d.image && prefs.readerAssetPaper],
    ]) {
      if (!id) continue
      try {
        const item = await readerAsset(kind, id, doc)
        if (!allowed()) return
        if (kind === 'paper') {
          doc.documentElement.style.backgroundImage = backgroundOf(theme, item?.url)
          doc.documentElement.style.backgroundSize = 'cover'
          doc.documentElement.style.backgroundPosition = 'center'
          doc.documentElement.style.backgroundAttachment = 'fixed'
          doc.body.style.backgroundColor = 'transparent'
        }
      } catch {
        if (allowed() && !warnings.has(id)) {
          warnings.add(id)
          notify(
            kind === 'font'
              ? '本地字体不可用，已使用系统字体。'
              : '阅读背景不可用，请重新选择本地图片。',
          )
        }
      }
    }
  }
  function close() {
    revision++
    scope = theme = null
    clearInterval(tick)
    root.style.removeProperty('--paper')
    delete root.dataset.paper
  }
  return { apply, progress, assets, close }
}
