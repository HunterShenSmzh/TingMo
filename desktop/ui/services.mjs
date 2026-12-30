import { icon } from './art.mjs'
import { roleReview } from './services-review.mjs'
import { requestDirection } from './services-sound.mjs'
import { voiceFinder } from './services-voices.mjs'
import { updateVoiceLabels, voiceLabel, voiceSelect } from './voice-labels.mjs'
import { fishStudio } from './services-fish.mjs'
import { mossStudio } from './services-moss.mjs'
import { ledgerDialog, profileDialog } from './services-usage.mjs'
import { rateEditor, rateFields } from './services-rate-editor.mjs'
import { estimateRoutes, narratorVoice as narratorFor } from './services-routes.mjs'
import { studioVoice } from './chapter-production.mjs'
import { priceLabel, parameterVoice } from './services-custom.mjs'
import { sampleDialog, chooseBackup } from './services-samples.mjs'
import { hubConfig, hubTools } from './services-hub.mjs'
import { actorScope } from './actor-voices.mjs'
import { mimoSharing } from './services-mimo.mjs'
import { readingSettings, mimoDesign, mimoClone } from './services-reading.mjs'
import { describeActor as writeVoice, matchVoices as castVoices } from './services-casting.mjs'
import {
  voicePolicyDialog,
  reviewDesigns,
  reviewSampleVoice,
  reviewHubVoices,
} from './services-casting-ui.mjs'

const prefix = '在线 · '
const presets = {
  openai: { title: 'OpenAI 兼容', format: 'wav', voices: ['alloy'] },
  hub: { title: 'AudioCppHub', model: 'breeze-tts', price: 0 },
  custom: {
    title: '自定义 HTTP · JSON 模板',
    format: 'wav',
    voices: ['default'],
    template: JSON.stringify(
      {
        model: '{{model}}',
        input: '{{input}}',
        voice: '{{voice}}',
        speed: '{{speed}}',
        response_format: '{{format}}',
      },
      null,
      2,
    ),
  },
  moss: {
    title: 'MOSS TTS',
    price: 0.2,
    url: 'https://api.moss.cn/v1/audio/speech',
    model: 'moss-tts-2.0-pro-preview',
    models: ['moss-tts-2.0-pro-preview', 'moss-tts-2.0-pro-preview-2026-12-15'],
  },
  mimo: {
    title: '小米 MiMo',
    url: 'https://api.xiaomimimo.com/v1/chat/completions',
    model: 'mimo-v2.5-tts',
    price: 0,
    voices: ['冰糖', '苏打', '茉莉', '白桦', 'Mia', 'Milo', 'Chloe', 'Dean'],
  },
  fish: {
    title: 'Fish Audio · 音色 ID',
    url: 'https://api.fish.audio/v1/tts',
    model: 's3-pro-free',
    autoCast: true,
    price: 0,
    models: ['s3-pro-free', 's2.1-pro-free', 's3-pro', 'drama-3', 's2.1-pro', 's2-pro'],
  },
  deepseek: {
    title: 'DeepSeek',
    model: 'deepseek-flash',
    url: 'https://api.deepseek.com/chat/completions',
    models: [
      'deepseek-flash',
      'deepseek-v4-flash',
      'deepseek-v4-flash-vision-exp',
      'deepseek-v4-pro',
    ],
  },
  'mimo-chat': {
    title: '小米 MiMo · 文字模型',
    model: 'mimo-v2.6-flash',
    url: 'https://api.xiaomimimo.com/v1/chat/completions',
    models: ['mimo-v2.6-flash', 'mimo-v2.6-pro', 'mimo-v2.6-pro-ultraspeed'],
  },
  modern: { title: 'OpenAI 兼容 · max_completion_tokens' },
  anthropic: { title: 'Anthropic 兼容 · Messages', auth: 'x-api-key' },
}
const labels = { speech: '在线语音', chat: '识别与翻译', budget: '今日用量' }
const call = (op, params = {}) => window.tingmo.call('services', { op, ...params })
const yuan = (value) =>
  Number.isFinite(value)
    ? '¥' + Number(value.toFixed(6)).toLocaleString('zh-CN', { maximumFractionDigits: 6 })
    : '未设单价'
const sample = '听墨试音。风停了，湖面渐渐平静。'
const demo = [{ id: 1, text: '小雨说，晚上见。', role: '旁白' }]

function dialog(title) {
  const el = document.createElement('dialog')
  el.className = 'service-dialog'
  el.setAttribute('aria-label', title)
  el.innerHTML =
    '<header><h2></h2><button aria-label="关闭">×</button></header><section></section><p role="status"></p><footer></footer>'
  const q = (s) => el.querySelector(s)
  q('h2').textContent = title
  q('header button').onclick = () => el.close()
  document.querySelector('#tm-afterglow').append(el)
  el.addEventListener('close', () => el.remove(), { once: true })
  const status = (message, error = false) => {
    q('[role=status]').textContent = message
    q('[role=status]').classList.toggle('service-error', error)
  }
  const perform = (action) => async () => {
    if (!el.open || el.hasAttribute('aria-busy')) return
    el.setAttribute('aria-busy', 'true')
    q('section').inert = q('footer').inert = true
    try {
      await action()
    } catch (e) {
      status(e.message, true)
    } finally {
      q('section').inert = q('footer').inert = false
      el.removeAttribute('aria-busy')
    }
  }
  return { el, q, status, perform }
}

// Keep setup and voice choice ahead of provider-specific tuning. The same
// form nodes remain live when profiles switch or a validation error opens them.
function serviceLayout(el, q, input, tts) {
  el.classList.add('service-setup')
  const body = q('section')
  const auth = input('auth').closest('label')
  const endpoint = input('url').closest('label')
  const model = input('model').closest('label')
  const key = input('credential').closest('label')
  const keyRow = key.parentElement
  const protocolRow = auth.parentElement
  protocolRow.classList.add('service-provider')
  keyRow.classList.add('service-account')
  protocolRow.append(model)
  const advanced = document.createElement('details')
  advanced.className = 'service-advanced'
  advanced.innerHTML = '<summary></summary><div></div>'
  const fields = advanced.lastElementChild
  const rates = input('price').closest('.service-pair')
  const timeout = input('timeoutSeconds').closest('label')
  const note = q('.service-note')
  const audition = q('.service-audition')
  q('.service-test').before(audition)
  note.before(advanced)
  return (id, fixed) => {
    const compact = id === 'moss' || id === 'deepseek'
    const render = q('.service-render-options')
    const cached = !tts && input('cachedPrice').closest('label')
    const bands = q('.service-bands')
    model.hidden = id === 'hub'
    el.dataset.protocol = id
    advanced.hidden = !compact && !fixed
    advanced.open = false
    advanced.firstElementChild.textContent = !compact
      ? '查看接口与鉴权方式'
      : tts
        ? '高级设置 · 单价、并发、超时与接口'
        : '高级设置 · 分时费率、超时与接口'
    if (compact) {
      if (render) fields.append(render)
      fields.append(timeout, rates)
      if (cached) fields.append(cached, bands)
      fields.append(endpoint, auth)
    } else {
      if (render) q('.service-reading').after(render)
      if (tts) q('.service-custom-meter').after(rates)
      else advanced.before(rates, cached, bands)
      rates.before(timeout)
      if (fixed) fields.append(endpoint, auth)
      else protocolRow.after(endpoint, auth)
    }
    auth.hidden = id === 'hub'
    body.scrollTop = 0
  }
}

export function servicePanel({
  notify,
  guard,
  ask,
  book,
  flush,
  applyRoles,
  onVoices,
  onDefaultVoice,
  defaultVoice,
  getContext,
  completedScene,
}) {
  const container = document.querySelector('.services')
  const q = (s) => container.querySelector(s)
  const tiles = { speech: 'eq', chat: 'book', budget: 'settings' }
  let state
  container.classList.add('sheet')
  container.innerHTML =
    '<div class="service-heading"><h3>模型与服务</h3><button class="service-profiles-open">常用配置与费率</button></div><div class="service-tiles"></div><div class="service-tools"><button class="service-policy-open">角色选声</button><button class="service-samples-open">独立制样</button><button class="service-hub-open">Hub 工具</button><button class="service-history-open">费用与请求明细</button></div>'
  const drafts = document.createElement('details')
  drafts.className = 'mobile-service-drafts'
  drafts.hidden = true
  container.append(drafts)
  const casting = {
    defaultVoice: () => studioVoice(state, defaultVoice()),
    call,
    ask,
    refresh,
    yuan,
    review: (params) => reviewDesigns(dialog, params),
    fishReview: (params) => reviewSampleVoice(dialog, params),
    mossReview: (params) => reviewSampleVoice(dialog, { ...params, moss: true }),
    hubReview: (params) => reviewHubVoices(dialog, params),
    backupReview: (params) => chooseBackup(dialog, { ...params, call }),
  }
  const describeActor = (p) => writeVoice(casting, p)
  const matchVoices = (p) =>
    castVoices(
      p.meteredCall
        ? { ...casting, call: (op, params = {}) => p.meteredCall('services', { op, ...params }) }
        : casting,
      p,
    )
  q('.service-policy-open').onclick = guard(async () => {
    await refresh()
    voicePolicyDialog({ state, dialog, call, paint, notify, yuan })
  })
  async function openHubTools() {
    await refresh()
    const saved = state.routes.find((r) => r.protocol === 'hub')
    const url = saved ? (saved.plain ? 'http://' : 'https://') + saved.host : ''
    hubTools({ dialog, state, call, ask, url })
  }
  q('.service-hub-open').onclick = guard(openHubTools)
  async function openSamples(preset) {
    await refresh()
    return sampleDialog({
      dialog,
      call,
      state,
      ask,
      yuan,
      paint,
      refresh,
      openSampleStudio,
      preset,
    })
  }
  q('.service-samples-open').onclick = guard(() => openSamples())
  q('.service-history-open').onclick = guard(async () => {
    await refresh()
    ledgerDialog({ dialog, call, state, yuan, providers: presets, book: book()?.book?.id })
  })
  q('.service-profiles-open').onclick = guard(async () => {
    await refresh()
    profileDialog({
      dialog,
      state,
      call,
      paint,
      ask,
      providers: presets,
      openTransfer: (result) => configure(result.kind, false, result),
    })
  })
  for (const [kind, glyph] of Object.entries(tiles)) {
    const button = document.createElement('button')
    button.className = 'service-tile'
    button.dataset.service = kind
    button.innerHTML =
      '<i>' +
      icon(glyph, 20) +
      '</i><span><b>' +
      labels[kind] +
      '</b><small></small></span><em>›</em>'
    button.onclick = guard(async () => {
      await refresh()
      if (kind === 'budget') budget()
      else configure(kind)
    })
    q('.service-tiles').append(button)
  }

  const quickVoice = document.createElement('div')
  quickVoice.className = 'service-quick-voice'
  quickVoice.hidden = true
  quickVoice.innerHTML = '<span></span><button>设为默认朗读音色</button>'
  q('.service-tiles').after(quickVoice)
  function updateDefault() {
    const id = state?.mossCatalogue && state.speech.voices[0]
    quickVoice.hidden = !id || defaultVoice()?.startsWith(prefix)
    if (quickVoice.hidden) return
    quickVoice.querySelector('span').textContent =
      'MOSS · ' + voiceLabel(id) + '。合成时发送朗读稿。'
    quickVoice.querySelector('button').onclick = guard(async () => {
      await onDefaultVoice(prefix + id)
      notify('默认朗读音色已切换到 MOSS · ' + voiceLabel(id))
    })
  }
  let syncingRevision
  window.tingmo.onCatalogue?.((event) => {
    if (event.revision !== state?.revision) return
    const progress =
      '已读取公用 ' +
      event.public.toLocaleString('zh-CN') +
      (event.private ? ' · 私有 ' + event.private : '') +
      ' 个'
    if (syncingRevision === event.revision)
      q('[data-service=speech] small').textContent = 'MOSS · ' + progress
    const dialog = document
      .querySelector('.service-dialog[open][aria-busy] .service-moss-sync:not([hidden])')
      ?.closest('dialog')
    if (dialog) dialog.querySelector('[role=status]').textContent = '正在同步音色… ' + progress
  })

  const counts = (view) =>
    '公用 ' +
    view.publicCount.toLocaleString('zh-CN') +
    ' · 私有 ' +
    view.privateCount.toLocaleString('zh-CN')
  function paint(data) {
    const old = state
    state = data
    const view = state.mossCatalogue
    const changed =
      !old ||
      old.revision !== state.revision ||
      old.mossCatalogue?.syncedAt !== view?.syncedAt ||
      old.mossCatalogue?.privateCount !== view?.privateCount ||
      old.speech?.disabled !== state.speech?.disabled ||
      (view &&
        view.voices.some(
          (v, i) =>
            v.personal &&
            (old.mossCatalogue?.voices[i]?.id !== v.id ||
              old.mossCatalogue.voices[i].name !== v.name),
        ))
    if (changed) updateVoiceLabels(view)
    const pending = state.mobileDrafts || []
    drafts.hidden = !pending.length
    if (!old || old.revision !== state.revision) {
      drafts.replaceChildren()
      if (pending.length) {
        const summary = document.createElement('summary')
        summary.textContent = '手机服务草稿 · ' + pending.length + ' 项待补全'
        const note = document.createElement('p')
        note.textContent =
          '没有迁入密钥、网址、模板或授权。请逐项核对费率、重新输入密钥或关联本机文件，另存为常用配置后再选择使用。'
        drafts.append(summary, note)
        for (const draft of pending) {
          const row = document.createElement('div')
          const name = document.createElement('span')
          name.textContent = draft.title + (draft.active ? ' · 手机默认' : '')
          const open = document.createElement('button')
          open.textContent = '补全'
          open.onclick = guard(async () => {
            const now = await refresh()
            const next = now.mobileDrafts.find((v) => v.mobileDraft === draft.mobileDraft)
            if (!next) throw new Error('草稿已处理。')
            await configure(next.kind, true, next)
          })
          const drop = document.createElement('button')
          drop.textContent = '移除'
          drop.onclick = guard(async () => {
            const revision = state.revision
            if (
              !(await ask(
                '移除「' + draft.title + '」手机草稿？',
                '已保存的服务和常用配置保持不变。',
                '移除草稿',
              ))
            )
              return
            paint(
              await call('mobileDraftDrop', {
                revision,
                confirmed: true,
                mobileDraft: draft.mobileDraft,
              }),
            )
          })
          row.append(name, open, drop)
          drafts.append(row)
        }
      }
    }
    const label = (kind, text) => {
      const el = q('[data-service=' + kind + '] small')
      el.textContent = el.title = text
    }
    label(
      'speech',
      state.speech?.needsSync
        ? 'MOSS · 请重新同步音色'
        : state.speech?.disabled
          ? '已停用 · 请设置密钥'
          : view
            ? 'MOSS · ' + counts(view)
            : state.speech
              ? state.speech.model + ' · ' + state.speech.voices.length + ' 个音色'
              : 'MOSS · 待配置',
    )
    label(
      'chat',
      state.chat?.disabled ? '已停用 · 请设置密钥' : (state.chat?.model ?? 'DeepSeek · 待配置'),
    )
    label(
      'budget',
      yuan(state.usage.spend) +
        ' / ' +
        (state.limit ? yuan(state.limit) : '不限') +
        ' · ' +
        state.usage.calls +
        ' 次',
    )
    if (changed)
      onVoices(
        state.speech?.disabled ? [] : (state.speech?.voices ?? []).map((id) => prefix + id),
        routes(),
      )
    updateDefault()
  }

  async function refresh() {
    paint(await call('state'))
    return state
  }

  async function load() {
    try {
      const current = await refresh()
      if (current.speech?.protocol === 'moss' && current.speech.hasKey && !current.mossCatalogue) {
        // Upgrade existing credentials without blocking the bookshelf on HTTP.
        const tile = q('[data-service=speech] small')
        tile.textContent = 'MOSS · 正在同步公用和私有音色…'
        syncingRevision = current.revision
        call('mossRefresh', { revision: current.revision })
          .then(async (next) => {
            if (state.revision > next.revision) return
            paint(next)
            notify('MOSS 已同步 · ' + counts(next.mossCatalogue))
          })
          .catch((e) => {
            if (state.revision !== current.revision) return
            tile.textContent = 'MOSS · 同步失败，点击重试'
            notify('MOSS 音色同步失败，已保留原配置。' + e.message)
          })
          .finally(() => {
            syncingRevision = undefined
          })
      }
    } catch (e) {
      for (const el of container.querySelectorAll('small')) el.textContent = '读取失败，点击重试'
      notify(e.message)
    }
  }

  function estimate(lines) {
    return estimateRoutes(state, lines)
  }
  function narratorVoice(role, fallback, profileId = '') {
    return narratorFor(state, role, profileId ? fallback : studioVoice(state, fallback), profileId)
  }
  function routes() {
    return structuredClone(state?.routes ?? [])
  }
  function actorBrief(profileId, brief, prompt, style) {
    const fields = state?.routes?.find((r) => r.id === (profileId ?? ''))?.briefFields
    return fields &&
      ((!prompt && fields.includes('prompt')) || (!style && fields.includes('style')))
      ? brief
      : ''
  }
  const routeScope = actorScope(() => state?.routes)
  function speechPolicy(profileId = '') {
    const route = state?.routes?.find((r) => r.id === (profileId ?? ''))
    return {
      merge: route?.merge === true,
      concurrency: route?.concurrency ?? 1,
      protocol: route?.protocol ?? '',
    }
  }

  function budget() {
    const { el, q, status, perform } = dialog('今日用量与限额')
    const { usage, limit, revision } = state
    q('section').innerHTML =
      '<div class="service-meter"><b></b><span></span><progress></progress></div><label>每日预估上限（元）<input type="number" min="0" max="1000000" step="0.01" required /></label><small>0 表示不设上限。按本机日期重置，所有在线模型、试音和连接测试共用额度。</small><small>按你填写的单价预留。文字模型按输入字节和输出上限预留，收到用量后校正。未回报用量或失败的请求保留预估值。实际收费以服务商账单为准。</small>'
    q('.service-meter b').textContent = '已预估 ' + yuan(usage.spend)
    q('.service-meter span').textContent =
      usage.calls +
      ' 次请求 · 合成 ' +
      usage.characters +
      ' 字 · 已回报用量 ' +
      (usage.input + usage.output) +
      ' tokens'
    q('progress').hidden = !limit
    q('progress').max = limit || 1
    q('progress').value = usage.spend
    q('input').value = limit
    q('footer').innerHTML = '<button class="service-primary">保存限额</button>'
    q('footer button').onclick = perform(async () => {
      if (!q('input').reportValidity()) return
      const next = q('input').valueAsNumber
      if (
        !next &&
        limit &&
        !(await ask('取消每日费用上限？', '在线请求将不再受本机预估限额控制。', '取消上限'))
      )
        return
      paint(await call('save', { kind: 'budget', config: { limit: next }, revision }))
      el.close()
      notify('已保存每日费用上限')
    })
    status('单价填 0 的项目不会占用额度。')
    el.showModal()
  }

  function openMossPanel(options) {
    mossStudio({
      dialog,
      ask,
      call,
      yuan,
      refresh,
      state,
      designPrice: state.speech?.designPrice ?? 0.2,
      afterClose: guard(refresh),
      ...options,
    })
  }

  async function openSampleStudio({ revision, ticket, protocol }) {
    const initialClip = await call('sampleStudio', { revision, ticket, protocol })
    if (protocol === 'moss') return openMoss({ initialClip, revision })
    const current = await refresh()
    const { speech } = current
    if (
      current.revision !== revision ||
      speech?.protocol !== 'fish' ||
      speech.fishInline ||
      speech.disabled
    )
      throw new Error('Fish 配置已变化，请重新核对。')
    if (speech.voices.length >= 150) throw new Error('音色列表已满，请先整理。')
    fishStudio({
      mode: 'clone',
      dialog,
      ask,
      call,
      yuan,
      refresh,
      initialClip,
      available: true,
      credentials: () => ({ protocol: 'fish', revision }),
      budget: () =>
        '今日已预估 ' +
        yuan(state.usage.spend) +
        '，上限' +
        (state.limit ? yuan(state.limit) : '不限') +
        '。',
      addVoice: async (id) => {
        if (speech.voices.includes(id)) return
        if (
          !(await ask(
            '将私有音色加入朗读设置？',
            '音色已在 Fish 账号就绪，也可以稍后在「我的音色」选用。',
            '加入',
          ))
        )
          return
        paint(
          await call('save', {
            revision,
            kind: 'speech',
            config: { ...speech, voices: [...speech.voices, id] },
          }),
        )
        notify('已加入 Fish 在线音色列表。')
      },
    })
  }

  async function openMoss({
    name = '',
    brief = '',
    examples = [],
    onChoose,
    initialClip,
    revision: expected,
  } = {}) {
    const { speech, revision } = await refresh()
    if (expected != null && expected !== revision) throw new Error('MOSS 配置已变化，请重新核对。')
    if (speech?.protocol !== 'moss' || speech.disabled)
      throw new Error('请先在在线语音设置中保存 MOSS 服务。')
    openMossPanel({
      name,
      brief,
      examples,
      initialClip,
      actor: !!name,
      model: speech.model,
      speechPrice: speech.price,
      available: true,
      credentials: () => ({ protocol: 'moss', revision, book: book()?.book?.id }),
      addVoice: async (id, label) => {
        if (state.revision !== revision) throw new Error('服务设置已改变，请重新打开声音工作室。')
        const current = await refresh()
        if (!current.speech?.voices.includes(id)) paint(await call('mossRefresh', { revision }))
        if (onChoose) await onChoose(id, label)
        else notify('已同步私有音色，可直接为角色选用。')
      },
    })
  }

  async function openCustom() {
    await refresh()
    return configure('speech', true)
  }

  async function openReaderProfile(recover = null) {
    await refresh()
    if (
      recover &&
      (recover.revision !== state.revision ||
        !state.providers.some(
          ({ kind, value }) => kind === 'speech' && value.protocol === recover.protocol,
        ))
    )
      throw new Error('原朗读服务已变化，请重新打开角色设置。')
    return configure('speech', !recover, null, { recover })
  }

  function configure(kind, onlyProfile = false, imported = null, reader = null) {
    const mobileDraft = imported?.mobileDraft
    const readerProfile = !!reader && onlyProfile
    const recover = reader?.recover
    const { el, q, status, perform } = dialog(
      recover
        ? '核对并切回原服务'
        : readerProfile
          ? '新建角色朗读配置'
          : mobileDraft
            ? '补全手机配置 · ' + imported.title
            : onlyProfile
              ? '新增临时朗读配置'
              : labels[kind],
    )
    const tts = kind === 'speech'
    const supported = tts
      ? ['openai', 'moss', 'mimo', 'fish', 'custom', 'hub']
      : ['openai', 'modern', 'deepseek', 'mimo-chat', 'anthropic']
    const initialProtocol = () =>
      recover?.protocol ||
      imported?.protocol ||
      (onlyProfile ? 'custom' : state[kind]?.protocol || (tts ? 'moss' : 'deepseek'))
    const stored = (id) =>
      onlyProfile || imported
        ? null
        : state[kind]?.protocol === id
          ? state[kind]
          : state.providers?.find((item) => item.kind === kind && item.value.protocol === id)?.value
    let saved = onlyProfile || imported ? null : state[kind],
      createdProfile = '',
      ticket = null
    const input = (name) => q('[name=' + name + ']')
    let revision = state.revision,
      context
    q('section').innerHTML = [
      imported
        ? '<div class="service-meter service-transfer-note"><b>已载入设置草稿</b><span></span></div>'
        : '',
      onlyProfile
        ? '<label>常用配置名称<input name="profileName" maxlength="40" required placeholder="如 书桌上的朗读服务"></label><small>独立保存到常用配置，制作所用的语音服务保持不变。此处不会读取现有配置里的密钥。</small>'
        : '',
      '<div class="service-pair"><label>接口协议<select name="protocol"></select></label><label>鉴权方式<select name="auth"><option>Bearer</option><option>x-api-key</option><option>api-key</option><option>Authorization</option></select></label></div>',
      '<div class="service-remembered" hidden><small></small><button type="button">忘记配置</button></div>',
      '<label>完整接口地址<input name="url" type="url" maxlength="2048" spellcheck="false" required></label>',
      '<div hidden class="service-hub"></div>',
      '<div class="service-pair"><label>模型 ID<input name="model" list="service-models" maxlength="160" spellcheck="false" required></label><label>API 密钥<input name="credential" type="password" autocomplete="new-password" maxlength="4096"></label></div><datalist id="service-models"></datalist>',
      '<div class="service-file" hidden><button>关联本机密钥文件</button><small></small></div>',
      '<label class="service-clear"><input type="checkbox" name="clear"><span></span></label>',
      '<details class="service-mimo-share" hidden></details>',
      '<button class="service-audition" hidden></button>',
      tts
        ? '<label class="service-toggle service-fish-default" hidden><input type="checkbox" name="useFishVoice">设为默认朗读音色，合成时向 Fish Audio 发送朗读稿</label>'
        : '',
      tts ? '<div class="service-reading" hidden></div>' : '',
      tts
        ? '<div class="service-render-options service-brief" hidden><label class="service-toggle"><input name="merge" type="checkbox">连续合成同一角色的短句</label><div class="service-pair"><label>单句合成<select name="streaming"><option value="sse">流式 PCM</option><option value="mp3">同步 MP3</option></select></label><label>同时制作的请求数<select name="concurrency"><option value="1">1 路</option><option value="2">2 路</option><option value="3">3 路</option><option value="4">4 路</option></select></label></div><small class="merge-note"></small></div>'
        : '',
      tts
        ? '<label><span class="service-voice-label"></span><textarea name="voices" rows="2" spellcheck="false" required></textarea></label><details class="service-catalogue" hidden></details><div hidden class="service-pair service-fish-actions"><button data-fish="design">设计音色</button><button data-fish="clone">克隆音色</button></div>'
        : '',
      tts
        ? '<div class="service-moss-sync" hidden><strong></strong><small></small><label hidden>首选音色<select name="mossVoice"></select></label><label class="service-toggle service-default-voice"><input type="checkbox" name="useVoice">设为默认朗读音色，合成时向 MOSS 发送朗读稿</label></div>'
        : '',
      tts ? '<button class="service-moss-open" hidden>声音工作室 · 管理、设计与注册</button>' : '',
      tts
        ? '<details class="service-moss-body" hidden><summary>MOSS 请求模板与预览</summary><div class="service-moss-template"><label>同步 MP3 模板<textarea name="mossTemplate" rows="7" maxlength="6000" spellcheck="false" placeholder="留空使用内置模板"></textarea></label><small>保留所选 model、{{input}} 与 {{voice_id}}。{{language}} 可选，使用 {{role}} 或 {{mood}} 时会同时发送角色名或语气。流式与合句自动切换为 PCM。请勿填入地址、密钥或本机路径。</small><div class="service-pair"><button class="moss-default">填入默认模板</button><button class="moss-body-preview">预览单句请求</button></div><pre hidden></pre></div></details>'
        : '',
      tts
        ? '<div class="service-custom-meter service-brief" hidden><div class="service-pair"><label>自定义接口计费<select name="metering"><option value="TEXT">按字符</option><option value="CALL">按请求</option><option value="AUDIO">按音频时长</option><option value="NONE">不计金额</option></select></label><label hidden>单次预留时长（秒）<input type="number" name="reserveSeconds" min="1" max="3600" step="1" required disabled></label></div><small></small></div>'
        : '',
      '<div class="service-pair"><label><span class="service-price"></span><input type="number" name="price" placeholder="免费填 0" min="0" max="1000000" step="any" required></label>',
      tts
        ? '<label>返回格式<select name="format"><option value="wav">WAV · 单声道 PCM16</option><option value="pcm">PCM16 · 24 kHz</option><option value="mp3">MP3 · 需要本机 FFmpeg</option></select></label>'
        : '<label>输出每百万 tokens（元）<input type="number" name="outputPrice" placeholder="免费填 0" min="0" max="1000000" step="any" required></label>',
      '</div>',
      tts
        ? ''
        : '<label>缓存命中每百万 tokens（元）<input type="number" name="cachedPrice" placeholder="沿用输入单价" min="0" max="1000000" step="any"></label>' +
          rateFields,
      tts
        ? [
            '<div class="service-template" hidden><label>朗读语言<select name="language"><option value="Chinese">中文</option><option value="English">英语</option><option value="Japanese">日语</option><option value="Korean">韩语</option><option value="French">法语</option><option value="German">德语</option><option value="Spanish">西班牙语</option><option value="Russian">俄语</option></select></label>',
            '<div class="service-pair"><label>语速倍率<input name="speed" type="number" step="any" min="0.25" max="4"></label><label>音调倍率<input name="pitch" type="number" step="any" min="0.25" max="4"></label></div>',
            '<label>声音描述<input name="prompt" maxlength="2000" placeholder="模板选用 prompt 时发送"></label>',
            '<div class="service-pair"><button class="service-rich">角色参数模板</button><button class="service-ref">参考音模板</button></div>',
            '<small>免费制样可仅使用 {{age}}、{{gender}}、{{role}} 或 {{speaker}} 等角色参数，音色 ID 可留空。制样使用匿名角色编号和固定样句，正常朗读按模板发送真实角色名和朗读稿。</small>',
            '<label>请求模板<textarea name="template" maxlength="8000" rows="6" spellcheck="false"></textarea></label><small>正文用一次 {{input}} 或 {{text}}。可选 {{model}}、{{voice}}、{{voice_id}}、{{speed}}、{{pitch}}、{{format}}、{{role}}、{{speaker}}、{{mood}}、{{mood_id}}、{{emotion}}、{{language}}、{{lang}}、{{prompt}}、{{style}}、{{age}}、{{gender}}、{{cue_id}}、{{is_narrator}}、{{pause_ms}}、{{pauses}} 和 {{readings}}。{{speed}} 合并服务、朗读与单句语速。</small>',
            '<small>参考音使用 {{reference_audio}} 和 {{reference_text}}，保存后在「独立制样」为每个音色绑定样音。请勿在模板中填写密钥、路径或网址。</small><label>音频 Base64 字段路径<input name="response" maxlength="256" placeholder="如 data.0.audio，二进制响应留空"></label><button class="service-preview">预览样句请求</button><pre hidden></pre></div>',
          ].join('')
        : '',
      '<label>请求超时<select name="timeoutSeconds"></select></label>',
      '<small class="service-note"></small>',
    ].join('')
    q('footer').innerHTML =
      '<button class="service-remove">移除服务</button><button class="service-undo">撤销</button><button class="service-test"></button><button class="service-primary">保存</button>'
    const testLabel = tts ? '保存并试听' : '保存并测试'
    const present = serviceLayout(el, q, input, tts)
    const rates = tts ? null : rateEditor(q, input)
    if (rates)
      input('model').addEventListener('input', () => rates.changeModel(input('model').value.trim()))
    q('.service-test').textContent = testLabel
    q('.service-remove').hidden = !saved
    if (imported) {
      q('.service-transfer-note span').textContent =
        '已保留' +
        imported.retained +
        '。请核对参数，补充服务地址、模型、密钥和音色。自定义模板须重新填写。保存时不会沿用本机原有密钥和样音。'
      input('protocol').disabled = true
    }
    if (onlyProfile) {
      if (mobileDraft) input('profileName').value = '手机 · ' + imported.title
      input('protocol').disabled = !readerProfile
      q('.service-test').hidden = true
      q('.service-primary').textContent = '仅保存为常用配置'
    }
    if (recover) {
      input('protocol').disabled = true
      q('.service-test').hidden = true
      q('.service-remembered button').hidden = true
    }
    for (const id of supported) input('protocol').add(new Option(presets[id].title, id))
    input('credential').disabled = !state.secure
    q('.service-clear').hidden = !saved?.hasKey
    const resetFinder = tts
      ? voiceFinder({
          input,
          q,
          status,
          perform,
          call: (op, params) => {
            if (readerProfile && !params.key && !params.ticket)
              throw new Error('请先为新配置填写密钥或关联密钥文件。')
            return call(op, params)
          },
          revision: () => revision,
          ticket: () => ticket,
        })
      : null
    const sharing = mimoSharing(q('.service-mimo-share'), kind, () => {
      if (sharing.usingSaved()) {
        forgetTicket()
        input('credential').value = ''
        input('clear').checked = false
      }
      showSource()
    })
    function forgetTicket() {
      if (ticket) call('dropLink', { ticket }).catch(() => {})
      ticket = null
    }
    function showFishActions() {
      if (!tts || input('protocol').value !== 'fish') return
      const inline = input('fishMode').value === 'ref'
      q('.service-fish-default').hidden = onlyProfile || inline || input('clear').checked
      if (!onlyProfile)
        q('.service-primary').textContent =
          !inline && !input('voices').value.trim() && !input('clear').checked
            ? '保存并查找旁白'
            : '保存'
    }
    if (tts) input('voices').addEventListener('input', showFishActions)
    function customLabel() {
      if (input('protocol').value !== 'custom') return
      const byParameters = parameterVoice(input('template').value)
      input('voices').required = !byParameters
      q('.service-voice-label').textContent = byParameters
        ? '本机音色名称，可留空使用「按角色参数」'
        : '音色 ID，多个用逗号或换行分隔'
    }
    if (tts) input('template').addEventListener('input', customLabel)
    function showMossVoices(preferred) {
      if (!tts) return
      const active = input('protocol').value === 'moss'
      const section = q('.service-moss-sync')
      section.hidden = !active || input('clear').checked
      if (!onlyProfile)
        q('.service-primary').textContent = section.hidden ? '保存' : '保存并同步音色'
      if (!active) return
      const fresh =
        ticket || input('credential').value.trim() || imported || saved?.protocol !== 'moss'
      const view = fresh ? null : state.mossCatalogue
      const select = input('mossVoice')
      select.closest('label').hidden = !view
      q('.service-default-voice').hidden = onlyProfile
      section.querySelector('strong').textContent = view ? counts(view) : '自动同步公用和私有音色'
      section.querySelector('small').textContent = view
        ? '上次同步 ' +
          new Date(view.syncedAt).toLocaleString('zh-CN') +
          '。保存时更新音色库，保留已有的角色选声。'
        : '保存时同步全部可用音色，优先选用中文。多角色制作可自动匹配公用音色。同步不会发送书籍内容或合成语音。'
      if (!view) {
        voiceSelect(select, [], '')
        return
      }
      const current = defaultVoice()?.replace(/^在线 · /, '')
      const id = [preferred, current, saved.voices[0]].find((v) => saved.voices.includes(v))
      const rows = view.voices.map(({ id }) => ({
        voice: prefix + id,
        value: id,
        label: voiceLabel(prefix + id),
      }))
      voiceSelect(select, rows, id || rows[0]?.value)
      select.onchange = () => {
        input('useVoice').checked = true
      }
    }
    input('credential').addEventListener('input', () => showMossVoices())
    function showSource() {
      const id = input('protocol').value
      const fixed = Boolean(presets[id].url)
      const same = saved?.protocol === id
      const linked = same && saved?.linked
      const clearing = input('clear').checked
      q('.service-clear').hidden =
        !!recover || !saved?.hasKey || Boolean(ticket) || sharing.usingSaved()
      q('.service-clear span').textContent = saved?.linked
        ? '保存时解除文件关联'
        : '保存时移除已存密钥'
      q('.service-file').hidden = !fixed || sharing.usingSaved()
      q('.service-file button').disabled = !state.secure
      q('.service-file button').textContent = ticket
        ? '取消选择'
        : linked
          ? '重新关联文件'
          : '关联本机密钥文件'
      q('.service-file small').textContent = ticket
        ? '已找到对应密钥，保存后生效。'
        : linked && !clearing
          ? '已关联。调用时只读本机文件中的对应密钥。'
          : '选择含 skey_list 的 JSON。仅加密保存路径，按需读取密钥。'
      input('credential').disabled =
        !state.secure || !!ticket || clearing || id === 'hub' || sharing.usingSaved()
      input('credential').placeholder = sharing.usingSaved()
        ? '选用其他 MiMo 配置'
        : !state.secure
          ? '系统密钥保护不可用'
          : ticket
            ? '将使用关联文件'
            : clearing
              ? '保存后移除'
              : linked
                ? '已关联，填入可替换'
                : same && saved?.hasKey
                  ? '已保存，留空沿用'
                  : fixed
                    ? '填写密钥或关联文件'
                    : '本机接口可留空'
      q('.service-test').disabled = clearing && fixed
      q('.service-test').textContent =
        id === 'fish' ? '保存并连接' : id === 'deepseek' ? '保存并检查余额' : testLabel
      q('.service-audition').hidden =
        onlyProfile || !!recover || clearing || !['fish', 'deepseek'].includes(id)
      q('.service-audition').textContent = id === 'deepseek' ? '保存并试用模型' : testLabel
      if (tts) q('.service-fish-default').hidden = true
      showMossVoices()
      showFishActions()
    }
    q('.service-file button').onclick = perform(async () => {
      if (ticket) forgetTicket()
      else {
        const selected = await window.tingmo.call('chooseServiceKey', {
          protocol: input('protocol').value,
          revision,
        })
        if (!selected) return
        ticket = selected
        if (!el.open) return forgetTicket()
        input('credential').value = ''
        input('clear').checked = false
        input('credential').dispatchEvent(new Event('input'))
      }
      mark(true)
      status('')
      showSource()
    })
    const hub = tts
      ? hubConfig({
          input,
          q,
          models: state.hubModels,
          call,
          revision: () => revision,
          status,
          perform,
          openTools: (url) => hubTools({ dialog, state, call, ask, url }),
        })
      : null
    const reading = tts
      ? readingSettings({ q, input, presets, resetFinder, status, hubModels: state.hubModels })
      : null
    function renderOptions() {
      const id = input('protocol').value
      q('.service-render-options').hidden =
        !['moss', 'hub', 'fish'].includes(id) ||
        (id === 'fish' && input('fishMode').value === 'ref')
      input('concurrency').closest('.service-pair').hidden = id !== 'moss'
      q('.merge-note').textContent =
        '每次最多合成 3 句，再按停顿切回单句。切点可能有偏差，费用预估已留出分隔符用量。' +
        (id === 'moss'
          ? '请求至少间隔 1.6 秒，遇到限流会自动降速。同步 MP3 需要本机 FFmpeg，合句始终使用流式 PCM。'
          : '')
    }
    if (tts)
      input('fishMode').addEventListener('change', () => {
        renderOptions()
        showFishActions()
      })
    function updateMeter(clear) {
      const protocol = input('protocol').value
      const custom = protocol === 'custom'
      const metering = custom ? input('metering').value : 'TEXT'
      const duration = metering === 'AUDIO'
      const off = metering === 'NONE'
      q('.service-custom-meter').hidden = !custom
      q('.service-custom-meter small').textContent = duration
        ? '先按每次预留时长核对限额，成功后按收到的音频毫秒数结算。超出预留时，已提交请求可能超过预算。未确认请求保留预估值。'
        : off
          ? '仅记录次数和字符，不占本机额度。服务商仍可能收费，此配置不可作免费制样来源。'
          : '试音、临时朗读与制作共用这个费率，请按服务商的计价单位填写。'
      input('reserveSeconds').disabled = !duration
      input('reserveSeconds').closest('label').hidden = !duration
      input('price').readOnly = off
      if (off || clear) input('price').value = off ? '0' : ''
      q('.service-price').textContent = priceLabel({ protocol, metering })
    }
    if (tts) input('metering').onchange = () => updateMeter(true)
    function use(id) {
      forgetTicket()
      saved = stored(id)
      const dormant = !!saved && state[kind]?.protocol !== id
      q('.service-remove').hidden = !saved || dormant
      q('.service-remembered').hidden = !dormant
      q('.service-remembered small').textContent = dormant
        ? recover
          ? '切回后将更换全局朗读服务。请保留原地址和模型，并核对音色与费用。参考音需要重新绑定。'
          : '已载入上次保存的配置。保存后启用，跨服务使用样音需重新绑定。'
        : ''
      for (const option of input('protocol').options)
        option.textContent =
          presets[option.value].title +
          (stored(option.value)
            ? option.value === state[kind]?.protocol
              ? ' · 当前'
              : ' · 已保存'
            : '')
      for (const area of el.querySelectorAll('pre')) {
        area.hidden = true
        area.textContent = ''
      }
      const preset = presets[id]
      const config = imported
        ? {
            url: preset.url,
            ...(mobileDraft
              ? {
                  model: preset.model,
                  auth: preset.auth,
                  format: preset.format,
                  template: preset.template,
                  voices: id === 'custom' ? preset.voices : undefined,
                }
              : {}),
            ...imported.config,
          }
        : saved?.protocol === id
          ? saved
          : preset
      input('protocol').value = id
      input('auth').value = config.auth || 'Bearer'
      input('auth').disabled = Boolean(preset.url)
      present(id, Boolean(preset.url))
      input('credential').closest('.service-pair').hidden = id === 'hub'
      q('.service-hub').hidden = id !== 'hub'
      input('url').value = config.url || ''
      input('url').type = id === 'hub' ? 'text' : 'url'
      input('url').readOnly = Boolean(preset.url)
      input('url').placeholder =
        id === 'hub'
          ? 'IP 和端口，或完整 HTTPS 地址'
          : 'https://…/v1/' +
            (tts ? 'audio/speech' : id === 'anthropic' ? 'messages' : 'chat/completions')
      input('model').value = config.model || ''
      q('#service-models').replaceChildren(...(preset.models ?? []).map((m) => new Option(m, m)))
      input('model').placeholder = tts ? '语音模型名称' : '语言模型名称'
      input('model').readOnly = id === 'mimo'
      input('credential').value = ''
      input('clear').checked = id === 'hub' && !!saved?.hasKey
      sharing.show(state, id, !onlyProfile && !imported && !recover)
      showSource()
      input('price').value = config.price ?? ''
      const seconds = config.timeoutSeconds || 0
      input('timeoutSeconds').replaceChildren(
        ...[...new Set([0, 60, 180, 300, 600, 900, 1800, 3600, seconds])]
          .sort((a, b) => a - b)
          .map(
            (value) =>
              new Option(
                value === 0 ? '默认' : value % 60 ? value + ' 秒' : value / 60 + ' 分钟',
                String(value),
              ),
          ),
      )
      input('timeoutSeconds').value = String(seconds)
      input('timeoutSeconds').title =
        id === 'hub' ? '排队和推理共用此时限，默认等待 15 分钟。' : '默认沿用接口的超时设置。'
      if (!tts) q('.service-price').textContent = '输入每百万 tokens（元）'
      if (tts) {
        input('metering').value = config.metering || 'TEXT'
        input('reserveSeconds').value = config.reserveSeconds ?? ''
        updateMeter(false)
        resetFinder(id)
        input('useVoice').checked =
          id === 'moss' &&
          !recover &&
          !onlyProfile &&
          (saved?.protocol !== 'moss' ||
            !saved.hasKey ||
            !state.mossCatalogue ||
            defaultVoice()?.startsWith(prefix))
        input('voices').closest('label').hidden = id === 'moss'
        input('useFishVoice').checked =
          id === 'fish' &&
          !recover &&
          !onlyProfile &&
          (saved?.protocol !== 'fish' || !saved.hasKey || defaultVoice()?.startsWith(prefix))
        input('voices').required = id !== 'moss'
        input('voices').disabled = id === 'moss'
        q('.service-fish-actions').hidden = id !== 'fish'
        q('.service-moss-open').hidden = id !== 'moss'
        q('.service-moss-body').hidden = id !== 'moss'
        q('.service-moss-body pre').hidden = true
        input('mossTemplate').value = config.mossTemplate || ''
        input('voices').value = id === 'moss' ? '' : config.voices?.join(', ') || ''
        input('voices').readOnly = false
        q('.service-voice-label').textContent = '音色 ID，多个用逗号或换行分隔'
        if (id === 'hub') {
          hub.open(config)
        }
        reading.use(id, config)
        showFishActions()
        input('merge').checked = config.merge ?? (config === preset && !imported)
        input('concurrency').value = String(config.concurrency ?? 2)
        input('streaming').value = (config.streaming ?? !state.mp3Available) ? 'sse' : 'mp3'
        renderOptions()
        input('voices').placeholder =
          id === 'fish' ? '32 位十六进制音色 ID' : '填写对应服务的音色 ID'
        input('format').value = config.format || 'wav'
        input('format').closest('label').hidden = !['openai', 'custom'].includes(id)
        q('.service-template').hidden = id !== 'custom'
        q('.service-template pre').hidden = true
        input('template').value = config.template || ''
        input('template').required = id === 'custom'
        customLabel()
        input('language').value = config.language || 'Chinese'
        input('speed').value = config.speed ?? 1
        input('pitch').value = config.pitch ?? 1
        input('prompt').value = config.prompt || ''
        input('response').value = config.response || ''
        if (imported || recover || readerProfile) {
          q('.service-catalogue').hidden = !readerProfile || id !== 'fish'
          q('.service-fish-actions').hidden = q('.service-moss-open').hidden = true
        }
      } else {
        input('outputPrice').value = config.outputPrice ?? ''
        input('cachedPrice').value = config.cachedPrice ?? ''
        rates.load({ ...config, protocol: id }, config === preset)
      }
      q('.service-note').textContent =
        id === 'hub'
          ? '选用已就绪的实例，无需密钥。HTTP 仅限本机或可信私网，明文发送朗读稿和绑定的参考音。服务端可能保留任务历史。'
          : (id === 'fish' ? '请将所选模型单价换算成人民币后按每万 UTF-8 字节填写。' : '') +
            '密钥由本机系统加密保存。只使用可信接口，HTTP 仅限本机回环地址。' +
            (tts
              ? '保存后可在默认音色或角色音色里选择在线音色。合成时发送朗读稿。'
              : '在制作页打开 AI 台本可选择识别或翻译范围，确认前不会改动台本。')
      status(
        '今日已预估 ' +
          yuan(state.usage.spend) +
          '，上限' +
          (state.limit ? yuan(state.limit) : '不限') +
          '。单价填 0 不计入限额。',
      )
    }
    use(initialProtocol())
    const mark = (dirty) => {
      q('.service-undo').hidden = !dirty
      q('.service-primary').classList.toggle('is-dirty', dirty)
      q('h2').textContent = el.getAttribute('aria-label') + (dirty ? ' · 未保存' : '')
    }
    mark(false)
    q('section').addEventListener('input', () => mark(true))
    q('section').addEventListener('change', () => mark(true))
    q('.service-undo').onclick = perform(async () => {
      use(initialProtocol())
      if (onlyProfile) input('profileName').value = mobileDraft ? '手机 · ' + imported.title : ''
      mark(false)
      status('已撤销未保存的修改。')
    })
    q('.service-remembered button').onclick = perform(async () => {
      const protocol = input('protocol').value
      if (
        !(await ask(
          '忘记「' + presets[protocol].title + '」？',
          '删除这个接口上次保存的设置和加密凭据。当前服务、常用配置及密钥源文件不受影响。',
          '忘记配置',
        ))
      )
        return
      const next = await call('forgetProvider', { kind, protocol, revision, confirmed: true })
      revision = next.revision
      paint(next)
      use(initialProtocol())
      mark(false)
      status('已忘记配置。')
    })
    input('protocol').onchange = () => use(input('protocol').value)
    input('clear').onchange = () => {
      if (input('clear').checked) sharing.clear()
      input('credential').value = ''
      showSource()
    }
    function config() {
      const fields = {
        protocol: input('protocol').value,
        auth: input('auth').value,
        url: input('url').value.trim(),
        model: input('model').value.trim(),
        price: input('price').valueAsNumber,
        timeoutSeconds: Number(input('timeoutSeconds').value),
      }
      if (imported) {
        for (const key of ['cachedPrice', 'writePrice', 'designPrice'])
          if (imported.config[key] !== undefined) fields[key] = imported.config[key]
      } else if (
        saved?.protocol === fields.protocol &&
        saved.model === fields.model &&
        saved.url === fields.url
      ) {
        for (const key of ['cachedPrice', 'writePrice', 'designPrice'])
          if (saved[key] !== undefined) fields[key] = saved[key]
      }
      if (!tts)
        return {
          ...fields,
          outputPrice: input('outputPrice').valueAsNumber,
          cachedPrice:
            input('cachedPrice').value === '' ? null : input('cachedPrice').valueAsNumber,
          offPeak: rates.read(),
        }
      fields.merge = !q('.service-render-options').hidden && input('merge').checked
      fields.concurrency = Number(input('concurrency').value)
      fields.streaming = input('streaming').value === 'sse'
      if (fields.protocol === 'moss') fields.mossTemplate = input('mossTemplate').value.trim()
      if (fields.protocol === 'hub') Object.assign(fields, hub.fields())
      if (['hub', 'mimo', 'fish', 'custom'].includes(fields.protocol))
        Object.assign(fields, reading.fields())
      if (fields.protocol === 'custom') {
        fields.metering = input('metering').value
        if (fields.metering === 'AUDIO')
          fields.reserveSeconds = input('reserveSeconds').valueAsNumber
        fields.language = input('language').value
        fields.speed = input('speed').valueAsNumber
        fields.pitch = input('pitch').valueAsNumber
        fields.prompt = input('prompt').value.trim()
        fields.template = input('template').value.trim()
        fields.response = input('response').value.trim()
      }
      return {
        ...fields,
        format: input('format').value,
        voices:
          fields.protocol === 'moss'
            ? [
                input('mossVoice').value || (saved?.protocol === 'moss' ? saved.voices[0] : ''),
              ].filter(Boolean)
            : input('voices')
                .value.split(
                  fields.protocol === 'mimo' && fields.model === mimoDesign
                    ? /\n/
                    : fields.protocol === 'hub' && hub.current().type === 'prompt'
                      ? /[,\n]/
                      : /[,，\n]/,
                )
                .map((v) => v.trim())
                .filter(Boolean),
      }
    }
    if (tts) {
      for (const rich of [true, false]) {
        q(rich ? '.service-rich' : '.service-ref').onclick = perform(async () => {
          if (
            input('template').value !== presets.custom.template &&
            !(await ask(
              '替换当前请求模板？',
              '此操作只修改当前表单，点击保存后才会生效。',
              '替换模板',
            ))
          )
            return
          const fields = rich
            ? {
                voice: '{{voice}}',
                speaker: '{{role}}',
                emotion: '{{mood}}',
                instructions: '{{prompt}}',
                speed: '{{speed}}',
                pitch: '{{pitch}}',
                pauses: '{{pauses}}',
                readings: '{{readings}}',
              }
            : { reference_audio: '{{reference_audio}}', reference_text: '{{reference_text}}' }
          input('template').value = JSON.stringify(
            { model: '{{model}}', input: '{{input}}', language: '{{lang}}', ...fields },
            null,
            2,
          )
          customLabel()
          q('.service-template pre').hidden = true
          mark(true)
          status(rich ? '仅选用的角色字段会随正文发送。' : '请保存后在「独立制样」绑定样音。')
        })
      }
      q('.service-moss-open').onclick = () => {
        if (input('protocol').value !== 'moss') return
        if (
          saved &&
          state.speech?.protocol !== 'moss' &&
          !ticket &&
          !input('credential').value.trim()
        )
          return status('请先保存并同步音色，再打开声音工作室。', true)
        openMossPanel({
          afterClose: guard(async () => {
            const id = input('mossVoice').value
            const current = await refresh()
            if (
              !el.open ||
              revision !== current.revision ||
              ticket ||
              input('credential').value.trim()
            )
              return
            saved = current.speech
            showMossVoices(id)
          }),
          available:
            !input('clear').checked &&
            !!(
              ticket ||
              input('credential').value.trim() ||
              (saved?.protocol === 'moss' && saved.hasKey)
            ),
          model: input('model').value.trim(),
          speechPrice: input('price').valueAsNumber,
          examples: (book()?.cues || []).slice(0, 20).map((c) => c.text),
          credentials: () => ({
            protocol: 'moss',
            revision,
            ticket,
            key: input('credential').value.trim(),
            clear: input('clear').checked,
          }),
          addVoice: async (id, label) => {
            const current = await refresh()
            if (revision !== current.revision) throw new Error('服务设置已改变，请重新打开。')
            saved = current.speech
            showMossVoices(id)
            if (!input('mossVoice').value) input('mossVoice').add(new Option(label, id))
            input('mossVoice').value = id
            input('useVoice').checked = true
            status('已选择「' + label + '」，保存时同步全部音色。')
          },
        })
      }
      for (const button of el.querySelectorAll('[data-fish]'))
        button.onclick = () => {
          if (input('protocol').value !== 'fish') return
          if (config().voices.length >= 150)
            return status('请先为新音色腾出一个位置，最多 150 个。', true)
          fishStudio({
            mode: button.dataset.fish,
            rates: reading.fishQuote?.(),
            dialog,
            ask,
            call,
            yuan,
            refresh,
            budget: () =>
              '今日已预估 ' +
              yuan(state.usage.spend) +
              '，上限' +
              (state.limit ? yuan(state.limit) : '不限') +
              '。',
            available:
              !input('clear').checked &&
              !!(
                ticket ||
                input('credential').value.trim() ||
                (saved?.protocol === 'fish' && saved.hasKey)
              ),
            credentials: () => ({
              protocol: 'fish',
              revision,
              ticket,
              key: input('credential').value.trim(),
              clear: input('clear').checked,
            }),
            addVoice: (id) => {
              input('voices').value = [...new Set([...config().voices, id])].join(', ')
              status('私有音色已就绪并加入列表，点击「保存」后可为角色选用。')
            },
          })
        }
      q('.moss-default').onclick = perform(async () => {
        if (
          input('mossTemplate').value.trim() &&
          !(await ask('替换当前模板？', '将用所选模型的同步 MP3 默认模板覆盖这份草稿。', '替换'))
        )
          return
        input('mossTemplate').value = JSON.stringify(
          {
            model: input('model').value.trim(),
            voice_id: '{{voice_id}}',
            input: '{{input}}',
            language: '{{language}}',
            stream: false,
            response_format: 'mp3',
            delivery_method: 'audio',
          },
          null,
          2,
        )
        q('.service-moss-body pre').hidden = true
        mark(true)
      })
      q('.moss-body-preview').onclick = perform(async () => {
        const preview = q('.service-moss-body pre')
        preview.hidden = true
        const body = await call('preview', {
          config: { ...config(), price: 0, voices: ['示例音色'] },
        })
        preview.textContent = JSON.stringify(body, null, 2)
        preview.hidden = false
        status('已用示例音色在本机生成单句请求，未调用服务。')
      })
      q('.service-preview').onclick = perform(async () => {
        const preview = q('.service-template pre')
        preview.hidden = true
        const body = await call('preview', { config: { ...config(), price: 0 } })
        preview.textContent = JSON.stringify(body, null, 2)
        preview.hidden = false
        status('仅在本机预览，未发送请求。')
      })
      q('section').addEventListener('input', () => {
        q('.service-template pre').hidden = true
        q('.service-moss-body pre').hidden = true
      })
    }
    async function save(test, connect = false) {
      const moss = tts && input('protocol').value === 'moss'
      const syncMoss = moss && !input('clear').checked
      if (
        syncMoss &&
        !ticket &&
        !input('credential').value.trim() &&
        !(saved?.protocol === 'moss' && saved.hasKey)
      ) {
        status('请填写 MOSS API 密钥或关联本机密钥文件，保存后自动同步全部音色。', true)
        input('credential').focus()
        return
      }
      const setVoice =
        !onlyProfile &&
        ((syncMoss && input('useVoice').checked) ||
          (tts &&
            input('protocol').value === 'fish' &&
            input('fishMode').value !== 'ref' &&
            !input('clear').checked &&
            input('useFishVoice').checked))
      for (const node of el.querySelectorAll('input,select,textarea'))
        if (!node.checkValidity()) {
          const folded = node.closest('details')
          if (folded) folded.open = true
          node.scrollIntoView({ block: 'nearest' })
          status('请检查「' + node.closest('label').firstChild.textContent + '」。', true)
          return
        }
      const values = config()
      const syncFish =
        values.protocol === 'fish' &&
        !input('clear').checked &&
        (connect || (!values.fishInline && !values.voices.length))
      if (values.protocol === 'hub')
        values.url = (await call('hubEndpoint', { url: values.url, revision })).url
      const host = new URL(values.url).host
      if (onlyProfile) {
        const profileName = input('profileName').value.trim()
        const key = input('credential').value.trim()
        if (!profileName) throw new Error('请填写常用配置名称。')
        if (
          (key || mobileDraft || readerProfile) &&
          !(await ask(
            mobileDraft || readerProfile ? '另存为常用配置？' : '保存此配置和密钥？',
            mobileDraft || readerProfile
              ? '将保存「' +
                  profileName +
                  '」用于 ' +
                  host +
                  '。密钥或关联信息由本机加密保护，当前服务保持不变。' +
                  (values.protocol === 'hub' && values.url.startsWith('http:')
                    ? '此 Hub 使用明文 HTTP，仅限可信网络。'
                    : '') +
                  (syncMoss
                    ? '将向 MOSS 同步公用和私有音色。'
                    : syncFish
                      ? '将核对 Fish 权限并查找可用旁白。'
                      : '本次保存不会发出请求。')
              : '密钥将加密保存在本机，仅用于 ' + host + ' 的已填接口。保存不会发出请求。',
            '同意保存',
          ))
        )
          return
        if (syncMoss) status('正在同步 MOSS 公用和私有音色…')
        const next = await call('save', {
          kind,
          syncMoss,
          syncFish,
          config: values,
          revision,
          profileName,
          key,
          confirmed: true,
          ...(readerProfile ? { readerProfile: true, ticket } : {}),
          ...(mobileDraft ? { mobileDraft, ticket, imported: true } : {}),
        })
        input('credential').value = ''
        ticket = null
        createdProfile = next.profiles.at(-1).id
        paint(next)
        el.close()
        notify(
          mobileDraft
            ? '已另存到「常用配置与费率」，可在其中切换服务。'
            : '已新增常用配置，制作语音服务保持不变。',
        )
        return
      }
      const bound = state.routes
        .find((p) => p.id === '')
        ?.references.includes(prefix + values.voices?.[0])
      const needsSample =
        (values.protocol === 'mimo' && values.model === mimoClone) ||
        (values.protocol === 'fish' && values.fishInline) ||
        (values.protocol === 'custom' && values.template.includes('{{reference_audio}}')) ||
        (values.protocol === 'hub' && (hub.current().requiresReference || bound))
      if (
        test &&
        needsSample &&
        (!bound ||
          saved?.model !== values.model ||
          saved.url !== values.url ||
          saved.protocol !== values.protocol)
      )
        throw new Error('请先保存此服务，在「独立制样」绑定首个音色的样音。')
      const plain =
        values.protocol === 'hub' &&
        values.url.startsWith('http:') &&
        !['127.0.0.1', 'localhost', '[::1]'].includes(new URL(values.url).hostname)
      if (
        plain &&
        saved?.url !== values.url &&
        !(await ask(
          '信任此局域网 Hub？',
          '当前地址 ' +
            host +
            ' 使用明文 HTTP。使用该配置时，网络中的其他人可能看到朗读稿、样音和任务信息。仅在可信网络中继续。',
          '同意使用',
        ))
      )
        return
      if (
        test &&
        !(await ask(
          testLabel + '？',
          '将保存设置并向 ' +
            host +
            (needsSample ? ' 发送一条自写样句及已绑定的样音和样音文本。' : ' 发送一条自写样句。') +
            '测试可能产生费用。',
          '继续',
        ))
      )
        return
      if (
        recover &&
        !(await ask(
          '切回原朗读服务？',
          '使用全局服务的书籍都会切回 ' +
            host +
            '。原角色设置将保留，参考音需重新绑定。' +
            (syncMoss
              ? '将向 MOSS 同步公用和私有音色。'
              : syncFish
                ? '将向 Fish 查询可用旁白。'
                : '本次切换不合成语音。'),
          '切回原服务',
        ))
      )
        return
      if (
        !recover &&
        !imported &&
        state[kind] &&
        (state[kind].protocol !== values.protocol ||
          state[kind].url !== values.url ||
          (tts && state[kind].model !== values.model)) &&
        !(await ask(
          tts ? '更换朗读服务？' : '更换文字服务？',
          (tts
            ? '与新服务同名的在线音色绑定将沿用，后续合成将把朗读稿发送至 '
            : '后续文字请求将发送至 ') +
            host +
            '。' +
            (state[kind].protocol !== values.protocol
              ? '本机会保留原协议的设置和加密凭据，切回时可直接使用或选择忘记。'
              : '此操作将替换同一协议的设置。'),
          '更换服务',
        ))
      )
        return
      if (
        imported &&
        state[kind] &&
        !(await ask(
          '使用导入的设置替换当前服务？',
          '将切换到 ' + host + '。若需保留现有密钥与样音绑定，请先将当前服务存为常用配置。',
          '确认替换',
        ))
      )
        return
      const mimoShare = sharing.choice()
      if (
        mimoShare &&
        !(await ask(
          '确认共用 MiMo 密钥？',
          '本次保存将为当前服务' +
            (mimoShare.targets.length ? '及勾选的 ' + mimoShare.targets.length + ' 个配置' : '') +
            '使用同一份 MiMo 密钥。更换凭据的配置需要重新绑定参考音。其他服务保持原样。',
          '确认共用',
        ))
      )
        return
      if (syncFish) status('正在检查 Fish Audio 权限和可用音色…')
      if (syncMoss) status('正在同步 MOSS 公用和私有音色，完成后即可使用…')
      const next = await call('save', {
        kind,
        syncMoss,
        syncFish,
        config: values,
        mimoShare,
        ticket,
        key: input('credential').value.trim(),
        clear: input('clear').checked,
        imported: !!imported,
        remember: !imported,
        ...(recover ? { restoreReader: recover.routeScope } : {}),
        revision,
      })
      input('credential').value = ''
      ticket = null
      revision = next.revision
      saved = next[kind]
      imported = null
      q('.service-transfer-note')?.remove()
      input('clear').checked = false
      sharing.show(next, values.protocol, true)
      paint(next)
      if (recover) createdProfile = '@restored'
      mark(false)
      q('.service-remembered').hidden = true
      for (const option of input('protocol').options)
        option.textContent =
          presets[option.value].title +
          (stored(option.value) ? (option.value === values.protocol ? ' · 当前' : ' · 已保存') : '')
      if (setVoice) await onDefaultVoice(prefix + next.speech.voices[0])
      showSource()
      if (syncMoss) showMossVoices(next.speech.voices[0])
      if (syncFish) input('voices').value = next.speech.voices.join(', ')
      q('.service-remove').hidden = false
      if (connect && values.protocol === 'deepseek') {
        status('已保存，正在检查 DeepSeek 余额…')
        try {
          const { available, currencies } = await call('balance', { revision })
          status(
            [
              available ? '账户可用' : '账户不可用',
              ...currencies.map((c) => c.currency + ' ' + c.total),
            ].join(' · '),
            !available,
          )
        } catch (e) {
          status('已保存。' + e.message, true)
        }
        return
      }
      if (connect && syncFish) {
        const { verified, narrator } = next.fishConnection
        status(
          (verified ? '已连接，权限核验通过。' : '已连接，服务未提供权限清单。') +
            (narrator ? '已选择旁白「' + narrator.name + '」。' : '') +
            (setVoice ? '已设为默认朗读音色。' : ''),
        )
        return
      }
      if (!test) {
        el.close()
        const notice = syncMoss
          ? 'MOSS 已同步 · ' + counts(next.mossCatalogue)
          : next.fishConnection?.narrator
            ? 'Fish 已选旁白「' + next.fishConnection.narrator.name + '」'
            : '已保存' + labels[kind] + '设置'
        notify(notice + (setVoice ? '，已设为默认朗读音色' : ''))
        return
      }
      if (!el.open) return
      status('已保存，正在测试 ' + host + '…')
      try {
        if (tts) {
          if (context) await context.close()
          context = new AudioContext()
          await context.resume()
          const wav = await window.tingmo.call('speak', {
            voice: prefix + next.speech.voices[0],
            text:
              values.protocol === 'hub' && values.model === 'irodori_tts'
                ? '朝の川辺に、やわらかな霧が広がっています。'
                : values.protocol === 'hub' && values.model === 'supertonic'
                  ? 'In the early morning, a light mist hangs over the river.'
                  : sample,
            rate: 0,
            volume: 100,
            serviceRevision: revision,
          })
          if (!el.open) return
          const source = context.createBufferSource()
          source.buffer = await context.decodeAudioData(new Uint8Array(wav).buffer)
          source.connect(context.destination)
          source.start()
        } else await call('analyze', { revision, cues: demo })
        status(
          syncMoss
            ? '连接成功，正在试听「' + voiceLabel(next.speech.voices[0]) + '」。'
            : tts
              ? '连接成功，正在试听第一个音色。'
              : '连接成功，已通过样句识别测试。',
        )
      } catch (e) {
        status('设置已保存。' + e.message, true)
      } finally {
        await refresh()
      }
    }
    q('.service-test').onclick = perform(() =>
      ['fish', 'deepseek'].includes(input('protocol').value) ? save(false, true) : save(true),
    )
    q('.service-audition').onclick = perform(() => save(true))
    q('.service-primary').onclick = perform(() => save(false))
    q('.service-remove').onclick = perform(async () => {
      if (
        !(await ask(
          '移除' + labels[kind] + '？',
          '移除模型配置和已保存的密钥。已有的录音与台本将保留。',
          '移除',
        ))
      )
        return
      paint(await call('save', { kind, config: null, revision }))
      el.close()
      notify('已移除' + labels[kind])
    })
    el.addEventListener('cancel', (event) => {
      if (el.hasAttribute('aria-busy')) event.preventDefault()
    })
    q('header button').onclick = () => {
      if (!el.hasAttribute('aria-busy')) el.close()
    }
    el.addEventListener(
      'close',
      () => {
        forgetTicket()
        input('credential').value = ''
        context?.close().catch(() => {})
      },
      { once: true },
    )
    el.showModal()
    if (onlyProfile || recover)
      return new Promise((resolve) =>
        el.addEventListener('close', () => resolve(createdProfile), { once: true }),
      )
  }

  document.querySelector('.analyzeRoles').onclick = guard(async () => {
    const data = book()
    if (!data || !(await flush())) return
    await refresh()
    if (!state.chat || state.chat.disabled) return configure('chat')
    if (book() !== data) return
    roleReview({
      data,
      state,
      book,
      applyRoles,
      refresh,
      call,
      dialog,
      yuan,
      notify,
      getContext,
      completedScene,
    })
  })
  return {
    load,
    refresh,
    directSound: (params, options) =>
      requestDirection({ refresh, call, ask, yuan }, params, options),
    configureProduction: (kind) =>
      kind === 'policy' ? q('.service-policy-open').click() : configure(kind),
    updateDefault,
    estimate,
    narratorVoice,
    actorBrief,
    openMoss,
    routes,
    routeScope,
    speechPolicy,
    openCustom,
    openReaderProfile,
    openSamples,
    openHubTools,
    describeActor,
    matchVoices,
  }
}
