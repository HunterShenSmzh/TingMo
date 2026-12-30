'use strict'
const { contextBridge, ipcRenderer } = require('electron')
contextBridge.exposeInMainWorld('lockScreen', {
  unlock: () => ipcRenderer.invoke('unlock'),
  onExit: (fn) => ipcRenderer.on('exit-pending', () => fn()),
})
