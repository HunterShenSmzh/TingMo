import { panel } from './dialog.mjs'
import { size } from './stats.mjs'

export function locationSettings({ guard, prepare }) {
  const text = document.querySelector('.dataPath')
  const change = document.querySelector('.changeLocation')
  const call = (action, token) => window.tingmo.call('dataLocation', { action, token })
  call('current')
    .then(({ directory }) => {
      text.textContent = text.title = directory
    })
    .catch(() => {
      text.textContent = '暂时无法读取数据位置'
    })
  let current
  window.tingmo.onLocationProgress(({ done, bytes }) => {
    if (!current?.el.open) return
    current.get('progress').value = bytes ? done / bytes : 0
    current.get('.locationStatus').textContent =
      done === bytes ? '正在完成校验…' : '正在复制并校验 · ' + size(done) + ' / ' + size(bytes)
  })
  change.onclick = guard(async () => {
    if (change.disabled) return
    let review
    change.disabled = true
    try {
      review = await call('choose')
    } finally {
      change.disabled = false
    }
    if (!review) return
    const p = panel(
      '迁移听墨数据',
      '<section class="locationReview"><strong>新的数据位置</strong><div class="locationTarget" dir="auto"></div>' +
        '<p class="locationStatus" role="status"></p><progress max="1" value="0" hidden></progress>' +
        '<p>书库、录音、阅读素材和服务配置会复制到新位置。请选用私人目录。外部密钥文件不移动。</p>' +
        '<p class="muted">校验成功后自动重启并使用新位置。原数据保留一份，不再同步。启动配置仍放在原位置，请勿删除整个原目录。</p></section>',
      '迁移并重启',
    )
    current = p
    p.get('.locationTarget').textContent = review.target
    p.get('.locationStatus').textContent =
      '预计复制 ' + size(review.bytes) + ' · 目标磁盘可用 ' + size(review.free)
    p.submit(async () => {
      await prepare()
      p.get('.locationStatus').textContent = '正在保存书库…'
      p.get('progress').hidden = false
      try {
        await call('transfer', review.token)
      } catch (e) {
        p.get('progress').hidden = true
        p.get('.locationStatus').textContent = '迁移未完成，仍使用原位置。'
        p.get('.submit').hidden = true
        p.get('.cancelPanel').textContent = '关闭'
        throw e
      }
    })
  })
}
