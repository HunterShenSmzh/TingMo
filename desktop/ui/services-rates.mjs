// The defaults and calendar are the mobile app's local PriceBook/DeepSeekHours.
// They are presets, never a replacement for an existing local price.
const holidays = new Map([
  [
    2026,
    [
      [101, 103],
      [215, 223],
      [404, 406],
      [501, 505],
      [619, 621],
      [925, 927],
      [1001, 1007],
    ],
  ],
  [
    2027,
    [
      [101, 103],
      [205, 213],
      [403, 405],
      [501, 505],
      [609, 609],
      [915, 915],
      [1001, 1007],
    ],
  ],
])
export const bandNames = { peak: '高峰', off: '低谷', weekday: '工作日估价', flat: '统一费率' }

export function deepSeekPreset(model) {
  if (['deepseek-flash', 'deepseek-v4-flash', 'deepseek-v4-flash-vision-exp'].includes(model))
    return {
      price: 2,
      cachedPrice: 0.04,
      outputPrice: 8,
      offPeak: { price: 1, cachedPrice: 0.02, outputPrice: 4 },
    }
  if (model === 'deepseek-v4-pro')
    return {
      price: 9,
      cachedPrice: 0.3,
      outputPrice: 27,
      offPeak: { price: 4.5, cachedPrice: 0.15, outputPrice: 13.5 },
    }
  return null
}
export function dualRate(p) {
  return p?.protocol === 'deepseek' && !!p.offPeak && !!deepSeekPreset(p.model)
}

export function billingBand(profile, now = Date.now()) {
  if (!dualRate(profile)) return 'flat'
  // Beijing standard time for the current tariff, independent of system time zone.
  const local = new Date(now + 8 * 3600000)
  const hour = local.getUTCHours(),
    day = local.getUTCDay()
  if (!day || day === 6 || !((hour >= 9 && hour < 12) || (hour >= 14 && hour < 18))) return 'off'
  const ranges = holidays.get(local.getUTCFullYear())
  if (!ranges) return 'weekday'
  const code = (local.getUTCMonth() + 1) * 100 + local.getUTCDate()
  return ranges.some(([start, end]) => code >= start && code <= end) ? 'off' : 'peak'
}
export function reserveTokens(profile, input, output) {
  const cap = (p) =>
    input * Math.max(p.price, p.cachedPrice ?? 0, p.writePrice ?? 0) + output * p.outputPrice
  return Math.ceil(Math.max(cap(profile), dualRate(profile) ? cap(profile.offPeak) : 0))
}
export function tokenCost(profile, band, { input, cached, written, output }) {
  const p = band === 'off' && dualRate(profile) ? profile.offPeak : profile
  return Math.ceil(
    (input - cached - written) * p.price +
      cached * (p.cachedPrice ?? p.price) +
      written * (p.writePrice ?? p.price) +
      output * p.outputPrice,
  )
}
