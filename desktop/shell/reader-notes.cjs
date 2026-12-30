const fs = require('node:fs/promises')
const { extname } = require('node:path')

function notesText({ book, chapters, bookmarks }) {
  const title = (value) =>
    String(value ?? '')
      .replace(/[\r\n\t\0]+/g, ' ')
      .trim()
  const paragraph = (value) =>
    String(value ?? '')
      .replaceAll('\0', '')
      .replace(/\r\n?|\n/g, '\r\n')
      .trim()
  const entries = bookmarks.map((note, index) => {
    const heading = chapters[note.chapter - 1]?.title || ''
    const parts = [
      index +
        1 +
        ' · 第 ' +
        note.chapter +
        ' 章　' +
        title(heading) +
        ' · 第 ' +
        (note.offset + 1) +
        ' 字',
      paragraph(note.label),
    ]
    const text = paragraph(note.note)
    if (text) parts.push('笔记　' + text)
    return parts.join('\r\n')
  })
  return (
    '\uFEFF《' +
    title(book.title) +
    '》 · ' +
    entries.length +
    ' 条书签\r\n\r\n' +
    entries.join('\r\n\r\n') +
    '\r\n'
  )
}

async function saveReaderNotes(win, dialog, request, { book }, write = fs.writeFile) {
  if (!Number.isSafeInteger(book) || book < 1) throw Error('请先打开一本书。')
  const source = await request('open', { book, mode: 'peek', readOnly: true })
  if (source.book.id !== book || !source.bookmarks.length) throw Error('本书没有可导出的书签。')
  const choice = await dialog.showSaveDialog(win, {
    defaultPath: '听墨书签.txt',
    filters: [{ name: '书签和笔记', extensions: ['txt'] }],
  })
  if (choice.canceled || !choice.filePath) return null
  if (extname(choice.filePath).toLowerCase() !== '.txt') throw Error('请使用 .txt 扩展名。')
  try {
    await write(choice.filePath, notesText(source), { encoding: 'utf8', flag: 'wx' })
  } catch (e) {
    if (e.code === 'EEXIST') throw Error('该文件已存在，请换一个新文件名。')
    throw e
  }
  return { count: source.bookmarks.length }
}
module.exports = { saveReaderNotes, notesText }
