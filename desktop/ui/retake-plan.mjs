import { nextJobs } from './production-groups.mjs'
import { editFields } from './script-desk.mjs'

export function compatibleTake(cue, speech, actor) {
  const previous = cue.route
  if (
    !actor?.voice ||
    !cue.current ||
    !previous?.voice ||
    previous.direct ||
    previous.solo ||
    speech.solo ||
    speech.direct ||
    speech.silent ||
    !speech.text?.trim() ||
    actor.voice !== speech.voice
  )
    return false
  const online = speech.voice.startsWith('在线 · ')
  return (
    previous.voice.startsWith('在线 · ') === online &&
    (!online || !!speech.routeScope) &&
    (previous.routeScope || '') === (speech.routeScope || '') &&
    (previous.profileId || '') === (speech.profileId || '') &&
    (previous.language || '') === (speech.language || '')
  )
}

export const lineKey = ({ cue }) => cue.chapter + '/' + cue.id

export function retakeChoices(lines) {
  const choices = []
  const add = (group, link = false) =>
    choices.push({
      key: group.map(lineKey).join('-'),
      lines: group,
      link,
      changed: !link && group[0].changed,
    })
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]
    add([line])
    if (!line.policy?.merge || line.cue.route.joined || line.cue.pending) continue
    const scope = lines
      .slice(i, i + 3)
      .filter((c) => c.cue.chapter === line.cue.chapter && !c.cue.pending)
    const cues = scope.map(({ cue }) => ({ ...cue, current: null }))
    const { jobs } = nextJobs(cues, 0, (cue) => ({
      ...scope.find((row) => row.cue.id === cue.id),
      cue,
    }))
    const joined = [line]
    for (let j = 0; j + 1 < jobs[0].length && jobs[0][j].continuous; j++) joined.push(scope[j + 1])
    if (joined.length > 1) {
      // Keep an uninterrupted phrase as an alternative to individual corrections.
      add(joined, true)
    }
  }
  return choices
}

export function selectTake(selected, choice, on) {
  const keys = new Set(choice.lines.map(lineKey))
  for (const [id, prior] of selected) {
    if (prior.lines.some((line) => keys.has(lineKey(line)))) selected.delete(id)
  }
  if (on) selected.set(choice.key, choice)
}

export function matchingTakes(choices, search, role, chapter, onlyChanged) {
  const needle = search.trim().toLocaleLowerCase()
  return choices.filter(
    (row) =>
      (!onlyChanged || row.changed) &&
      (!chapter || row.lines[0].cue.chapter === Number(chapter)) &&
      (!role || role === row.lines[0].cue.role) &&
      (!needle ||
        [
          row.lines[0].cue.role,
          ...['cue', 'speech'].map((k) => row.lines.map((line) => line[k].text).join('')),
        ].some((v) => v.toLocaleLowerCase().includes(needle))),
  )
}

export async function retakeOne(choice, { book, call, getSpeech, mp3 }) {
  const lines = choice.lines,
    chapter = lines[0].cue.chapter
  const items = lines.map(({ cue, speech }, i) => {
    if (JSON.stringify(speech) !== JSON.stringify(getSpeech(cue)))
      throw Error('音色或台本设置已更改，请重新核对。')
    return {
      id: cue.id,
      expected: cue.current,
      expectedScript: editFields(cue),
      speech: { ...speech, continuous: choice.link && i < lines.length - 1 },
    }
  })
  const scope = { book, chapter, mp3 }
  if (choice.link) {
    const result = await call('speakGroup', { ...scope, items })
    if (!result) throw Error('当前服务无法整句连读，请核对合句开关与音色。')
    return result
  }
  return call('retakeCue', { ...scope, ...items[0] })
}
