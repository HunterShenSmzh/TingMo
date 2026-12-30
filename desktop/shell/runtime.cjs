'use strict'
const { join } = require('node:path')

// The three JVM entry points must use the same runtime, including when a
// restored book collection is opened with a different working directory.
const packaged = !!process.versions.electron && require('electron').app.isPackaged
const home = packaged ? join(process.resourcesPath, 'jre') : process.env.JAVA_HOME
const java = home ? join(home, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : 'java'
const studio = packaged ? process.resourcesPath : join(__dirname, '..', 'build')
const library = join(studio, 'studio', 'lib', '*')
const notice = packaged
  ? join(__dirname, '..', 'user-agreement.txt')
  : join(__dirname, '..', '..', 'app', 'src', 'main', 'assets', 'user-agreement.txt')

module.exports = { java, library, notice }
