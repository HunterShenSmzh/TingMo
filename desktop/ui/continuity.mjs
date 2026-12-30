import { panel } from './dialog.mjs'
import { checkMode } from './production-mode.mjs'
import { prepareForListening, languageOptions, scriptOptions } from './continuous-script.mjs'
import { languages } from './batch-plan.mjs'
import { editFields } from './translation-draft.mjs'
import { automaticScope } from './player-scope.mjs'
import { allowance, reconcileAllowance } from './request-cost.mjs'

const online = (line) => line.voice?.startsWith('在线 · ')
const money = (value) => Number((value / 1e6).toFixed(6)) + ' 元'
const match = (entry, book, series) =>
  series ? !!book.series && entry.series === book.series : entry.book === book.id
const scope = (data, cue) => ({ book: data.book.id, chapter: data.chapter, id: cue.id })

export function charge(entry, quote) {
  if (!quote.host || !entry.hosts.includes(quote.host) || entry.revision !== quote.revision)
    throw Error('服务设置或音色来源已变化，请重新确认自动合成范围。')
  if (quote.limit && quote.used + quote.cost > quote.limit)
    throw Error('预计超过今日服务用量上限。')
  const units = Math.round(quote.cost * 1e6)
  if (!Number.isSafeInteger(units) || units < 0 || !Number.isSafeInteger(entry.spent + units))
    throw Error('自动合成预估异常。')
  if (entry.limit && entry.spent + units > Math.round(entry.limit * 1e6))
    throw Error('自动合成已达累计上限，请先调整或重置额度。')
  return entry.spent + units
}

export function reserveSample(entry, quote, cost, source) {
  if (!source) return charge(entry, { ...quote, host: entry.hosts[0], cost })
  if (
    source.confirmed !== true ||
    source.revision !== entry.revision ||
    source.revision !== quote.revision
  )
    throw Error('制样来源已变化，请重新确认。')
  const host = source.local === true ? 'local' : source.host
  if (typeof host !== 'string' || !host.trim() || (source.local === true && cost !== 0))
    throw Error('请先核对制样服务和费用。')
  // This one-off confirmation never extends the set of authorized synthesis hosts.
  return charge({ ...entry, hosts: [host] }, { ...quote, host, cost })
}

// Per-book playback choices are local state. They grant no authority to render.
export function listeningPlan(prefs, override) {
  const value = (key) =>
    typeof override?.[key] === 'boolean' ? override[key] : prefs[key] !== false
  return {
    continuous: value('continuous'),
    seriesContinuous: value('seriesContinuous'),
    custom: !!override,
  }
}

export function retainedSpend(existing, selected, reset) {
  return reset ? 0 : Math.max(existing?.spent ?? 0, selected?.spent ?? 0)
}

export async function* chaptersAhead(data, entry, prefs, call, alive, options = {}) {
  const { chapters, queued } = options
  let left = Math.min(
    entry.ahead === 0 ? Infinity : entry.ahead,
    chapters == null ? Infinity : chapters - 1,
  )
  if (queued?.(data.book, data.chapter)) return
  let current = data,
    after = data.chapter,
    volumes
  while (alive() && left > 0) {
    for (const chapter of automaticScope(current, prefs)) {
      if (!alive() || !left) return
      if (chapter.number <= after) continue
      if (queued?.(current.book, chapter.number)) return
      const chapterData = await call('open', {
        book: current.book.id,
        chapter: chapter.number,
        mode: 'peek',
        compact: true,
      })
      if (
        !alive() ||
        !match(entry, chapterData.book, !!entry.series) ||
        queued?.(current.book, chapter.number)
      )
        return
      yield chapterData
      left--
    }
    if (!left || !entry.series || !prefs.seriesContinuous || !alive()) return
    volumes ??= (await call('library')).books
      .filter((v) => !v.hidden && v.series === entry.series && v.volume > data.book.volume)
      .sort((a, b) => a.volume - b.volume)
    const next = volumes.shift()
    if (!next || !alive()) return
    current = await call('open', { book: next.id, chapter: 1, mode: 'peek', readOnly: true })
    if (current.book.series !== entry.series) return
    after = 0
  }
}

// A single writer reserves a book or series allowance before each dispatch. Only the local
// recording index can resolve an ambiguous completion. Never replay a failed paid request.
export function continuousSynthesis({
  prefs,
  call,
  services,
  casting,
  director,
  updated,
  getSpeech,
  ask,
  notify,
  book,
  flush,
  voices,
  busy,
}) {
  const name = 'continuous'
  let entries = [],
    playback = {},
    generation = 0,
    tail = Promise.resolve(),
    paused,
    scan,
    controller = new AbortController()
  const pending = new Map()
  const prepared = new WeakMap()
  const plan = (data) => listeningPlan(prefs, playback[data?.book.id])
  const choose = (data) => {
    if (!data) return
    const { continuous, seriesContinuous } = plan(data)
    if (!continuous) return
    return (
      (seriesContinuous && entries.find((e) => e.enabled && match(e, data.book, true))) ||
      entries.find((e) => e.enabled && match(e, data.book, false))
    )
  }
  const save = () => call('workState', { name, data: structuredClone({ entries, playback }) })
  async function load() {
    const state = await call('workState', { name })
    playback = Object.fromEntries(
      Object.entries(state.playback || {}).filter(
        ([id, p]) =>
          /^[1-9]\d*$/.test(id) &&
          p &&
          typeof p === 'object' &&
          (typeof p.continuous === 'boolean' || typeof p.seriesContinuous === 'boolean'),
      ),
    )
    entries = (Array.isArray(state.entries) ? state.entries : []).filter(
      (e) =>
        e &&
        Number.isSafeInteger(e.spent) &&
        e.spent >= 0 &&
        Number.isFinite(e.limit) &&
        e.limit >= 0 &&
        e.limit <= 10000 &&
        typeof e.enabled === 'boolean' &&
        Number.isInteger(e.ahead) &&
        e.ahead >= 0 &&
        e.ahead <= 5 &&
        Array.isArray(e.hosts) &&
        ((typeof e.series === 'string' && e.series.length > 0 && e.book == null) ||
          (Number.isSafeInteger(e.book) && e.book > 0 && !e.series)),
    )
  }
  function stop() {
    generation++
    controller.abort()
    controller = new AbortController()
    paused = null
    scan = null
  }
  async function settle() {
    stop()
    await tail
  }
  async function setPlan(data, key, value) {
    if (!data || !['continuous', 'seriesContinuous', 'defaults'].includes(key)) return
    await settle()
    const id = data.book.id
    const old = structuredClone({ entries, playback })
    if (key === 'defaults') delete playback[id]
    else playback[id] = { ...playback[id], [key]: !!value }
    const { continuous, seriesContinuous } = plan(data)
    for (const e of entries) {
      if (
        (!continuous && match(e, data.book, false)) ||
        ((!continuous || !seriesContinuous) && match(e, data.book, true))
      )
        e.enabled = false
    }
    try {
      await save()
    } catch (error) {
      entries = old.entries
      playback = old.playback
      throw error
    }
  }
  function check(token, data, entry) {
    if (token !== generation || !entry || choose(data) !== entry) throw Error('自动合成已暂停。')
    if (busy()) throw Error('请先暂停手动制作队列，再继续自动合成。')
    if (paused) throw paused
  }
  function update(data, cue, result) {
    const visible = book()
    const copy = {
      current: result.current,
      pendingVersion: null,
      previous: result.previous,
      route: result.route ?? null,
      durationMs: result.durationMs ?? cue.durationMs,
    }
    Object.assign(cue, copy)
    if (
      visible &&
      visible !== data &&
      visible.book.id === data.book.id &&
      visible.chapter === data.chapter
    ) {
      const line = visible.cues.find((c) => c.id === cue.id)
      if (line) Object.assign(line, copy)
    }
    return result
  }
  async function generate(data, cue, token, entry) {
    check(token, data, entry)
    const id = scope(data, cue)
    const cached = cue.pendingVersion ? null : await call('readCue', id)
    if (cached) return update(data, cue, cached)
    check(token, data, entry)
    const single = prefs.productionSolo ? prefs.soloVoice : ''
    if (single !== (entry.soloVoice || '')) throw Error('制作方式已变化，请重新授权自动合成。')
    const meter = allowance(call, globalThis.window?.tingmo?.metered, (delta) =>
      reconcileAllowance(entry, delta, save),
    )
    if (prepared.get(data) !== token) {
      checkMode(data, single)
      const reserve = async (cost, chatHost, source) => {
        await meter.finish()
        check(token, data, entry)
        const quote = services.estimate([])
        const previous = entry.spent
        entry.spent = chatHost
          ? charge({ ...entry, hosts: [entry.chatHost] }, { ...quote, host: chatHost, cost })
          : reserveSample(entry, quote, cost, source)
        try {
          await save()
          check(token, data, entry)
        } catch (e) {
          entry.spent = previous
          await save()
          throw e
        }
        meter.begin(entry.spent - previous)
      }
      try {
        await prepareForListening({
          data,
          entry,
          book,
          call: meter.send,
          services,
          casting,
          director,
          check: () => check(token, data, entry),
          save,
          reserve,
          updated,
        })
      } finally {
        await meter.finish()
      }
      check(token, data, entry)
      prepared.set(data, token)
    }
    const speech = getSpeech(cue, data)
    if (speech.pendingReader || (!speech.silent && speech.profileId && !online(speech)))
      throw Error('角色朗读音色尚未就绪，请先核对绑定和制样来源。')
    if (!speech.silent && !speech.profileId && !voices().includes(speech.voice))
      throw Error('未找到绑定音色，请在制作页重新选声。')
    if (online(speech)) {
      const signal = controller.signal
      for (const ms of [1000, 3000, 9000]) {
        if (globalThis.navigator?.onLine !== false) break
        await new Promise((resolve) => {
          const timer = setTimeout(resolve, ms)
          signal.addEventListener(
            'abort',
            () => {
              clearTimeout(timer)
              resolve()
            },
            { once: true },
          )
        })
        check(token, data, entry)
      }
      if (globalThis.navigator?.onLine === false) throw Error('网络未恢复，请联网后继续收听。')
      await services.refresh()
      check(token, data, entry)
      const prior = entry.spent
      entry.spent = charge(entry, services.estimate([speech]))
      try {
        await save()
      } catch (e) {
        entry.spent = prior
        throw e
      }
      try {
        check(token, data, entry)
        if (JSON.stringify(speech) !== JSON.stringify(getSpeech(cue, data)))
          throw Error('合成设置已变化，请重新确认。')
      } catch (e) {
        entry.spent = prior
        await save()
        throw e
      }
      meter.begin(entry.spent - prior)
    }
    const result = await meter
      .send('speakCue', {
        ...id,
        expectedScript: editFields(cue),
        speech: { ...speech, batchId: entry.batchId, streaming: true },
        mp3: prefs.compressAudio === true,
      })
      .finally(meter.finish)
    if (result.fallback) notify('压缩失败，本句已保存 WAV。')
    return update(data, cue, result)
  }
  function ensure(data, cue) {
    const entry = choose(data),
      token = generation
    const id = [token, data.book.id, data.chapter, cue.id].join('/')
    if (pending.has(id)) return pending.get(id)
    const task = tail.then(() => generate(data, cue, token, entry))
    tail = task
      .catch((e) => {
        if (token === generation) paused = e
      })
      .finally(() => pending.delete(id))
    pending.set(id, task)
    return task
  }
  function prefetch(data, cue, options = {}) {
    const entry = choose(data)
    if (!entry || paused || busy() || options.queued?.(data.book, data.chapter)) return
    const start = data.cues.findIndex((c) => c.id === cue.id) + 1
    if (!start) return
    if (scan?.data === data && start >= scan.start) {
      scan.start = start
      return
    }
    const current = (scan = { data, start }),
      token = generation
    const alive = () =>
      current === scan && generation === token && choose(data) === entry && !paused && !busy()
    async function fill(chapter, first) {
      for (let i = first; i < chapter.cues.length && alive(); i++) {
        if (chapter === data && i < current.start) continue
        const line = chapter.cues[i]
        if (!line.current) await ensure(chapter, line)
      }
    }
    current.work = (async () => {
      await fill(data, start)
      if (alive() && plan(data).continuous)
        for await (const chapter of chaptersAhead(
          data,
          entry,
          { ...prefs, ...plan(data) },
          call,
          alive,
          options,
        )) {
          if (choose(chapter) !== entry) return
          await fill(chapter, 0)
        }
    })().catch((e) => {
      if (token === generation && scan === current) {
        paused = e
        notify('自动合成暂停 · ' + e.message)
      }
    })
  }
  async function settings(data) {
    if (!data || !(await flush())) return
    const state = await services.refresh()
    const remote = [
      ...new Set([
        ...(state.speech && !state.speech.disabled ? [new URL(state.speech.url).host] : []),
        ...(services.routes?.() || []).map((r) => r.host).filter(Boolean),
      ]),
    ]
    const chatHost = state.chat && !state.chat.disabled ? new URL(state.chat.url).host : ''
    const p = panel(
      '自动合成后续章节',
      `<p class="muted autoTitle"></p>
      <label>开启自动合成<input type="checkbox" name="enabled" role="switch"></label>
      <label class="autoSeries">允许全系列自动合成<input type="checkbox" name="series" role="switch"></label>
      <label>提前准备<select name="ahead"><option value="1">1 章</option><option value="2">2 章</option><option value="3">3 章</option><option value="4">4 章</option><option value="5">5 章</option><option value="0">全部剩余章节</option></select></label>
      <label>未标注台词自动分析<input type="checkbox" name="auto" role="switch"></label>
      <label>缺少音色时<select name="cast"><option value="keep">跟随默认音色</option><option value="local">分配本机音色</option><option value="auto">按服务设置自动选声</option></select></label>
      <label>旁白语言<select name="narrator">${languageOptions}</select></label>
      <label>对白语言<select name="dialogue">${languageOptions}</select></label>
      <label>已有自动译稿切回原文<input type="checkbox" name="useSource"></label>
      <p class="muted">设置目标语言会补译缺句，更新语种、说话人或净化后原文有变化的自动译稿。沿用手写稿和未核验的同语种旧译稿。均选原文时默认沿用当前稿件。</p>
      <p class="muted autoChat"></p>
      <label>累计上限（元）<input type="number" name="limit" min="0.000001" max="10000" step="0.000001" required></label>
      <label>不限额<input type="checkbox" name="unlimited" role="switch"></label>
      <div class="lineup"><span class="allowance muted"></span><button type="button" class="resetAllowance">重置累计</button></div>
      <p class="muted">从播放处开始，仅补齐缺句。沿用已保存的台本、角色音色及跳过非正文设置。暂停后不再追加，已发出的请求仍可能计费。</p>
      <p class="muted autoPrivacy"></p>`,
    )
    const f = (key) => p.get('[name=' + key + ']')
    const get = () => entries.find((e) => match(e, data.book, f('series').checked))
    const selected =
      choose(data) ||
      entries.find((e) => e.enabled && match(e, data.book, true)) ||
      entries.find((e) => e.enabled && match(e, data.book, false))
    f('series').checked = !!selected?.series
    p.get('.autoSeries').hidden = !data.book.series
    p.get('.autoPrivacy').textContent = remote.length
      ? '使用在线音色时，所需朗读稿与角色信息会发往 ' +
        remote.join('、') +
        '。已绑定样音的接口还会收到对应样音。累计按请求前预估值计算，实际费用以服务商为准。'
      : '当前仅授权本机语音。'
    if (prefs.productionSolo) {
      f('auto').closest('label').hidden = f('cast').closest('label').hidden = true
      p.get('.autoTitle').title = '单音色 · ' + prefs.soloVoice
    }
    p.get('.autoChat').textContent = chatHost
      ? '启用分析或翻译时，正文、角色、术语与前文将发往 ' +
        chatHost +
        '。分析、选声、翻译和配音共享累计上限。涉及创建音色时会再确认。'
      : '启用分析或翻译前，请先在设置中配置台本服务。'
    f('unlimited').onchange = () => {
      f('limit').disabled = f('unlimited').checked
    }
    let reset = false
    const languagesChanged = () => {
      const disabled = !!(f('narrator').value || f('dialogue').value)
      f('useSource').disabled = f('useSource').closest('label').hidden = disabled
    }
    f('narrator').onchange = f('dialogue').onchange = languagesChanged
    function render() {
      reset = false
      const e = get()
      p.get('.autoTitle').textContent = f('series').checked
        ? '全系列共用限额 · ' + data.book.series
        : '仅本书 · ' + data.book.title
      f('enabled').checked = e?.enabled ?? !!selected
      const options = scriptOptions(e || {})
      f('auto').checked = options.auto
      f('cast').value = options.cast
      for (const target of ['narrator', 'dialogue'])
        f(target).value = options.targets?.[target] || ''
      f('useSource').checked = !!options.useSource
      languagesChanged()
      f('unlimited').checked = e?.limit === 0
      f('limit').disabled = f('unlimited').checked
      f('limit').value = e?.limit || 5
      f('ahead').value = e?.ahead ?? 2
      const spent = retainedSpend(e, selected, false)
      p.get('.allowance').textContent = '已用及预留 ' + money(spent)
      p.get('.resetAllowance').disabled = !spent
    }
    f('series').onchange = render
    render()
    p.get('.resetAllowance').onclick = async () => {
      if (
        await ask(
          '重置当前范围的预估用量？',
          '原有服务账单与今日限额保持不变。保存后生效。',
          '重置',
        )
      ) {
        reset = true
        p.get('.allowance').textContent = '保存后重置为 0 元'
      }
    }
    p.submit(async (values) => {
      const enabled = !!values.enabled,
        series = !!values.series,
        limit = values.unlimited ? 0 : Number(values.limit)
      const options = scriptOptions({
        auto: !prefs.productionSolo && !!values.auto,
        cast: prefs.productionSolo ? 'keep' : values.cast,
        targets: { narrator: values.narrator, dialogue: values.dialogue },
        useSource: !!values.useSource,
      })
      const chat = options.auto || (options.targets && !options.useSource)
      if (
        enabled &&
        prefs.productionSolo &&
        (!prefs.soloVoice ||
          (options.targets && options.targets.narrator !== options.targets.dialogue))
      )
        throw Error('单音色模式需要指定一种音色，旁白和对白请设为相同语言。')
      if (enabled && chat && !chatHost) throw Error('请先配置台本服务。')
      const plan = [
        prefs.productionSolo ? '单音色 · ' + prefs.soloVoice : '',
        options.auto ? '自动标注尚未确认的台词' : '',
        options.useSource
          ? '未核对的自动译稿将切回原文'
          : options.targets
            ? '旁白 ' +
              languages[options.targets.narrator] +
              '，对白 ' +
              languages[options.targets.dialogue]
            : '',
        chat ? '当前章节及相关角色、术语与前文会发往 ' + chatHost + '。' : '',
        options.cast === 'auto'
          ? '按服务设置选声，涉及上传样音与创建音色会再确认。'
          : options.cast === 'local'
            ? '普通角色缺少音色时从本机分配。角色独立朗读配置优先，涉及制样会单独确认。'
            : '',
      ]
        .filter(Boolean)
        .join('　')
      if (book() !== data) throw Error('书籍已切换，请重新打开。')
      if (!Number.isFinite(limit) || (!values.unlimited && limit <= 0) || limit > 10000)
        throw Error('请填写有效额度。')
      if (
        enabled &&
        !(await ask(
          '授权' + (series ? '全系列' : '本书') + '自动合成？',
          (series ? '将同时开启跨卷连播。' : '将自动播放下一章。') +
            (remote.length
              ? '在线配音可向 ' + remote.join('、') + ' 发送本范围内所需朗读稿。'
              : '仅使用本机音色。') +
            (limit ? '累计上限 ' + limit + ' 元。' : '未设置累计费用上限。') +
            '已用及预留 ' +
            money(retainedSpend(get(), selected, reset)) +
            '。' +
            '每次播放期间自动补齐缺句。' +
            plan,
          '确认授权',
        ))
      )
        return false
      await settle()
      if (book() !== data) throw Error('书籍已切换，请重新打开。')
      const old = structuredClone({ entries, playback }),
        existing = get()
      const next = {
        ...(series ? { series: data.book.series } : { book: data.book.id }),
        enabled,
        revision: state.revision,
        hosts: remote,
        soloVoice: prefs.productionSolo ? prefs.soloVoice : '',
        chatHost: chat ? chatHost : '',
        ...options,
        useSource: !!options.useSource,
        batchId: crypto.randomUUID(),
        voiceMatch: undefined,
        limit,
        spent: retainedSpend(existing, selected, reset),
        ahead: Number(values.ahead),
      }
      if (selected && selected !== existing) selected.enabled = false
      if (existing) Object.assign(existing, next)
      else entries.push(next)
      if (enabled)
        playback[data.book.id] = {
          ...playback[data.book.id],
          continuous: true,
          ...(series ? { seriesContinuous: true } : {}),
        }
      try {
        await save()
      } catch (e) {
        entries = old.entries
        playback = old.playback
        throw e
      }
      notify(enabled ? '已授权，下次播放时生效' : '已关闭自动合成')
    })
  }
  async function dissolve(series) {
    await settle()
    entries = entries.filter((e) => e.series !== series)
    await save()
  }
  async function disable() {
    await settle()
    for (const entry of entries) entry.enabled = false
    await save()
  }
  return {
    load,
    plan,
    setPlan,
    shared: (data, target) => {
      const entry = choose(data)
      return !!entry && choose(target) === entry
    },
    enabled: (data) => !!choose(data),
    settings,
    ensure,
    prefetch,
    stop,
    settle,
    dissolve,
    async forgetBooks(ids, series) {
      await settle()
      entries = entries.filter((e) => !ids.includes(e.book) && !series.includes(e.series))
      for (const id of ids) delete playback[id]
      await save()
    },
    disable,
    get running() {
      return !!pending.size
    },
  }
}
