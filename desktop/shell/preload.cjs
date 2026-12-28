const { contextBridge, ipcRenderer } = require('electron')
contextBridge.exposeInMainWorld('tingmo', {
  async call(method, params = {}) {
    const { value, error } = await ipcRenderer.invoke('studio', method, params)
    if (error) throw new Error(error)
    return value
  },
  onClose(callback) {
    ipcRenderer.on('closing', () => callback())
  },
})
