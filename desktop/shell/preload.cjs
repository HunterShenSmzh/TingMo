const { contextBridge, ipcRenderer, webUtils } = require('electron')
contextBridge.exposeInMainWorld('tingmo', {
  packaged: process.argv.includes('--tingmo-packaged'),
  async call(method, params = {}) {
    if (method === 'droppedBooks') throw new Error('请从本机拖入文件。')
    const { value, error } = await ipcRenderer.invoke('studio', method, params)
    if (error) throw new Error(error)
    return value
  },
  metered(method, params) {
    if (!['services', 'speakCue', 'speakGroup', 'retakeCue'].includes(method))
      throw Error('此操作不支持用量回执。')
    return ipcRenderer.invoke('studio', method, params, true)
  },
  onCatalogue(callback) {
    ipcRenderer.on('catalogue-progress', (_event, value) => callback(value))
  },
  onProgress(callback) {
    ipcRenderer.on('production-progress', (_event, value) => callback(value))
  },
  onLocationProgress(callback) {
    ipcRenderer.on('location-progress', (_event, value) => callback(value))
  },
  onPauseProduction(callback) {
    ipcRenderer.on('production-pause', () => callback())
  },
  onClose(callback) {
    ipcRenderer.on('closing', () => callback())
  },
  async dropBooks(files) {
    const paths = files.map((file) => webUtils.getPathForFile(file)).filter(Boolean)
    const { value, error } = await ipcRenderer.invoke('studio', 'droppedBooks', { paths })
    if (error) throw new Error(error)
    return value
  },
})
