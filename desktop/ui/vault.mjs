import { panel } from './dialog.mjs'

const service = (op, params = {}) => window.tingmo.call('services', { op, ...params })
export async function openVault(restore, notify, refreshServices) {
  const state = await service('state')
  if (!state.secure) throw Error('当前设备无法使用系统凭据保护。')
  const choices = [
    { ...state.speech, id: 'speech', name: '当前语音服务' },
    { ...state.chat, id: 'chat', name: '当前文字模型' },
    ...state.profiles,
    ...(state.providers || []).map(({ kind, value }) => ({
      ...value,
      id: 'provider/' + kind + '/' + value.protocol,
      name: (kind === 'speech' ? '已保存的语音 · ' : '已保存的文字 · ') + value.protocol,
    })),
  ].filter((item) => item.hasKey && !item.linked)
  if (!restore && !choices.length) throw Error('没有可导出的手填密钥配置。本机关联的文件不会复制。')
  const p = panel(
    restore ? '导入加密服务配置' : '导出加密服务配置',
    `
    <section class="vaultOptions">
      <p class="muted">${restore ? '只打开本人信任的听墨服务文件。导入时会新增常用配置，保留当前服务。' : '仅导出所选服务的配置与手填密钥。不含本机关联文件、样音和使用记录。密码遗失后无法找回，请单独保管。'}</p>
      <div class="vaultRows"></div>
      <label>${restore ? '文件密码' : '设置文件密码'}<input type="password" class="vaultPassword" autocomplete="new-password" minlength="12" maxlength="256" placeholder="至少 12 位" required /></label>
      ${restore ? '' : '<label>确认密码<input class="vaultConfirm" type="password" autocomplete="new-password" maxlength="256" required /></label>'}
    </section>`,
    restore ? '选择文件' : '确认范围',
  )
  const { get } = p
  if (!restore)
    for (const item of choices) {
      const row = document.createElement('label')
      const box = document.createElement('input')
      box.type = 'checkbox'
      box.value = item.id
      row.append(box, item.name + ' · ' + (item.host || new URL(item.url).host))
      get('.vaultRows').append(row)
    }
  const wipe = () => {
    for (const field of p.el.querySelectorAll('input[type=password]')) field.value = ''
  }
  p.el.addEventListener('close', wipe, { once: true })
  p.submit(async () => {
    const ids = Array.from(p.el.querySelectorAll('.vaultRows input:checked'), (x) => x.value)
    if (!restore && (!ids.length || ids.length > 100))
      throw Error('请勾选 1 至 100 份要导出的服务配置。')
    const passphrase = get('.vaultPassword').value
    if (passphrase.trim().length < 12) throw Error('密码至少需要 12 位。')
    if (!restore && get('.vaultConfirm').value !== passphrase) throw Error('两次填写的密码不同。')
    wipe()
    const result = await service(restore ? 'vaultImport' : 'vaultExport', {
      passphrase,
      revision: state.revision,
      ids,
      confirmed: true,
    })
    if (!result) return
    if (restore) await refreshServices()
    notify(
      restore
        ? '已新增 ' + result.count + ' 份常用配置，请在「模型与服务」复核后使用。'
        : '已导出 ' + result.count + ' 份加密服务配置。',
    )
  })
}
