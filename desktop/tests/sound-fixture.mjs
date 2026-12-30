import { encodeWave } from '../ui/pcm.mjs'
import { packs, sha256 } from '../shell/sound-pack-catalog.cjs'

// Test-only, in-memory library for Electron UI exercises. Neither the test nor
// the renderer needs a real ZIP, MP3 recording or a download connection.
export function createSoundFixture({ installed = true, holdDownload = false } = {}) {
  const bytes = encodeWave({ sampleRate: 16000, channels: [new Float32Array(24000)] })
  const hash = sha256(bytes)
  const library = [
    ['ambience', 'beds', 'rain', '雨夜', '窗外的细雨', '雨夜|大雨|细雨'],
    ['ambience', 'beds', 'window_rain', '雨打窗', '雨滴落在玻璃窗上', '雨打窗|窗外雨声'],
    ['ambience', 'beds', 'sea', '海浪', '远处潮水涌动', '潮水|海浪'],
    ['music', 'music', 'calm', '静谧', '宁静、休憩', '静谧|清晨'],
    ['music', 'music', 'tense', '悬念', '悬疑、危机', '危机|悬念'],
    ['music', 'music', 'tender', '温情', '重逢、和解', '重逢|和解|长配'],
    ['effects', 'beds', 'nt_fire', '篝火', '夜里燃烧的篝火', '篝火燃起'],
    ['effects', 'shots', 'md_knock', '敲木门', '指节轻敲实木门', '敲门|敲了敲门', '木门'],
    ['effects', 'shots', 'md_second', '轻叩木门', '轻轻叩响木门', '轻叩木门', '木门'],
    ['effects', 'stings', 'em_look', '惊觉', '骤然察觉异样', '猛然惊醒'],
  ].map(([pack, kind, id, name, description, words, family = '']) => ({
    id,
    kind,
    name,
    pack,
    description,
    category: packs.find((p) => p.id === pack).name,
    tags: words.split('|'),
    family,
    seconds: id === 'tender' ? 125 : 1.5,
  }))
  const groups = new Set()
  const enable = () => packs.forEach((p) => groups.add(p.id))
  if (installed) enable()
  const has = (id) => library.some((a) => a.id === id && groups.has(a.pack))
  let cancel
  function state() {
    const assets = library.filter((a) => groups.has(a.pack))
    return {
      assets,
      version: groups.size === 3 ? 'v2' : '',
      busy: !!cancel,
      error: '',
      phase: cancel ? 'download' : '',
      received: cancel ? 3000000 : 0,
      total: cancel ? 404000000 : 0,
      packs: packs.map(({ id, name }) => {
        const count = assets.filter((a) => a.pack === id).length
        return { id, name, count, bytes: count * bytes.length, error: '' }
      }),
    }
  }
  return {
    state,
    get busy() {
      return !!cancel
    },
    file: () => '',
    digest: (id) => (has(id) ? hash : ''),
    async call({ action, id, pack }) {
      if (action === 'download' && holdDownload) {
        await new Promise((resolve) => {
          cancel = resolve
        })
        cancel = null
        return { canceled: true }
      }
      if (action === 'cancel') cancel?.()
      if (action === 'read') {
        if (!has(id)) throw Error('找不到测试素材。')
        return { bytes: bytes.slice() }
      }
      if (action === 'download' || action === 'import') enable()
      if (action === 'remove') {
        if (pack === 'all') groups.clear()
        else groups.delete(pack)
      }
      return state()
    },
  }
}
