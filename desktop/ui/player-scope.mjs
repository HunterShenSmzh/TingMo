// The desktop catalogue groups volumes by their series name. Standalone books use
// their library ID instead so two books with the same title remain independent.
function scopeKey(book) {
  return book.series ? 'series:' + book.series : 'book:' + book.id
}

function exceptions(prefs) {
  return Array.isArray(prefs?.unfilteredBooks) ? prefs.unfilteredBooks : []
}

export function skipExtras(book, prefs) {
  return !exceptions(prefs).includes(scopeKey(book))
}

export function unfilteredBooks(book, prefs, skip) {
  const entries = new Set(exceptions(prefs))
  if (skip) entries.delete(scopeKey(book))
  else entries.add(scopeKey(book))
  return [...entries]
}

export function retainedExceptions(prefs, ids, series) {
  const remove = new Set([
    ...ids.map((id) => 'book:' + id),
    ...series.map((name) => 'series:' + name),
  ])
  return exceptions(prefs).filter((entry) => !remove.has(entry))
}

export function extraReason(chapter) {
  return typeof chapter.extraReason === 'string' ? chapter.extraReason.trim() : ''
}

// Only automatic queues use this list. Preserve the original chapter numbers and
// never infer an exclusion from a title when the library has no classification.
export function automaticScope({ book, chapters }, prefs) {
  return skipExtras(book, prefs) ? chapters.filter((chapter) => !extraReason(chapter)) : chapters
}
