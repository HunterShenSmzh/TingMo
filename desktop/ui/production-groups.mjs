const shared = [
  'profileId',
  'routeScope',
  'serviceRevision',
  'voice',
  'role',
  'mood',
  'lineRate',
  'language',
  'direct',
  'rate',
  'gender',
  'style',
  'age',
]
function canShare(line) {
  return (
    !!line.policy.merge &&
    !line.cue.pendingVersion &&
    !line.speech.silent &&
    !line.speech.pauses?.length &&
    [0, 300].includes(line.speech.pauseMs)
  )
}
function connects(a, b) {
  const boundary = /[。！？!?．.，,、；;…—─:：][”’」』＂"'）)\]】》〉\s]*$/u
  return (
    a.cue.start >= 0 &&
    a.cue.end === b.cue.start &&
    a.cue.start + a.cue.text.length === a.cue.end &&
    !boundary.test(a.cue.text) &&
    !boundary.test(a.speech.text)
  )
}
export function nextJobs(cues, start, make) {
  const jobs = []
  let pos = start,
    parallel = 1
  while (pos < cues.length && jobs.length < parallel && !cues[pos].current) {
    const line = make(cues[pos])
    if (
      jobs.length &&
      (line.policy.protocol !== 'moss' || line.speech.routeScope !== jobs[0][0].speech.routeScope)
    )
      break
    if (line.policy.protocol === 'moss')
      parallel = Math.max(1, Math.min(4, Math.trunc(line.policy.concurrency || 1)))
    const group = [line]
    pos++
    let size = line.speech.text.length
    if (canShare(line)) {
      while (group.length < 3 && pos < cues.length && !cues[pos].current) {
        const other = make(cues[pos])
        const prior = group.at(-1)
        if (
          !canShare(other) ||
          other.cue.id !== prior.cue.id + 1 ||
          shared.some((k) => line.speech[k] !== other.speech[k])
        )
          break
        size += 12 + other.speech.text.length
        if (size > 170) break
        prior.continuous = connects(prior, other)
        group.push(other)
        pos++
      }
    }
    jobs.push(group)
  }
  return { jobs, next: pos }
}

export async function processJobs(jobs, execute) {
  // Wait for every request already allowed in this wave before switching tasks.
  // A successful sibling remains saved even if another provider request failed.
  const results = await Promise.allSettled(jobs.map(execute))
  const failure = results.find((r) => r.status === 'rejected')
  if (failure) throw failure.reason
  return results.every((r) => r.value !== false)
}
