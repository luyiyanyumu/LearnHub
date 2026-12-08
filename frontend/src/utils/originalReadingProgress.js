// Uploaded originals are immutable for the lifetime of a library file ID.
function validPosition(position) {
  return Number.isSafeInteger(position?.page) && position.page > 0 && Number.isFinite(position.offset)
}

export function readOriginalPosition(fileId) {
  try {
    const value = JSON.parse(globalThis.localStorage?.getItem(`lh-original-progress:${fileId}`) || 'null')
    return validPosition(value) ? value : null
  } catch { return null }
}

export function saveOriginalPosition(fileId, position) {
  if (!fileId || !validPosition(position)) return
  const { page, offset } = position
  try { globalThis.localStorage?.setItem(`lh-original-progress:${fileId}`, JSON.stringify({ page, offset })) } catch { /* Storage is optional. */ }
}

export function lastReadingTab(fileId) {
  try { return globalThis.localStorage?.getItem(`lh-reading-tab:${fileId}`) === 'text' ? 'text' : 'doc' } catch { return 'doc' }
}

export function saveReadingTab(fileId, tab) {
  if (!fileId || !['doc', 'text'].includes(tab)) return
  try { globalThis.localStorage?.setItem(`lh-reading-tab:${fileId}`, tab) } catch { /* Storage is optional. */ }
}
