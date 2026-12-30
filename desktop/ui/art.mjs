const colors = [
  ['#18194c', '#5854a7', '#ea7e96', '#ffc18a', '#563f8e', '#11173e', '#fc823b'],
  ['#622246', '#c24548', '#ff8249', '#ffda8c', '#ae364a', '#4c2442', '#ffd553'],
  ['#072735', '#14605e', '#74a79a', '#f9dd9c', '#28534e', '#062830', '#ffdfad'],
  ['#110e37', '#37307d', '#9a6ac8', '#f69fbc', '#4a2f79', '#18153b', '#88d9ff'],
  ['#4c204e', '#ad4e73', '#fd999a', '#ffe2ba', '#8f365f', '#3b183e', '#ff7853'],
  ['#103983', '#1983b5', '#6cd3e3', '#fbecc1', '#107db0', '#0c336f', '#fc894a'],
]
let seed = 47
function rnd() {
  seed = (Math.imul(1664525, seed) + 1013904223) >>> 0
  return seed / 4294967296
}
const tau = Math.PI * 2
function painter(c) {
  const box = (x, y, w, h, f) => {
    c.fillStyle = f
    c.fillRect(x, y, w, h)
  }
  const dot = (x, y, r, f) => {
    c.fillStyle = f
    c.beginPath()
    c.arc(x, y, r, 0, tau)
    c.fill()
  }
  const poly = (points, f) => {
    c.fillStyle = f
    c.beginPath()
    for (const [x, y] of points) c.lineTo(x, y)
    c.closePath()
    c.fill()
  }
  const line = (x, y, a, b, color, w = 1) => {
    c.strokeStyle = color
    c.lineWidth = w
    c.beginPath()
    c.moveTo(x, y)
    c.lineTo(a, b)
    c.stroke()
  }
  function grad(g, arr) {
    arr.forEach((s, i) => g.addColorStop(i / (arr.length - 1), s))
    return g
  }
  const fade = (x, y, u, v, ...stops) => grad(c.createLinearGradient(x, y, u, v), stops)
  const glow = (x, y, r, ...stops) => grad(c.createRadialGradient(x, y, 0, x, y, r), stops)
  const gull = (x, y, s, color) => {
    c.fillStyle = color
    c.beginPath()
    c.moveTo(x - s, y - s * 0.48)
    c.quadraticCurveTo(x - 2, y - s * 0.49, x, y)
    c.quadraticCurveTo(x + s * 0.38, y - s * 0.33, x + s, y - s * 0.19)
    c.quadraticCurveTo(x + s * 0.28, y - s * 0.24, x, y + s * 0.25)
    c.closePath()
    c.fill()
  }
  const pine = (x, y, h, col) => {
    line(x, y, x, y - h, col, h * 0.024)
    for (let t = 0.14; t <= 0.88; t += 0.047) {
      const m = h * t * 0.24 * (0.65 + 0.34 * rnd()),
        v = y - h * (1 - t)
      poly(
        [
          [x, v - h * 0.18],
          [x - m, v],
          [x, v - h * 0.035],
          [x + m * (0.45 + 0.7 * rnd()), v - h * 0.02],
        ],
        col,
      )
    }
  }
  const grain = (amount) => {
    const b = c.getImageData(0, 0, c.canvas.width, c.canvas.height),
      d = b.data
    for (let i = 0; i < d.length; i += 4) {
      const n = (rnd() - 0.5) * amount
      d[i] += n
      d[i + 1] += n
      d[i + 2] += n
    }
    c.putImageData(b, 0, 0)
  }
  return { box, dot, poly, line, fade, glow, gull, pine, grain }
}
function drawSea(canvas, idx) {
  seed = 1165 + idx * 43
  const c = canvas.getContext('2d'),
    { box, dot, poly, line, fade, glow, gull, pine, grain } = painter(c)
  c.setTransform(canvas.width / 1200, 0, 0, canvas.height / 450, 0, 0)
  const [night, sky, blush, light, hill, deep, spot] = colors[idx]
  const sun = 799,
    h = 251,
    sea = 312
  box(0, 0, 1200, 450, fade(0, 0, -25, 316, night, sky, blush, light))
  box(0, 0, 1200, 450, glow(sun, h, 465, light, blush + '66', sky + '00'))
  box(0, 0, 1200, 450, fade(0, 125, 795, 240, night, sky + 'bb', sky + '00'))
  for (let j = 0; j < 420; j++) {
    const x = rnd() * 1200,
      y = rnd() ** 1.4 * 191
    c.globalAlpha = (0.06 + rnd() * 0.78) * (1 - y / 200)
    dot(x, y, rnd() ** 4 * 1.3 + 0.18, '#fffbff')
  }
  c.globalAlpha = 1
  for (const [x, y, l] of [
    [545, 78, 75],
    [1091, 81, 33],
    [326, 109, 17],
  ]) {
    line(x, y, x + l, y - l * 0.5, fade(x, y, x + l, y - l * 0.5, '#fff9', '#ffffff00'), 0.9)
    dot(x, y, 1.1, '#fff9')
  }
  for (let k = 0; k < 29; k++) {
    const x = rnd() * 1370 - 100,
      y = 97 + rnd() * 187,
      w = 60 + rnd() * 415
    for (let s = 0; s < 10; s++) {
      const a = x + rnd() * w * 0.75,
        b = y + (a - x) * 0.026 + (rnd() - 0.5) * 11,
        r = rnd() * w * 0.6 + 25
      c.globalAlpha = 0.017 + rnd() * 0.08
      c.fillStyle = fade(a - r, b, a + r, b, '#ffffff00', k % 3 ? light : blush, '#ffffff00')
      c.beginPath()
      c.ellipse(a, b, r, 0.45 + rnd() ** 3 * 3.1, 0.026, 0, tau)
      c.fill()
    }
  }
  c.globalAlpha = 1
  box(0, 30, 1200, 320, glow(sun, h, 193, '#ffe4a2cd', '#ff9b5525', '#ff743900'))
  dot(sun, h, 32, fade(0, h - 32, 0, h + 32, '#fffece', '#ffdab4'))
  for (let i = 0; i < 10; i++)
    box(sun - 60 + rnd() * 65, h + 10 + rnd() * 18, rnd() * 64 + 30, rnd() * 1.8, light + '85')
  function ridge(points, color, fuzz, closed = false) {
    const p = []
    let last = 0
    for (let n = 1; n < points.length; n++) {
      const [x0, y0] = points[n - 1],
        [x1, y1] = points[n]
      const steps = Math.ceil(Math.hypot(x1 - x0, y1 - y0) / 1.7)
      for (let j = 0; j < steps; j++) {
        last = 0.74 * last + (rnd() - 0.5) * fuzz
        p.push([x0 + ((x1 - x0) * j) / steps, y0 + ((y1 - y0) * j) / steps + last])
      }
    }
    poly(closed ? p : [...p, [points.at(-1)[0], 470], [points[0][0], 470]], color)
  }
  ridge(
    [
      [0, 155],
      [130, 173],
      [232, 219],
      [296, 193],
      [371, 224],
      [435, 207],
      [497, 247],
      [548, 221],
      [646, 268],
      [682, 255],
      [747, 281],
      [812, 285],
      [875, 262],
      [899, 268],
      [969, 225],
      [998, 237],
      [1099, 187],
      [1200, 230],
    ],
    fade(0, 181, 0, 312, hill + 'cc', blush + '93'),
    3,
  )
  ridge(
    [
      [0, 189],
      [98, 231],
      [186, 208],
      [280, 242],
      [359, 217],
      [503, 267],
      [560, 255],
      [593, 268],
      [639, 261],
      [749, 294],
      [795, 303],
      [867, 291],
      [948, 250],
      [991, 258],
      [1108, 219],
      [1200, 246],
    ],
    fade(0, 210, 0, 327, hill, blush + '9e'),
    2.5,
  )
  ridge(
    [
      [0, 235],
      [131, 226],
      [254, 254],
      [301, 241],
      [480, 281],
      [570, 273],
      [653, 300],
      [724, 310],
      [820, 318],
      [927, 285],
      [1078, 251],
      [1200, 205],
    ],
    fade(500, 180, 835, 278, deep, sky + '9c'),
    2.6,
  )
  box(0, sea, 1200, 450 - sea, fade(0, sea, 0, 450, sky, night, deep))
  box(0, sea, 1200, 138, glow(sun, sea, 366, light, blush + '93', sky + '00'))
  for (let j = 0; j < 2050; j++) {
    const d = rnd() ** 1.55,
      x = rnd() * 1200,
      y = sea + d * 141
    c.globalAlpha = 0.045 + 0.27 * rnd()
    box(x, y, rnd() * 38 * (0.35 + d), 0.45 + d * rnd() * 1.55, j % 3 ? night : light)
  }
  for (let j = 0; j < 395; j++) {
    const d = rnd(),
      x = sun + (rnd() + rnd() - 1) * (41 + d * 94),
      y = sea + d * 128
    c.globalAlpha = (1 - d * 0.79) * rnd() * 0.96
    box(x, y, (3 + rnd() * 24) * (d + 0.55), 0.4 + rnd() * 1.45, '#ffebb0')
  }
  c.globalAlpha = 1
  ridge(
    [
      [0, 239],
      [132, 239],
      [220, 276],
      [290, 281],
      [418, 324],
      [533, 340],
      [679, 370],
      [602, 375],
      [553, 391],
      [413, 411],
      [528, 422],
      [655, 449],
      [690, 465],
    ],
    fade(0, 275, 0, 455, night, deep),
    2.1,
  )
  const ledge = [
    [826, 350],
    [874, 337],
    [896, 323],
    [927, 312],
    [952, 293],
    [1016, 285],
    [1080, 306],
    [1201, 259],
    [1201, 398],
    [1010, 392],
    [982, 377],
    [949, 374],
    [925, 366],
    [877, 364],
  ]
  ridge(ledge, deep, 2.7, true)
  for (let j = 0; j < 154; j++) {
    const y = 350 + rnd() * 100
    box(817 + (y - 350) * 1.68 + rnd() * 69, y, rnd() * 45, rnd() * 1.65, night + '7d')
  }
  ridge(
    [
      [930, 340],
      [1014, 320],
      [1090, 269],
      [1171, 226],
      [1201, 233],
      [1201, 468],
      [1101, 457],
      [1057, 401],
      [1012, 379],
      [978, 368],
    ],
    night,
    3.2,
    true,
  )
  for (let n = 0; n < 41; n++) {
    const x = 1028 + rnd() * 195
    pine(x, 310 - (x - 1030) * 0.4 + rnd() * 11, (x - 1020) * 0.31 + rnd() * 32, deep)
  }
  const X = 983,
    Y = 285
  c.save()
  c.translate(X, Y)
  const beam = fade(-347, -80, 2, -80, '#ffdb9400', '#ffdea344', '#fff9ceca')
  poly(
    [
      [-1, -96],
      [-348, -118],
      [-348, -58],
      [-1, -89],
    ],
    beam,
  )
  poly(
    [
      [0, -96],
      [188, -105],
      [188, -71],
      [0, -91],
    ],
    fade(0, 0, 188, 0, '#ffeab16a', '#ffdb9400'),
  )
  box(-49, -19, 59, 23, fade(-44, -18, -13, 0, '#efa594', hill))
  poly(
    [
      [-52, -18],
      [-39, -31],
      [-4, -30],
      [5, -17],
    ],
    deep,
  )
  for (let i = 0; i < 4; i++) box(-44 + i * 8, -13, 3, 5, '#ffd491')
  poly(
    [
      [-13, 5],
      [-7, -78],
      [7, -78],
      [13, 4],
    ],
    fade(-11, 0, 10, 0, '#ffe5a6', '#ffbb96', hill, night),
  )
  for (const v of [-69, -32])
    poly(
      [
        [-8, v],
        [8, v],
        [10, v + 14],
        [-10, v + 14],
      ],
      fade(-8, 0, 8, 0, spot, '#c94c54', night),
    )
  box(-10, -84, 20, 7, deep)
  box(-13, -85, 26, 2, night)
  for (let i = -12; i < 13; i += 4) box(i, -90, 0.9, 6, deep)
  box(-12, -90, 24, 1, deep)
  box(-6, -99, 12, 14, night)
  box(-5, -98, 8, 11, '#fffab9')
  poly(
    [
      [-10, -99],
      [0, -108],
      [10, -99],
    ],
    deep,
  )
  line(0, -107, 0, -114, deep, 1.2)
  dot(0, -92, 24, glow(-2, -92, 24, '#fffec6', '#ffc45978', '#ff974300'))
  dot(-2, -92, 3, '#ffffde')
  for (const y of [-57, -22]) box(-4, y, 2, 5, night)
  c.restore()
  for (let i = 0; i < 23; i++) {
    const x = 894 + rnd() * 139
    dot(x, 329 - (x - 893) * 0.24 + rnd() * 6, rnd() * 1.2 + 0.45, '#ffc37a')
  }
  ridge(
    [
      [895, 463],
      [936, 438],
      [967, 412],
      [1020, 404],
      [1068, 368],
      [1106, 360],
      [1152, 335],
      [1202, 330],
    ],
    deep,
    5,
  )
  for (let i = 0; i < 17; i++) {
    const x = 40 + rnd() * 388
    pine(x, 270 + (x - 50) * 0.3, rnd() * 93 + 13, night)
  }
  for (const [x, y, s] of [
    [714, 215, 9],
    [686, 198, 6],
    [740, 198, 6],
    [755, 226, 4],
    [701, 239, 5],
    [694, 224, 3],
  ])
    gull(x, y, s, deep + 'ce')
  function sail(x, y, s) {
    c.save()
    c.translate(x, y)
    c.scale(s, s)
    line(0, -57, 0, 0, night, 1)
    poly(
      [
        [-2, -55],
        [-20, -5],
        [-2, -8],
      ],
      '#fff1ca',
    )
    poly(
      [
        [2, -45],
        [17, -4],
        [2, -6],
      ],
      '#f4ae9b',
    )
    poly(
      [
        [-25, -3],
        [22, -3],
        [13, 3],
        [-17, 3],
      ],
      deep,
    )
    for (let j = 0; j < 11; j++) box(-16 + rnd() * 21, 5 + j * 1.4, rnd() * 13, 1.2, deep + '76')
    c.restore()
  }
  sail(758, 373, 0.71)
  sail(863, 329, 0.24)
  grain(13)
}
function cover(canvas, i, scene, title) {
  const c = canvas.getContext('2d'),
    { box, poly, dot, gull, fade, glow, line, pine, grain } = painter(c)
  c.setTransform(2, 0, 0, 2, 0, 0)
  const [ink, sky, rose, sand, far, dark, accent] = colors[i]
  const label = (str, x, y, size, font, fill, align = 'center') => {
    c.fillStyle = fill
    c.textAlign = align
    c.font = font + ' ' + size + 'px "Songti SC","SimSun",serif'
    c.fillText(str, x, y, 185)
  }
  seed = 1915 + 23 * i
  box(0, 0, 216, 300, fade(20, 0, 100, 300, ink, sky, rose, sand))
  if (i === 0) {
    c.drawImage(scene, 985, 0, 778, 720, -60, 0, 325, 300)
    box(0, 0, 216, 133, fade(0, 0, 0, 130, '#090739bd', '#00000000'))
    label(title, 109, 68, 37, 'bold', '#ffedcc')
    label('T I N G   M O', 109, 86, 8, '400', '#ffebee')
  } else if (i === 1) {
    box(0, 0, 216, 300, fade(0, 0, 70, 300, '#ffd77b', '#ff8a37', '#e34326'))
    dot(139, 146, 61, '#fff2b1')
    for (let j = 0; j < 38; j++) box(rnd() * 150, 164 + rnd() * 38, 94, 1.3, '#ff9752')
    poly(
      [
        [0, 156],
        [94, 210],
        [216, 195],
        [216, 300],
        [0, 300],
      ],
      '#ec5125',
    )
    poly(
      [
        [0, 197],
        [83, 237],
        [216, 200],
        [216, 300],
        [0, 300],
      ],
      '#8b272c',
    )
    poly(
      [
        [0, 211],
        [114, 257],
        [216, 233],
        [216, 300],
        [0, 300],
      ],
      '#4f2434',
    )
    for (const [x, y, s] of [
      [27, 106, 1],
      [51, 131, 0.58],
      [178, 73, 0.78],
      [163, 93, 0.4],
    ])
      gull(x, y, 11 * s, ink)
    line(203, 160, 203, 300, '#43202c', 2)
    line(0, 167, 203, 175, dark, 1)
    label(title, 109, 52, 39, 'bold', '#802133')
    label('T I N G   M O', 107, 72, 9, 'bold', '#87243a')
  } else if (i === 2) {
    box(0, 0, 216, 300, fade(0, 0, 0, 300, '#022f32', '#13766d', '#b4c894', '#f8d7a6'))
    dot(96, 179, 41, '#ffda93')
    for (let z = 0; z < 4; z++) {
      const shade = ['#458479', '#185b52', '#0c433b', '#06282d'][z]
      for (let k = 0; k < 37; k++) {
        let x = rnd() * 230 - 7
        pine(x, 254 + 22 * z, 30 + rnd() * 50 + Math.abs(108 - x) * 0.72, shade)
      }
    }
    for (let j = 0; j < 120; j++) dot(rnd() * 216, 145 + rnd() * 157, rnd() * 0.9, '#ffdd968c')
    label(title, 108, 55, 30, 'bold', '#ffe4a2')
    label('T I N G   M O', 108, 76, 10, '400', '#fdf8d2')
  } else if (i === 3) {
    box(0, 0, 216, 300, fade(0, 0, 196, 258, '#130d34', '#4d248f', '#db78bd', '#291e6f'))
    for (let j = 0; j < 870; j++) dot(216 * rnd(), 300 * rnd(), rnd() ** 4 + 0.1, '#fff7')
    dot(117, 156, 71, glow(73, 114, 114, '#ffdbe7', '#dc7dbd', '#7e47c3', '#281450', '#140927'))
    for (let j = 0; j < 18; j++) {
      c.lineWidth = 0.4 + rnd()
      c.strokeStyle = j % 2 ? '#ffeafc95' : '#ffbdea7a'
      c.beginPath()
      c.ellipse(123, 153, 134 + j, 17 + j * 0.78, -0.51, 0.13, Math.PI * 1.03)
      c.stroke()
    }
    dot(51, 99, 9, glow(49, 96, 13, '#eeccfa', '#7c56ce', '#34164c'))
    label(title, 109, 50, 34, 'bold', '#f8eeff')
    label('T I N G   M O', 108, 68, 10, '400', '#ffe5e9')
  } else if (i === 4) {
    box(0, 0, 216, 300, fade(0, 0, 130, 280, '#ffead8', '#ffd2bf', '#f3959f'))
    dot(86, 137, 55, '#e4423a')
    for (let k = 0; k < 5; k++) {
      let x = 84,
        y = 149 + k * 21,
        w = 32 + 10 * k
      box(x - w * 0.61, y, w * 1.22, 30, '#772634')
      for (let j = 0; j < 5; j++) box(x - w * 0.51 + j * w * 0.23, y + 6, 3, 8, '#ffe4ad')
      poly(
        [
          [x - w, y + 6],
          [x - 8, y - 10],
          [x + 5, y - 10],
          [x + w, y + 6],
          [x + w * 0.44, y + 9],
          [x - w * 0.5, y + 8],
        ],
        '#301e34',
      )
    }
    line(84, 106, 84, 143, '#302137', 1.4)
    for (let j = 0; j < 520; j++) {
      let x = rnd() * 232,
        y = rnd() * 338
      if ((x < 64 && y < x * -1.55 + 106) || y > 236 + Math.cos(x / 25) * 17)
        dot(x, y, 1 + rnd() * 7, ['#ed6480', '#fff3cb', '#ff93a4', '#c53a56'][j % 4])
    }
    Array.from(title)
      .slice(0, 6)
      .forEach((v, j) =>
        label(v, 173, 49 + j * (title.length > 5 ? 31 : 35), 32, 'bold', '#391928'),
      )
  } else {
    box(0, 0, 216, 300, fade(0, 0, 0, 300, '#034690', '#0194be', '#83d6cd'))
    dot(159, 124, 35, '#ffb872')
    for (let k = 0; k < 9; k++) {
      const y = 148 + 19 * k
      c.fillStyle = [
        '#e9f8e9',
        '#78cec2',
        '#0193a7',
        '#075999',
        '#d5f5ea',
        '#1eb5bf',
        '#0278a1',
        '#024388',
        '#072758',
      ][k]
      c.beginPath()
      c.moveTo(-10, y)
      c.bezierCurveTo(116, y + 90, 136, y - 70, 248, y - 10)
      c.lineTo(244, 310)
      c.lineTo(-10, 310)
      c.fill()
    }
    gull(48, 100, 9, '#fff')
    gull(69, 91, 6, '#fff')
    label(title, 108, 52, 32, 'bold', '#ffffe5')
    label('T I N G   M O', 108, 71, 8, '400', '#d2f2ff')
  }
  grain(21)
}
const icons = {
  export: 'M12 3v12M7 10l5 5 5-5M4 15v5h16v-5',
  info: 'M12 21a9 9 0 1 1 0-18 9 9 0 0 1 0 18ZM12 11v5M12 7.5v.2',
  more: 'M6 11v2m6-2v2m6-2v2',
  folder: 'M3 6a2 2 0 0 1 2-2h5l2 3h7a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2ZM3 10h18',
  search: 'M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0Zm-2 5 6 6',
  flag: 'M5 21V4q4-2 7 0t7 0v10q-4 2-7 0t-7 0',
  down: 'M6 9l6 6 6-6',
  history: 'M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v5l4 2',
  picture:
    'M3 7a3 3 0 0 1 3-3h12a3 3 0 0 1 3 3v10a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3zM4 16l5-5 4 4 2-2 5 5M17 8.5a1.5 1.5 0 1 1-3 0 1.5 1.5 0 0 1 3 0',
  settings: 'M4 6h16M4 12h16M4 18h16M9 4v4m6 2v4m-6 2v4',
  audio: 'M3 4h18v16H3zM7 11v3m3-6v8m4-7v6m3-4v2',
  add: 'M12 4v16M4 12h16',
  pencil: 'M4 16 16.5 3.5a2 2 0 0 1 3 0l1 1a2 2 0 0 1 0 3L8 20l-5 1zM14 6l4 4',
  shelf: 'M3 4h4v16H3zM10 4v16M14 5l4-1 4 15-4 1z',
  book: 'M12 6Q8 3 2 5v14q6-2 10 1 4-3 10-1V5q-6-2-10 1v14',
  eq: 'M2 10v4m5-9v14m5-17v20m5-15v10m5-7v4',
  phones: 'M3 16v-4a9 9 0 0 1 18 0v4M3 14q0-2 2-2h2v8H5q-2 0-2-2zM21 14q0-2-2-2h-2v8h2q2 0 2-2z',
  open: 'M6 3h12v18l-6-4-6 4z',
  tiles: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  list: 'M3 5h.5M3 12h.5M3 19h.5M8 5h13m-13 7h13m-13 7h13',
  moon: 'M20.7 14A9.3 9.3 0 0 1 10 3.2a9 9 0 1 0 10.7 10.8z',
  sun: 'M16 12a4 4 0 1 1-8 0 4 4 0 0 1 8 0ZM12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5',
  play: 'M6 4Q6 2.8 7.5 3.8L20 11Q21.7 12 20 13L7.5 20.2Q6 21.2 6 20Z',
  pause: 'M6 5h4v14H6zM14 5h4v14h-4z',
  prev: 'M5 5v14M19 5 8 12l11 7Z',
  next: 'M19 5v14M5 5l11 7-11 7Z',
  check: 'm5 12 4 4L19 6',
  undo: 'M4 4v6h6M4 10a8 8 0 1 1 1 8',
}
function icon(n, w = 17) {
  return (
    '<svg width="' +
    w +
    '" height="' +
    w +
    '" viewBox="0 0 24 24" fill="' +
    (['play', 'pause', 'next', 'prev'].includes(n) ? 'currentColor' : 'none') +
    '" aria-hidden="true" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="' +
    icons[n] +
    '"/></svg>'
  )
}

export function landscapeTools(canvas, idx) {
  seed = 5189 + idx * 137
  const c = canvas.getContext('2d')
  c.setTransform(canvas.width / 1200, 0, 0, canvas.height / 450, 0, 0)
  return { c, rnd, ...painter(c) }
}
export { drawSea, cover, icon, colors }
