import { soundTimeline, localPlan } from './sound-plan.mjs'

export const enabled = (s) => !!(!s.pureVoice && (s.effects || s.scene || s.score))
export const automatic = (s) =>
  enabled(s) && !!(s.effects || s.score === 'auto' || s.scene === 'auto')

const loop = (kind) => kind === 'music' || kind === 'beds'

// Loop sources overlap in the audio clock. They are never stretched to match
// a faster reading speed. The narration clock only chooses scene/shot onsets.
function layer(ctx, buffer, item, offset, gain) {
  const volume = ctx.createGain()
  volume.connect(ctx.destination)
  const looping = loop(item.kind)
  const sources = new Set()
  const ramp = looping ? Math.min(item.kind === 'music' ? 1.45 : 0.6, buffer.duration / 4) : 0.012
  let stopped = false,
    next
  const now = ctx.currentTime
  volume.gain.setValueAtTime(0, now)
  volume.gain.linearRampToValueAtTime(gain, now + ramp)
  function start(at, skip = 0, overlap = false) {
    const part = ctx.createBufferSource(),
      fade = ctx.createGain()
    part.buffer = buffer
    part.connect(fade).connect(volume)
    const end = at + buffer.duration - skip
    if (overlap) {
      fade.gain.setValueAtTime(0, at)
      fade.gain.linearRampToValueAtTime(1, at + ramp)
    }
    if (looping) {
      if (buffer.duration < 0.4) part.loop = true
      else {
        next = end - ramp
        fade.gain.setValueAtTime(1, Math.max(at, next))
        fade.gain.linearRampToValueAtTime(0, end)
      }
    }
    sources.add(part)
    part.onended = () => {
      sources.delete(part)
      part.disconnect()
      fade.disconnect()
      if (!sources.size && (stopped || !looping)) volume.disconnect()
    }
    part.start(at, skip)
  }
  const skip = looping ? offset % Math.max(0.05, buffer.duration - ramp) : offset
  if (skip < buffer.duration) start(now, skip)
  else volume.disconnect()
  let last = gain
  return {
    update(level) {
      if (next && next < ctx.currentTime + 0.12) start(Math.max(ctx.currentTime, next), 0, true)
      if (last !== level) {
        last = level
        volume.gain.setTargetAtTime(level, ctx.currentTime, 0.035)
      }
    },
    stop(immediate) {
      if (stopped) return
      stopped = true
      const at = ctx.currentTime
      const end = at + (immediate ? 0 : ramp)
      volume.gain.cancelScheduledValues(at)
      volume.gain.setValueAtTime(volume.gain.value, at)
      volume.gain.linearRampToValueAtTime(0, end)
      for (const part of sources) part.stop(end)
      if (!sources.size) volume.disconnect()
    },
  }
}

// Each call comes from the same media element that drives the transcript.
// Discard late reads on seek/stop, and keep playing speech if a pack is absent.
export function soundPlayer({ state, call, notify, display }) {
  let ctx,
    clock,
    current,
    timeline = [],
    chapter,
    plan,
    ticket = 0,
    paused = false,
    between,
    lastLabel = '',
    lastTime
  let recent = '',
    until = 0
  const playing = new Map(),
    cache = new Map(),
    bad = new Set()
  function label(value) {
    if (value === lastLabel) return
    lastLabel = value
    display(value)
  }
  function clear(immediate = true) {
    for (const voice of playing.values()) voice.handle?.stop(immediate)
    playing.clear()
    recent = ''
    label('')
    lastTime = undefined
  }
  function suspend() {
    clearInterval(clock)
    if (ctx && ctx.state === 'running') ctx.suspend().catch(() => {})
  }
  function stop() {
    ++ticket
    clearTimeout(between)
    clear()
    suspend()
    paused = false
    chapter = plan = current = null
    timeline = []
  }
  function getBuffer(id) {
    if (bad.has(id)) return Promise.resolve(null)
    if (cache.has(id)) return cache.get(id)
    const pending = call('read', { id })
      .then(({ bytes }) => ctx.decodeAudioData(new Uint8Array(bytes).buffer))
      .catch(() => {
        if (cache.get(id) === pending) {
          if (!bad.size) notify('部分音效不可用，人声将继续播放。请检查音效包。')
          bad.add(id)
        }
        return null
      })
    cache.set(id, pending)
    if (cache.size > 6) cache.delete(cache.keys().next().value)
    return pending
  }
  function tick() {
    if (!current || paused || !ctx || current.media.paused || current.media.seeking) return
    const { media, start } = current
    const time = start + media.currentTime * 1000
    if (lastTime != null && (time < lastTime - 120 || time > lastTime + 1400)) clear()
    lastTime = time
    const active = new Set(),
      names = []
    for (const item of timeline) {
      if (item.atMs > time + 900) break
      if (item.endMs <= time) continue
      const { kind, id } = item
      if (item.atMs > time) {
        if (!cache.has(id)) void getBuffer(id)
        continue
      }
      const key = loop(kind) ? kind + ':' + id : item.key
      const level = media.volume * item.gain
      active.add(key)
      const live = playing.get(key)
      if (live) {
        live.gain = level
        live.handle?.update(level)
      } else {
        const voice = { gain: level }
        playing.set(key, voice)
        void getBuffer(id).then((buffer) => {
          if (!buffer || playing.get(key) !== voice || !current) return
          const elapsed = Math.max(
            0,
            (current.start + current.media.currentTime * 1000 - item.atMs) / 1000,
          )
          voice.handle = layer(ctx, buffer, item, elapsed, voice.gain)
          if (!loop(kind)) {
            recent = item.name
            until = performance.now() + 1900
          }
        })
      }
      if (loop(kind) && !bad.has(id)) names.push(item.name)
    }
    for (const [key, voice] of playing) {
      if (!active.has(key)) {
        voice.handle?.stop(false)
        playing.delete(key)
      }
    }
    if (recent && performance.now() < until) names.push(recent)
    label(names.join('  ·  '))
  }
  function run() {
    clearInterval(clock)
    if (paused || !current || !timeline.length) return
    ctx ??= new AudioContext()
    ctx.resume().catch(() => {})
    tick()
    clock = setInterval(tick, 40)
  }
  function build() {
    if (!current || !plan) return
    const { edges, data, temporary, i, media } = current
    const { assets, settings } = state()
    const names = new Map(assets.map((a) => [a.id, a.name]))
    const cues = data.cues.map((c, n) => ({
      ...c,
      durationMs:
        (edges ? edges[n + 1] - edges[n] : (n === i && media.duration) || 0) * 1000 || c.durationMs,
      pauseMs: 0,
    }))
    current.start = edges
      ? edges[i] * 1000
      : cues.slice(0, i).reduce((n, c) => n + (c.durationMs || 250 + c.text.length * 210), 0)
    timeline = soundTimeline(cues, assets, plan.events, settings).map((item, n) => ({
      ...item,
      key: 'hit:' + item.line + ':' + n + ':' + item.id,
      name: names.get(item.id),
    }))
    if (!timeline.length) {
      clear()
      suspend()
    } else run()
  }
  async function sync(force = false) {
    const { assets, settings } = state()
    if (!current) return
    if (!enabled(settings) || !assets.length) {
      clear()
      suspend()
      return
    }
    const { data, temporary } = current
    if (!force && chapter === data && plan) return build()
    const id = ++ticket
    const result = temporary
      ? { events: localPlan(data.cues, assets) }
      : await call('plan', { book: data.book.id, chapter: data.chapter })
    if (id !== ticket || current?.data !== data || !enabled(state().settings)) return
    chapter = data
    plan = result
    build()
  }
  function refresh(force = false) {
    sync(force).catch(() => {
      clear()
      suspend()
      notify('本章音效加载失败，已保留人声播放。')
    })
  }
  return {
    attach(data, i, media, edges, temporary = false) {
      clearTimeout(between)
      paused = false
      if (chapter && chapter !== data) {
        clear(false)
        plan = null
      }
      current = { data, i, media, edges, temporary, start: 0 }
      refresh()
    },
    gap() {
      clearInterval(clock)
      clearTimeout(between)
      between = setTimeout(suspend, 1300)
    },
    pause() {
      paused = true
      suspend()
    },
    stop,
    refresh,
    reset() {
      clear()
      bad.clear()
      cache.clear()
      plan = null
      refresh(true)
    },
  }
}
