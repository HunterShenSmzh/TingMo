'use strict'

// Older mobile books may predate the daily journal. This carry is immutable:
// never assign it a calendar day or turn it into individual reading sessions.
function validUndatedRead(value) {
  if (value === undefined) return true
  if (!value || Array.isArray(value) || typeof value !== 'object') return false
  let total = 0
  const rows = Object.entries(value)
  if (rows.length > 100000) return false
  for (const [book, ms] of rows) {
    if (
      !/^[1-9]\d*$/.test(book) ||
      !Number.isSafeInteger(Number(book)) ||
      !Number.isSafeInteger(ms) ||
      ms <= 0 ||
      ms > 2147483647000
    )
      return false
    total += ms
    if (!Number.isSafeInteger(total)) return false
  }
  return true
}

module.exports = { validUndatedRead }
