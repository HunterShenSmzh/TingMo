import { icon } from './art.mjs'

const actions = {
  analyze: ['先做台本', '识别角色，留待校对后再配音', 'list'],
  automatic: ['自动配音', '识别角色并配音，保留已录好的句子', 'eq'],
  direct: ['原文直读', '只用旁白读原文，跳过识别与翻译', 'book'],
  script: ['按台本配音', '沿用角色和音色，补齐缺少的录音', 'audio'],
  reviewed: ['按校对稿配音', '只补录缺句，跳过识别与翻译', 'check'],
  solo: ['单音色配音', '用一个声音朗读现有台本和译稿', 'phones'],
  translate: ['仅生成译稿', '按设定语言翻译，保留原文', 'export'],
}

// Entry points change which actions are prominent, never what a button does.
export function availableActions({ follow, trial, direct, solo, reviewed }) {
  const audio = solo ? 'solo' : 'script'
  if (follow) return { main: [audio, solo ? 'script' : 'solo', 'direct'], more: [] }
  let main = ['analyze', solo ? 'solo' : 'automatic', 'direct']
  if (trial) main = [audio, 'direct', solo ? 'script' : 'solo']
  if (direct || reviewed) main = [direct ? 'direct' : 'reviewed']
  return {
    main,
    more: Object.keys(actions).filter((k) => !main.includes(k) && (!trial || k !== 'analyze')),
  }
}

export function actionName(key) {
  return actions[key][0]
}

export function renderActions(panel, context) {
  const { main, more } = availableActions(context)
  const row = (key) => {
    const [label, hint, glyph] = actions[key]
    const button = document.createElement('button')
    button.type = 'submit'
    button.name = 'mode'
    button.value = key
    button.className = 'batchAction'
    const verb = context.defer ? '加入待办' : context.trial && key !== 'translate' ? '试配' : ''
    const note =
      context.trial && key === 'automatic'
        ? '先识别本章角色，只配所选句子'
        : context.follow && key === 'script' && context.recognize
          ? '识别本章角色，按台本配音'
          : hint
    button.innerHTML =
      '<span class="actionGlyph">' +
      icon(glyph, 20) +
      '</span><span><strong>' +
      label +
      '</strong><small>' +
      note +
      '</small></span>' +
      (verb ? '<span class="actionVerb">' + verb + '</span>' : '') +
      icon(context.defer ? 'add' : 'play', 14)
    return button
  }
  panel.get('.batchMain').replaceChildren(...main.map(row))
  panel.get('.batchExtra').replaceChildren(...more.map(row))
  panel.get('.batchMore').hidden = !more.length
  const quotes = panel.get('.estimateActions')
  quotes.replaceChildren(
    ...[...main, ...more].map((key) => {
      const button = document.createElement('button')
      button.type = 'button'
      button.dataset.quote = key
      button.textContent = actionName(key)
      return button
    }),
  )
}

export const batchFields = `
  <p class="muted batchName"></p>
  <button class="batchResumeScript" type="button" hidden></button>
  <div class="lineup rangeChoices" role="group" aria-label="制作范围">
    <button class="only" type="button">仅本章</button>
    <button class="whole" type="button">整本书</button>
    <button class="batchList" type="button">选章节</button>
    <button class="trial" type="button">试配一段</button>
  </div>
  <input type="hidden" name="first"><input type="hidden" name="last"><input type="hidden" name="ranges">
  <label class="batchSkip" hidden><span></span><input type="checkbox" name="skip" checked></label>
  <p class="muted batchRange" aria-live="polite"></p>
  <div class="trialSelection" hidden>
    <label>从第几句<input name="startCue" type="number" min="1"></label>
    <label>到第几句<input name="endCue" type="number" min="1"></label>
  </div>
  <div class="batchMain" role="group" aria-label="制作操作"></div>
  <details class="batchMore">
    <summary>更多操作</summary>
    <div class="batchExtra"></div>
  </details>
  <details class="batchOptions">
    <summary>制作设置<span class="batchLimit"></span></summary>
    <div class="batchFields">
      <div class="batchVoice">
        <label class="directNarrator">旁白音色<select name="narrator"></select></label>
      </div>
      <label hidden>按台本配音时识别未核对的默认角色<input type="checkbox" name="auto" disabled></label>
      <label>为新角色自动分配本机音色<input type="checkbox" name="cast"></label>
      <details class="batchLanguages">
        <summary>配音语言</summary>
        <label>旁白<select name="narration"></select></label>
        <label>对白<select name="dialogue"></select></label>
        <label class="sourceMode">已有自动译稿切回原文<input type="checkbox" name="useSource"></label>
        <label>重译未核验的旧译稿（另计费用）<input type="checkbox" name="refreshLegacy"></label>
        <p class="muted">按书保存。默认沿用已有稿件，保护手改、已核对和已录音的句子。原文直读与按校对稿配音不翻译。</p>
      </details>
      <label class="batchCosts">本批上限（元）<input type="number" min="0" max="10000" step="0.000001" name="limit" value="0" aria-describedby="batchLimitHint batchLimitState" required><span id="batchLimitState" role="status">不限额</span></label>
      <label class="batchConsent">在本批上限内一次确认用量<input type="checkbox" name="batchApproval"></label>
      <p class="muted batchConsentNote" id="batchLimitHint">0 表示不设单批上限。一次确认需设置正数上限，暂停后需再次确认。</p>
      <label>加入待办，稍后手动开始<input type="checkbox" name="defer"></label>
    </div>
  </details>
  <details class="batchEstimate">
    <summary class="batchQuote">用量预估</summary>
    <p class="muted">选择要估算的操作，仅计算用量。</p>
    <div class="estimateActions"></div>
    <p class="batchAmount muted" role="status" hidden></p>
  </details>
`
