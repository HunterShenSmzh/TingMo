import '/engine/view.js'
import { bindStrip, chapterStrip, spokenPosition, visibleOffsets } from './reader-strip.mjs'
import { artStyles } from './reader-art.mjs'
import { readerPresence } from './reader-presence.mjs'
import { readerSelection } from './reader-selection.mjs'
import { installReadingOptions, readerTurns, seamStyles } from './reader-turn.mjs'
import { activeProfile, sharedAppearance } from './reader-theme.mjs'
import { pageLayout, pageCSS } from './reader-layout.mjs'
import { installStylePanel } from './reader-style.mjs'
import { rulePanel } from './reader-rules.mjs'
import { textButton } from './dialog.mjs'
import { adjacentVolumes, navigationTools, readingMetrics } from './reader-navigation.mjs'
import { readerControls } from './reader-controls.mjs'
import { loadReaderSource, readerLifetime } from './reader-lifetime.mjs'

// The scrolling document may include neighbouring chapters. Its display-only headings never
// count towards the chapter-local UTF-16 coordinates used for reading, notes and playback.
export function reader({
  prefs,
  select,
  offset,
  shortcut,
  nextChapter,
  playing,
  notify,
  crossChapter,
  onSelection,
  guard,
  savePrefs,
  restyle,
  canUpdateBook,
  refresh,
  readAt,
  enterChapter,
  audioDetached,
  setFollow,
}) {
  installReadingOptions(prefs)
  const q = (s) => document.querySelector('.reader ' + s)
  const host = q('.words')
  const presence = readerPresence({ prefs, notify, guard, host, savePrefs, setFollow })
  const metrics = readingMetrics(window.tingmo.call)
  const layout = pageLayout(host, notify, metrics)
  let volumes = {}
  async function neighbors(book) {
    if (!book.series || !readAt) return {}
    return adjacentVolumes(book, (await window.tingmo.call('library')).books)
  }
  let view, lifetime, body, doc, section, seen, settled, mapping, strip, selection, gestures, theme
  let scrollTimer, refreshVisible
  const { catalog, recordJump, begin } = navigationTools({
    prefs,
    savePrefs,
    guard,
    readAt,
    section: () => view && section,
    metrics,
    neighbors,
    notify,
  })
  function chapter(direction, fromEdge = false) {
    if (!view) return
    const number = section.chapter + direction
    if (number > 0 && number <= section.chapters.length) {
      if (fromEdge && crossChapter) return crossChapter(number, direction > 0 ? 0 : -1)
      return readAt ? readAt(section.book, number, undefined) : nextChapter(direction > 0)
    }
    const book = volumes[direction]
    if (book) return readAt(book, direction > 0 ? 1 : book.count, direction > 0 ? 0 : -1)
  }
  installStylePanel({
    prefs,
    guard,
    savePrefs,
    notify,
    onApplied: async () => {
      // Restyling also queues font and animation-frame callbacks in Foliate.
      // Release the old document first so those callbacks target only the new one.
      const current = view && section
      close()
      restyle()
      if (!current) return
      await open(current)
      if (section === current && view)
        show(current.cues.find((c) => c.end > offset()) || current.cues.at(-1))
    },
  })
  const shortcuts = document.querySelector('.type')
  const selectionAction =
    onSelection &&
    ((value) => {
      if (value.action !== 'purify') return onSelection(value)
      if (!section || section.book.id !== value.book) return false
      return rulePanel(
        { ...section.book, chapter: value.chapter },
        { notify, refresh, canUpdateBook, selectedText: value.text },
      )
    })
  const rules = textButton(
    '净化规则',
    guard(() => {
      if (!view || !section) return
      shortcuts.hidden = true
      document.querySelector('.font').setAttribute('aria-expanded', 'false')
      return rulePanel(
        { ...section.book, chapter: section.chapter },
        { notify, refresh, canUpdateBook },
      )
    }),
  )
  rules.className = 'readerStyleQuick readerRulesQuick'
  shortcuts.append(rules)
  const controls = readerControls({
    prefs,
    savePrefs,
    guard,
    notify,
    playing,
    host,
    turn,
    onAuto: presence.auto,
    onSelectionEnabled: (enabled) => selection?.selectable(enabled),
    toggleNight: async () => {
      const dark = host.closest('#tm-afterglow').style.colorScheme === 'dark'
      const slot = activeProfile(prefs, dark).display.theme
      Object.assign(prefs, sharedAppearance(slot >= 5 ? 'day' : 'night'))
      restyle()
      await savePrefs()
    },
    renderer: () => settled && view?.renderer,
  })
  let lastCSS
  function style() {
    presence.style(!!view)
    if (!view?.renderer) return
    const dark = getComputedStyle(document.querySelector('#tm-afterglow')).colorScheme === 'dark'
    theme = activeProfile(prefs, dark)
    layout.apply(theme, section)
    view.renderer.toggleAttribute(
      'animated',
      theme.display.turn !== 4 &&
        !prefs.reduced &&
        !matchMedia('(prefers-reduced-motion:reduce)').matches,
    )
    view.renderer.setAttribute(
      'max-column-count',
      prefs.spread && prefs.flow === 'paginated' ? '2' : '1',
    )
    const css = pageCSS(theme, view.renderer.clientHeight - 24) + artStyles + seamStyles
    if (css !== lastCSS) {
      view.renderer.setStyles(css)
      lastCSS = css
    }
    if (doc) layout.assets(doc, prefs)
  }
  function show(cue, follow = true) {
    if (!doc || !body || !cue) return
    const win = doc.defaultView
    win.CSS.highlights.delete('found')
    if (!audioDetached?.())
      win.CSS.highlights.set('spoken', new win.Highlight(mapping.range(cue.start, cue.end)))
    const pos = offset()
    if (follow && (!seen || pos < seen.start || pos >= seen.end)) {
      view.renderer.scrollToAnchor(mapping.anchor(pos))
    }
  }
  function followTime(audio, cue, time, duration) {
    if (
      !section ||
      section !== audio ||
      audioDetached?.() ||
      !body ||
      !mapping ||
      !seen ||
      !doc ||
      doc.getSelection()?.type === 'Range' ||
      document.querySelector('dialog[open]')
    )
      return
    if (cue.start >= seen.start && cue.end <= seen.end) return
    const pos = spokenPosition(section.body, cue, time, duration)
    if (pos !== null && (pos < seen.start || pos >= seen.end))
      view.renderer.scrollToAnchor(mapping.anchor(pos))
  }
  let passage
  function spoken(audio, cue) {
    presence.audio(audio, cue, !!audioDetached?.())
    if (!audio || passage?.audio !== audio || passage?.start !== audio.offset) passage = null
    if (!doc || !strip) return
    const win = doc.defaultView
    const part = audio && strip.records.get(audio.chapter)
    if (part && part.section.book.id === audio.book.id && cue) {
      const range = passage || cue
      win.CSS.highlights.set(
        'spoken',
        new win.Highlight(part.mapping.range(range.start, range.end)),
      )
    } else if (audioDetached?.()) win.CSS.highlights.delete('spoken')
  }
  function spokenRange(audio, start, end) {
    if (!audio) return
    passage = { audio, start, end }
    const part = strip?.records.get(audio.chapter)
    if (!doc || part?.section.book.id !== audio.book.id) return
    const win = doc.defaultView
    win.CSS.highlights.set('spoken', new win.Highlight(part.mapping.range(start, end)))
  }
  function highlight(offset, length) {
    if (!doc || !mapping || !length) return
    const win = doc.defaultView
    const mark = new win.Highlight(
      mapping.range(offset, Math.min(offset + length, section.body.length)),
    )
    mark.priority = 1
    win.CSS.highlights.set('found', mark)
  }
  function turn(forward) {
    if (!view?.renderer || !body) return
    const b = forward ? q('.nextPage') : q('.prevPage')
    if (b.disabled) return
    if (b.dataset.edge === 'true') return chapter(forward ? 1 : -1, true)
    return lifetime.track(forward ? view.renderer.next() : view.renderer.prev())
  }
  q('.prevPage').onclick = () => turn(false)
  q('.nextPage').onclick = () => turn(true)
  function close() {
    if (!view) return
    clearTimeout(scrollTimer)
    refreshVisible = null
    presence.style(false)
    controls.close()
    lastCSS = null
    gestures?.close()
    layout.close()
    selection?.close()
    gestures = selection = null
    strip?.close()
    strip = mapping = null
    const previous = lifetime
    lifetime = null
    view = null
    doc = null
    body = null
    seen = null
    settled = false
    return previous.close()
  }
  function chapterButtons() {
    for (const dir of [-1, 1]) {
      const control = document.querySelector(dir < 0 ? '.prevChapter' : '.nextChapter')
      const boundary = dir < 0 ? section.chapter === 1 : section.chapter === section.chapters.length
      control.disabled = boundary && !volumes[dir]
      control.title =
        boundary && volumes[dir]
          ? (dir < 0 ? '上一卷' : '下一卷') + ' · ' + volumes[dir].title
          : dir < 0
            ? '上一章'
            : '下一章'
    }
  }
  function adopt(current, rolling = false) {
    if (!view || !strip || !current) return false
    if (
      rolling &&
      current.chapter !== section.chapter &&
      ((current.chapter === strip.first && strip.first > 1) ||
        (current.chapter === strip.last && strip.last < current.chapters.length))
    )
      return false
    const entry = strip.activate(current)
    if (!entry) return false
    section = current
    body = entry.article
    mapping = entry.mapping
    seen = null
    chapterButtons()
    layout.apply(theme, section)
    refreshVisible?.()
    return true
  }
  async function open(current) {
    close()
    controls.apply()
    section = current
    begin(current.book.id)
    // Install content as text nodes only, after parsing a constant blank document.
    const blob = new Blob(['<!doctype html><meta charset="utf-8"><article></article>'], {
      type: 'text/html;charset=UTF-8',
    })
    let url, parts
    const filtered = new Map()
    const v = document.createElement('foliate-view')
    const cycle = readerLifetime(v)
    lifetime = cycle
    view = v
    v.addEventListener('load', (e) => {
      if (view !== v) return
      doc = e.detail.doc
      presence.bind(doc)
      strip = bindStrip({
        doc,
        parts,
        current,
        filtered,
        pages: q('.pages'),
        options: {
          speaker: prefs.readerSpeaker,
          paragraphs: !!(
            prefs.readerStyle?.slots ||
            theme.display.indent ||
            theme.display.paragraph
          ),
        },
      })
      adopt(current)
      layout.assets(doc, prefs)
      selection = readerSelection({
        doc,
        host,
        resolve: strip.locate,
        onSelection: selectionAction,
        notify,
      })
      selection.selectable(prefs.readerControls?.select !== false)
      gestures = readerTurns({
        prefs,
        controls,
        renderer: v.renderer,
        doc,
        host,
        strip,
        number: () => section.chapter,
        section,
        playing,
        turn,
        crossChapter: (number) => chapter(number > section.chapter ? 1 : -1, true),
        volumes,
        turnStyle: theme.display.turn,
        notify,
      })
      v.renderer.addEventListener('scroll', selection.schedule)
      doc.addEventListener('keydown', (event) => {
        if (view === v && !selection.key(event) && !gestures.key(event) && !strip.art(event))
          shortcut(event)
      })
      doc.addEventListener('click', (event) => {
        if (view !== v || doc.getSelection()?.type === 'Range' || strip.art(event)) return
        if (controls.tap(event, doc.defaultView.frameElement)) return
        const caret = doc.caretPositionFromPoint(event.clientX, event.clientY)
        const caretSelection = doc.getSelection()
        const point =
          strip.point(caret?.offsetNode, caret?.offset) ??
          strip.point(caretSelection?.focusNode, caretSelection?.focusOffset)
        if (point && point.chapter !== section.chapter)
          return enterChapter?.(point.chapter, point.offset)
        if (point) select(point.offset, true)
      })
    })
    const publication = {
      metadata: { language: 'zh-CN' },
      dir: 'ltr',
      sections: [
        {
          id: 0,
          size: current.body.length,
          load: () => (url = URL.createObjectURL(blob)),
          unload: () => URL.revokeObjectURL(url),
        },
      ],
      resolveHref: () => ({ index: 0, anchor: () => (view === v ? mapping.anchor(offset()) : 0) }),
    }
    const continuous = prefs.flow === 'scrolled' && prefs.continuousReading !== false
    const adjacent =
      continuous || current.chapter === 1 || current.chapter === current.chapters.length
        ? await neighbors(current.book)
        : {}
    if (view !== v) return
    volumes = adjacent
    chapterButtons()
    const dark = getComputedStyle(host.closest('#tm-afterglow')).colorScheme === 'dark'
    const transform = activeProfile(prefs, dark).display.transform
    const display = async (part) => {
      if (part.filteredDisplay || transform) {
        try {
          filtered.set(
            part.chapter,
            await window.tingmo.call('textTools', {
              book: current.book.id,
              chapter: part.chapter,
              action: 'display',
              transform,
            }),
          )
        } catch (e) {
          notify(e.message || '无法应用净化，已显示原文。')
        }
      }
    }
    await display(current)
    if (view !== v) return
    parts = await chapterStrip(
      current,
      continuous,
      async (chapter) => {
        try {
          const part = await window.tingmo.call('open', {
            book: current.book.id,
            chapter,
            mode: 'peek',
            compact: true,
            includeArt: true,
            readOnly: true,
          })
          if (view === v) await display(part)
          return part
        } catch {
          return null
        }
      },
      () => view === v,
    )
    if (view !== v) return
    await cycle.track(
      v.open(publication).then(() => {
        if (view === v) host.prepend(v)
        else host.append(v)
      }),
    )
    if (view !== v) return
    const r = v.renderer
    r.setAttribute('max-column-count', '1')
    r.setAttribute('max-inline-size', '696px')
    r.setAttribute('margin', '12px')
    r.setAttribute('flow', prefs.flow)
    let leading,
      trailing,
      lastY = 0
    refreshVisible = () => {
      if (view !== v || !body) return
      const { start, end } = visibleOffsets(section.chapter, section.body.length, leading, trailing)
      seen = { start, end }
      q('.pages span').textContent =
        prefs.flow === 'paginated'
          ? r.page + ' / ' + Math.max(1, r.pages - 2)
          : '本章 ' + Math.min(100, Math.round((end * 100) / section.body.length)) + '%'
      layout.progress(end, q('.pages span').textContent)
      const first = prefs.flow === 'paginated' ? r.atStart : r.start <= 1
      const last = prefs.flow === 'paginated' ? r.atEnd : r.viewSize - r.end <= 2
      q('.prevPage').dataset.edge = first
      q('.nextPage').dataset.edge = last
      q('.prevPage').textContent = first ? '上一章' : '上一页'
      q('.nextPage').textContent = last ? '下一章' : '下一页'
      if (first && section.chapter === 1 && volumes[-1]) q('.prevPage').textContent = '上一卷'
      if (last && section.chapter === section.chapters.length && volumes[1])
        q('.nextPage').textContent = '下一卷'
      q('.prevPage').disabled = first && section.chapter === 1 && !volumes[-1]
      q('.nextPage').disabled = last && section.chapter === section.chapters.length && !volumes[1]
    }
    function updateCursor(first = leading, last = trailing) {
      if (!settled || view !== v || !body || playing?.() || doc.getSelection()?.type === 'Range')
        return
      const bottom = continuous && r.start > 1 && r.viewSize - r.end <= 2
      const target = bottom && last ? last : first
      if (continuous && target && target.chapter !== section.chapter) {
        const pos = first?.chapter === target.chapter ? first.offset : 0
        return enterChapter?.(target.chapter, pos)
      }
      if (seen && (offset() < seen.start || offset() >= seen.end)) select(seen.start, false)
    }
    r.addEventListener('relocate', (event) => {
      if (view !== v || !body) return
      const { range: visible, reason } = event.detail
      lastY = r.start
      leading = strip.point(visible.startContainer, visible.startOffset)
      trailing = strip.point(visible.endContainer, visible.endOffset)
      refreshVisible()
      if (
        reason === 'page' ||
        reason === 'scroll' ||
        reason === 'snap' ||
        reason === null ||
        controls.running
      )
        updateCursor()
    })
    if (continuous)
      r.addEventListener('scroll', () => {
        if (view !== v) return
        clearTimeout(scrollTimer)
        // Foliate coalesces the first native scroll after navigation. Recover its source
        // point even when the wheel stops before a second relocate event is emitted.
        scrollTimer = setTimeout(() => {
          if (view !== v || !settled || !doc || Math.abs(lastY - r.start) < 2 || controls.running)
            return
          const origin = doc.defaultView.frameElement.getBoundingClientRect()
          const area = r.getBoundingClientRect()
          const x = Math.max(0, body.getBoundingClientRect().left + 8)
          function hit(y) {
            const at = doc.caretPositionFromPoint(x, y - origin.top)
            return strip.point(at?.offsetNode, at?.offset)
          }
          leading = hit(area.top + 24)
          trailing = hit(area.bottom - 24)
          if (leading) {
            refreshVisible()
            updateCursor()
          }
        }, 300)
      })
    style()
    await cycle.track(loadReaderSource(v))
    if (view !== v) return
    if (!body || body.textContent !== (filtered.get(current.chapter)?.text ?? current.body))
      throw new Error('正文无法排版，请尝试其他章节。')
    requestAnimationFrame(() => {
      if (view === v) settled = true
    })
  }
  return {
    open,
    show,
    spoken,
    spokenRange,
    followTime,
    adopt,
    style,
    turn,
    close,
    chapter,
    catalog,
    recordJump,
    highlight,
  }
}
