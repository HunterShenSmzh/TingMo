import { panel } from './dialog.mjs'
import { productionVoice } from './production-voice.mjs'
import { automaticScope } from './player-scope.mjs'

export function modeSettings({ solo, voice, amount, ahead }) {
  const batchLimit = Number(amount)
  const batchAhead = Number(ahead)
  if (!Number.isFinite(batchLimit) || batchLimit < 0 || batchLimit > 10000)
    throw Error('请填写 0 至 10000 元之间的有效费用上限。')
  if (
    !Number.isInteger(batchAhead) ||
    batchAhead < 0 ||
    batchAhead > 5 ||
    (batchAhead && !batchLimit)
  )
    throw Error('自动预制后续章节前，请设置大于零的单批上限。')
  if (solo && !voice) throw Error('请先选择单音色。')
  return { productionSolo: !!solo, soloVoice: voice || '', batchLimit, batchAhead }
}
export function preproduction(data, prefs, ready) {
  const numbers = [data.chapter]
  if (!prefs.batchLimit || !prefs.batchAhead) return numbers
  const recorded = new Set(ready)
  for (const ch of automaticScope(data, prefs)) {
    if (ch.number > data.chapter + prefs.batchAhead) break
    if (ch.number <= data.chapter || recorded.has(ch.number) || ch.chars === 0) continue
    numbers.push(ch.number)
    if (numbers.length > prefs.batchAhead) break
  }
  return numbers
}

export function checkMode(data, soloVoice) {
  if (data?.cues?.some((c) => (c.current || c.pendingVersion) && c.route?.mobileSolo))
    throw Error(
      '本章含手机单音色录音，原引擎未核实。可继续收听，要重新制作请先备份并清理该章录音。',
    )
  const prior = data?.cues?.filter((c) => (c.current || c.pendingVersion) && c.route?.voice) ?? []
  if (prior.some((c) => (c.route.solo ? c.route.voice !== soloVoice : !!soloVoice)))
    throw Error(
      '本章已有其他制作模式或单音色的录音。请沿用原设置，或备份后在「疑点与重置」中重置本章。',
    )
}

export function productionSettings({ prefs, voices, savePrefs, playback, notify }) {
  const d = panel(
    '制作模式、费用和预制',
    `
 <label>默认制作方式<select name="mode"><option value="script">多角色</option><option value="solo">单音色</option></select></label>
 <label>指定音色<select name="voice"></select></label>
 <p class="muted">单音色沿用台本和发音修订，同一声音朗读全部角色。新章节直接按原文分句。原文直读只影响所选任务。</p>
 <label>单批费用上限（元）<input type="number" name="limit" min="0" max="10000" step="0.000001" required></label>
 <label>制作本章时一并预制<select name="ahead"><option value="0">关闭</option></select></label>
 <p class="muted">0 元表示不设单批上限。自动预制需设置正数额度，确认范围后从本书选取尚未配齐的正文。连续收听的自动合成单独授权和计费。</p>`,
    '保存制作设置',
  )
  const get = (name) => d.get('[name=' + name + ']')
  const voice = get('voice')
  const showVoice = productionVoice(voice, voices, prefs.soloVoice || prefs.voice)
  for (let n = 1; n <= 5; n++) get('ahead').add(new Option('后续 ' + n + ' 章', String(n)))
  get('mode').value = prefs.productionSolo ? 'solo' : 'script'
  get('mode').onchange = () => {
    showVoice(get('mode').value === 'solo')
  }
  get('mode').onchange()
  get('limit').value = prefs.batchLimit || 0
  get('ahead').value = prefs.batchAhead || 0
  d.submit(async (values) => {
    const next = modeSettings({
      solo: values.mode === 'solo',
      voice: values.voice ?? prefs.soloVoice,
      amount: values.limit,
      ahead: values.ahead,
    })
    const previous = Object.fromEntries(Object.keys(next).map((k) => [k, prefs[k]]))
    playback.stop()
    Object.assign(prefs, next)
    try {
      await savePrefs()
    } catch (e) {
      Object.assign(prefs, previous)
      throw e
    }
    playback.invalidate()
    notify('已保存制作设置')
  })
}
