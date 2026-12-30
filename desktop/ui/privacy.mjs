export function privacyPanel({ guard, notify, call }) {
  const root = document.querySelector('.privacyPanel')
  const enabled = root.querySelector('.privacyEnabled'),
    delay = root.querySelector('.privacyDelay')
  const apply = root.querySelector('.privacySave'),
    lock = root.querySelector('.lockNow')
  const sync = (status) => {
    enabled.checked = status.enabled
    delay.value = String(status.delay)
    delay.disabled = !status.enabled
    lock.hidden = !status.enabled
    apply.disabled = false
  }
  enabled.onchange = () => {
    delay.disabled = !enabled.checked
  }
  const command = (action, body = {}) => call('privacy', { action, ...body })
  apply.onclick = guard(async () => {
    apply.disabled = true
    try {
      const status = await command('save', { enabled: enabled.checked, delay: Number(delay.value) })
      sync(status)
      notify(status.enabled ? '已开启应用锁' : '已关闭应用锁')
    } catch (e) {
      sync(await command('state'))
      throw e
    } finally {
      apply.disabled = false
    }
  })
  lock.onclick = guard(() => command('lock'))
  return {
    load: async () => sync(await command('state')),
    page: async (settings) => {
      await command('page', { settings })
    },
  }
}
