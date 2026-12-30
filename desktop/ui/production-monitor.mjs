import { panel } from './dialog.mjs'

const names = {
  start: '开始制作',
  chapter: '开始本章',
  saved: '本章已完成',
  failure: '请求或写入未完成',
  limit: '达到费用上限',
  format: '返回内容需要核对',
  pause: '暂停制作',
  finished: '制作结束',
  offline: '等待网络恢复',
  online: '网络已恢复',
  timeout: '等待网络超时',
  'lock-screen': '锁定屏幕',
  'unlock-screen': '解锁屏幕',
  suspend: '系统休眠',
  resume: '系统唤醒',
  unavailable: '未能阻止自动休眠',
}
const causes = {
  auth: '请核对服务凭据和访问权限',
  limit: '请核对用量或费用上限',
  busy: '请求频率受限，请稍后再试',
  network: '连接异常，先核对是否已计费',
  timeout: '响应超时，请核对服务记录',
  provider: '服务端未完成处理',
  format: '请复核台本或音频格式',
  voice: '请核对音色或参考音',
  storage: '请检查存储空间和文件权限',
  changed: '设置或原文有变，请重新复核',
  other: '请复核本章任务',
}
export function failureInfo(error) {
  const status = error?.httpStatus
  const message = error?.message || ''
  const reason = [401, 403].includes(status)
    ? 'auth'
    : status === 429
      ? 'busy'
      : status === 408 || status === 504
        ? 'timeout'
        : status >= 500
          ? 'provider'
          : /凭据|鉴权|密钥|权限不足/.test(message)
            ? 'auth'
            : /费用|限额|预算/.test(message)
              ? 'limit'
              : /超时/.test(message)
                ? 'timeout'
                : /连接|网络|代理/.test(message)
                  ? 'network'
                  : /音色|样音|参考音/.test(message)
                    ? 'voice'
                    : /格式|解析|译稿|语种|JSON/.test(message)
                      ? 'format'
                      : /存储|写入|空间|文件/.test(message)
                        ? 'storage'
                        : /改变|变化|已更新/.test(message)
                          ? 'changed'
                          : 'other'
  return {
    reason,
    ...(Number.isInteger(status) && status >= 400 && status <= 599 ? { status } : {}),
  }
}
export function waitForNetwork(target, signal, timeout = 1800000) {
  return new Promise((resolve, reject) => {
    function done(outcome) {
      target.removeEventListener('online', connected)
      signal.removeEventListener('abort', aborted)
      clearTimeout(timer)
      if (outcome === 'timeout') reject(Error('等待网络已超时，请联网后手动继续。'))
      else resolve(outcome)
    }
    const connected = () => done(true)
    const aborted = () => done(false)
    const timer = setTimeout(() => done('timeout'), timeout)
    target.addEventListener('online', connected, { once: true })
    signal.addEventListener('abort', aborted, { once: true })
    if (signal.aborted) aborted()
    else if (target.navigator.onLine !== false) connected()
  })
}
export function productionWatch({ call, prefs, notify }) {
  let controller = new AbortController(),
    warned = false
  const record = (event, chapter = 0, error) =>
    call('productionMonitor', {
      event,
      chapter,
      awake: !!prefs.keepAwake,
      ...(error ? failureInfo(error) : {}),
    }).catch(() => {
      if (!warned) {
        notify('未能写入本机制作诊断。')
        warned = true
      }
    })
  function start() {
    controller.abort()
    controller = new AbortController()
    record('start')
  }
  async function online(chapter, display) {
    if (controller.signal.aborted) return false
    if (window.navigator.onLine !== false) return true
    display('等待网络恢复 · 最长 30 分钟')
    record('offline', chapter)
    try {
      const ok = await waitForNetwork(window, controller.signal)
      if (ok) record('online', chapter)
      return ok
    } catch (e) {
      record('timeout', chapter)
      throw e
    } finally {
      display('')
    }
  }
  async function open() {
    const state = await call('productionMonitor')
    const p = panel(
      '后台制作与诊断',
      '<h3 class="monitorState"></h3><p class="muted">离线时会在下一次发送前等待最多 30 分钟。已发送但没有收到回复的付费请求需手动核对。制作时可在系统托盘暂停。最近 100 条记录仅保留时间、章号、事件、错误类别与 HTTP 状态。</p><div class="monitorEvents"></div>',
      '',
    )
    p.get('.monitorState').textContent =
      (state.active ? '制作中' : '队列空闲') +
      ' · ' +
      (state.awake ? '制作期间保持唤醒' : '使用系统休眠设置') +
      ' · ' +
      (navigator.onLine ? '网络已连接' : '当前离线')
    const container = p.get('.monitorEvents')
    for (const { event, chapter, at, reason, status } of state.rows) {
      const row = document.createElement('div')
      const time = document.createElement('small')
      time.textContent = new Date(at).toLocaleString()
      row.append(
        time,
        (chapter ? '第 ' + chapter + ' 章 · ' : '') +
          names[event] +
          (status ? ' · HTTP ' + status : '') +
          (reason ? ' · ' + causes[reason] : ''),
      )
      container.append(row)
    }
    if (!container.childElementCount) container.textContent = '暂无制作事件。'
  }
  return { start, record, online, open, cancel: () => controller.abort() }
}
