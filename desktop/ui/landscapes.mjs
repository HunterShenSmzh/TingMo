import { drawSea, landscapeTools } from './art.mjs'

const scenes = new Map()
export function landscape(style) {
  if (scenes.has(style)) return scenes.get(style)
  const canvas = document.createElement('canvas')
  canvas.width = 1920
  canvas.height = 720
  if (!style) drawSea(canvas, 0)
  else {
    const tools = landscapeTools(canvas, style)
    ;[null, sunset, forest, orbit, kyoto, tide][style](tools)
    tools.grain(12)
  }
  scenes.set(style, canvas)
  return canvas
}

function ridge({ poly, rnd }, y, amplitude, color, phase) {
  const points = [[0, 460]]
  for (let x = 0; x <= 1210; x += 10) {
    points.push([
      x,
      y +
        amplitude *
          (Math.sin(x / 137 + phase) + 0.32 * Math.cos(x / 59 + phase * 2) + 0.12 * rnd()),
    ])
  }
  poly([...points, [1210, 460]], color)
}

function sunset(t) {
  const { box, dot, gull, fade, glow, line, poly, rnd } = t
  box(0, 0, 1200, 450, fade(0, 0, 0, 363, '#64294b', '#ec6042', '#ffa454', '#ffda8b'))
  box(0, 0, 1200, 450, glow(832, 239, 355, '#fffaa8', '#ffc46788', '#ee623800'))
  dot(832, 239, 109, '#fff5b6')
  for (let i = 0; i < 42; i++) {
    const x = rnd() * 1200,
      y = 98 + rnd() * 172
    poly(
      [
        [x, y],
        [x + 95 * rnd(), y - rnd() * 6],
        [x + 190 * rnd(), y],
      ],
      '#ffdf9c73',
    )
  }
  for (const [x, y, s] of [
    [688, 147, 15],
    [722, 160, 9],
    [680, 177, 7],
    [993, 124, 11],
    [1015, 106, 6],
  ])
    gull(x, y, s, '#702138')
  ridge(t, 289, 19, '#e3603f', 2.7)
  box(0, 300, 1200, 150, fade(0, 300, 0, 450, '#ffb65b', '#e3472f', '#aa2740'))
  for (let i = 0; i < 280; i++) {
    const y = rnd() * 124
    box(823 + (rnd() - 0.5) * (234 - y * 1.38), 300 + y, rnd() * 55, 0.8 + rnd(), '#fff4ae99')
  }
  ridge(t, 376, 46, '#a43438', 1)
  // A waterfront city, with windows beginning to light up.
  for (let i = 0; i < 133; i++) {
    const x = rnd() * 1200,
      y = 340 + rnd() * 65 - 100 * Math.min(1, Math.abs(x - 793) / 340)
    const w = 10 + rnd() * 27
    box(x, y, w, 450 - y, '#68233b')
    if (i % 4 === 0) line(x + w * 0.6, y, x + w * 0.6, y - 28, '#68233b', 1.5)
    for (let v = 5; v < 80; v += 8)
      for (let u = 4; u < w - 4; u += 7) if (rnd() > 0.71) box(x + u, y + v, 3, 4, '#ffb865')
  }
  for (const [x, y] of [
    [565, 235],
    [1030, 170],
    [1130, 120],
  ]) {
    line(x, y, x, 450, '#361932', 4)
    line(x - 14, y + 7, x + 14, y + 7, '#361932', 3)
  }
  for (let n = 0; n < 2; n++) {
    t.c.beginPath()
    t.c.moveTo(565, 243 + n * 10)
    t.c.quadraticCurveTo(800, 349 + n * 10, 1030, 178 + n * 10)
    t.c.lineTo(1230, 80 + n * 10)
    t.c.strokeStyle = '#401835'
    t.c.lineWidth = 1.1
    t.c.stroke()
  }
  ridge(t, 433, 21, '#341832', 3)
}

function forest(t) {
  const { box, dot, fade, glow, rnd, pine, line, poly } = t
  box(0, 0, 1200, 450, fade(0, 0, 0, 375, '#032b3f', '#178479', '#a6c697', '#ffe4a0'))
  box(0, 0, 1200, 450, glow(845, 247, 300, '#ffe89a', '#ffecb048', '#ffeaac00'))
  dot(845, 241, 73, '#fff4b2')
  for (let i = 0; i < 4; i++) {
    const color = ['#6eab90', '#338379', '#116062', '#093a44'][i]
    const at = (x) =>
      208 + 55 * i - 39 * Math.cos(x / 165 + i * 0.3) + 48 * Math.cos((845 - x) / 102 + i * 0.3)
    for (let x = 0; x < 1201; x += 5) {
      const y = at(x)
      box(x, y, 6, 460 - y, color)
      pine(x, y + 8, 15 + rnd() * (18 + 13 * i), color)
    }
    box(
      0,
      228 + i * 46,
      1200,
      116,
      fade(0, 228 + i * 46, 0, 344 + i * 46, '#faedb500', '#ffeeb543'),
    )
  }
  box(0, 346, 1200, 106, fade(0, 346, 0, 452, '#155c59', '#06232f'))
  for (let i = 0; i < 150; i++)
    box(783 + rnd() * 144, 346 + rnd() * 105, 2 + rnd() * 38, 1, '#ffd38666')
  for (const side of [0, 1200]) {
    for (let i = 0; i < 48; i++) {
      const d = rnd() * (side ? 190 : 590)
      const h = (1 - d / (side ? 220 : 740)) * (185 + 282 * rnd())
      pine(side ? side - d : d, 481, h, '#052c32')
    }
  }
  poly(
    [
      [590, 445],
      [678, 401],
      [726, 396],
      [753, 408],
      [820, 411],
      [914, 444],
      [970, 450],
      [550, 450],
    ],
    '#04262c',
  )
  // A small tent and its reflection on the lakeshore.
  poly(
    [
      [699, 402],
      [720, 369],
      [758, 377],
      [777, 407],
    ],
    '#d8813f',
  )
  poly(
    [
      [699, 402],
      [720, 369],
      [737, 405],
    ],
    '#ffe087',
  )
  poly(
    [
      [707, 402],
      [720, 377],
      [723, 403],
    ],
    '#694636',
  )
  line(695, 410, 724, 364, '#3d4340', 1.4)
  box(629, 293, 180, 180, glow(719, 383, 85, '#ffb3415c', '#ffb34100'))
  for (let i = 0; i < 168; i++)
    dot(rnd() * 1200, 260 + rnd() * 196, 0.35 + rnd() * 1.3, '#ffdc84af')
}

function orbit(t) {
  const { box, dot, fade, glow, rnd, c, poly } = t
  box(0, 0, 1200, 450, fade(70, 0, 1010, 430, '#070d34', '#271862', '#943e9c', '#d7639d'))
  box(0, 0, 1200, 450, glow(907, 185, 397, '#ed9fc0', '#a663e242', '#280d6400'))
  for (let i = 0; i < 2300; i++) dot(rnd() * 1200, rnd() * 450, rnd() ** 5 * 1.4 + 0.14, '#fff6')
  const rings = (front) => {
    for (let i = 0; i < 48; i++) {
      if (i > 33 && i < 38) continue
      c.beginPath()
      c.ellipse(
        864,
        219,
        245 + i * 1.7,
        45 + i * 0.51,
        -0.424,
        front ? 0 : Math.PI,
        front ? Math.PI : 2 * Math.PI,
      )
      c.strokeStyle = ['#fff3dc75', '#fcc7dd80', '#e7cbffbf', '#c086ec82'][i % 4]
      c.lineWidth = 0.4 + rnd() * 1.4
      c.stroke()
    }
  }
  rings(false)
  dot(
    864,
    219,
    140,
    glow(807, 126, 219, '#fff3cb', '#f2a8ca', '#ad64ce', '#412670', '#1c1143', '#080b2d'),
  )
  rings(true)
  dot(640, 128, 19, glow(631, 119, 32, '#c6edff', '#8386ec', '#2e1851'))
  dot(1098, 281, 36, glow(1080, 262, 55, '#fff1dc', '#e196cf', '#4b2568', '#241134'))
  for (const [x, y] of [
    [510, 194],
    [1150, 76],
    [614, 290],
    [760, 31],
  ]) {
    poly(
      [
        [x - 10, y],
        [x - 1, y - 1],
        [x, y - 12],
        [x + 1, y - 1],
        [x + 10, y],
        [x + 1, y + 1],
        [x, y + 12],
        [x - 1, y + 1],
      ],
      '#fffde6',
    )
  }
  ridge(t, 422, 31, '#38206e', 2)
  ridge(t, 455, 40, '#151335', 1)
}

function kyoto(t) {
  const { box, fade, poly, dot, line, rnd, c } = t
  box(0, 0, 1200, 450, fade(50, 0, 60, 403, '#82436b', '#f89c95', '#ffdbc2', '#e58983'))
  dot(801, 225, 112, '#ea493c')
  ridge(t, 325, 42, '#d57077', 3)
  ridge(t, 371, 39, '#a74561', 1)
  for (let i = 0; i < 52; i++) {
    const x = rnd() * 1200,
      y = 344 + rnd() * 80
    box(x, y, 67, 107, '#733054')
    poly(
      [
        [x - 17, y],
        [x + 9, y - 20],
        [x + 55, y - 20],
        [x + 86, y],
      ],
      '#50254a',
    )
    for (let j = 0; j < 6; j++) box(x + 6 + j * 9, y + 9, 5, 9, '#ffbf80')
  }
  const x = 933
  line(x, 71, x, 450, '#381934', 4)
  for (let i = 0; i < 9; i++) dot(x, 90 + i * 4, 3 + i * 0.65, '#4c2340')
  for (let i = 0; i < 5; i++) {
    const y = 151 + i * 53,
      w = 65 + i * 16
    box(x - w * 0.61, y, w * 1.22, 91, '#74233b')
    for (let j = -4; j <= 4; j++) box(x + w * j * 0.118 - 4, y + 12, 8, 20, '#ffc383')
    box(x - w * 0.74, y + 36, 1.48 * w, 5, '#391935')
    c.beginPath()
    c.moveTo(x - w, y - 8)
    c.quadraticCurveTo(x - w * 0.64, y, x - 6, y - 28)
    c.lineTo(x + 6, y - 28)
    c.quadraticCurveTo(x + w * 0.6, y, x + w, y - 8)
    c.lineTo(x + w * 0.65, y + 8)
    c.lineTo(x - w * 0.65, y + 8)
    c.closePath()
    c.fillStyle = '#361832'
    c.fill()
  }
  ridge(t, 440, 25, '#371432', 2)
  for (let i = 0; i < 900; i++) {
    const x = rnd() * 1200,
      y = rnd() * 450
    const branch =
      (x > 1000 && y < (x - 990) * 0.91) ||
      (y > 350 && x > 1045) ||
      (x < 500 && y > 394 - 0.26 * (500 - x))
    if (branch || rnd() < 0.065)
      dot(
        x,
        y,
        1 + rnd() * (branch ? 12 : 3),
        ['#ed7e96', '#ffddd5', '#ffadae', '#e25376', '#fff0dc'][i % 5],
      )
  }
}

function tide(t) {
  const { box, fade, dot, gull, poly, c, line } = t
  box(0, 0, 1200, 450, fade(0, 0, 0, 321, '#073980', '#008dc2', '#a3ebdc'))
  dot(905, 206, 93, fade(0, 110, 0, 294, '#ff9d58', '#ffde94'))
  for (const [x, y, s] of [
    [720, 142, 18],
    [741, 162, 12],
    [1077, 119, 16],
    [673, 153, 10],
  ])
    gull(x, y, s, '#fffbe2')
  for (const [i, col] of [
    '#ecf8e0',
    '#58d0c7',
    '#098cb3',
    '#035ca4',
    '#fff6d7',
    '#5bd6c7',
    '#0899b5',
    '#004b86',
    '#062d67',
  ].entries()) {
    const y = 237 + i * 25
    c.beginPath()
    c.moveTo(-10, y)
    c.bezierCurveTo(321, y + 113, 405, y - 104, 677, y)
    c.bezierCurveTo(944, y + 94, 976, y - 134, 1230, y - 33)
    c.lineTo(1230, 491)
    c.lineTo(-10, 491)
    c.closePath()
    c.fillStyle = col
    c.fill()
    if (i === 2) {
      line(803, 193, 803, 306, '#07335d', 2)
      poly(
        [
          [799, 196],
          [753, 295],
          [799, 285],
        ],
        '#fff5cf',
      )
      poly(
        [
          [809, 220],
          [847, 288],
          [809, 284],
        ],
        '#fffce0',
      )
      poly(
        [
          [741, 299],
          [857, 297],
          [835, 316],
          [758, 318],
        ],
        '#07335d',
      )
    }
  }
}
