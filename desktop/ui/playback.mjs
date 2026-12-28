import { audio, decode } from './editor.mjs'
import { duration, maxSamples, peaks, stamp } from './pcm.mjs'

const q = (s) => document.querySelector(s)
const wave = q('.wave canvas'),
  seek = q('.wave input')
const voices = ['#9c84ed', '#ed73ab', '#4abadd']
const expressive = { 自然: [0, 100], 低语: [-1, 68], 疑问: [1, 94], 温柔: [-1, 88], 紧张: [2, 100] }
export function player({
  prefs,
  book,
  index,
  select,
  roleColor,
  voiceOf,
  notify,
  guard,
  editor,
  goAudio,
  advance,
  savePrefs,
  flush,
}) {
  let job = 0,
    playing = false,
    paused = false,
    rendering = false,
    currentSource,
    visualFrame
  let edges = [],
    fraction = 0,
    queue = []
  const volume = audio.createGain()
  volume.connect(audio.destination)
  const total = () => edges.at(-1) || 0
  const getCues = () => book()?.cues || []
  function controls() {
    const btn = q('.go')
    btn.innerHTML =
      playing && !paused
        ? '<svg width="16" height="18" viewBox="0 0 16 18" fill="currentColor"><rect x="2" y="1" width="4" height="16" rx="1"/><rect x="10" y="1" width="4" height="16" rx="1"/></svg>'
        : '<svg width="19" height="19" viewBox="0 0 18 18" fill="currentColor"><path d="M4 2v14l12-7z"/></svg>'
    btn.setAttribute('aria-label', paused ? '继续播放' : playing ? '暂停播放' : '播放')
    q('#tm-afterglow').classList.toggle('playing', playing && !paused)
    q('.generation').hidden = !rendering
    for (const el of document.querySelectorAll('.details,.cliplist,.player')) el.inert = rendering
    for (const el of document.querySelectorAll(
      '.produce,.editCue,.preview,.retakeCue,.restoreCue,.go,.tryVoice',
    ))
      el.disabled = rendering
    q('.rate').textContent = prefs.speed + '×'
  }
  function stop() {
    job++
    playing = false
    paused = false
    rendering = false
    cancelAnimationFrame(visualFrame)
    if (currentSource) {
      const s = currentSource
      currentSource = null
      s.onended = null
      s.stop()
      s.disconnect()
    }
    fraction = 0
    if (edges.length) progress()
    controls()
  }
  async function speak(cue, rate = prefs.sampleRate, data = book(), action = 'speakCue') {
    const voice = voiceOf(cue.role)
    const [adjust, volume] = expressive[cue.mood] || expressive['自然']
    const speech = { voice, text: cue.speech || cue.text, rate: prefs.rate + adjust, volume }
    if (action === 'speak') {
      if (!voice) throw new Error('没有找到系统语音，请在 Windows 中安装语音包后重启听墨。')
      return decode(await window.tingmo.call('speak', speech), Number(rate))
    }
    const result = await window.tingmo.call(action, {
      book: data.book.id,
      chapter: data.chapter,
      id: cue.id,
      speech,
    })
    return decode(result.bytes, Number(rate))
  }
  function progress() {
    const i = index()
    const time = edges[i] + fraction * (edges[i + 1] - edges[i])
    q('.needle').style.left = Math.min(100, ((time || 0) * 100) / (total() || 1)) + '%'
    q('.times b').textContent = stamp(time || 0)
    q('.times span').textContent =
      (queue.length && queue.every(Boolean) ? '' : '约 ') + stamp(total())
    seek.value = time || 0
    seek.setAttribute('aria-valuetext', '第 ' + (i + 1) + ' 句')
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
    edges = [0]
    getCues().forEach((cue, j) => {
      edges.push(
        total() + (queue[j]?.length || 0.25 + (cue.speech || cue.text).length * 0.21) + cue.pause,
      )
    })
    seek.max = total()
    seek.step = 0.01
    draw()
  }
  function invalidate(i) {
    if (i === undefined) queue = Array(getCues().length).fill(null)
    else queue[i] = null
    recalc()
  }
  function record(i, pcm) {
    queue[i] = { length: duration(pcm), peaks: peaks(pcm.channels[0], 100) }
    recalc()
  }
  function playPCM(pcm, finished, track, pause = 0) {
    // The gap belongs to the buffer so pause and rate changes also affect silence.
    const frames = pcm.channels[0].length + Math.round(pause * pcm.sampleRate)
    const buffer = audio.createBuffer(1, frames, pcm.sampleRate)
    buffer.copyToChannel(pcm.channels[0], 0)
    const node = audio.createBufferSource()
    node.buffer = buffer
    node.playbackRate.value = prefs.speed
    volume.gain.value = prefs.volume / 100
    node.connect(volume)
    currentSource = node
    let last = audio.currentTime
    function frame() {
      if (currentSource !== node) return
      const now = audio.currentTime
      fraction = Math.min(1, fraction + ((now - last) * node.playbackRate.value) / buffer.duration)
      last = now
      progress()
      visualFrame = requestAnimationFrame(frame)
    }
    node.onended = () => {
      currentSource = null
      node.disconnect()
      cancelAnimationFrame(visualFrame)
      finished()
    }
    node.start()
    if (track) frame()
  }
  async function listen(single = false) {
    stop()
    const generation = job
    playing = true
    controls()
    try {
      await audio.resume()
      if (generation !== job) return
      const i = index(),
        cue = getCues()[i]
      if (!cue) {
        stop()
        return
      }
      const pcm = await speak(cue)
      if (generation !== job) return
      record(i, pcm)
      playPCM(
        pcm,
        guard(async () => {
          if (generation !== job) return
          if (single) return stop()
          if (i + 1 < getCues().length) {
            select(i + 1)
            await listen()
          } else {
            stop()
            if (prefs.continuous && book().chapter < book().chapters.length && (await advance()))
              await listen()
          }
        }),
        true,
        cue.pause,
      )
    } catch (e) {
      if (generation === job) {
        stop()
        throw e
      }
    }
  }
  async function produce(single) {
    stop()
    if (!(await editor.pending())) return
    const id = job
    const data = book(),
      cues = single ? [data.cues[index()]] : data.cues.slice()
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
        const pcm = await speak(cue, sampleRate, data)
        if (id !== job) return
        record(single ? index() : i, pcm)
        const samples = pcm.channels[0]
        const gap = Math.round(cue.pause * sampleRate)
        if (count + samples.length + gap > maxSamples)
          throw new Error('本章过长，请降低采样率或按句制作。')
        parts.push([count, samples])
        count += samples.length + gap
        if (!single && i % 6 === 0) await new Promise((resolve) => setTimeout(resolve, 0))
      }
      const track = new Float32Array(count)
      for (const [start, samples] of parts) track.set(samples, start)
      editor.load(
        { channels: [track], sampleRate },
        data.book.title +
          ' - ' +
          data.chapters[data.chapter - 1].title +
          (single ? ' - 句' + (index() + 1) : ''),
      )
      rendering = false
      controls()
      if (await goAudio()) notify('已送入音频编辑，可剪辑或直接导出 WAV')
    } finally {
      if (id === job) stop()
    }
  }
  q('.go').onclick = guard(async () => {
    if (!playing) return listen()
    paused = !paused
    controls()
    if (paused) await audio.suspend()
    else await audio.resume()
  })
  q('.preview').onclick = guard(() => listen(true))
  q('.produce').onclick = guard(() => produce(false))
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
      const pcm = await speak(cue, prefs.sampleRate, data, action)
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
    await audio.resume()
    const pcm = await speak(
      {
        text: '你好，这里是听墨。让我们从这一页开始。',
        role: '',
        mood: '自然',
      },
      prefs.sampleRate,
      null,
      'speak',
    )
    if (token === job) playPCM(pcm, stop, false)
  })
  q('.rate').onclick = guard(async () => {
    const speeds = [1, 1.25, 1.5, 2, 0.75]
    prefs.speed = speeds[(speeds.indexOf(prefs.speed) + 1) % speeds.length]
    if (currentSource) currentSource.playbackRate.value = prefs.speed
    controls()
    await savePrefs()
  })
  seek.oninput = () => {
    const value = seek.valueAsNumber
    const shouldPlay = playing && !paused
    stop()
    const i = edges.findIndex((point) => point > value)
    select(i < 0 ? getCues().length - 1 : Math.max(0, i - 1))
    if (shouldPlay) guard(() => listen())()
  }
  new ResizeObserver(draw).observe(wave)
  controls()
  return {
    listen,
    stop,
    draw,
    invalidate,
    get playing() {
      return playing
    },
    get rendering() {
      return rendering
    },
  }
}
