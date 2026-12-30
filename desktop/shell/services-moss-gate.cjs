'use strict'

const { setTimeout: sleep } = require('node:timers/promises')
const { AsyncResource } = require('node:async_hooks')
const delays = [4000, 10000, 25000]
const canRetry = (e) => e.httpStatus === 429 || e.beforeSend === true

function retryAfter(value, now = Date.now()) {
  if (!value) return 0
  const seconds = Number(value)
  if (Number.isFinite(seconds)) return Math.max(0, Math.ceil(seconds * 1000))
  const date = Date.parse(value)
  return Number.isNaN(date) ? 0 : Math.max(0, date - now)
}

// Shared by all production requests. A retry keeps the original reservation.
// Already submitted work may finish, but a failed batch stops pending sends.
class MossGate {
  constructor({ clock = () => performance.now(), wait = sleep } = {}) {
    this.clock = clock
    this.wait = wait
    this.queue = []
    this.limits = new Map()
    this.active = 0
    this.next = 0
  }
  run(batchId, limit, send, prepare) {
    return new Promise((resolve, reject) => {
      // A different caller can drain the gate. Run charging and dispatch in
      // the original request context, including after a rate-limit delay.
      this.queue.push({
        batchId,
        limit,
        send: AsyncResource.bind(send),
        prepare: prepare && AsyncResource.bind(prepare),
        resolve,
        reject,
        retries: 0,
      })
      this.pump()
    })
  }
  async pump() {
    if (this.pumping) return
    this.pumping = true
    try {
      while (this.queue.length) {
        const task = this.queue[0]
        if (this.active >= Math.min(task.limit, this.limits.get(task.batchId) ?? 4)) return
        const delay = this.next - this.clock()
        if (delay > 0) {
          await this.wait(Math.ceil(delay))
          continue
        }
        this.queue.shift()
        this.active++
        // Space the actual starts, not the start of the account and budget
        // checks. The HTTP response is allowed to overlap a subsequent start.
        await new Promise((started) => {
          this.perform(task, started).finally(() => {
            this.active--
            started()
            this.pump()
          })
        })
      }
    } catch {
      for (const item of this.queue.splice(0))
        item.reject(new Error('无法等待 MOSS 请求，请暂停后重试。'))
    } finally {
      this.pumping = false
    }
  }
  async perform(task, started) {
    try {
      if (task.prepare) {
        do {
          const delay = this.next - this.clock()
          if (delay > 0) await this.wait(Math.ceil(delay))
          await task.prepare()
          // A concurrent request may have received 429 during preparation.
        } while (this.next > this.clock())
      }
      this.next = this.clock() + 1600
      started()
      task.resolve(await task.send())
    } catch (e) {
      const retryAfterMs = e.retryAfterMs || 0
      if (canRetry(e) && task.retries < delays.length && retryAfterMs <= 120000) {
        const current = Math.min(task.limit, this.limits.get(task.batchId) ?? 4)
        if (this.limits.size >= 128) this.limits.delete(this.limits.keys().next().value)
        this.limits.set(task.batchId, current <= 2 || task.retries ? 1 : 2)
        const delay = Math.max(delays[task.retries++], retryAfterMs)
        this.next = Math.max(this.next, this.clock() + delay)
        this.queue.unshift(task)
        return
      }
      // Never replay a timeout, a partial stream, or an ambiguous submission.
      const stopped = new Error('同批 MOSS 请求失败，未发送其余排队请求。')
      this.queue = this.queue.filter((item) => {
        if (item.batchId !== task.batchId) return true
        item.reject(stopped)
        return false
      })
      task.reject(e)
    }
  }
}
module.exports = { MossGate, retryAfter, canRetry }
