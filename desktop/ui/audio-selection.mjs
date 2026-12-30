import { stamp } from './pcm.mjs'

// Work in integer milliseconds so a label and its grid line use the same instant.
export function ruler(seconds, width) {
  if (!(seconds > 0 && width > 0)) return []
  const length = seconds * 1000
  const min = length / Math.max(1, Math.floor(width / 80))
  const step =
    [
      1, 2, 5, 10, 20, 50, 100, 200, 250, 500, 1000, 2000, 5000, 10000, 15000, 30000, 60000, 120000,
      300000, 600000, 900000, 1800000, 3600000,
    ].find((value) => value >= min && (length < 5000 || value >= 1000)) ?? Math.ceil(min)
  return Array.from({ length: Math.floor(length / step) + 1 }, (_, i) => ({
    label: stamp((i * step) / 1000, step < 1000),
    fraction: (i * step) / length,
  }))
}

export function moveEdge(start, end, edge, position, total) {
  return edge === 'start'
    ? [Math.max(0, Math.min(end, position)), end]
    : [start, Math.max(start, Math.min(total, position))]
}

export function edgeKey(value, key, shift, total) {
  const delta = shift ? 10 : 1
  if (key === 'Home') return 0
  if (key === 'End') return total
  if (key === 'ArrowLeft' || key === 'ArrowDown') return (Math.round(value * 1000) - delta) / 1000
  if (key === 'ArrowRight' || key === 'ArrowUp') return (Math.round(value * 1000) + delta) / 1000
  return null
}
