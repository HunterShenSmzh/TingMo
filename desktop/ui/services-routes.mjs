import { fishSilent, serviceText } from './services-prosody.mjs'
import { speechMeter } from './services-custom.mjs'

const prefix = '在线 · '
const encoder = new TextEncoder()

export function narratorVoice(state, role, fallback, profileId = '') {
  if (role !== '旁白') return fallback
  const route = state?.routes?.find((r) => r.id === (profileId ?? ''))
  const voice = route?.narratorVoice
  return voice && route.voices.includes(voice) && route.references.includes(voice)
    ? voice
    : fallback
}

// Each role is pinned to the exact saved profile. A missing route is an error:
// silent fallback could send prose to a different service without consent.
export function estimateRoutes(state, lines) {
  const routes = new Map((state?.routes ?? []).map((r) => [r.id, r]))
  const groups = new Map()
  let characters = 0,
    micro = 0
  for (const line of lines) {
    const id = line.profileId ?? ''
    const pending = line.pendingReader === true && !line.voice && !!line.routeScope
    if (!pending && !line.voice?.startsWith(prefix)) {
      if (id) throw new Error('本机音色不能使用在线服务配置，请重新为角色选声。')
      continue
    }
    const route = routes.get(id)
    if (!route || (!pending && !route.voices.includes(line.voice)))
      throw new Error('角色绑定的服务或音色不可用，请检查常用配置和角色选声。')
    if (line.routeScope && line.routeScope !== route.scope)
      throw new Error('朗读服务已变化，请重新确认角色选声。')
    if (line.serviceRevision != null && line.serviceRevision !== state.revision)
      throw new Error('服务设置已更改，请重新确认。')
    if (route.protocol === 'fish' && fishSilent(line.text)) continue
    if (!pending && route.requiresReference && !route.references.includes(line.voice))
      throw new Error('请在常用配置中先为此音色绑定样音。')
    const { text } = serviceText(route.protocol, line)
    // A plan can be regrouped when recordings already exist. Budget at most
    // one separator per eligible cue, regardless of its position in a take.
    const extra =
      route.merge &&
      line.cueId &&
      !line.pauses?.length &&
      !line.pendingVersion &&
      !line.skipCache &&
      (line.pauseMs == null || [0, 300].includes(line.pauseMs))
        ? route.protocol === 'moss'
          ? 12
          : 1
        : 0
    const n = Array.from(text).length + extra
    const units = route.protocol === 'fish' ? encoder.encode(text).length + extra : n
    const amount = speechMeter(route, units).cost
    const usage = groups.get(id) ?? {
      id,
      label: route.label,
      host: route.host,
      model: route.model,
      requiresReference: route.requiresReference,
      characters: 0,
      micro: 0,
    }
    usage.characters += n
    usage.micro += amount
    if (route.references?.includes(line.voice)) usage.requiresReference = true
    groups.set(id, usage)
    characters += n
    micro += amount
  }
  const summaries = [...groups.values()].map(({ micro, ...r }) => ({ ...r, cost: micro / 1e6 }))
  const hosts = [...new Set(summaries.map((r) => r.host))]
  const referenceHosts = [
    ...new Set(summaries.filter((r) => r.requiresReference).map((r) => r.host)),
  ]
  return {
    characters,
    cost: micro / 1e6,
    limit: state?.limit ?? 0,
    used: state?.usage?.spend ?? 0,
    revision: state?.revision ?? 0,
    host: hosts.join('、'),
    hosts,
    referenceHosts,
    routes: summaries,
  }
}
