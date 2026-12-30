'use strict'

const { setTimeout: sleep } = require('node:timers/promises')

// Cloud.kt accepts an explicit second count or HTTP date. Missing or malformed
// values are not a zero-second retry hint. Keep the MOSS gate's parser separate.
function refusal(headers, now = Date.now()) {
  const raw = headers.get('retry-after')?.trim()
  let delay = null
  if (raw && /^\d+$/.test(raw)) delay = Math.min(121, Number(raw)) * 1000
  else if (raw) {
    const date = Date.parse(raw)
    if (Number.isFinite(date) && new Date(date).toUTCString() === raw)
      delay = Math.max(0, date - now)
  }
  const code = headers.get('x-fish-error-code')
  return { delay, fish: code == null ? null : code === 'concurrency_exceeded' }
}

// Retry only a refused speech request, never an ambiguous delivery, voice
// creation, upload or registration. No transaction stays open during the wait.
async function limitedSpeech(protocol, attempt, release, wait = sleep) {
  for (let retries = 0; ; retries++) {
    try {
      return await attempt(retries)
    } catch (e) {
      if (e.httpStatus !== 429) throw e
      await release()
      const { delay, fish } = e.refusal
      const temporary = protocol === 'fish' && fish !== null ? fish : delay !== null
      if (!temporary || retries >= 2 || delay > 120000) {
        e.message = !temporary
          ? '语音服务拒绝请求，请核对额度和并发限制后继续。'
          : retries >= 2
            ? '语音服务仍在限流，已重试两次。请稍后继续。'
            : '语音服务要求等待超过两分钟，请稍后继续。'
        throw e
      }
      await wait(Math.max(delay ?? 0, retries ? 3000 : 1000))
    }
  }
}

module.exports = { refusal, limitedSpeech }
