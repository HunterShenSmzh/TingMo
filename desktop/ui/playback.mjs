import { decode } from './editor.mjs'
import { leveledWave, recordedGap } from './audio-level.mjs'
import { duration, maxSamples, peaks, stamp } from './pcm.mjs'
import { playerControls } from './player-controls.mjs'
import { listenQueue } from './player-queue.mjs'
import { listeningJournal, playerLog } from './player-log.mjs'
import { playerFocus } from './player-focus.mjs'
import { awaitRecording, listeningMenu, pagePlan } from './player-listening.mjs'
import { chapterMenu, inSample, playSample, samplePicker, sampleReady } from './player-sample.mjs'
import {
  pageCues,
  selectionCues,
  moveSpoken,
  spokenStart,
  spokenStep,
  temporaryReader,
  temporarySpeed,
  chunkSize,
} from './player-temporary.mjs'
import { retainedExceptions } from './player-scope.mjs'
import { continuationMode, firstRecording as firstReady, nextRecording } from './player-route.mjs'
import {
  gapDelay,
  listenRate,
  canShorten,
  longSilences,
  skipSilence,
  locate,
  resumeRewind,
  resumeSeconds,
  silenceEdges,
  sleepGain,
  timeline,
} from './player-timeline.mjs'

const q = (s) => document.querySelector(s)
const wave = q('.wave canvas'),
  seek = q('.wave input')
const voices = ['#9c84ed', '#ed73ab', '#4abadd']
const expressive = { 自然: [0, 100], 低语: [-1, 68], 疑问: [1, 94], 温柔: [-1, 88], 紧张: [2, 100] }
const activityChanged = () => window.dispatchEvent(new Event('tingmo-playback'))
export function speechFor(cue, voice, rate) {
  const [adjust, volume] = Object.hasOwn(expressive, cue.mood)
    ? expressive[cue.mood]
    : expressive['自然']
  return { voice, text: cue.speech || cue.text, rate: rate + adjust, volume }
}

export function player({
  sound,
  prefs,
  book,
  index,
  select,
  selectSpoken,
  followTime,
  readAlong,
  readingPage = book,
  useReadingPage,
  selectIdle = select,
  voices: availableVoices = () => [],
  services,
  ask,
  continuity,
  production,
  jumpPoint,
  onFlags,
  roleColor,
  voiceOf,
  notify,
  guard,
  editor,
  goAudio,
  advance,
  savePrefs,
  saveListening,
  getSpeech = (cue) => speechFor(cue, voiceOf(cue.role), prefs.rate),
  authorize = async () => true,
  onVersion,
  flush,
}) {
  let job = 0,
    playing = false,
    paused = false,
    rendering = false,
    source,
    visualFrame,
    preview = false,
    excerpt,
    intent = 'ordinary',
    readingSelection = false,
    passage,
    moving = false,
    heldSeek = false,
    pending,
    dragging,
    timer,
    countdown
  let edges = [],
    queue = []
  const call = window.tingmo.call
  const journal = listeningJournal(saveListening)
  const log = playerLog({
    call,
    book,
    ask,
    guard,
    flush,
    onHistoryChanged: journal.forget,
    jumpPoint: (point, flagged) => {
      if (flagged) focus.close()
      return jumpPoint(point, flagged)
    },
    onFlags: () => {
      onFlags?.()
      focus.refresh()
    },
  })
  const badge = document.createElement('div')
  badge.className = 'playerSource'
  const normal = q('.now .muted')
  normal.after(badge)
  function showMode(text = '') {
    badge.title = badge.textContent = text
    if (readingSelection) badge.style.setProperty('--read-position', '0%')
    else badge.style.removeProperty('--read-position')
    normal.hidden = !!text
    badge.hidden = !text
  }
  showMode()
  const readOriginal = temporaryReader({ prefs, voices: availableVoices, services, ask, call })
  async function chooseVoice({ voice, profileId }) {
    if (readingSelection) stop()
    readOriginal.revoke()
    prefs.temporaryVoice = voice
    prefs.temporaryProfile = profileId
    refresh()
    await savePrefs()
  }
  const playlist = listenQueue({
    call,
    book,
    guard,
    notify,
    play: (chapter) => turn(1, true, chapter),
    changed: () => {
      if (playlist.active(book())) continuity?.stop()
      refresh()
    },
  })
  const plan = (data) => continuity?.plan(data) ?? prefs
  const panel = playerControls({
    prefs,
    book,
    voices: availableVoices,
    routes: () => services.routes(),
    chooseVoice: guard(chooseVoice),
    configureReader: guard(async () => {
      const id = await services.openCustom()
      if (!id) return
      const route = services.routes().find((r) => r.id === id)
      if (!route?.voices.length) return notify('已保存服务，请在常用配置中启用音色。')
      await chooseVoice({ voice: route.voices[0], profileId: id })
      notify('已选择临时朗读服务 · ' + route.label)
    }),
    readPage: guard(readFromPage),
    listenPage: guard(openListeningMenu),
    reading: () => readingSelection,
    stop,
    openQueue: guard(playlist.open),
    openHistory: guard(log.history),
    openJump: guard(log.jump),
    queueLength: () => playlist.order(book()).length,
    plan,
    automatic: () => !!(book() && continuity?.enabled(book())),
    configure: guard(async () => {
      if (book()) await continuity?.settings(book())
      refresh()
    }),
    change: guard(async (key, value) => {
      if (['continuous', 'seriesContinuous', 'defaults'].includes(key) && continuity && book()) {
        try {
          await continuity.setPlan(book(), key, value)
          if (
            playing &&
            intent === 'ordinary' &&
            !continuity.enabled(book()) &&
            source?.cue?.current
          )
            intent = 'recorded'
        } finally {
          refresh()
        }
        return
      }
      prefs[key] = value
      if (['unfilteredBooks', 'continuous', 'seriesContinuous'].includes(key)) continuity?.stop()
      if (key === 'continuous' || key === 'seriesContinuous' || key === 'levelVoice') {
        const setting = q('[data-pref="' + key + '"]')
        if (setting) setting.checked = value
      }
      refresh()
      await savePrefs()
    }),
    skip: (delta) => seekTo(elapsed() + delta),
    setTimer,
  })
  const total = () => edges.at(-1) || 0
  const getCues = () => book()?.cues || []
  const focus = playerFocus({
    state: () => ({
      running: playing && !paused,
      data: book(),
      index: index(),
      audio: queue[index()],
      seconds: elapsed() - (edges[index()] || 0),
      remaining:
        Math.max(0, total() - elapsed()) / (source?.media.playbackRate || prefs.speed || 1),
      rendering,
      selection: readingSelection,
    }),
    guard,
    shortcut,
    seek: jump,
    prefs,
    chapter: (number) => turn(1, true, number),
    history: log.history,
    queue: playlist.open,
    jump: log.jump,
    repair: (point) => jumpPoint(point, true),
    readAlong,
    openContinuous: panel.openContinuous,
    upcoming: (data) => ({
      plan: plan(data),
      order: playlist.active(data) ? playlist.order(data) : null,
      chapters: timer?.chapters,
      preview,
      intent,
      automatic: intent === 'ordinary' && !!continuity?.enabled(data),
      producing: !!production?.running,
      making: (chapter) => production?.making({ book: data.book, chapter }, 1),
    }),
    showReader: panel.openReading,
    onFlags,
  })
  const headset = {
    play: () => paused && q('.go').click(),
    pause: () => !paused && q('.go').click(),
    stop,
    previoustrack: () => step(-1),
    nexttrack: () => step(1),
    seekbackward: ({ seekOffset }) => seekTo(elapsed() - (seekOffset || prefs.rewindSec)),
    seekforward: ({ seekOffset }) => seekTo(elapsed() + (seekOffset || prefs.forwardSec)),
    seekto: ({ seekTime }) => Number.isFinite(seekTime) && seekTo(edges[index()] + seekTime),
  }
  let usingHeadset = false
  function updateMediaKeys() {
    const session = navigator.mediaSession
    if (!session || playing === usingHeadset) return
    usingHeadset = playing
    for (const [key, run] of Object.entries(headset)) {
      try {
        session.setActionHandler(key, playing ? guard(run) : null)
      } catch {
        // Some operating systems expose only a subset of media controls.
      }
    }
  }

  function refresh() {
    panel.refresh()
    updateStepButtons()
    if (source) {
      source.media.playbackRate = readingSelection
        ? temporarySpeed(prefs)
        : listenRate(prefs, preview ? null : source.cue)
      adjustVolume()
    }
  }
  function controls() {
    const btn = q('.go')
    btn.innerHTML =
      playing && !paused
        ? '<svg width="16" height="18" viewBox="0 0 16 18" fill="currentColor"><rect x="2" y="1" width="4" height="16" rx="1"/><rect x="10" y="1" width="4" height="16" rx="1"/></svg>'
        : '<svg width="19" height="19" viewBox="0 0 18 18" fill="currentColor"><path d="M4 2v14l12-7z"/></svg>'
    btn.setAttribute(
      'aria-label',
      passage?.failed ? '重试朗读' : paused ? '继续播放' : playing ? '暂停播放' : '播放',
    )
    q('#tm-afterglow').classList.toggle('playing', playing && !paused)
    q('.generation').hidden = !rendering
    for (const el of document.querySelectorAll('.details,.cliplist,.player')) el.inert = rendering
    for (const el of document.querySelectorAll(
      '.produce,.editCue,.preview,.retakeCue,.restoreCue,.go,.followChapter',
    ))
      el.disabled = rendering || el.dataset.unavailable === 'true'
    panel.readingControls()
    seek.disabled = readingSelection
    for (const button of document.querySelectorAll('.rewindSec,.forwardSec'))
      button.disabled = readingSelection
    updateStepButtons()
    updateMediaKeys()
    activityChanged()
  }
  function release() {
    cancelAnimationFrame(visualFrame)
    if (!source) return
    sound?.gap()
    const { media, url } = source
    source = null
    media.onended = media.onerror = media.ontimeupdate = null
    media.onloadedmetadata = null
    media.onplaying = media.onwaiting = null
    media.pause()
    media.removeAttribute('src')
    media.load()
    URL.revokeObjectURL(url)
    activityChanged()
  }
  function stop(keepReader = false) {
    remember(true)
    continuity?.stop()
    job++
    playing = false
    paused = false
    rendering = false
    preview = false
    excerpt = null
    intent = 'ordinary'
    readingSelection = false
    passage = undefined
    if (keepReader !== true) readOriginal.revoke()
    showMode()
    heldSeek = false
    pending = null
    dragging = null
    release()
    sound?.stop()
    if (edges.length) progress()
    controls()
  }
  async function forgetBooks(ids, series = []) {
    if (ids.includes(book()?.book.id)) stop()
    for (const id of ids) journal.forget(id)
    if (ids.includes(pending?.book)) pending = null
    await playlist.forgetBooks(ids)
    const keep = retainedExceptions(prefs, ids, series)
    if (keep.length !== prefs.unfilteredBooks?.length) {
      prefs.unfilteredBooks = keep
      await savePrefs()
    }
  }
  async function speak(cue, rate = prefs.sampleRate, data = book(), action = 'speakCue') {
    const point = { book: data.book.id, chapter: data.chapter, id: cue.id }
    // A stale renderer must never turn a request for an existing take into
    // a paid render, even if the file was removed after the chapter opened.
    const result =
      action === 'speakCue' && cue.current
        ? await call('readCue', point)
        : await call(action, {
            ...point,
            speech: action === 'restoreCue' ? {} : getSpeech(cue, data),
            mp3: prefs.compressAudio,
          })
    if (!result) throw Error('本句录音已变化，请重新打开本章。')
    return acceptRecording(cue, result, rate, data)
  }
  async function acceptRecording(cue, result, rate, data, generated = false) {
    if (result.fallback) notify('MP3 压缩失败，已保留 WAV。请检查本机 FFmpeg。')
    const pcm = await decode(result.bytes, Number(rate))
    const changed =
      generated ||
      result.script ||
      cue.current !== result.current ||
      cue.previous !== result.previous
    if (result.script) Object.assign(cue, result.script)
    if (changed || result.route) cue.route = result.route ?? null
    cue.current = result.current
    cue.pendingVersion = null
    cue.previous = result.previous
    cue.durationMs = Math.round(duration(pcm) * 1000)
    if (changed && book() === data) onVersion?.(cue)
    return { pcm, bytes: result.bytes }
  }
  function elapsed() {
    const i = index()
    const cue = getCues()[i]
    const local =
      source?.cue && source.cue === cue
        ? source.media.currentTime
        : pending && pending.id === cue?.id
          ? (pending.ms || 0) / 1000
          : 0
    return Math.min(edges[i + 1] || 0, (edges[i] || 0) + local)
  }
  function followNow() {
    if (!source?.cue || preview || readingSelection || !source.started) return
    followTime?.(book(), source.cue, source.media.currentTime, source.media.duration)
  }
  function progress() {
    focus.position()
    const time = dragging ?? elapsed()
    q('.needle').style.left = Math.min(100, ((time || 0) * 100) / (total() || 1)) + '%'
    q('.times b').textContent = stamp(time || 0)
    if (dragging == null) seek.value = time || 0
    const cursor = dragging == null ? index() : locate(edges, time)?.index
    seek.setAttribute('aria-valuetext', '第 ' + (cursor + 1) + ' 句 · ' + stamp(time))
  }
  function draw() {
    if (!wave.clientWidth || !getCues().length) return
    const ctx = wave.getContext('2d')
    const w = (wave.width = wave.clientWidth * 2),
      h = (wave.height = wave.clientHeight * 2)
    getCues().forEach((cue, j) => {
      const left = (edges[j] * w) / total(),
        length = ((edges[j + 1] - edges[j]) * w) / total()
      const color = voices[roleColor(cue.role)]
      ctx.fillStyle = color + (index() === j ? 'dd' : '30')
      ctx.beginPath()
      ctx.roundRect(left, 7, Math.max(0.5, length - 3), h - 14, Math.min(length * 0.15, 8))
      ctx.fill()
      const bars = queue[j]?.peaks
      ctx.fillStyle = index() === j ? '#ffffff' : color
      if (bars) {
        for (let x = 3; x < length - 3; x += 4) {
          const height = 3 + bars[Math.floor((x / length) * bars.length)] * h * 0.76
          ctx.fillRect(left + x, (h - height) * 0.5, 2.3, height)
        }
      } else ctx.fillRect(left + 2, h / 2 - 1, Math.max(0, length - 7), 2)
    })
    progress()
  }
  function recalc() {
    edges = timeline(getCues(), queue)
    const estimated = getCues().some((cue, i) => !cue.durationMs && !queue[i])
    q('.times span').textContent = (estimated ? '约 ' : '') + stamp(total())
    q('.times').title = '原速录音时长，不含额外句间停顿'
    seek.max = total()
    seek.step = 0.01
    seek.setAttribute('aria-label', '拖动定位到章内时间')
    draw()
  }
  function invalidate(i) {
    if (i === undefined) {
      queue = Array(getCues().length).fill(null)
      pending = null
      panel.refresh()
      if (book()) playlist.load().catch((error) => notify(error.message))
      updateStepButtons()
    } else queue[i] = null
    recalc()
  }
  function record(i, pcm) {
    queue[i] = {
      length: duration(pcm),
      peaks: peaks(pcm.channels[0], 100),
      ...silenceEdges(pcm.channels[0], pcm.sampleRate),
      skips: longSilences(pcm.channels[0], pcm.sampleRate),
    }
    recalc()
  }
  function positionFor(i, ms) {
    const data = book()
    const cue = data.cues[i]
    return {
      book: data.book.id,
      chapter: data.chapter,
      id: cue.id,
      offset: cue.start,
      ms: Math.max(0, Math.round(ms)),
      version: cue.current ?? null,
    }
  }
  function remember(history = false) {
    if (!preview) journal.remember(source, history)
  }
  function adjustVolume() {
    if (!source) return
    const remaining = Math.max(0, total() - elapsed()) / source.media.playbackRate
    const fade =
      !preview && source.cue ? sleepGain(timer, Date.now(), remaining, prefs.sleepFade) : 1
    source.media.volume = (prefs.volume / 100) * fade
  }
  function setTimer(next) {
    clearInterval(countdown)
    const rangeChanged = timer?.chapters !== next?.chapters
    timer = next
    if (rangeChanged && playing && !preview && intent === 'ordinary') {
      continuity?.stop()
      if (source?.started) prefetch(source.cue)
    }
    panel.updateTimer(timer)
    focus.refresh()
    adjustVolume()
    if (timer?.end)
      countdown = setInterval(() => {
        if (Date.now() >= timer.end) finishTimer(elapsed())
        else {
          panel.updateTimer(timer)
          adjustVolume()
        }
      }, 500)
  }
  function finishTimer(time) {
    if (readingSelection) stop()
    else if (playing && !preview) {
      stop()
      seekTo(time)
      if (pending) pending.resume = true
    }
    // A chapter transition has released the old media clock. Invalidate
    // the outstanding turn too, otherwise a slow open can restart playback.
    else if (moving && !playing) stop()
    setTimer(null)
    notify('定时结束，已停止收听')
  }

  // The native media clock keeps seek, pause and speed changes sample-position independent.
  // Chromium preserves pitch when changing playbackRate. Only one blob is retained at a time.
  async function play(bytes, position, finished, history) {
    if (prefs.levelVoice && (position || readingSelection)) bytes = leveledWave(bytes)
    const media = new Audio()
    const url = URL.createObjectURL(new Blob([bytes], { type: 'audio/wav' }))
    const active = (source = {
      media,
      url,
      position,
      needsHistory: history,
      cue: position && getCues()[index()],
    })
    media.defaultPlaybackRate = readingSelection
      ? temporarySpeed(prefs)
      : listenRate(prefs, preview ? null : active.cue)
    if (readingSelection)
      media.onloadedmetadata = () => {
        if (source === active && passage?.cursor) seekSpoken()
      }
    media.src = url
    media.preservesPitch = true
    media.playbackRate = media.defaultPlaybackRate
    media.onplaying = media.onwaiting = activityChanged
    if (position?.ms) media.currentTime = position.ms / 1000
    pending = null
    adjustVolume()
    const skips = position && !preview ? queue[index()]?.skips : null
    function shorten() {
      if (!skips?.length || media.seeking || paused || !canShorten(prefs)) return
      const at = media.currentTime
      const target = skipSilence(skips, at)
      if (target - at > 0.02) media.currentTime = target
    }
    function frame() {
      if (source !== active) return
      shorten()
      progress()
      if (!paused) visualFrame = requestAnimationFrame(frame)
    }
    media.ontimeupdate = () => {
      if (source !== active) return
      if (readingSelection) return followPassage(media)
      if (preview || !active.cue) return
      shorten()
      followNow()
      if (Date.now() - active.saved > 4000) remember()
      if (timer) adjustVolume()
    }
    media.onended = () => {
      if (source !== active) return
      remember(index() + 1 === getCues().length)
      release()
      finished()
    }
    media.onerror = () => {
      if (source !== active) return
      stop()
      notify('音频播放失败，请重配本句或恢复上一版。')
    }
    if (position) active.frame = frame
    if (!paused) await start(active)
  }
  async function start(active) {
    try {
      await active.media.play()
      if (source !== active) return
      active.started = true
      if (!paused && readingSelection && passage)
        sound?.attach(passage, passage.index, active.media, null, true)
      else if (!paused && active.cue && (!preview || excerpt))
        sound?.attach(book(), index(), active.media, edges)
      if (readingSelection) followPassage(active.media)
      activityChanged()
      cancelAnimationFrame(visualFrame)
      active.frame?.()
      remember()
      prefetch(active.cue)
    } catch (error) {
      if (source === active && !paused && error.name !== 'AbortError') {
        stop()
        throw error
      }
    }
  }
  function prefetch(cue) {
    const data = book()
    if (
      !paused &&
      !preview &&
      intent === 'ordinary' &&
      cue &&
      !playlist.active(data) &&
      continuity?.enabled(data)
    )
      continuity.prefetch(data, cue, {
        chapters: timer?.chapters,
        queued: (book, number) => playlist.order({ book }).includes(number),
      })
  }
  async function nextCue(generation, i, previous) {
    if (generation !== job) return
    if (preview && (!excerpt || !inSample(excerpt, i + 1))) return stop()
    if (i + 1 < getCues().length) {
      select(i + 1)
      return load(generation, previous)
    }
    const nextIntent = continuationMode({
      preview,
      intent,
      continuous: plan(book()).continuous,
      chapters: timer?.chapters,
    })
    if (timer?.chapters) {
      if (--timer.chapters === 0) return finishTimer(total())
      panel.updateTimer(timer)
    }
    const deadline = timer
    stop()
    if (nextIntent && (await turn(1, true, undefined, nextIntent))) return
    if (timer === deadline && timer?.chapters && !playing) {
      setTimer(null)
      notify('已到收听末尾，定时已关闭')
    }
  }
  async function listeningAudio(generation, data, cue) {
    const stopped = () => generation !== job || data !== book()
    if (cue.current) return speak(cue)
    if (preview && !excerpt) {
      if (!(await authorize([cue], data, stopped)) || stopped()) return null
      return speak(cue)
    }
    if (intent === 'cache') {
      notify('本段录音已播完。未合成缺句。')
      return null
    }
    if (intent === 'follow' || production?.making(data, cue.id)) {
      showMode('等待第 ' + cue.id + ' 句配音…')
      const result = await awaitRecording({
        cue,
        stopped,
        making: () => production?.making(data, cue.id),
        detached: () => readingPage()?.cues !== data.cues,
        read: () => call('readCue', { book: data.book.id, chapter: data.chapter, id: cue.id }),
      })
      if (!result || stopped()) return null
      showMode('边配边听 · 第 ' + cue.id + ' 句')
      return acceptRecording(cue, result, prefs.sampleRate, data, true)
    }
    if (intent === 'recorded') {
      // A task may already have moved on while this book was playing in
      // the background. The local store is authoritative for the final take.
      const result = await call('readCue', {
        book: data.book.id,
        chapter: data.chapter,
        id: cue.id,
      })
      if (stopped()) return null
      if (result?.current && result.current !== cue.pendingVersion)
        return acceptRecording(cue, result, prefs.sampleRate, data, true)
      notify('已到现有录音末尾。可从本页继续配音或临时朗读。')
      return null
    }
    if (playlist.active(data)) throw new Error('队列章节的录音已变化，请重新选择。')
    if (continuity?.enabled(data)) {
      const result = await continuity.ensure(data, cue)
      if (!result || stopped()) return null
      return acceptRecording(cue, result, prefs.sampleRate, data, true)
    }
    const bytes = await readOriginal(cue, data, stopped)
    if (!bytes || stopped()) return null
    return { bytes, pcm: await decode(bytes, Number(prefs.sampleRate)), temporary: true }
  }
  async function load(generation, previous) {
    try {
      const data = book()
      const i = index()
      const cue = getCues()[i]
      if (!cue) return stop()
      showMode(
        excerpt
          ? '试听样片 · 第 ' +
              (i - excerpt.first + 1) +
              ' / ' +
              (excerpt.last - excerpt.first + 1) +
              ' 句'
          : intent === 'cache'
            ? '仅播放已有录音'
            : intent === 'follow'
              ? '边配边听 · 第 ' + cue.id + ' 句'
              : !preview && !cue.current && !continuity?.enabled(data)
                ? '临时朗读 · 第 ' + cue.id + ' 句'
                : '',
      )
      const result = await listeningAudio(generation, data, cue)
      if (generation !== job) return
      if (!result) return stop()
      const { pcm, bytes } = result
      record(i, pcm)
      const { tail, head } = queue[i]
      if (previous) {
        const wait = gapDelay(
          previous.cue,
          cue,
          prefs,
          previous.tail,
          head,
          Date.now() - previous.end,
        )
        if (wait > 0) await new Promise((resolve) => setTimeout(resolve, wait))
        if (generation !== job) return
      }
      const start = resumeSeconds(pending, data, cue, duration(pcm))
      const position = positionFor(i, start * 1000)
      if (result.temporary) position.version = null
      await play(
        bytes,
        position,
        guard(() => nextCue(generation, i, { cue, tail, end: Date.now() })),
        !previous,
      )
    } catch (e) {
      if (generation === job) {
        stop()
        throw e
      }
    }
  }
  async function listen(
    single = false,
    position = null,
    mode = 'ordinary',
    range = null,
    keepReader = false,
  ) {
    const from = position ?? (single ? null : pending)
    const back =
      !single && !range && from && (from.resume === true || from === book()?.listening)
        ? resumeRewind(book(), edges, index(), from, prefs.sleepRewind)
        : undefined
    stop(keepReader)
    preview = single || !!range
    excerpt = range
    intent = single && !range ? 'preview' : mode
    playing = true
    if (back && back.index !== index()) select(back.index)
    pending = back ? positionFor(back.index, back.ms) : from
    controls()
    const generation = job
    try {
      if (!preview) await playlist.load()
      if (generation !== job) return
      if (intent === 'ordinary' && !playlist.active(book())) {
        const cue = getCues()[index()]
        if (cue && production?.making(book(), cue.id)) intent = 'follow'
        else if (cue?.current && !continuity?.enabled(book())) intent = 'recorded'
      }
      if (generation === job) await load(generation)
    } catch (error) {
      if (generation === job) stop()
      throw error
    }
  }
  async function startListening(data, first, mode, range = null) {
    if (data !== book() || rendering || !data.cues[first]) return
    stop()
    const generation = job
    if (!(await flush()) || generation !== job || book() !== data) return
    const begin = (type) => {
      if (generation !== job || data !== book()) return
      select(first)
      return listen(false, null, type, range)
    }
    if (range)
      return playSample({
        data,
        range,
        production,
        continuity,
        stopped: () => generation !== job || data !== book(),
        begin,
      })
    if (mode === 'cache') return begin('cache')
    const start = data.cues[first]
    if (production?.making(data, start.id)) return begin('follow')
    if (mode === 'page' && !playlist.active(data) && continuity?.enabled(data))
      return begin('ordinary')
    if (data.cues.slice(first).every((c) => c.current)) return begin('recorded')
    if (!production) throw Error('请先在制作页补齐录音。')
    await continuity?.settle?.()
    if (generation !== job || data !== book()) return
    return production.follow(data, first + 1, () => begin('follow'))
  }
  async function sample() {
    const data = book()
    if (!data || rendering || !(await flush()) || data !== book()) return
    stop()
    samplePicker({
      data,
      solo: prefs.productionSolo,
      peek: (chapter) =>
        call('open', { book: data.book.id, chapter, mode: 'peek', readOnly: true }),
      start: async (selected, range) => {
        if (book() !== data) throw Error('书籍已切换，请重新选段。')
        if (selected.chapter !== data.chapter && !(await turn(1, false, selected.chapter))) return
        const current = book()
        if (current?.book.id !== data.book.id || current.chapter !== selected.chapter)
          throw Error('章节已切换，请重新选段。')
        const original = sampleReady(selected.cues, range)
        const updated = sampleReady(current.cues, range)
        if (original.lines.some((c, i) => c.text !== updated.lines[i].text))
          throw Error('原文已变化，请重新选段。')
        await startListening(current, range.first, 'sample', range)
      },
    })
  }
  async function openListeningMenu() {
    const data = readingPage()
    if (!data || rendering) return
    const plan = pagePlan(data)
    await playlist.load()
    if (readingPage() !== data) return
    // Merely inspecting this page's options must not interrupt a detached
    // session. Hand the player to the visible page only after an action.
    const here =
      (action) =>
      (...args) => {
        if (readingPage() !== data || rendering) return
        useReadingPage?.()
        if (book() === data) return action(...args)
      }
    listeningMenu({
      data,
      plan,
      guard,
      automatic: !playlist.active(data) && !!continuity?.enabled(data),
      making: !!production?.making(data, plan.first),
      start: here((i, mode) => startListening(data, i, mode)),
      read: here(readFromPage),
      sample: here(sample),
      options: panel.openReading,
      configure: async () => {
        if (data !== readingPage()) return
        await continuity?.settings(data)
        refresh()
      },
    })
  }
  const followChapter = document.createElement('button')
  followChapter.type = 'button'
  followChapter.className = 'followChapter'
  followChapter.textContent = '边配边听'
  followChapter.title = '从章首边配边听，已完成的句子直接播放'
  followChapter.onclick = guard(() => startListening(book(), 0, 'chapter'))
  q('.script .scripttitle').append(followChapter)
  function passageLabel() {
    const { cues, fromPage, index, cursor } = passage
    const count = cues[index].steps?.length
    showMode(
      (fromPage ? '原文朗读' : '选文朗读') +
        ' · ' +
        (index + 1) +
        ' / ' +
        cues.length +
        ' 段' +
        (count > 1 ? ' · ' + (cursor + 1) + ' / ' + count + ' 句' : ''),
    )
  }
  function highlightSpoken(cursor) {
    const step = passage.cues[passage.index].steps?.[cursor]
    if (!step || passage.step === step) return
    passage.step = step
    passage.cursor = cursor
    passageLabel()
    if (selectSpoken && Number.isInteger(step.offset)) selectSpoken(step.offset, step.until)
    else if (Number.isInteger(step.index)) select(step.index)
    updateStepButtons()
  }
  function seekSpoken() {
    const media = source?.media
    if (!media?.readyState || !passage) return
    media.currentTime = spokenStart(passage.cues[passage.index], passage.cursor, media.duration)
  }
  function followPassage(media) {
    if (!passage || !media || !source?.started) return
    if (media.duration > 0) {
      const cue = passage.cues[passage.index]
      const step = spokenStep(cue, media.currentTime, media.duration)
      if (step && passage.step !== step) highlightSpoken(cue.steps.indexOf(step))
      const fraction =
        (passage.index + Math.min(1, media.currentTime / media.duration)) / passage.cues.length
      badge.style.setProperty('--read-position', (fraction * 100).toFixed(1) + '%')
    }
  }
  async function readFromPage() {
    const data = book()
    if (!data || rendering) return
    if (
      !prefs.temporaryProfile &&
      !prefs.temporaryVoice &&
      !availableVoices().some((v) => !v.startsWith('在线 · '))
    ) {
      panel.openReading()
      return notify('请先选择临时朗读音色，或添加独立的 HTTP 服务。')
    }
    const generation = job
    const cues = await pageCues(data, prefs.temporaryChunk, async (text) => {
      const value = await call('textTools', {
        action: 'voice',
        map: true,
        book: data.book.id,
        chapter: data.chapter,
        text,
      })
      return value
    })
    if (data !== book() || generation !== job) return
    return beginPassage(data, cues, true)
  }
  async function readSelection(selection) {
    const data = book()
    if (!data || rendering) return
    const cues = selectionCues(selection, data.body, chunkSize(prefs.temporaryChunk))
    return beginPassage(data, cues, false)
  }
  async function beginPassage(data, cues, fromPage) {
    stop()
    const session = (passage = {
      selection: true,
      cues,
      fromPage,
      bySentence: cues.some((c) => c.steps?.length > 1),
      index: 0,
      cursor: 0,
      next,
      ticket: 0,
      book: data.book,
    })
    preview = playing = readingSelection = true
    async function next(i, cursor = 0) {
      if (passage !== session || book() !== data || i < 0) return
      if (i >= cues.length) return stop()
      const ticket = ++session.ticket
      const stopped = () => passage !== session || session.ticket !== ticket || book() !== data
      release()
      session.failed = false
      session.index = i
      session.cursor = cursor
      session.step = null
      session.wait = paused
      passageLabel()
      controls()
      if (paused) return highlightSpoken(cursor)
      try {
        const bytes = await readOriginal(cues[i], session, stopped)
        if (stopped()) return
        if (!bytes) return stop()
        await play(
          bytes,
          null,
          guard(() => next(i + 1)),
          false,
        )
      } catch (error) {
        if (!stopped()) {
          session.failed = session.wait = paused = true
          controls()
          showMode('朗读失败 · 第 ' + (i + 1) + ' 段')
          notify(error.message + ' 点击播放重试，或切换到下一段。')
        }
      }
    }
    await next(0)
  }
  function seekTo(time) {
    const next = locate(edges, time)
    if (!next || rendering || readingSelection || !Number.isFinite(time)) return
    const { index: i, ms } = next
    if (excerpt && !inSample(excerpt, i)) return progress()
    const target = positionFor(i, ms)
    if (i === index() && source?.position) {
      remember(true)
      if (paused) source.exact = true
      source.media.currentTime = Math.min(ms / 1000, Math.max(0, edges[i + 1] - edges[i] - 0.001))
      remember(true)
      progress()
      return
    }
    const running = playing && !paused
    const hold = paused
    const single = preview
    const mode = intent
    const range = excerpt
    const keepReader = !single && (running || hold) && mode === 'ordinary'
    stop(keepReader)
    select(i)
    pending = target
    progress()
    if (running) return guard(() => listen(single, target, mode, range, keepReader))()
    if (hold) {
      // While paused, seeking into an unrecorded cue must not trigger a paid request.
      playing = paused = heldSeek = true
      preview = single
      excerpt = range
      intent = mode
      controls()
    }
    if (!single) journal.store(target, true)
  }
  function jump(i) {
    if (!getCues()[i]) return
    seekTo(edges[i])
  }
  function spokenTarget(delta, alternate = false) {
    const { cues, index, cursor, failed } = passage
    return moveSpoken(cues, index, cursor, delta, alternate || failed)
  }
  function updateStepButtons() {
    focus.refresh()
    const data = book()
    const chapters = prefs.chapterButtons && !preview
    const order = chapters && data ? playlist.order(data) : []
    const pos = chapters && data && playlist.active(data) ? order.indexOf(data.chapter) : -1
    for (const delta of [-1, 1]) {
      const button = q(delta < 0 ? '.back' : '.next')
      const direction = delta < 0 ? '上一' : '下一'
      const sentences = passage?.bySentence && !passage.failed
      const title = direction + (readingSelection && !sentences ? '段' : chapters ? '章' : '句')
      button.title = sentences
        ? title + ' · 长按切换到' + direction + '段'
        : preview
          ? title
          : title + ' · 长按切换到' + direction + (chapters ? '句' : '章')
      button.setAttribute('aria-label', title)
      let possible = !!data?.cues[index() + delta]
      if (chapters && data)
        possible =
          pos >= 0
            ? !!order[pos + delta]
            : !!data.chapters[data.chapter - 1 + delta] ||
              (plan(data).seriesContinuous && data.book.series)
      if (readingSelection) possible = !!spokenTarget(delta)
      if (excerpt) possible = inSample(excerpt, index() + delta)
      button.disabled = !possible || moving || rendering
    }
  }
  async function turn(
    delta,
    resume,
    requested,
    mode = intent === 'cache'
      ? 'cache'
      : intent === 'recorded' || intent === 'follow'
        ? 'recorded'
        : 'ordinary',
  ) {
    if (moving || rendering || !book()) return false
    const data = book(),
      generation = job
    moving = true
    updateStepButtons()
    try {
      const chapter = requested ?? (await playlist.target(data, delta))
      if (chapter === null || data !== book() || generation !== job) return false
      stop()
      const token = job
      const current = () => {
        if (token !== job) return false
        if (!resume || !timer?.end || Date.now() < timer.end) return true
        finishTimer(elapsed())
        return false
      }
      const alive = () => data === book() && current()
      const canAdvance = async (book, target) => {
        const next = await nextRecording({
          source: data,
          book,
          chapter: target,
          mode,
          call,
          alive,
          shared: continuity?.shared,
          queued: playlist.active(data) || playlist.order({ book }).includes(target),
          making: (section, id) => production?.making(section, id),
        })
        if (!alive()) return false
        if (!next) {
          notify('目标章节未缓存，已保留当前收听位置。')
          return false
        }
        mode = next
        return true
      }
      if (
        !(await advance({ chapter, delta, canAdvance: resume ? canAdvance : undefined })) ||
        !current()
      )
        return false
      if (resume && !playing && !rendering) await listen(false, null, mode)
      return true
    } finally {
      moving = false
      updateStepButtons()
    }
  }
  function step(delta, alternate = false) {
    if (rendering || moving || !book()) return
    if (readingSelection) {
      const target = spokenTarget(delta, alternate)
      if (!target) return
      if (target.index === passage.index) {
        highlightSpoken(target.step)
        seekSpoken()
        return
      }
      if (passage.failed) paused = false
      return passage.next(target.index, target.step)
    }
    if (!!prefs.chapterButtons !== alternate && !preview) return turn(delta, playing && !paused)
    return playing ? jump(index() + delta) : selectIdle(index() + delta)
  }
  for (const delta of [-1, 1]) {
    const button = q(delta < 0 ? '.back' : '.next')
    let timeout
    function clear() {
      clearTimeout(timeout)
      button.removeAttribute('data-held')
    }
    button.addEventListener('pointerdown', (event) => {
      clear()
      if (event.button || button.disabled || (preview && !passage?.bySentence)) return
      timeout = setTimeout(() => {
        button.dataset.held =
          (delta < 0 ? '上一' : '下一') +
          (readingSelection ? '段' : prefs.chapterButtons ? '句' : '章')
      }, 480)
    })
    button.addEventListener('pointerleave', clear)
    button.addEventListener('pointercancel', clear)
    button.addEventListener(
      'click',
      (event) => {
        const alternate = button.hasAttribute('data-held') || event.shiftKey
        clear()
        if (!alternate || (preview && !passage?.bySentence)) return
        event.stopImmediatePropagation()
        guard(() => step(delta, true))()
      },
      true,
    )
  }
  function shortcut(event) {
    if (
      !book() ||
      rendering ||
      event.altKey ||
      event.metaKey ||
      event.isComposing ||
      event.target?.closest?.('input,textarea,select,[contenteditable=true]')
    )
      return false
    let action
    if (event.ctrlKey && event.shiftKey && event.code === 'KeyL')
      action = readingSelection ? stop : readFromPage
    else if (event.ctrlKey && !event.shiftKey) {
      if (event.code === 'KeyG') action = log.jump
      if (event.code === 'KeyH') action = log.history
    } else if (event.shiftKey && !event.ctrlKey) {
      if (event.code === 'ArrowRight') action = () => step(1, true)
      if (event.code === 'ArrowLeft') action = () => step(-1, true)
    } else if (!event.ctrlKey && !event.shiftKey) {
      if (event.code === 'KeyK') action = () => q('.go').click()
      if (event.code === 'KeyJ') action = () => seekTo(elapsed() - prefs.rewindSec)
      if (event.code === 'KeyL') action = () => seekTo(elapsed() + prefs.forwardSec)
    }
    if (!action) return false
    event.preventDefault()
    if (!event.repeat) guard(action)()
    return true
  }
  async function produce(single, existingOnly = false) {
    stop()
    const id = job
    if (!(await editor.pending()) || !(await flush()) || id !== job) return
    const data = book(),
      cues = single ? [data.cues[index()]] : data.cues.slice()
    const missing = cues.filter((cue) => !cue.current)
    if (existingOnly && missing.length) throw Error('录音已变化，请先通过制作任务补齐本章。')
    if (missing.length && (!(await authorize(missing, data)) || id !== job)) return
    const sampleRate = Number(prefs.sampleRate)
    const parts = []
    let count = 0
    rendering = true
    controls()
    try {
      for (const [i, cue] of cues.entries()) {
        if (id !== job) return
        q('.generation progress').value = i / cues.length
        q('.generation span').textContent = '合成 ' + (i + 1) + ' / ' + cues.length
        const { pcm } = await speak(cue, sampleRate, data)
        if (id !== job) return
        record(single ? index() : i, pcm)
        const samples = pcm.channels[0]
        // A cue written back to the library must not acquire a second trailing pause.
        const gap = single || recordedGap(cue, cues[i + 1]) ? 0 : Math.round(cue.pause * sampleRate)
        if (count + samples.length + gap > maxSamples)
          throw new Error('本章过长，请降低采样率或按句制作。')
        parts.push([count, samples])
        count += samples.length + gap
        if (!single && i % 6 === 0) await new Promise((resolve) => setTimeout(resolve, 0))
      }
      if (id !== job) return
      const track = new Float32Array(count)
      for (const [start, samples] of parts) track.set(samples, start)
      editor.load(
        { channels: [track], sampleRate },
        data.book.title +
          ' - ' +
          data.chapters[data.chapter - 1].title +
          (single ? ' - 句' + (index() + 1) : ''),
        single
          ? {
              book: data.book.id,
              chapter: data.chapter,
              id: cues[0].id,
              version: cues[0].current,
              index: index(),
            }
          : null,
      )
      rendering = false
      controls()
      if (await goAudio()) notify('已送入音频编辑，可剪辑或直接导出 WAV')
    } finally {
      if (id === job) stop()
    }
  }
  async function toggle() {
    if (heldSeek) return listen(preview, pending, intent, excerpt, true)
    if (!playing) return listen()
    if (paused && !preview && source?.started && !source.exact) {
      const back = resumeRewind(
        book(),
        edges,
        index(),
        { ...source.position, ms: source.media.currentTime * 1000 },
        prefs.sleepRewind,
      )
      if (back) {
        if (back.index !== index()) {
          seekTo(edges[back.index] + back.ms / 1000)
          if (heldSeek) return listen(preview, pending, intent, excerpt, true)
        } else source.media.currentTime = back.ms / 1000
      }
    }
    if (source) source.exact = false
    paused = !paused
    if (paused) sound?.pause()
    if (paused) continuity?.stop()
    if (!paused && passage?.wait) return passage.next(passage.index, passage.cursor)
    controls()
    const active = source
    if (!active) return
    if (paused) {
      active.media.pause()
      remember(true)
    } else await start(active)
  }
  q('.go').onclick = guard(toggle)
  q('.preview').onclick = guard(() => listen(true))
  q('.produce').onclick = guard(async () => {
    const data = book()
    if (!prefs.productionSolo) {
      stop()
      if (!(await editor.pending())) return
      await continuity?.settle?.()
      if (book() === data)
        await production.startChapter(data, {
          edit: () => produce(false, true),
          local: () => produce(false),
        })
      return
    }
    chapterMenu({
      data,
      prefs,
      guard,
      sample,
      edit: () => {
        if (book() !== data || data.cues.some((cue) => !cue.current))
          throw Error('录音已变化，请重新打开制作面板。')
        return produce(false, true)
      },
      schedule: async () => {
        if (book() !== data) return
        stop()
        await continuity?.settle?.()
        if (book() === data) await production.openChapter(data)
      },
    })
  })
  q('.editCue').onclick = guard(() => produce(true))
  async function changeRecording(action) {
    stop()
    const generation = job,
      data = book(),
      i = index(),
      cue = data?.cues[i]
    if (!cue) return
    rendering = true
    q('.generation progress').value = 0
    q('.generation span').textContent = action === 'restoreCue' ? '恢复录音' : '重配本句'
    controls()
    try {
      if (!(await flush()) || generation !== job) return
      if (
        action === 'retakeCue' &&
        (!(await authorize([{ ...cue, current: null }], data)) || generation !== job)
      )
        return
      const { pcm } = await speak(cue, prefs.sampleRate, data, action)
      if (generation !== job) return
      record(i, pcm)
      notify(action === 'restoreCue' ? '已恢复上一版录音' : '本句重配完成')
    } finally {
      if (generation === job) stop()
    }
  }
  q('.retakeCue').onclick = guard(() => changeRecording('retakeCue'))
  q('.restoreCue').onclick = guard(() => changeRecording('restoreCue'))
  q('.cancel').onclick = () => {
    stop()
    notify('已停止，完成的录音保留在本机缓存中。')
  }
  q('.tryVoice').onclick = guard(async () => {
    stop()
    const token = job
    const cue = { text: '你好，这里是听墨。让我们从这一页开始。', role: '', mood: '自然' }
    if (!(await authorize([cue], null)) || token !== job) return
    const bytes = await window.tingmo.call('speak', getSpeech(cue, null))
    if (token === job) await play(bytes, null, stop)
  })
  // Preview the needle while dragging. A long drag should never synthesize intermediate cues.
  seek.oninput = () => {
    dragging = seek.valueAsNumber
    progress()
  }
  seek.onchange = () => {
    dragging = null
    seekTo(seek.valueAsNumber)
  }
  seek.onpointercancel = () => {
    dragging = null
    progress()
  }
  new ResizeObserver(draw).observe(wave)
  controls()
  return {
    followNow,
    resume: () => playing && paused && toggle(),
    get session() {
      return !playing ? null : readingSelection ? 'passage' : preview ? 'preview' : 'book'
    },
    async firstRecording(section) {
      const [ready] = await Promise.all([
        call('readyChapters', { book: section.book.id }),
        playlist.load(),
      ])
      return firstReady(section, prefs, playlist.order(section), ready.chapters)
    },
    openQueue: playlist.openFor,
    listen,
    jump,
    step,
    updateStepButtons,
    readSelection,
    readFromPage,
    sample,
    forgetBooks,
    forgetChapters: playlist.forgetChapters,
    shortcut,
    get active() {
      return playing && !paused
    },
    get readingSelection() {
      return readingSelection
    },
    refresh,
    editCurrent: () => produce(true),
    stop,
    draw,
    invalidate,
    get playing() {
      return playing
    },
    get listening() {
      return !!(
        playing &&
        (!preview || readingSelection) &&
        !paused &&
        source?.started &&
        !source.media.paused &&
        !source.media.ended &&
        source.media.readyState >= 3
      )
    },
    get rendering() {
      return rendering
    },
  }
}
