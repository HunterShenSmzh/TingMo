import { panel } from './dialog.mjs'

const agreement = (action) => window.tingmo.call('agreement', { action })

export async function showAgreement() {
  const text = await agreement('text')
  const [title, ...paragraphs] = text.trim().replaceAll('\r\n', '\n').split('\n\n')
  const p = panel(title, '', '知道了')
  p.el.classList.add('agreementText')
  p.get('.cancelPanel').hidden = true
  for (const value of paragraphs) {
    const node = document.createElement(value.length <= 16 ? 'h3' : 'p')
    node.textContent = value
    p.get('.panelBody').append(node)
  }
  p.submit(() => true)
}

const layerNames = { effects: '动作音效', scene: '环境音', score: '背景音乐' }

// Export layers are a new decision on every invocation. Never persist the checkboxes,
// change listening settings or send the renderer file names or gain overrides.
function chooseLayers(p, mix, canDecode) {
  const box = p.get('.exportLayers')
  const selected = new Set()
  const heading = document.createElement('strong')
  box.append(heading)
  heading.textContent = '纯人声'
  if (!mix || !Object.keys(mix.gains).length || !canDecode) {
    const hint = document.createElement('span')
    hint.textContent =
      !mix || !Object.keys(mix.gains).length ? '未安装音效包' : '混音导出需要本机 FFmpeg'
    box.append(hint)
    return () => null
  }
  for (const [key, name] of Object.entries(layerNames)) {
    const gain = mix.gains[key]
    if (gain === undefined) continue
    const label = document.createElement('label')
    const input = document.createElement('input')
    input.name = key
    input.type = 'checkbox'
    input.disabled = gain <= 0
    input.onchange = () => {
      if (input.checked) selected.add(key)
      else selected.delete(key)
      heading.textContent = selected.size ? '人声与所选音轨' : '纯人声'
    }
    label.append(
      name + (gain > 0 ? ' · ' + Math.round(gain * 100) + '%' : '已静音，请先调整音量'),
      input,
    )
    box.append(label)
  }
  const hint = document.createElement('p')
  hint.textContent = '沿用播放器的音量和选曲，仅混入本次导出的副本。'
  box.append(hint)
  return () => (selected.size ? { revision: mix.revision, layers: [...selected] } : null)
}

async function prompt(action, options) {
  const first = !action
  const p = panel(
    first ? '听墨用户协议' : '确认' + action,
    (options ? '<div class="exportLayers"></div>' : '') +
      '<section class="audioNotice"><h3>有声书仅限非商业用途</h3><p>可自听、经授权免费分享。纯人声也不得售卖、收费代制或用于广告分成。</p><button type="button" class="readAgreement">查看用户协议</button></section>',
    first ? '同意并继续' : '同意并' + action,
  )
  p.el.classList.add(first ? 'welcomeAgreement' : 'audioConsent')
  if (first) {
    p.get('.cancelPanel').textContent = '不同意，退出'
    p.get('header .dismiss').hidden = true
    p.get('.readAgreement').focus()
  }
  const selected = options && chooseLayers(p, options.mix, options.mp3)
  p.get('.readAgreement').onclick = () => showAgreement().catch((error) => p.error(error.message))
  return new Promise((resolve) => {
    let accepted = false
    p.el.addEventListener('close', () => resolve(accepted), { once: true })
    p.submit(async () => {
      if (first) await agreement('accept')
      accepted = selected ? { mix: selected() } : true
    })
  })
}

export async function welcomeAgreement() {
  return (await agreement('state')).accepted || prompt()
}

export function confirmAudio(action) {
  return prompt(action)
}

export function confirmExport(options) {
  return prompt('导出', options)
}
