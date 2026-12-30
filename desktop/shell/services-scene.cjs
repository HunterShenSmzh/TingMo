'use strict'

// Lightweight scene cues ride on the ordinary script request. They are
// distinct from the separately confirmed full sound director request.
const allowed = {
  scene: new Set([
    'rain',
    'window_rain',
    'sea',
    'wind',
    'forest',
    'night',
    'env_thunder',
    'env_falls',
    'env_frogs',
    'env_leaves',
    'env_hearth',
    'env_clock',
    'env_rail',
    'env_fountain',
    'none',
  ]),
  score: new Set(['calm', 'tense', 'tender', 'none']),
}
function scenePrompt(input, context) {
  const hints = context?.soundHints
  if (!hints || context.recheck || (hints.scene !== true && hints.score !== true)) return
  const data = JSON.parse(input.content)
  const rows = Array.isArray(data) ? { rows: data } : data
  let prompt =
    ' 在同一 JSON 顶层追加以下数组，每项为[本批旁白编号,代码字符串]，按编号升序，每句最多一项。只标当前现场的持续变化，省略即延续，未变化返回空数组。章首确认承接上章时重申一次。标题、对白提及、回忆、假设、否定、比喻均不触发新音轨。不要给引语、术语或上下文编号加标记。'
  if (hints.scene === true) {
    rows.previousScene = allowed.scene.has(hints.previousScene) ? hints.previousScene : 'none'
    prompt +=
      ' 环境声 scene，前态见 previousScene。rain 室外雨，window_rain 室内听雨，sea 海浪，wind 风声，forest 林间，night 夜虫。消失时标 none。例如 "scene":[[1,"rain"],[5,"window_rain"],[9,"none"]]。'
  }
  if (hints.score === true) {
    rows.previousScore = allowed.score.has(hints.previousScore) ? hints.previousScore : 'none'
    prompt +=
      ' 配乐 score，前态见 previousScore。calm 宁静，tense 紧张，tender 温情。配乐全章连续，开头选合适的主题，情节明显转折才换曲，不标 none。例如 "score":[[3,"tense"],[8,"calm"]]。'
  }
  input.instructions += prompt
  input.content = JSON.stringify(rows)
}

function sceneChanges(answer, rows, results, context) {
  const hints = context?.soundHints
  if (!hints || context.recheck) return
  const changes = rows.map(({ id }) => ({ id }))
  const eligible = new Set(
    rows
      .filter((v, i) => results[i].role === '旁白' && !/^\s*[“‘「『«"《〈]/u.test(v.text))
      .map((v) => v.id),
  )
  let marked = false
  for (const [name, keep] of [
    ['scene', 'keepScene'],
    ['score', 'keepScore'],
  ]) {
    const list = answer?.[name]
    if (hints[name] !== true || !Array.isArray(list)) continue
    const found = new Map()
    for (const pair of list) {
      if (!Array.isArray(pair) || pair.length !== 2) continue
      const [id, track] = pair
      if (eligible.has(id) && !found.has(id) && allowed[name].has(track)) found.set(id, track)
    }
    if (!found.size && list.length) continue
    marked = true
    for (const change of changes) {
      change[keep] = true
      if (found.has(change.id)) change[name] = found.get(change.id)
    }
  }
  if (marked) results[0].soundMarks = changes
}
module.exports = { scenePrompt, sceneChanges }
