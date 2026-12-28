// Prefer broad areas of colour over text, paper margins and isolated saturated pixels.
export function palette(pixels) {
  const buckets = new Map()
  for (let i = 0; i < pixels.length; i += 4) {
    const red = pixels[i] / 255,
      green = pixels[i + 1] / 255,
      blue = pixels[i + 2] / 255
    const max = Math.max(red, green, blue),
      min = Math.min(red, green, blue)
    const chroma = max - min,
      light = (max + min) / 2
    if (pixels[i + 3] < 128 || chroma < 0.055 || light < 0.065 || light > 0.94) continue
    const angle =
      max === red
        ? (green - blue) / chroma
        : max === green
          ? (blue - red) / chroma + 2
          : (red - green) / chroma + 4
    const hue = (Math.round(angle * 3) + 18) % 18
    const weight = (0.18 + chroma) * (1 - Math.abs(light - 0.5))
    buckets.set(hue, (buckets.get(hue) || 0) + weight)
  }
  const ordered = [...buckets].sort((a, b) => b[1] - a[1])
  const hue = (ordered[0]?.[0] ?? 11) * 20
  const alt = ordered.find(([h]) => Math.abs(h * 20 - hue) >= 50 && Math.abs(h * 20 - hue) <= 310)
  return { hue, secondary: alt ? alt[0] * 20 : (hue + 34) % 360, muted: !ordered.length }
}

export function styleOf(book) {
  const index = themes.findIndex((t) => t.title === book.title)
  if (index >= 0) return index
  return (
    Array.from(book.title).reduce((v, ch) => (v * 31 + ch.codePointAt(0)) >>> 0, 0) % themes.length
  )
}
export const themes = [
  { title: '雾港来信', chapter: '最后一班渡船', hue: 252, scene: '灯塔海湾' },
  { title: '夏日偏航', chapter: '橘子汽水', hue: 14, scene: '落日之城' },
  { title: '深林回响', chapter: '山径尽头', hue: 171, scene: '林间营火' },
  { title: '环形星夜', chapter: '第九次日落', hue: 280, scene: '环形星夜' },
  { title: '漫游京都', chapter: '花见小路', hue: 342, scene: '樱花古都' },
  { title: '海的另一面', chapter: '白色的帆', hue: 202, scene: '晴海风帆' },
]
