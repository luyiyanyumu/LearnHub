import { computed, ref, watch } from 'vue'
import { readOriginalPosition } from '../utils/originalReadingProgress.js'

const STORAGE_KEY = 'learnhub-reader-tabs-v1'
const MAX_TABS = 40

function validId(id) {
  return typeof id === 'string' && /^[1-9]\d*$/.test(id) && Number.isSafeInteger(Number(id))
}

function listQuery(query) {
  if (query?.view === 'all') return { view: 'all' }
  return validId(query?.folderId) ? { folderId: query.folderId } : {}
}

// Whitelist metadata in both directions. A reader route may include a source
// excerpt, a job identifier or unrelated query parameters; never serialize it.
function metadata(tab) {
  const result = { id: tab.id, title: typeof tab.title === 'string' ? tab.title.trim().slice(0, 200) : '' }
  if (['doc', 'text', 'extraction'].includes(tab.view)) result.view = tab.view
  const { readPage, readMode, readScale } = tab.position || {}
  if (Number.isSafeInteger(readPage) && readPage > 0
    && ['single', 'double', 'continuous'].includes(readMode)
    && Number.isFinite(readScale) && readScale > 0 && readScale <= 5) {
    result.position = { readPage, readMode, readScale }
  }
  return result
}

function readerTab(item) {
  return { ...item, key: 'file:' + item.id, kind: 'file', title: item.title || '资料 ' + item.id, route: null }
}

function restore(storage) {
  try {
    const saved = JSON.parse(storage?.getItem(STORAGE_KEY) || 'null')
    if (!Array.isArray(saved?.files)) return null
    const seen = new Set()
    const files = []
    for (const item of saved.files.slice(-MAX_TABS)) {
      if (!validId(item?.id) || seen.has(item.id)) continue
      seen.add(item.id)
      files.push(readerTab(metadata(item)))
    }
    return { files, list: listQuery(saved.list) }
  } catch { return null }
}

function sessionStorageOrNull() {
  try { return globalThis.sessionStorage } catch { return null }
}

export function useReaderTabs(route, storage = sessionStorageOrNull()) {
  const saved = restore(storage)
  const files = ref(saved?.files || [])
  const fileListQuery = ref(saved?.list || {})
  const activeFile = computed(() => route.path === '/files'
    ? files.value.find(tab => tab.id === route.query.read)
    : null)

  watch(() => ({ list: fileListQuery.value, files: files.value.slice(-MAX_TABS).map(metadata) }), state => {
    try { storage?.setItem(STORAGE_KEY, JSON.stringify(state)) } catch { /* Storage is optional. */ }
  }, { flush: 'sync' })

  // The URL selects the active tab. Restored background tabs stay unmounted
  // until selected, then remain mounted through ordinary tab switches.
  watch(() => route.fullPath, (_, previous) => {
    if (route.path !== '/files') return
    const query = route.query
    const id = query.read
    if (!validId(id) || query.folderId || query.view === 'all') fileListQuery.value = listQuery(query)
    if (!validId(id)) return
    let tab = activeFile.value
    if (!tab) {
      files.value.push(readerTab({ id, title: '载入资料…' }))
      tab = activeFile.value
    }
    const job = Object.keys(query).some(key => key.endsWith('Job'))
    const linked = query.page || query.readerView || job
    if (!tab.route) {
      const initial = { ...query }
      // A reload may still have the link that originally opened the book.
      // Follow fresh deep links, but don't rewind a reader who has moved on.
      const reload = previous === undefined && globalThis.performance?.getEntriesByType?.('navigation')?.[0]?.type === 'reload'
      if (tab.view && (!linked || reload && !job)) {
        initial.readerView = tab.view
        // Word, EPUB and Markdown store an exact offset in their own reader.
        if (query.page) {
          const moved = tab.position ? String(tab.position.readPage) !== query.page : readOriginalPosition(id)
          if (tab.view !== 'doc' || moved) delete initial.page
        }
      }
      tab.route = { path: '/files', query: initial, position: tab.position }
    } else if (linked) {
      tab.route.query = { ...query }
    }
  }, { immediate: true })

  function forgetFile(id) {
    files.value = files.value.filter(tab => tab.id !== String(id))
  }

  return { files, fileListQuery, activeFile, forgetFile }
}
