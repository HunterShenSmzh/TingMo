import '/engine/view.js'

// A single escaped chapter is the renderer's publication. SQLite owns navigation
// across chapters, and the renderer reports offsets into the unchanged source.
export function reader({ prefs, select, offset, shortcut }) {
  const q = (s) => document.querySelector('.reader ' + s)
  const host = q('.words')
  let view, body, doc, section, seen, settled

  function range(start, end = start) {
    const r = doc.createRange()
    r.setStart(body, start)
    r.setEnd(body, end)
    return r
  }
  function style() {
    if (!view) return
    const dark = getComputedStyle(document.querySelector('#tm-afterglow')).colorScheme === 'dark'
    const font =
      prefs.font === 'serif'
        ? '"Source Han Serif SC","Songti SC","SimSun",serif'
        : '"Microsoft YaHei","PingFang SC",sans-serif'
    view.renderer.toggleAttribute(
      'animated',
      !prefs.reduced && !matchMedia('(prefers-reduced-motion:reduce)').matches,
    )
    // Chromium may paint an opaque white canvas for an embedded light document in a dark app.
    const palette = dark
      ? 'color-scheme:dark;color:#edeafa;background:#171925'
      : 'color-scheme:light;color:#232139;background:#fcf9f1'
    view.renderer.setStyles(
      'html,body{margin:0;' +
        palette +
        '}article{white-space:pre-wrap;overflow-wrap:anywhere;line-break:strict;text-wrap:pretty;letter-spacing:.035em;font:' +
        prefs.size +
        'px/' +
        prefs.leading +
        ' ' +
        font +
        '}::highlight(spoken){background:' +
        (dark ? '#604146' : '#ffe1c3') +
        ';color:' +
        (dark ? '#ffe9d4' : '#753514') +
        '}',
    )
  }
  function show(cue, follow = true) {
    if (!doc || !body || !cue) return
    const win = doc.defaultView
    win.CSS.highlights.set('spoken', new win.Highlight(range(cue.start, cue.end)))
    const pos = offset()
    if (follow && (!seen || pos < seen.start || pos >= seen.end)) {
      view.renderer.scrollToAnchor(range(pos))
    }
  }
  function turn(forward) {
    if (!view) return
    const b = forward ? q('.nextPage') : q('.prevPage')
    if (!b.disabled) return forward ? view.renderer.next() : view.renderer.prev()
  }
  q('.prevPage').onclick = () => turn(false)
  q('.nextPage').onclick = () => turn(true)
  function close() {
    if (!view) return
    const previous = view
    view = null
    doc = null
    body = null
    seen = null
    settled = false
    previous.close()
    previous.remove()
  }
  async function open(current) {
    close()
    section = current
    const article = document.createElement('article')
    article.textContent = current.body
    const blob = new Blob(['<!doctype html><meta charset="utf-8">' + article.outerHTML], {
      type: 'text/html;charset=UTF-8',
    })
    let url
    const v = document.createElement('foliate-view')
    view = v
    v.addEventListener('load', (e) => {
      if (view !== v) return
      doc = e.detail.doc
      body = doc.querySelector('article').firstChild
      doc.addEventListener('keydown', shortcut)
      doc.addEventListener('click', (event) => {
        const caret = doc.caretPositionFromPoint(event.clientX, event.clientY)
        const selection = doc.getSelection()
        const pos =
          selection?.focusNode === body
            ? selection.focusOffset
            : caret?.offsetNode === body
              ? caret.offset
              : null
        if (pos !== null) select(pos, true)
      })
    })
    await v.open({
      metadata: { language: 'zh-CN' },
      dir: 'ltr',
      sections: [
        {
          id: 0,
          size: blob.size,
          load: () => (url = URL.createObjectURL(blob)),
          unload: () => URL.revokeObjectURL(url),
        },
      ],
      resolveHref: () => ({ index: 0, anchor: () => range(offset()) }),
    })
    if (view !== v) return
    host.append(v)
    const r = v.renderer
    r.setAttribute('max-column-count', '1')
    r.setAttribute('max-inline-size', '696px')
    r.setAttribute('margin', '12px')
    r.setAttribute('flow', prefs.flow)
    r.addEventListener('relocate', (event) => {
      if (view !== v || !body) return
      const { range: visible, reason } = event.detail
      const start = visible.startContainer === body ? visible.startOffset : 0
      const end = visible.endContainer === body ? visible.endOffset : section.body.length
      seen = { start, end }
      q('.pages span').textContent =
        prefs.flow === 'paginated'
          ? r.page + ' / ' + Math.max(1, r.pages - 2)
          : '本节 ' + Math.min(100, Math.round((end * 100) / section.body.length)) + '%'
      q('.prevPage').disabled = prefs.flow === 'paginated' ? r.atStart : r.start <= 1
      q('.nextPage').disabled = prefs.flow === 'paginated' ? r.atEnd : r.viewSize - r.end <= 2
      if (
        settled &&
        (reason === 'page' || reason === 'scroll' || reason === 'snap' || reason === null) &&
        (offset() < start || offset() >= end)
      )
        select(start, false)
    })
    style()
    await v.goTo('source')
    if (view !== v) return
    if (!body || body.data !== current.body) throw new Error('正文无法排版，请尝试其他章节。')
    requestAnimationFrame(() => {
      if (view === v) settled = true
    })
  }
  return { open, show, style, turn, close }
}
