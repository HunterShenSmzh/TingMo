import { icon } from './art.mjs'
import { immersion } from './immersion.mjs'
import { welcomeAgreement, showAgreement } from './agreement.mjs'
import { settingsNavigation } from './settings-navigation.mjs'
import { locationSettings } from './data-location.mjs'
import { shelf } from './shelf.mjs'
import { artwork, miniature } from './visuals.mjs'
import { importTools } from './collection.mjs'
import { backupPanel } from './backup.mjs'
import { privacyPanel } from './privacy.mjs'
import { retakePanel } from './retake-panel.mjs'
import { reviewTools } from './script-review.mjs'
import { statsPanel } from './stats.mjs'
import { sourcePanel } from './sources.mjs'
import { openExporter } from './exporter.mjs'
import { servicePanel } from './services.mjs'
import { silentScript, fishPause } from './services-prosody.mjs'
import { voiceLabel, voiceSelect } from './voice-labels.mjs'
import { production } from './production.mjs'
import { localTakes } from './chapter-production.mjs'
import { productionSettings } from './production-mode.mjs'
import { pronounce } from './casting.mjs'
import { chapterLanguage } from './translation-draft.mjs'
import { castLibrary } from './cast-library.mjs'
import { scriptContext, suspicious } from './script-context.mjs'
import { proofreading } from './script-desk.mjs'
import { manualDelivery, speechLabel } from './translation-draft.mjs'
import { productionWatch } from './production-monitor.mjs'
import { panel } from './dialog.mjs'
import { notebook } from './notebook.mjs'
import { reader } from './reader.mjs'
import { bookmarkRow, searchResult, searchTerm } from './reader-find.mjs'
import { editor, stopEditor } from './editor.mjs'
import { player, speechFor } from './playback.mjs'
import { automaticScope } from './player-scope.mjs'
import { listeningAnchor, readingRoute } from './player-route.mjs'
import { continuousSynthesis } from './continuity.mjs'

const root = document.querySelector('#tm-afterglow')
const q = (s) => root.querySelector(s),
  all = (s) => Array.from(root.querySelectorAll(s))
const call = window.tingmo.call
const defaults = {
  collapseExtras: false,
  readerControls: null,
  readerBrightness: 100,
  readerAwake: false,
  readerAwakeMinutes: '0',
  theme: 'system',
  backdrop: 'auto',
  layout: 'grid',
  shelfColumns: 'auto',
  shelfReverse: false,
  seriesFolders: true,
  unfilteredBooks: [],
  reduced: false,
  resume: false,
  font: 'serif',
  readerStyle: {},
  readerDay: 0,
  readerNight: 5,
  readerMode: 'auto',
  readerSpeaker: 'roles',
  readerAssetFont: '',
  readerAssetPaper: '',
  size: 19,
  leading: 1.95,
  flow: 'scrolled',
  voice: '',
  rate: 0,
  volume: 85,
  speed: 1,
  gapMs: 325,
  gapMode: 'natural',
  productionSolo: false,
  soloVoice: '',
  batchAhead: 0,
  batchLimit: 0,
  rewindSec: 10,
  forwardSec: 10,
  sleepFade: true,
  sleepRewind: 0,
  paper: 'default',
  spread: false,
  encoding: '自动',
  sort: 'recent',
  autoSeries: true,
  seriesContinuous: true,
  continuous: true,
  chapterButtons: false,
  skipLongSilence: false,
  expression: true,
  unquoted: false,
  directorReview: true,
  pronunciation: true,
  rhythm: true,
  keepAwake: true,
  levelVoice: false,
  temporaryVoice: '',
  temporaryPitch: 1,
  temporaryProfile: '',
  temporaryChunk: 200,
  temporarySpeed: 1,
  continuousReading: true,
  pageDrag: true,
  sampleRate: '24000',
  compressAudio: false,
}
const prefs = structuredClone(defaults)
let data,
  cursor = 0,
  screen = 'shelf',
  voices = [],
  tab = 'toc',
  systemVoices = [],
  pendingOnly = false,
  changing = false,
  ready = false,
  exiting = false
let saveTimer,
  toastTimer,
  write = Promise.resolve(),
  errorWriting
const cue = () => data.cues[cursor]
// Keep the exact playback object alive during asynchronous decoding. Only the reader gets
// a new cursor when the user chooses to explore a different part of the book.
let detached
const audioData = () => detached?.source ?? data
const audioIndex = () => detached?.cursor ?? cursor
const audioCue = () => audioData()?.cues[audioIndex()]
const currentChapter = () => data.chapters[data.chapter - 1]
const key = () => ({ book: data.book.id, chapter: data.chapter })
const roleColor = (role) =>
  role === '旁白' ? 0 : role === '对白' ? 1 : 1 + (role.codePointAt(0) % 2)
const voiceOf = (role, book = data?.book) => {
  if (prefs.productionSolo) return prefs.soloVoice
  const actor = book && casting.resolve(book, role)
  return actor?.readerIssue ? '' : actor?.voice || services.narratorVoice(role, prefs.voice)
}
let selectedVoice
const getSpeech = (item, source, { estimateOnly = false } = {}) => {
  const scripted = source && !source.directVoice
  const soloVoice = scripted
    ? (source.soloVoice ?? (prefs.productionSolo ? prefs.soloVoice : ''))
    : ''
  const actor = scripted && !soloVoice ? casting.resolve(source.book, item.role) : {}
  const original = item.voiceText ?? item.text
  const text = scripted
    ? pronounce(item.speech || original, casting.rules(source.book, !!item.speech))
    : item.speech || item.text
  // Older books can have a stand-alone punctuation cue with a stable ID.
  // Keep the position, even if its former voice or profile no longer exists.
  const silence = silentScript(text, item.pendingVersion)
  if (silence) return silence
  const pendingReader = estimateOnly && actor.readerPending
  if (actor.readerIssue && !pendingReader) throw new Error(actor.readerIssue)
  const voice = pendingReader
    ? ''
    : source?.directVoice ||
      soloVoice ||
      actor.voice ||
      (scripted
        ? services.narratorVoice(item.role, prefs.voice, actor.profileId || '')
        : prefs.voice)
  const delivery = scripted ? item.delivery : null
  const fish =
    (pendingReader || voice?.startsWith('在线 · ')) &&
    services.speechPolicy(actor.profileId).protocol === 'fish'
  const pauseMs = Math.round((item.pause || 0) * 1000)
  const lineRate = delivery?.lineRate || 100
  const adjustment = voice?.startsWith('在线 · ') ? 0 : Math.round(Math.log2(lineRate / 100) * 6)
  return {
    ...speechFor({ ...item, text, speech: text }, voice, prefs.rate + adjustment),
    lineRate,
    pendingVersion: item.pendingVersion,
    profileId: actor.profileId || '',
    ...(pendingReader ? { pendingReader: true } : {}),
    routeScope:
      pendingReader || voice?.startsWith('在线 · ')
        ? services.routeScope(actor.profileId || '')
        : '',
    direct: !!source?.directVoice,
    solo: !!soloVoice,
    role: item.role,
    mood: item.mood,
    book: source?.book.id,
    batchId: source?.batchId,
    streaming: source?.streaming === true,
    cueId: item.id,
    language: delivery?.language || item.language,
    pauseMs,
    ...(fish && fishPause(pauseMs) ? { renderedPauseMs: pauseMs } : {}),
    style: item.style || actor.style,
    age: item.age || actor.age,
    gender: item.gender || actor.gender,
    prompt: item.prompt,
    actorBrief:
      actor.brief &&
      services.actorBrief(
        actor.profileId || '',
        actor.brief,
        item.prompt,
        item.style || actor.style,
      ),
    pauses: delivery?.text === text ? delivery.pauses : undefined,
    readings: delivery?.text === text ? delivery.readings : undefined,
    serviceRevision: services.estimate([]).revision,
  }
}
const reduced = () => prefs.reduced || matchMedia('(prefers-reduced-motion: reduce)').matches
const isWork = () => screen === 'read' || screen === 'studio'
const overlay = navigator.windowControlsOverlay
if (overlay) {
  const syncFrame = () =>
    document.documentElement.classList.toggle('windowCaption', overlay.visible)
  overlay.addEventListener('geometrychange', syncFrame)
  syncFrame()
}
for (const el of all('[data-img]')) el.outerHTML = icon(el.dataset.img)

function notify(message) {
  clearTimeout(toastTimer)
  const toast = q('.toast')
  toast.textContent = message
  toast.hidden = false
  toastTimer = setTimeout(() => (toast.hidden = true), 3600)
}
function guard(fn) {
  return async (...args) => {
    try {
      return await fn(...args)
    } catch (e) {
      notify(e.message || '操作失败，请重试。')
    }
  }
}
function ask(title, description, yes) {
  const dialog = q('.confirm')
  if (dialog.open) return Promise.resolve(false)
  q('.confirm h3').textContent = title
  q('.confirm p').textContent = description
  q('.agree').textContent = yes
  dialog.returnValue = ''
  q('.agree').onclick = () => dialog.close('yes')
  q('.decline').onclick = () => dialog.close('no')
  dialog.showModal()
  return new Promise((resolve) =>
    dialog.addEventListener('close', () => resolve(dialog.returnValue === 'yes'), { once: true }),
  )
}

// A chapter switch must never race a pending cursor or script write.
function persist(method, params) {
  const payload = structuredClone(params)
  const saved = write.then(() => call(method, payload))
  write = saved.catch((e) => {
    errorWriting = e
    notify('未能保存 · ' + e.message)
  })
  return write
}
let pendingPosition
function savePosition() {
  clearTimeout(saveTimer)
  saveTimer = null
  if (!pendingPosition) return
  const [method, payload] = pendingPosition
  pendingPosition = null
  return persist(method, payload)
}
async function flush() {
  if (saveTimer) savePosition()
  await write
  if (errorWriting) {
    const error = errorWriting
    if (
      !(await ask('有修改未成功保存', error.message + '。继续可能丢失未保存的修改。', '仍然继续'))
    )
      return false
    errorWriting = null
  }
  return true
}
const savePrefs = () => persist('saveSettings', { settings: prefs })
const privacy = privacyPanel({ guard, notify, call })
backupPanel({
  refreshServices: () => services.refresh(),
  guard,
  notify,
  flush,
  applySettings: async (values) => {
    playback.stop()
    Object.assign(prefs, values)
    shelfPage.retheme()
    playback.invalidate()
    playback.refresh()
    restyle()
    await savePrefs()
    await flush()
  },
})
const audioEditor = editor({
  notify,
  ask,
  guard,
  prefs,
  returnToCue: async (context, edited) => {
    const screenBefore = context.screen || 'studio'
    if (
      await navigate(screenBefore, { id: context.book }, context.chapter, false, {
        id: context.id,
        peek: true,
      })
    ) {
      if (edited) notify('已应用到本书，可在制作页恢复上一版。')
    }
  },
  currentScreen: () => screen,
})
async function canUpdateBook(id, { reorders = false } = {}) {
  if (
    jobs.running ||
    playback.playing ||
    playback.readingSelection ||
    playback.rendering ||
    audioEditor.dirty ||
    continuity.running
  ) {
    notify('请先停止播放与制作，保存音频编辑后再更新。')
    return false
  }
  if (reorders) {
    if (jobs.contains(id)) {
      notify('更新会改变章节序号，请先完成或移除本书制作任务。')
      return false
    }
    if ((await call('workState', { name: 'listenQueue' })).books?.[id]?.length) {
      notify('更新会改变章节序号，请先清空本书的自选播放队列。')
      return false
    }
  }
  return flush()
}
async function refreshUpdatedBook(id) {
  await director.load()
  if (id && data?.book.id === id) {
    playback.stop()
    if (isWork()) return navigate(screen, { id })
    data = undefined
    dock()
  }
  shelfPage.refresh(await call('library'), id)
}
let removedSeries = []
async function canRemove(ids) {
  if (changing || screen !== 'shelf' || !(await canUpdateBook(ids[0]))) return false
  if (ids.some((id) => jobs.contains(id))) {
    notify('请先完成或移除所选书籍的制作待办。')
    return false
  }
  const { books } = await call('library')
  const remove = new Set(ids)
  const keepSeries = new Set(books.filter((b) => !remove.has(b.id)).map((b) => b.series))
  removedSeries = [
    ...new Set(
      books
        .filter((b) => remove.has(b.id) && b.series && !keepSeries.has(b.series))
        .map((b) => b.series),
    ),
  ]
  return true
}
async function removed(ids) {
  const series = removedSeries
  removedSeries = []
  if (ids.includes(data?.book.id)) {
    playback.stop()
    data = undefined
    dock()
  }
  audioEditor.forgetBooks(ids)
  await Promise.all(
    [casting, director, continuity, playback].map((module) => module.forgetBooks(ids, series)),
  )
  await savePrefs()
}
async function editSeries(args) {
  const id =
    args.renameSeries?.books?.[0] || args.dissolveSeries?.books?.[0] || args.changes?.[0]?.book
  if (!(await canUpdateBook(id))) throw Error('保存编辑并停止播放或制作后再整理系列。')
  await Promise.all([continuity.settle(), casting.settle()])
  const result = await call('shelfEdit', args)
  if (args.dissolveSeries)
    prefs.unfilteredBooks = prefs.unfilteredBooks.filter(
      (k) => k !== 'series:' + args.dissolveSeries.name,
    )
  if (args.renameSeries) {
    const { from, to } = args.renameSeries
    prefs.unfilteredBooks = prefs.unfilteredBooks.map((k) =>
      k === 'series:' + from ? 'series:' + to : k,
    )
  }
  await Promise.all([casting.load(), continuity.load()])
  if (result.pausedSeries) notify('系列成员已变化，已暂停相关自动合成，请在连播设置重新确认。')
  return result
}
const shelfPage = shelf({
  editSeries,
  openQueue: (...args) => playback.openQueue(...args),
  openAt: (entry, chapter, mode, point = {}) =>
    navigate(
      mode === 'studio' ? 'studio' : 'read',
      entry,
      chapter,
      mode === 'listen',
      mode === 'read' && point?.offset != null ? { readOffset: point.offset } : point || {},
    ),
  openExport: async (entry, chapter) => {
    const source = await call('open', { book: entry.id, chapter, mode: 'peek', readOnly: true })
    return openExporter({ book: () => source, flush, prefs, notify })
  },
  openStorage: async (entries) => {
    if (await navigate('settings'))
      await statistics.selectBooks(Array.isArray(entries) ? entries : [entries])
  },
  canRemove,
  removed,
  canUpdateBook,
  refresh: refreshUpdatedBook,
  openCast: async (entry) => {
    if (await navigate('studio', entry)) await casting.open()
  },
  openListening: async (entry) => {
    if (await navigate('read', entry)) await continuity.settings(data)
  },
  prefs,
  guard,
  notify,
  changed: (book) => {
    if (data?.book.id === book.id) {
      data.book = book
      miniature(book)
    }
  },
  setPref,
  open: (entry, listen) => navigate('read', entry, undefined, listen),
})
importTools({
  editSeries,
  prefs,
  savePrefs,
  guard,
  notify,
  refresh: async (id) => shelfPage.refresh(await call('library'), id),
  open: async (entry, direct = false) => {
    if (await navigate(direct ? 'studio' : 'read', entry)) {
      if (direct) await jobs.prepare(true)
    }
  },
})
sourcePanel({
  guard,
  notify,
  canUpdateBook,
  open: (entry) => navigate('read', entry),
  refresh: refreshUpdatedBook,
})
const services = servicePanel({
  defaultVoice: () => prefs.voice,
  getContext: (source) => director.prepare(source),
  completedScene: (data, summary) => director.complete(data, summary),
  notify,
  guard,
  ask,
  book: () => data,
  flush,
  applyRoles: async (edits, source, marks) => {
    await applyChanges(await casting.reconcile(source, edits), source)
    await sound.marks(source, marks)
  },
  onDefaultVoice: (voice) => {
    if (!voices.includes(voice)) throw Error('语音设置已更新，请重新选择默认音色。')
    return setPref('voice', voice)
  },
  onVoices: (remote) => {
    voices = [...systemVoices, ...remote]
    if (!voices.includes(prefs.voice))
      prefs.voice = systemVoices.find((v) => v.includes('Huihui')) || systemVoices[0] || ''
    voiceOptions()
    if (ready) restyle()
  },
})
const casting = castLibrary({
  onRename: (data, role) => reviewer.rename(data, role),
  onRecast: (data, role) => jobs.recast(data, role),
  call,
  prefs,
  services,
  guard,
  notify,
  ask,
  book: () => data,
  savePrefs,
  flush,
  voices: () => voices,
  applyChanges,
  updated: () => {
    playback.stop()
    playback.invalidate()
    if (screen === 'studio') detail()
  },
})
const sound = immersion({
  services,
  ask,
  notify,
  guard,
  book: () => data,
  index: () => cursor,
  flush,
})
const director = scriptContext({ call, casting, prefs, book: () => data, notify, sound })
q('.viewAgreement').onclick = guard(showAgreement)
q('.directorSetup').onclick = guard(director.configure)
q('.productionSetup').onclick = guard(() =>
  productionSettings({ prefs, voices: () => voices, savePrefs, playback, notify }),
)
const monitor = productionWatch({ call, prefs, notify })
q('.monitorOpen').onclick = guard(monitor.open)
for (const link of all('[data-project]'))
  link.onclick = guard(() => call('projectLink', { target: link.dataset.project }))
const jobs = production({
  sound,
  openProof: () => scriptDesk.open(),
  director,
  monitor,
  saveTasks: async (tasks) => call('workState', { name: 'production', data: { tasks } }),
  notify,
  guard,
  ask,
  book: () => data,
  flush,
  getSpeech,
  services,
  prefs,
  savePrefs,
  voices: () => voices,
  casting,
  updated: (repaint, changed) => {
    if (screen === 'studio') {
      if (changed) {
        for (const item of changed) {
          const index = data.cues.indexOf(item)
          if (index >= 0) paintRow(q('.cliplist').children[index], item)
        }
        if (changed.includes(cue())) detail()
      } else if (repaint) {
        rows()
        locate()
      } else {
        detail()
        filter()
      }
    }
    playback.invalidate()
  },
})
const continuity = continuousSynthesis({
  prefs,
  casting,
  director,
  updated: () => {
    if (screen === 'studio') {
      rows()
      locate(false)
    }
  },
  call,
  services,
  getSpeech,
  ask,
  notify,
  book: () => data,
  flush,
  voices: () => voices,
  busy: () => jobs.running,
  savePrefs,
})
const pages = reader({
  prefs,
  readAt: (book, chapter, readOffset) => navigate('read', book, chapter, false, { readOffset }),
  canUpdateBook,
  refresh: refreshUpdatedBook,
  guard,
  savePrefs,
  restyle,
  playing: () => !detached && (playback.active || playback.playing || playback.readingSelection),
  audioDetached: () => !!detached,
  setFollow,
  enterChapter: guard((chapter, readOffset) => {
    if (screen !== 'read' || changing || (!detached && playback.playing)) return
    return navigate('read', data.book, chapter, false, { readOffset, strip: true })
  }),
  notify,
  onSelection: guard(handleSelection),
  crossChapter: guard((chapter, readOffset) =>
    navigate('read', data.book, chapter, false, { readOffset }),
  ),
  offset: () => data.offset,
  shortcut,
  nextChapter: (forward) => q(forward ? '.nextChapter' : '.prevChapter').click(),
  select: (pos, clicked) => {
    if (changing || screen !== 'read') return
    if (clicked && !detached) playback.stop()
    if (detached || !playback.playing) selectOffset(pos, false)
  },
})
const playback = player({
  sound: sound.player,
  production: jobs,
  readAlong,
  readingPage: () => data,
  useReadingPage,
  prefs,
  jumpPoint: async (point, flagged) =>
    navigate(flagged ? 'studio' : 'read', audioData().book, point.chapter, !flagged, point),
  onFlags: () => {
    if (detached && detached.source.book.id === data?.book.id) data.flags = detached.source.flags
    markState()
    nav()
  },
  services,
  ask,
  continuity,
  voices: () => voices,
  selectIdle: (i) => (detached ? moveAudio(i) : select(i)),
  followTime: (audio, item, current, duration) => {
    if (!detached && !changing && screen === 'read' && data === audio && item === cue())
      pages.followTime(audio, item, current, duration)
  },
  selectSpoken: (offset, until) => {
    if (detached) moveAudio(undefined, offset)
    else selectOffset(offset, true, false)
    if (until > offset) pages.spokenRange(audioData(), offset, until)
  },
  book: audioData,
  index: audioIndex,
  select: (i) => (detached ? moveAudio(i) : select(i, false)),
  getSpeech,
  authorize: jobs.authorize,
  onVersion: (item) => {
    if (screen === 'studio') {
      const index = data.cues.indexOf(item)
      if (index >= 0) paintRow(q('.cliplist').children[index], item)
      detail()
      filter()
    }
  },
  saveListening: (pos) => {
    if (detached?.source.book.id === pos.book) detached.source.listening = pos
    if (data?.book.id === pos.book) {
      data.listening = pos
      q('.resumeAudio').hidden = false
    }
    return persist('saveListening', pos)
  },
  roleColor,
  voiceOf,
  notify,
  guard,
  editor: audioEditor,
  goAudio: () => navigate('audio'),
  savePrefs,
  flush,
  advance: advanceListening,
})
const scriptDesk = proofreading({
  call,
  prefs,
  playback,
  guard,
  ask,
  flush,
  book: () => data,
  getSpeech,
  jobs,
  jump: (entry, item) => navigate('studio', entry, item.chapter, false, { id: item.id }),
  update: (scope, changes, flags) => {
    if (data?.book.id !== scope.book) return
    if (flags) {
      data.flags = flags
      nav()
      markState()
    }
    if (changes && data.chapter === scope.chapter) {
      const item = data.cues.find((c) => c.id === scope.id)
      if (item) {
        Object.assign(item, changes)
        playback.invalidate()
        if (screen === 'studio') {
          paintRow(q('.cliplist').children[data.cues.indexOf(item)], item)
          filter()
          detail()
        }
      }
    }
  },
})
const reviewer = reviewTools({
  call,
  book: () => data,
  guard,
  ask,
  notify,
  flush,
  playback,
  canChange: async (id, chapters, action) => {
    if (!(await canUpdateBook(id))) return false
    if (action !== 'check' && jobs.contains(id)) {
      notify('请先完成或移除本书的制作待办。')
      return false
    }
    if (await call('exportStatus')) {
      notify('请等导出完成后再修改。')
      return false
    }
    return data?.book.id === id
  },
  reload: async (id, chapters, action) => {
    if (action === 'reset')
      await Promise.all([
        playback.forgetChapters(id, chapters),
        director.forgetChapters(id, chapters),
      ])
    if (action === 'rename') await casting.load()
    if (data?.book.id === id && isWork())
      await navigate(screen, { id }, data.chapter, false, { id: cue()?.id, peek: true })
  },
  edit: (item, done) => scriptDesk.open(item, done),
  jump: (entry, item) => navigate('studio', entry, item.chapter, false, { id: item.id }),
})
q('.scriptDesk').onclick = guard(() => scriptDesk.open())
q('.retakeMany').onclick = guard(
  retakePanel({
    book: () => data,
    call,
    getSpeech,
    services,
    casting,
    guard,
    notify,
    prefs,
    canChange: async (id) => {
      if (!(await canUpdateBook(id))) return false
      if (await call('exportStatus')) {
        notify('请等导出完成后再重配。')
        return false
      }
      return data?.book.id === id
    },
    edit: (item, done) => scriptDesk.open(item, done),
    reload: async (id) => {
      if (data?.book.id === id && screen === 'studio')
        await navigate(screen, { id }, data.chapter, false, { id: cue()?.id, peek: true })
    },
  }),
)
q('.hubTools').onclick = guard(() => services.openHubTools())
const statistics = statsPanel({
  chapter: () => (playback.playing ? audioData()?.chapter : data?.chapter),
  prefs,
  ready: () => ready,
  book: () => (playback.playing ? audioData()?.book.id : data?.book.id),
  playback,
  guard,
  notify,
  canManage: async () => {
    if (jobs.running || continuity.running || audioEditor.dirty) {
      notify(audioEditor.dirty ? '请先保存音频编辑。' : '请先暂停制作队列与自动合成。')
      return false
    }
    return flush()
  },
  onManaged: async (bookId, changedChapter) => {
    if (
      data &&
      (!bookId || bookId === data.book.id) &&
      (!changedChapter || changedChapter === data.chapter)
    ) {
      const source = data
      const fresh = await call('open', { ...key(), mode: 'peek', compact: true, readOnly: true })
      if (source === data) {
        const indexed = new Map(fresh.cues.map((c) => [c.id, c]))
        for (const item of data.cues) {
          const current = indexed.get(item.id)
          if (current)
            Object.assign(item, {
              current: current.current,
              previous: current.previous,
              durationMs: current.durationMs,
            })
        }
        data.listening = fresh.listening
        playback.invalidate()
      }
    }
    if (screen === 'shelf') shelfPage.refresh(await call('library'))
  },
})
function dock() {
  if (screen === 'read') pages.spoken(playback.playing || detached ? audioData() : null, audioCue())
  const visible = data && playback.playing && (screen === 'shelf' || screen === 'settings')
  q('.dock').hidden = !visible
  if (!visible) return
  const paused = !root.classList.contains('playing')
  q('.dockPause').innerHTML = icon(paused ? 'play' : 'pause')
  q('.dockPause').setAttribute('aria-label', paused ? '继续播放' : '暂停播放')
  q('.dockTitle').textContent =
    data.book.title + ' · 第 ' + data.chapter + ' 章 · 第 ' + cue().id + ' 句'
}
window.addEventListener('tingmo-playback', dock)
q('.dockPause').onclick = () => q('.go').click()
q('.dockStop').onclick = () => playback.stop()
q('.dockTitle').onclick = guard(readAlong)
q('.exportChapters').onclick = guard(() => openExporter({ book: () => data, flush, prefs, notify }))

function options(el, items, value) {
  el.replaceChildren(...items.map((v) => new Option(v.label, v.value)))
  el.value = value
}
function voiceOptions() {
  const items = voices.map((v) => ({
    value: v,
    voice: v,
    label: voiceLabel(v)
      .replace(/^Microsoft /, '')
      .replace(/ Desktop$/, ''),
  }))
  voiceSelect(
    q('[data-pref=voice]'),
    systemVoices.length ? items : [{ voice: '', value: '', label: '请选择音色' }, ...items],
    prefs.voice,
  )
  if (!data) options(q('.voice'), [{ value: '', label: '跟随默认音色' }], '')
  q('.tryVoice').disabled = !prefs.voice
}
const system = matchMedia('(prefers-color-scheme:dark)')
function showPreference(el) {
  const value = el.valueAsNumber
  const text =
    el.dataset.pref === 'rate'
      ? value === 0
        ? '默认'
        : (value > 0 ? '+' : '') + value
      : ['volume', 'readerBrightness'].includes(el.dataset.pref)
        ? value + '%'
        : el.value
  el.nextElementSibling.textContent = text
  el.setAttribute('aria-valuetext', text)
}
function restyle() {
  const dark = prefs.theme === 'system' ? system.matches : prefs.theme === 'dark'
  root.style.colorScheme = dark ? 'dark' : 'light'
  root.classList.toggle('reduced', prefs.reduced)
  q('.night').innerHTML = icon(dark ? 'sun' : 'moon')
  q('.type span').textContent = prefs.size + ' px'
  q('.less').disabled = prefs.size <= 12
  q('.more').disabled = prefs.size >= 44
  for (const el of all('[data-pref]')) {
    const v = prefs[el.dataset.pref]
    if (el.type === 'checkbox') el.checked = v
    else el.value = v
    if (el.type === 'range') showPreference(el)
  }
  q('.rate').textContent = prefs.speed + '×'
  q('.tryVoice').disabled = !prefs.voice
  pages.style()
}
function setPref(k, v) {
  prefs[k] = v
  if (k === 'theme') {
    prefs.readerMode = 'auto'
    prefs.paper = 'default'
  }
  if (k === 'voice') services.updateDefault()
  if (k === 'backdrop') shelfPage.retheme()
  if (k === 'volume' || k === 'speed') playback.refresh()
  if (['voice', 'rate', 'sampleRate'].includes(k)) {
    playback.stop()
    playback.invalidate()
  }
  restyle()
  return savePrefs()
}
system.addEventListener('change', restyle)
for (const el of all('[data-pref]')) {
  if (el.type === 'range') el.oninput = () => showPreference(el)
  el.onchange = guard(() =>
    setPref(
      el.dataset.pref,
      el.type === 'range' ? el.valueAsNumber : el.type === 'checkbox' ? el.checked : el.value,
    ),
  )
}
q('.night').onclick = () => setPref('theme', root.style.colorScheme === 'dark' ? 'light' : 'dark')
q('.font').onclick = () => {
  q('.type').hidden = !q('.type').hidden
  q('.font').setAttribute('aria-expanded', !q('.type').hidden)
}
q('.less').onclick = () => setPref('size', Math.max(12, prefs.size - 1))
q('.more').onclick = () => setPref('size', Math.min(44, prefs.size + 1))
root.addEventListener('click', (e) => {
  if (!e.target.closest('.font,.type')) {
    q('.type').hidden = true
    q('.font').setAttribute('aria-expanded', 'false')
  }
})
q('.resetSettings').onclick = guard(async () => {
  if (
    !(await ask(
      '恢复默认设置？',
      '将恢复本机显示、阅读和播放偏好，关闭自动合成。服务配置、角色档案、书库、台本、预估用量和音频均会保留。',
      '恢复默认',
    ))
  )
    return
  playback.stop()
  await continuity.disable()
  Object.assign(prefs, structuredClone(defaults))
  shelfPage.retheme()
  prefs.voice = systemVoices[0] || ''
  playback.stop()
  playback.invalidate()
  restyle()
  await savePrefs()
})

let navTicket = 0,
  searchTimer
const tabs = {
  toc: '查找章节',
  marks: '查找书签和笔记',
  fullText: '搜索全书正文',
  listeningHistory: '最近 30 个收听位置',
  flags: '查找已标错台词',
}
const nav = guard(async () => {
  const ticket = ++navTicket
  if (!data || q('.nav').hidden) return
  const term = searchTerm(q('.findChapter').value)
  const query = term.toLowerCase()
  for (const name of Object.keys(tabs)) q('.' + name).setAttribute('aria-pressed', tab === name)
  q('.findChapter').placeholder = tabs[tab]
  q('.findChapter').disabled = tab === 'listeningHistory'
  const book = data.book.id,
    fragment = document.createDocumentFragment()
  let list,
    selected,
    truncated = false
  if (tab === 'fullText') {
    if (!query) {
      q('.entries').textContent = '输入文字搜索全书'
      return
    }
    q('.entries').textContent = '正在查找原文…'
    const result = await call('search', { book, query: term })
    list = result.hits
    truncated = result.truncated
  } else if (tab === 'listeningHistory') list = (await call('history', { book })).history
  else list = tab === 'marks' ? data.bookmarks : tab === 'flags' ? data.flags : data.chapters
  if (ticket !== navTicket || data.book.id !== book) return
  list = pages.catalog(data, tab, query, list, nav)
  if (tab === 'fullText' && list.length) {
    const count = document.createElement('small')
    count.setAttribute('role', 'status')
    count.textContent = truncated
      ? '显示前 ' + list.length + ' 处，请细化关键词。'
      : '找到 ' + list.length + ' 处'
    fragment.append(count)
  }
  for (const item of list) {
    const chapter = item.chapter ?? item.number
    const label =
      item.label ||
      item.note ||
      '第 ' +
        item.id +
        ' 句' +
        (tab === 'listeningHistory' ? ' · ' + (item.ms / 1000).toFixed(1) + ' 秒' : '')
    const title =
      tab === 'toc'
        ? item.title
        : '第 ' + chapter + ' 章　' + label + (item.label && item.note ? ' · ' + item.note : '')
    if (
      query &&
      tab !== 'fullText' &&
      !title.toLowerCase().includes(query) &&
      !(tab === 'toc' && String(chapter) === query)
    )
      continue
    const b = document.createElement('button')
    b.textContent = title
    const isActive = chapter === data.chapter && (tab === 'toc' || item.offset === data.offset)
    b.setAttribute('aria-pressed', isActive)
    if (isActive) selected = b
    if (tab === 'fullText') searchResult(b, item, term)
    b.onclick = guard(async () => {
      const mode = tab
      if (screen === 'read') pages.recordJump?.()
      if (!detached || mode === 'listeningHistory') playback.stop()
      if (mode === 'listeningHistory') await navigate('read', data.book, chapter, true, item)
      else {
        if (chapter !== data.chapter && !(await navigate(screen, data.book, chapter))) return
        if (mode !== 'toc') selectOffset(item.offset, true)
        if (mode === 'fullText' && screen === 'read') pages.highlight?.(item.offset, term.length)
      }
      if (innerWidth <= 940) q('.nav').hidden = true
    })
    if (tab === 'marks') {
      const update = async (enabled, note) => {
        if (!enabled && !(await confirmUnmark())) return
        if (data?.book.id !== book) throw Error('书籍已切换，请重新选择书签。')
        const state = await call('bookmark', {
          book,
          chapter,
          offset: item.offset,
          label: item.label,
          note,
          enabled,
        })
        if (data?.book.id !== book) return
        data.bookmarks = state.bookmarks
        markState()
        nav()
      }
      fragment.append(bookmarkRow(b, item, update, guard))
    } else fragment.append(b)
  }
  if (!fragment.childNodes.length)
    fragment.append(
      query
        ? '没有匹配的内容'
        : { marks: '本书暂无书签', flags: '本书暂无标错', listeningHistory: '暂无收听记录' }[tab] ||
            '暂无内容',
    )
  q('.entries').replaceChildren(fragment)
  selected?.scrollIntoView({ block: 'nearest' })
})
q('.navToggle').onclick = () => {
  q('.nav').hidden = !q('.nav').hidden
  nav()
}
q('.hideNav').onclick = () => (q('.nav').hidden = true)
for (const key of Object.keys(tabs))
  q('.' + key).onclick = () => {
    tab = key
    q('.findChapter').value = ''
    nav()
    if (key === 'fullText') q('.findChapter').focus()
  }
q('.findChapter').oninput = () => {
  navTicket++
  clearTimeout(searchTimer)
  searchTimer = setTimeout(nav, tab === 'fullText' ? 240 : 60)
}
q('.flagCue').onclick = guard(async () => {
  const state = audioData(),
    item = audioCue()
  const enabled = !isFlagged()
  const result = await call('flagCue', {
    book: state.book.id,
    chapter: state.chapter,
    id: item.id,
    enabled,
    note: Array.from(item.text).slice(0, 55).join(''),
  })
  if (audioData() !== state) return
  state.flags = result.flags
  if (data.book.id === state.book.id) data.flags = result.flags
  notify(enabled ? '已标错，在「目录 → 标错」可回到这句。' : '已清除标错')
  nav()
  markState()
})
function isFlagged() {
  const state = audioData()
  return state.flags?.some((f) => f.chapter === state.chapter && f.id === audioCue()?.id)
}
q('.resumeAudio').onclick = guard(() => navigate('read', data.book, undefined, true))
q('.cueAudio').onclick = guard(() => playback.editCurrent())
q('.prevChapter').onclick = guard(() =>
  screen === 'read' ? pages.chapter(-1) : navigate(screen, data.book, data.chapter - 1),
)
q('.nextChapter').onclick = guard(() =>
  screen === 'read' ? pages.chapter(1) : navigate(screen, data.book, data.chapter + 1),
)
function useReadingPage() {
  if (!detached) return
  playback.stop()
  detached = null
  playback.invalidate()
  locate(false)
}
for (const button of all('.readFromPage,.cueAudio'))
  button.addEventListener(
    'click',
    () => {
      if (!playback.readingSelection || button.matches('.cueAudio')) useReadingPage()
    },
    true,
  )
q('.go').addEventListener(
  'click',
  () => {
    if (!playback.playing) useReadingPage()
  },
  true,
)
async function handleSelection({ action, start, end, text, spoken, source, book, chapter }) {
  if (action === 'search' && screen === 'read' && data?.book.id === book && !changing) {
    q('.nav').hidden = false
    q('.fullText').click()
    q('.findChapter').value = searchTerm(text)
    return nav()
  }
  if (
    screen === 'read' &&
    !changing &&
    data?.book.id === (book?.id ?? book) &&
    chapter !== data.chapter
  ) {
    if (action === 'note') {
      if (!(await navigate('read', data.book, chapter, false, { readOffset: start, strip: true })))
        return
    } else if (action === 'edit') {
      if (await navigate('studio', data.book, chapter, false, { readOffset: start }))
        q('.speech').focus()
      return
    } else if (
      action === 'read' &&
      !(await navigate('read', data.book, chapter, false, { readOffset: start, strip: true }))
    )
      return
  }
  const current = data
  if (
    !current ||
    screen !== 'read' ||
    changing ||
    current.book.id !== (book?.id ?? book) ||
    chapter !== data.chapter
  )
    return
  if (action === 'read') {
    useReadingPage()
    return playback.readSelection({ start, end, text: spoken ?? text, source })
  }
  if (action === 'edit') {
    const line = current.cues.find((c) => c.end > start)
    if (line && (await navigate('studio', current.book, chapter, false, { id: line.id })))
      q('.speech').focus()
    return
  }
  if (action !== 'note') return
  const scope = key(),
    old = current.bookmarks.find((b) => b.chapter === chapter && b.offset === start)
  const p = panel(
    old ? '编辑书摘' : '摘录选文',
    '<p class="quote muted"></p><label>笔记<textarea name="note" maxlength="1000" rows="5" placeholder="写下想法"></textarea></label>',
  )
  const excerpt = Array.from(text).slice(0, 100).join('')
  p.get('.quote').textContent = excerpt + (excerpt.length < text.length ? '…' : '')
  p.get('textarea').value = old?.note ?? ''
  p.submit(async ({ note }) => {
    const result = await call('bookmark', {
      ...scope,
      offset: start,
      enabled: true,
      label: excerpt,
      note,
    })
    if (current !== data) return
    data.bookmarks = result.bookmarks
    nav()
    markState()
    notify('已保存到书摘')
  })
}
function markState() {
  q('.flagCue').setAttribute('aria-pressed', !!isFlagged())
  q('.flagCue').title = detached ? '标记或清除正在朗读的这句错误' : '标记或清除本句错误'
  q('.resumeAudio').hidden = !data.listening
  const exists = data.bookmarks.some((m) => m.chapter === data.chapter && m.offset === data.offset)
  q('.mark').setAttribute('aria-pressed', exists)
  return exists
}
const confirmUnmark = () => ask('删除这条书签？', '摘录与笔记将一并删除。', '删除')
q('.mark').onclick = guard(async () => {
  const current = data
  const enabled = !markState()
  const offset = data.offset
  const label = Array.from(data.body.slice(offset).trimStart() || cue().text)
    .slice(0, 96)
    .join('')
  if (!enabled && (!(await confirmUnmark()) || current !== data)) return
  const result = await call('bookmark', { ...key(), offset, enabled, label })
  if (current !== data) return
  data.bookmarks = result.bookmarks
  notify(enabled ? '已添加书签' : '已移除书签')
  nav()
  markState()
})

function paintRow(row, item) {
  row.dataset.r = roleColor(item.role)
  row.innerHTML = '<small></small><b></b><span></span>' + (item.checked ? icon('check', 15) : '')
  row.querySelector('small').textContent = String(item.id).padStart(2, '0')
  row.querySelector('b').textContent = item.role
  row.title = item.role
  row.querySelector('span').textContent = item.speech || item.text
  row.setAttribute(
    'aria-label',
    '第 ' + item.id + ' 句，' + item.role + '，' + (item.speech || item.text),
  )
}
function filter() {
  const needle = q('.findCue').value.toLowerCase().trim()
  const hints = suspicious(data.cues)
  for (const c of data.cues) if (c.issues) hints.set(c.id, c.issues)
  for (const [i, item] of data.cues.entries()) {
    const row = q('.cliplist').children[i]
    row.classList.toggle('questionable', hints.has(item.id) && !item.reviewed)
    row.title = hints.get(item.id) || item.role
    row.hidden = !!(
      (pendingOnly === 2 ? item.reviewed || !hints.has(item.id) : pendingOnly && item.checked) ||
      (needle && ![item.text, item.speech, item.role].some((v) => v.toLowerCase().includes(needle)))
    )
  }
  q('.unchecked').setAttribute('aria-pressed', !!pendingOnly)
  q('.unchecked').textContent = pendingOnly === 2 ? '仅疑点' : pendingOnly ? '仅待核对' : '待核对'
  const recordingLanguage = q('.recordingLanguage')
  const moss = !prefs.productionSolo && services.speechPolicy().protocol === 'moss'
  const retakes = moss ? localTakes(data, casting.resolve).length : 0
  const pending = data.cues.some((c) => !c.current)
  const language = chapterLanguage(data.cues, prefs.languages?.[data.book.id])
  recordingLanguage.textContent = retakes
    ? 'MOSS 可重配 ' + retakes + ' 句本机录音　自动识别角色并选声'
    : (moss && pending ? 'MOSS 自动配音　' : '') + language
  recordingLanguage.title = retakes
    ? recordingLanguage.textContent + '　' + language
    : recordingLanguage.textContent
  q('.produce').title = prefs.productionSolo
    ? '单音色制作'
    : retakes || pending
      ? '自动识别角色、匹配音色并合成。开始前确认范围和用量。'
      : '本章已配齐，打开音频编辑'
  q('.count').textContent =
    data.cues.filter((c) => c.checked).length + ' / ' + data.cues.length + ' 已核对'
}
function rows() {
  pendingOnly = false
  q('.findCue').value = ''
  const fragment = document.createDocumentFragment()
  data.cues.forEach((item, i) => {
    const row = document.createElement('button')
    paintRow(row, item)
    row.onclick = () => {
      playback.stop()
      select(i)
    }
    fragment.append(row)
  })
  q('.cliplist').replaceChildren(fragment)
  filter()
}
q('.findCue').oninput = filter
q('.unchecked').onclick = () => {
  pendingOnly = pendingOnly === true ? 2 : pendingOnly ? false : true
  filter()
}
function detail() {
  const item = cue()
  const recorded = !!item.current
  const retake = recorded || !!item.pendingVersion
  q('.details').dataset.recorded = String(recorded)
  q('.preview').textContent = recorded ? '试听录音' : '生成试听'
  q('.editCue').textContent = recorded ? '编辑音频' : '生成并编辑'
  q('.retakeCue').textContent = retake ? '重配本句' : '仅生成录音'
  q('.retakeCue').title = retake ? '重新配音，成功后才替换旧录音' : '生成并保存本句录音，不自动播放'
  const restore = q('.restoreCue')
  restore.dataset.unavailable = String(!item.previous)
  restore.disabled = !item.previous || q('.details').inert
  restore.title = item.previous ? '切换到上一版录音和台本' : '本句还没有上一版录音'
  q('.recordingState').textContent = item.current
    ? '已有录音 · ' +
      (item.durationMs ? (item.durationMs / 1000).toFixed(1) + ' 秒 · ' : '') +
      '改稿或换声后请重配'
    : item.pendingVersion
      ? '修订待重配 · 旧录音可在全书校对试听'
      : '暂无录音 · 生成后自动保存'
  q('.now .muted').textContent = item.role + ' · 第 ' + item.id + ' 句'
  q('.details').dataset.r = roleColor(item.role)
  q('.details h3 span').textContent = '第 ' + item.id + ' 句'
  q('.speaker strong').textContent = item.role
  q('.speaker strong').title = item.role
  const actor = casting.resolve(data.book, item.role)
  const routeId = prefs.productionSolo ? '' : actor.profileId || ''
  const route = services.routes().find((v) => v.id === routeId)
  const targetVoice = voiceOf(item.role)
  const moss = route?.protocol === 'moss' && targetVoice?.startsWith('在线 · ')
  const caption = q('.speaker .muted')
  caption.textContent = item.route?.mobileSolo
    ? '手机单音色 · 原引擎未核实'
    : !prefs.productionSolo && actor.readerIssue
      ? actor.readerPending
        ? '独立模型待核对'
        : '独立模型不可用'
      : (moss ? 'MOSS · ' : '') + voiceLabel(targetVoice || '未配置音色')
  const recordedVoice = item.current && item.route?.voice
  if (!recorded && !prefs.productionSolo && !actor.voice && !actor.reader && !actor.readerIssue) {
    const selected = caption.textContent
    caption.textContent =
      targetVoice && !targetVoice.startsWith('在线 · ')
        ? '本机试听 · ' + selected
        : '整章制作时自动选声'
    caption.title = '单句试听 · ' + selected + '。制作本章会先检查在线语音服务与角色选声设置。'
  } else if (recordedVoice && !item.route.mobileSolo && recordedVoice !== targetVoice) {
    const original = recordedVoice.startsWith('在线 · ') ? voiceLabel(recordedVoice) : '本机音色'
    caption.title = '现有录音 · ' + voiceLabel(recordedVoice) + '，重配 · ' + caption.textContent
    caption.textContent = '现有录音 · ' + original
  } else caption.title = caption.textContent
  const roles = new Set(['旁白', '对白', ...data.cues.map((c) => c.role)])
  q('#roles').replaceChildren(...Array.from(roles, (x) => new Option(x, x)))
  q('.role').value = item.role
  q('.sampleForRole').hidden = !(route?.acceptsReference && route.voices?.includes(targetVoice))
  q('.sampleForRole').onclick = guard(() =>
    services.openSamples({ profileId: routeId, voice: targetVoice }),
  )
  q('.voice').closest('label').hidden = !!prefs.productionSolo
  selectedVoice = casting.voiceMenu(
    q('.voice'),
    actor.local ? actor : null,
    !actor.local && actor.voice
      ? '跟随档案 · ' + voiceLabel(actor.voice)
      : moss
        ? '跟随 MOSS 默认音色'
        : '跟随默认音色',
  )
  q('.speech').value = item.speech
  q('.speech').closest('label').firstChild.textContent =
    item.speech || item.delivery?.translation ? speechLabel(item) : '配音文本'
  q('.speech').placeholder = item.text
  q('.speech').title = '原文 · ' + item.text
  q('.emotion').value = item.mood
  q('.pause').value = item.pause
  q('.details output').textContent = item.pause.toFixed(1) + ' 秒'
  q('.ok').setAttribute('aria-pressed', item.checked)
  q('.ok').innerHTML = item.checked ? icon('undo') + '撤销核对' : icon('check') + '标为已核对'
}
function locate(follow = true) {
  const item = cue()
  if (!item) return
  if (screen === 'read') pages.show(item, follow)
  if (screen === 'studio') {
    const row = q('.cliplist').children[cursor]
    const old = q('.cliplist .active')
    old?.classList.remove('active')
    old?.setAttribute('aria-pressed', 'false')
    row.classList.add('active')
    row.setAttribute('aria-pressed', 'true')
    if (follow) row.scrollIntoView({ block: 'nearest', behavior: reduced() ? 'instant' : 'smooth' })
    detail()
  }
  displayAudio()
}
function displayAudio() {
  const item = audioCue()
  if (!item) return
  q('.now strong').textContent = audioData().book.title
  q('.now .muted').textContent = item.role + ' · 第 ' + item.id + ' 句'
  if (screen === 'read') pages.spoken(playback.playing || detached ? audioData() : null, item)
  playback.updateStepButtons()
  markState()
  playback.draw()
}
function moveAudio(index, offset) {
  const source = detached.source
  if (index === undefined) {
    index = source.cues.findIndex((c) => c.end > offset)
    if (index < 0) index = source.cues.length - 1
  }
  if (!source.cues[index]) return
  detached.cursor = index
  source.offset = offset ?? source.cues[index].start
  displayAudio()
}
function chapterHeader() {
  q('.chapterName').textContent = data.book.title
  q('.prevChapter').disabled = data.chapter === 1 && !(screen === 'read' && data.book.series)
  q('.nextChapter').disabled =
    data.chapter === data.chapters.length && !(screen === 'read' && data.book.series)
  q('.scripttitle .muted').textContent = q('.chapterhead small').textContent =
    '第 ' + data.chapter + ' 章　/　共 ' + data.chapters.length + ' 章'
  const title = currentChapter().title
  for (const heading of all('.scripttitle h2, .chapterhead h2'))
    heading.textContent = heading.title = title
  nav()
}
async function setFollow(enabled) {
  if (changing || screen !== 'read' || !data) return
  if (!enabled) {
    if (detached || !playback.playing) return
    detached = { source: data, cursor }
    data = { ...data }
    pages.adopt(data)
    displayAudio()
    return
  }
  if (!detached) return
  const anchor = detached
  if (!(await flush()) || detached !== anchor || changing || screen !== 'read') return
  changing = true
  root.dataset.busy = 'true'
  try {
    pages.recordJump?.()
    if (data.book.id === anchor.source.book.id) {
      anchor.source.bookmarks = data.bookmarks
      anchor.source.flags = data.flags
    } else {
      artwork(anchor.source.book, prefs.backdrop)
      miniature(anchor.source.book)
    }
    data = anchor.source
    cursor = anchor.cursor
    detached = null
    chapterHeader()
    if (!pages.adopt(data)) await pages.open(data)
    locate(true)
    requestAnimationFrame(() => playback.followNow())
  } finally {
    changing = false
    root.dataset.busy = 'false'
  }
}
function selectOffset(pos, follow = true, save = true) {
  if (!data) return
  let offset = Math.max(0, Math.min(pos, data.body.length))
  if (/[\uDC00-\uDFFF]/.test(data.body.charAt(offset))) offset--
  const i = data.cues.findIndex((c) => offset < c.end)
  cursor = i < 0 ? data.cues.length - 1 : i
  data.offset = offset
  locate(follow)
  if (save) {
    clearTimeout(saveTimer)
    pendingPosition =
      screen === 'studio'
        ? ['saveStudio', { ...key(), id: cue().id }]
        : ['saveReading', { ...key(), offset }]
    saveTimer = setTimeout(savePosition, 250)
  }
}
function select(i, save = true) {
  if (data.cues[i]) selectOffset(data.cues[i].start, true, save)
}
q('.back').onclick = guard(() => playback.step(-1))
q('.next').onclick = guard(() => playback.step(1))
function editCue(field, value) {
  playback.stop()
  const old = cue(),
    item = { ...old, [field]: value }
  if (field !== 'checked') {
    item.checked = false
    item.reviewed = false
    delete item.issues
  }
  if (field === 'speech' && old.delivery && old.speech !== value)
    item.delivery = manualDelivery(old, value)
  data.cues[cursor] = item
  persist('updateCue', { ...key(), ...item })
  paintRow(q('.cliplist').children[cursor], item)
  filter()
  detail()
  if (field !== 'checked') playback.invalidate(cursor)
  if (pendingOnly && item.checked) {
    const i = data.cues.findIndex((c, j) => !c.checked && j > cursor)
    if (i >= 0) select(i)
  }
}
q('.ok').onclick = () => editCue('checked', !cue().checked)
q('.role').onchange = (e) => editCue('role', e.target.value.trim() || cue().role)
q('.speech').onchange = (e) => editCue('speech', e.target.value.trim())
q('.emotion').onchange = (e) => editCue('mood', e.target.value)
q('.pause').oninput = (e) =>
  (q('.details output').textContent = e.target.valueAsNumber.toFixed(1) + ' 秒')
q('.pause').onchange = (e) => editCue('pause', e.target.valueAsNumber)
q('.voice').onchange = guard(async () => {
  playback.stop()
  await casting.bind(data.book, cue().role, selectedVoice())
  if (screen === 'studio') detail()
  playback.invalidate()
})

async function applyChanges(changes, source) {
  if (data !== source) throw new Error('章节已切换，请重新打开。')
  if (!changes.length) return
  playback.stop()
  if (!(await flush())) return
  const result = await call('updateCues', { ...key(), cues: changes })
  if (data !== source) return
  const updates = new Map(result.cues.map((c) => [c.id, c]))
  for (const item of source.cues)
    if (updates.has(item.id)) Object.assign(item, updates.get(item.id))
  playback.invalidate()
  if (screen === 'studio') {
    rows()
    locate()
  }
}
function readAlong() {
  const section = audioData()
  if (!section) return
  const target = playback.playing || detached ? { readAlong: true } : { readOffset: section.offset }
  return navigate('read', section.book, section.chapter, false, target)
}
let movingPlayer
async function advanceListening({ chapter: requested, delta = 1, canAdvance } = {}) {
  const original = audioData()
  // An audio chapter may end while Foliate is opening the original text.
  // Let the screen transfer finish without losing that automatic turn.
  if (movingPlayer) await movingPlayer
  if (!original || audioData() !== original) return false
  const available = automaticScope(original, prefs)
  let book = original.book,
    chapter =
      requested ??
      (delta < 0
        ? available.findLast((c) => c.number < original.chapter)
        : available.find((c) => c.number > original.chapter)
      )?.number
  if (!chapter) {
    if (!book.series || !continuity.plan(original).seriesContinuous) return false
    const volumes = (await call('library')).books.filter(
      (b) => !b.hidden && b.series === book.series && (b.volume - book.volume) * delta > 0,
    )
    for (const volume of volumes.sort((a, b) => (a.volume - b.volume) * delta)) {
      if ((!detached && changing) || audioData() !== original) return false
      const candidate = await call('open', {
        book: volume.id,
        chapter: 1,
        mode: 'peek',
        readOnly: true,
      })
      chapter = automaticScope(candidate, prefs).at(delta < 0 ? -1 : 0)?.number
      if (chapter) {
        book = volume
        break
      }
    }
    if (!chapter || (!detached && changing) || audioData() !== original) return false
  }
  if (canAdvance && (!(await canAdvance(book, chapter)) || audioData() !== original)) return false
  if (detached) {
    const session = detached
    const opened = await call('open', { book: book.id, chapter, mode: 'listen' })
    if (!opened.cues.length || detached !== session || session.source !== original) return false
    session.source = opened
    session.cursor = 0
    opened.offset = opened.cues[0].start
    playback.invalidate()
    displayAudio()
    return true
  }
  if (!isWork()) {
    if (changing || !(await flush())) return false
    const section = await call('open', { book: book.id, chapter, mode: 'listen' })
    if (changing || isWork()) return false
    data = section
    cursor = 0
    data.offset = data.cues[0].start
    playback.invalidate()
    return true
  }
  return navigate(screen, book, chapter, false, { advance: true })
}
async function navigate(next, entry, chapter, listen = false, target = {}) {
  if (!ready || changing) return false
  const route = readingRoute({
    screen,
    next,
    entry,
    chapter,
    listen,
    target,
    source: audioData(),
    session: playback.session || (detached && target.readAlong ? 'book' : null),
  })
  if (route === 'stay') return true
  const along = route === 'follow' || route === 'resume'
  const browse = route === 'browse'
  if (along && screen === 'read') {
    if (detached) await setFollow(true)
    if (detached || changing || screen !== 'read') return false
    locate(true)
    playback.followNow()
    if (route === 'resume') await playback.resume()
    return true
  }
  let returned
  if (route || (playback.playing && ['shelf', 'settings'].includes(next)))
    movingPlayer = new Promise((resolve) => {
      returned = resolve
    })
  changing = true
  root.dataset.busy = 'true'
  try {
    if (
      playback.rendering &&
      !(await ask('停止本章制作？', '已完成的句子会保留在本机。', '停止制作'))
    )
      return false
    const work = next === 'read' || next === 'studio'
    const exploring =
      !!detached &&
      screen === 'read' &&
      next === 'read' &&
      !listen &&
      !target.advance &&
      (!entry ||
        entry.id === data.book.id ||
        (data.book.series && entry.series === data.book.series))
    if (screen === 'settings' && next !== 'settings') await privacy.page(false)
    const background =
      playback.playing && (next === 'settings' || next === 'shelf') && !playback.rendering
    if (!background && !exploring && !route && !target.advance) playback.stop()
    stopEditor()
    if (!(await flush())) return false
    if (detached && !exploring) {
      if (background) {
        data = detached.source
        cursor = detached.cursor
      }
      detached = null
      if (!background) playback.invalidate()
    }
    let position
    if (work && !along) {
      const b = entry || (data && !data.book.hidden ? data.book : shelfPage.selected())
      const id = b.id ?? (await call('sample', { index: b.index })).id
      const mode = listen || target.advance ? 'listen' : target.peek ? 'peek' : next
      if (next === 'studio' && !entry && screen === 'read') chapter = data.chapter
      let opened = await call('open', { book: id, chapter, mode })
      if (listen && !chapter && !target.id && !opened.listening) {
        const first = await playback.firstRecording(opened)
        if (first) {
          if (first !== opened.chapter)
            opened = await call('open', { book: id, chapter: first, mode })
          opened.offset = 0
        }
      }
      if (!opened.cues.length) throw new Error('本章没有正文。')
      position = target.id
        ? target
        : listen
          ? opened.listening
          : target.advance
            ? opened.cues[0]
            : next === 'studio'
              ? opened.studio
              : null
      if (position)
        opened.offset = opened.cues.find((c) => c.id === position.id)?.start ?? opened.offset
      if (target.readOffset != null)
        opened.offset = target.readOffset < 0 ? opened.body.length : target.readOffset
      if (target.fromListening) opened.offset = listeningAnchor(opened, target.fromListening)
      if (data?.book.id !== id) {
        tab = 'toc'
        q('.findChapter').value = ''
      }
      if (browse) detached = { source: data, cursor }
      data = opened
    }
    shelfPage.leave()
    const retained = target.strip && screen === 'read' && next === 'read' && pages.adopt(data, true)
    if (!retained) pages.close()
    screen = next
    root.dataset.page = screen
    dock()
    q('.home').hidden = next !== 'shelf'
    q('.work').hidden = q('.chapterbar').hidden = q('.player').hidden = !work
    q('.reader').hidden = q('.font').hidden = next !== 'read'
    q('.desk').hidden = next !== 'studio'
    q('.exportChapters').hidden = next !== 'studio'
    q('.audio-page').hidden = next !== 'audio'
    q('.prefs').hidden = next !== 'settings'
    for (const el of all('[data-screen]'))
      el.setAttribute('aria-pressed', el.dataset.screen === screen)
    if (next === 'shelf') {
      shelfPage.refresh(await call('library'))
      q('.home').scrollTop = 0
    }
    if (next === 'settings') {
      await privacy.page(true)
      guard(() => services.refresh())()
    }
    if (work) {
      artwork(data.book, prefs.backdrop)
      miniature(data.book)
      if (!exploring && !route) playback.invalidate()
      chapterHeader()
      if (screen === 'studio') rows()
      else if (!retained) await pages.open(data)
      if (along) {
        locate(true)
        requestAnimationFrame(() => playback.followNow())
      } else
        selectOffset(
          data.offset,
          !retained,
          target.readOffset != null ||
            !!target.fromListening ||
            (next === 'studio' && !target.advance),
        )
    }
    // Keep the player, toolbar and Foliate frame on a stable hit-test surface
    // throughout chapter changes, including at fractional display scale.
    const panel = work
      ? q(next === 'read' ? '.chapterhead' : '.scripttitle')
      : q(next === 'shelf' ? '.home' : next === 'audio' ? '.audio-page' : '.prefs')
    if (!target.strip && !reduced())
      panel.animate(
        [
          { opacity: 0.35, transform: 'translateY(6px)' },
          { opacity: 1, transform: 'none' },
        ],
        { duration: 300, easing: 'cubic-bezier(.2,.75,.25,1)' },
      )
    if (route === 'resume') guard(playback.resume)()
    else if (listen) {
      guard(() => playback.listen(false, position))()
      if (!target.advance && !jobs.running) guard(sound.offer)(data)
    }
    return true
  } finally {
    changing = false
    root.dataset.busy = 'false'
    if (returned) {
      movingPlayer = undefined
      returned()
    }
  }
}
for (const el of all('[data-screen]')) el.onclick = guard(() => navigate(el.dataset.screen))
q('.brand').onclick = guard(() => navigate('shelf'))
q('.openNotes').onclick = guard(() =>
  notebook({
    notify,
    guard,
    jump: async (entry) => {
      if (await navigate('read', { id: entry.book }, entry.chapter)) selectOffset(entry.offset)
    },
  }),
)

function shortcut(e) {
  if (
    e.defaultPrevented ||
    q('dialog[open]') ||
    e.isComposing ||
    e.target.closest?.('input,select,textarea')
  )
    return
  if (e.key === 'Escape') {
    if (screen === 'shelf') shelfPage.restore()
    q('.nav').hidden = true
    q('.type').hidden = true
    playback.stop()
    useReadingPage()
    stopEditor()
    return
  }
  if (!isWork()) return
  if (e.ctrlKey && e.shiftKey && e.code === 'KeyF') {
    e.preventDefault()
    guard(scriptDesk.open)()
    return
  }
  if (e.ctrlKey && e.shiftKey && e.code === 'KeyL' && !playback.readingSelection) useReadingPage()
  if (playback.shortcut?.(e)) return
  if (e.ctrlKey && e.key.toLowerCase() === 'f') {
    e.preventDefault()
    q('.nav').hidden = false
    q('.fullText').click()
  }
  if (e.code === 'Space' && !e.target.closest?.('button')) {
    e.preventDefault()
    q('.go').click()
  }
  if (['ArrowLeft', 'ArrowRight'].includes(e.key)) {
    e.preventDefault()
    const forward = e.key === 'ArrowRight'
    if (e.ctrlKey) q(forward ? '.nextChapter' : '.prevChapter').click()
    else if (screen === 'read') pages.turn(forward)
    else q(forward ? '.next' : '.back').click()
  }
}
document.addEventListener('keydown', shortcut)
window.tingmo.onClose(
  guard(async () => {
    if (exiting) return
    exiting = true
    try {
      document.activeElement?.blur()
      if (
        playback.rendering &&
        !(await ask('停止制作并退出？', '已生成的句子会保留在本机。', '退出'))
      )
        return
      if (!(await audioEditor.pending())) return
      playback.stop()
      if (q('.confirm').open) q('.confirm').close('no')
      if (jobs.running) notify('正在保存当前制作进度…')
      await Promise.all([jobs.settle(), continuity.settle(), casting.settle()])
      if (!(await flush())) return
      stopEditor()
      await call('closed')
    } finally {
      exiting = false
    }
  }),
)
settingsNavigation(q('.prefs'), reduced)
locationSettings({
  guard,
  prepare: async () => {
    if (jobs.running || continuity.running || playback.rendering)
      throw Error('请先暂停制作和自动合成，再迁移数据。')
    if (audioEditor.dirty) throw Error('请先保存音频编辑。')
    playback.stop()
    await Promise.all([jobs.settle(), continuity.settle(), casting.settle()])
    if (!(await flush())) throw Error('有修改还未保存，已取消迁移。')
  },
})

async function start() {
  if (!(await welcomeAgreement())) return call('closed')
  let initial
  try {
    initial = await call('initial')
  } catch (e) {
    notify(e.message)
  }
  const state = await call('library')
  Object.assign(prefs, state.settings)
  await privacy.load()
  await casting.load()
  await director.load()
  void sound.load()
  restyle()
  try {
    systemVoices = await call('voices')
  } catch {
    notify('系统语音不可用，仍可阅读和编辑本地音频。')
  }
  voices = systemVoices
  await services.load().catch((e) => notify(e.message))
  if (!voices.includes(prefs.voice))
    prefs.voice = systemVoices.find((v) => v.includes('Huihui')) || systemVoices[0] || ''
  voiceOptions()
  restyle()
  ready = true
  shelfPage.refresh(state)
  jobs.restore((await call('workState', { name: 'production' })).tasks)
  await continuity.load()
  if (initial || (prefs.resume && state.books.some((b) => !b.hidden)))
    await navigate('read', initial)
  else
    for (const el of all('[data-screen]'))
      el.setAttribute('aria-pressed', el.dataset.screen === 'shelf')
  root.dataset.ready = 'true'
}
start().catch((e) => {
  q('.chapterline').textContent = e.message
  notify(e.message)
})
