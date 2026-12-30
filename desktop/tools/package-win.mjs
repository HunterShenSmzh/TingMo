import { execFileSync } from 'node:child_process'
import { constants } from 'node:fs'
import { copyFile, lstat, mkdir, readFile, readdir, writeFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { NtExecutable, NtExecutableResource, Resource, Data } from 'resedit'
import { studioBitmap } from '../shell/desktop-controls.cjs'

const desktop = fileURLToPath(new URL('../', import.meta.url))
const project = dirname(resolve(desktop))
const target = resolve(process.argv[2])
const app = join(target, 'resources', 'app')
const pkg = JSON.parse(await readFile(join(desktop, 'package.json'), 'utf8'))
const require = createRequire(import.meta.url)
const electron = dirname(require('electron'))
if (
  process.platform !== 'win32' ||
  process.arch !== 'x64' ||
  dirname(dirname(target)) !== join(desktop, 'build') ||
  (await readFile(join(electron, 'version'), 'utf8')).trim() !== pkg.devDependencies.electron
)
  throw Error('Expected Windows x64 and the locked Electron runtime in a new build directory.')

// The tray and the Explorer icon share a drawing. Windows icon bitmaps store
// rows bottom-up followed by a one-bit transparency mask.
function icon(side) {
  const pixels = studioBitmap(side)
  const stride = Math.ceil(side / 32) * 4
  const bytes = Buffer.alloc(40 + pixels.length + side * stride)
  bytes.writeUInt32LE(40, 0)
  bytes.writeInt32LE(side, 4)
  bytes.writeInt32LE(side * 2, 8)
  bytes.writeUInt16LE(1, 12)
  bytes.writeUInt16LE(32, 14)
  for (let row = 0; row < side; row++) {
    const start = (side - row - 1) * side * 4
    pixels.copy(bytes, 40 + row * side * 4, start, start + side * 4)
    for (let x = 0; x < side; x++) {
      if (!pixels[start + 4 * x + 3])
        bytes[40 + pixels.length + stride * row + (x >> 3)] |= 128 >> (x % 8)
    }
  }
  return Data.IconItem.from(bytes)
}

async function executable() {
  const binary = NtExecutable.from(await readFile(join(electron, 'electron.exe')))
  const resources = NtExecutableResource.from(binary)
  const [group] = Resource.IconGroupEntry.fromEntries(resources.entries)
  Resource.IconGroupEntry.replaceIconsForResource(
    resources.entries,
    group.id,
    group.lang,
    [16, 24, 32, 48, 64, 128, 256].map(icon),
  )
  const [version] = Resource.VersionInfo.fromEntries(resources.entries)
  for (const locale of version.getAllLanguagesForStringValues()) {
    version.setFileVersion(pkg.version, locale.lang)
    version.setProductVersion(pkg.version, locale.lang)
    version.setStringValues(locale, {
      CompanyName: 'TingMo',
      FileDescription: pkg.productName,
      ProductName: pkg.productName,
      InternalName: 'TingMo',
      OriginalFilename: 'TingMo.exe',
      LegalCopyright: 'Copyright 2026 TingMo contributors',
    })
  }
  version.outputToResourceEntries(resources.entries)
  resources.outputResource(binary)
  await writeFile(join(target, 'TingMo.exe'), Buffer.from(binary.generate()), { flag: 'wx' })
}

async function copy(source, to) {
  if (!(await lstat(source)).isFile()) throw Error('Expected a regular file: ' + source)
  await mkdir(dirname(to), { recursive: true })
  await copyFile(source, to, constants.COPYFILE_EXCL)
}

async function files(from, to, accept) {
  for (const file of await readdir(from, { withFileTypes: true })) {
    if (file.isSymbolicLink()) throw Error('Unexpected link in runtime')
    const source = join(from, file.name),
      dest = join(to, file.name)
    if (file.isDirectory()) await files(source, dest, accept)
    else if (accept(file.name)) await copy(source, dest)
  }
}

await mkdir(target)
await executable()
for (const name of [
  'chrome_100_percent.pak',
  'chrome_200_percent.pak',
  'd3dcompiler_47.dll',
  'dxcompiler.dll',
  'electron_wer.dll',
  'ffmpeg.dll',
  'icudtl.dat',
  'LICENSES.chromium.html',
  'resources.pak',
  'snapshot_blob.bin',
  'v8_context_snapshot.bin',
  'vk_swiftshader_icd.json',
  'vk_swiftshader.dll',
  'vulkan-1.dll',
])
  await copy(join(electron, name), join(target, name))
await copy(join(electron, 'LICENSE'), join(target, 'licenses', 'Electron.txt'))
await files(join(electron, 'locales'), join(target, 'locales'), (name) => name.endsWith('.pak'))

// Do not copy the checkout, build directory, app profile, caches or development dependencies.
const tracked = execFileSync('git', ['ls-files', '-z', '--', 'shell', 'ui', 'samples'], {
  cwd: desktop,
  encoding: 'utf8',
})
for (const path of tracked.split('\0').filter(Boolean)) {
  if (
    !/^(?:shell\/(?:[a-z0-9-]+\.cjs|services-sound-director\.txt)|ui\/[a-z0-9-]+\.(?:html|css|mjs)|samples\/[^/]+\.txt)$/.test(
      path,
    )
  )
    throw Error('Unexpected application resource: ' + path)
  await copy(join(desktop, path), join(app, path))
}
const { name, productName, version, main } = pkg
await writeFile(
  join(app, 'package.json'),
  JSON.stringify({ name, productName, version, main }) + '\n',
)
await copy(join(project, 'app/src/main/assets/user-agreement.txt'), join(app, 'user-agreement.txt'))
const modules = join(app, 'node_modules')
for (const file of [
  'view.js',
  'paginator.js',
  'epubcfi.js',
  'overlayer.js',
  'progress.js',
  'text-walker.js',
  'LICENSE',
])
  await copy(join(desktop, 'node_modules/foliate-js', file), join(modules, 'foliate-js', file))
const undici = join(desktop, 'node_modules/undici')
for (const file of ['index.js', 'index-fetch.js', 'package.json', 'LICENSE'])
  await copy(join(undici, file), join(modules, 'undici', file))
await files(
  join(undici, 'lib'),
  join(modules, 'undici/lib'),
  (file) => file.endsWith('.js') || file === 'LICENSE',
)

const jars = join(desktop, 'build/studio/lib')
for (const file of await readdir(jars)) {
  if (
    !/^(?:TingMoDesktop|(?:icu4j|json|jsoup|kotlin-stdlib(?:-jdk[78])?|kotlinx-coroutines-core-jvm|okhttp|okio-jvm|re2j|sqlite-jdbc|slf4j-api)-[\d.]+)\.jar$/.test(
      file,
    )
  )
    throw Error('Unexpected JVM component: ' + file)
  await copy(join(jars, file), join(target, 'resources/studio/lib', file))
}
for (const file of [
  'LICENSE',
  'LICENSE-GPLv3.txt',
  'AUDIO-LICENSE.md',
  'licenses/Apache-2.0.txt',
  'licenses/jsoup-MIT.txt',
  'licenses/RE2J-1.8.txt',
  'licenses/ICU-76.1.txt',
])
  await copy(join(project, file), join(target, file))
const notices = await readFile(join(project, 'THIRD_PARTY_NOTICES.md'), 'utf8')
const repo = 'https://github.com/HunterShenSmzh/TingMo/blob/dot/desktop/'
await writeFile(
  join(target, 'THIRD_PARTY_NOTICES.md'),
  notices
    .replaceAll('](app/src/main/assets/user-agreement.txt)', '](resources/app/user-agreement.txt)')
    .replace(
      /\]\(((?:app|desktop|docs)\/[^)]+|build\.gradle\.kts)\)/g,
      (_, path) => '](' + repo + path + ')',
    ),
)
await copy(join(desktop, 'tools/portable.txt'), join(target, 'README.txt'))
