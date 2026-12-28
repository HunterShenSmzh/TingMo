import { cover } from './art.mjs'
import { landscape } from './landscapes.mjs'
import { palette, styleOf, themes } from './palette.mjs'

const root = document.querySelector('#tm-afterglow')
const q = (s) => root.querySelector(s)
const cache = new Map()
const reduced = () =>
  root.classList.contains('reduced') || matchMedia('(prefers-reduced-motion: reduce)').matches
const surface = (w, h) => {
  const a = document.createElement('canvas')
  a.width = w
  a.height = h
  return a
}
function fill(canvas, image, bleed = 0) {
  const w = canvas.width,
    h = canvas.height
  const ratio = Math.max((w + bleed * 2) / image.width, (h + bleed * 2) / image.height)
  const iw = image.width * ratio,
    ih = image.height * ratio
  canvas.getContext('2d').drawImage(image, (w - iw) / 2, (h - ih) / 2, iw, ih)
}
export async function decodeArt(data) {
  if (!data) return null
  const image = new Image()
  image.src = 'data:image/jpeg;base64,' + data
  await image.decode()
  const thumbnail = surface(40, 40)
  const c = thumbnail.getContext('2d')
  c.drawImage(image, 0, 0, 40, 40)
  return { image, ...palette(c.getImageData(0, 0, 40, 40).data) }
}
export function clearArt(book) {
  for (const slot of ['cover', 'banner', 'original']) cache.delete(book.id + '-' + slot)
  currentKey = null
}
export async function loadArt(book, slot) {
  if (!book[slot] || !book.id) return null
  const key = book.id + '-' + slot
  if (cache.has(key)) {
    const result = cache.get(key)
    cache.delete(key)
    cache.set(key, result)
    return result
  }
  const result = window.tingmo
    .call('image', { book: book.id, slot })
    .then((r) => decodeArt(r.image))
    .catch(() => {
      cache.delete(key)
      return null
    })
  cache.set(key, result)
  if (cache.size > 12) cache.delete(cache.keys().next().value)
  return result
}
export function jacket(book) {
  return loadArt(book, book.cover ? 'cover' : 'original')
}
export function drawJacket(canvas, book, art) {
  if (art) {
    fill(canvas, art.image)
    return
  }
  const letters = Array.from(book.title)
  const title = letters.length <= 9 ? book.title : letters.slice(0, 8).join('') + '…'
  const target = canvas.width === 432 ? canvas : surface(432, 600)
  const style = styleOf(book)
  cover(target, style, style === 0 ? landscape(0) : null, title)
  if (canvas !== target) fill(canvas, target)
}
// A soft extension of the real jacket. Keep the sharp jacket separate from the
// backdrop so it can keep its aspect ratio at any window size.
function extend(canvas, art) {
  const c = canvas.getContext('2d')
  const sat = art.muted ? 15 : 67
  const { width: w, height: h } = canvas
  c.save()
  c.filter = 'blur(' + Math.round(w * 0.032) + 'px) saturate(1.45)'
  fill(canvas, art.image, w * 0.085)
  c.restore()
  const wash = c.createLinearGradient(0, 0, w, h * 0.6)
  wash.addColorStop(0, 'hsl(' + art.hue + ' ' + sat + '% 14% / .97)')
  wash.addColorStop(0.56, 'hsl(' + art.hue + ' ' + sat + '% 33% / .63)')
  wash.addColorStop(1, 'hsl(' + art.secondary + ' ' + sat + '% 44% / .49)')
  c.fillStyle = wash
  c.fillRect(0, 0, w, h)
  const light = c.createRadialGradient(w * 0.745, h * 0.58, 0, w * 0.745, h * 0.58, w * 0.37)
  light.addColorStop(0, 'hsl(' + art.secondary + ' ' + sat + '% 80% / .79)')
  light.addColorStop(1, 'hsl(' + art.hue + ' ' + sat + '% 55% / 0)')
  c.fillStyle = light
  c.fillRect(0, 0, w, h)
}
export function drawBackdrop(canvas, book, front, banner, mode = 'auto') {
  const fixed = mode !== 'auto' && themes[Number(mode)]
  const style = fixed ? Number(mode) : styleOf(book)
  if (!fixed && banner) {
    fill(canvas, banner.image)
    return { ...banner, kind: 'banner' }
  }
  if (!fixed && front) {
    extend(canvas, front)
    return { ...front, kind: 'cover' }
  }
  canvas.getContext('2d').drawImage(landscape(style), 0, 0, canvas.width, canvas.height)
  return { hue: themes[style].hue, kind: 'scene-' + style }
}

const base = q('.artwork canvas')
const overlay = base.cloneNode(false)
base.after(overlay)
let serial = 0,
  currentKey,
  fade,
  miniSerial = 0
export async function miniature(book) {
  const id = ++miniSerial
  const front = await jacket(book)
  if (id === miniSerial) drawJacket(q('.now canvas'), book, front)
}
export async function artwork(book, mode) {
  const id = ++serial
  const key = mode === 'auto' ? 'book-' + (book.id ?? 'sample-' + book.index) : 'fixed-' + mode
  if (currentKey === key) return
  const banner = mode === 'auto' ? await loadArt(book, 'banner') : null
  const front = mode === 'auto' && !banner ? await jacket(book) : null
  if (id !== serial) return
  const animate = currentKey !== undefined && !reduced()
  // Snapshot a partial transition before the next one. The backing canvas stays opaque.
  const ctx = base.getContext('2d')
  if (fade) {
    ctx.globalAlpha = Number(getComputedStyle(overlay).opacity)
    ctx.drawImage(overlay, 0, 0)
    ctx.globalAlpha = 1
    fade.cancel()
    fade = null
  }
  const visual = drawBackdrop(animate ? overlay : base, book, front, banner, mode)
  currentKey = key
  root.dataset.backdrop = visual.kind
  root.style.setProperty('--art-hue', visual.hue)
  root.style.setProperty('--art-chroma', visual.muted ? '18%' : '66%')
  // Yellows and greens need a deeper button colour to keep white labels legible.
  const bright = visual.hue >= 40 && visual.hue <= 190
  root.style.setProperty(
    '--art-depth',
    bright ? '26%' : visual.hue >= 200 && visual.hue < 215 ? '35%' : '41%',
  )
  const featured = q('.featureCover')
  featured.replaceChildren()
  if (visual.kind === 'cover') {
    const img = front.image.cloneNode()
    img.alt = ''
    featured.append(img)
  }
  if (animate) {
    const transition = overlay.animate([{ opacity: 0 }, { opacity: 1 }], {
      duration: 500,
      easing: 'ease-in-out',
      fill: 'forwards',
    })
    fade = transition
    transition.onfinish = () => {
      if (transition !== fade) return
      ctx.drawImage(overlay, 0, 0)
      transition.cancel()
      fade = null
    }
  }
}
