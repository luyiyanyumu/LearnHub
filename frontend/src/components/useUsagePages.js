import { reactive } from 'vue'

/** A cursor belongs to one exact query. Failed page changes keep the last successful page. */
export function useUsagePages(fetchPage, limit = 20) {
  const page = reactive({ rows: [], number: 1, more: false, loading: false, ready: false, error: '' })
  let filters = null, request = null, cursors = [null], nextCursor = null, attempted = cursors

  async function load(target) {
    if (!filters) return
    request?.abort()
    const controller = new AbortController()
    request = controller
    attempted = target
    page.error = ''
    page.loading = true
    try {
      const beforeId = target.at(-1)
      const result = await fetchPage({ ...filters, limit, ...(beforeId != null && { beforeId }) }, controller.signal)
      if (request !== controller) return
      cursors = target
      nextCursor = result.nextBeforeId
      Object.assign(page, { rows: result.rows, number: target.length, more: nextCursor != null, ready: true })
    } catch (failure) {
      if (request === controller) page.error = failure?.message || '暂时无法读取记录，请重试。'
    } finally {
      if (request === controller) {
        request = null
        page.loading = false
      }
    }
  }

  function reset(query = null) {
    request?.abort()
    request = null
    filters = query
    nextCursor = null
    cursors = [null]
    attempted = cursors
    Object.assign(page, { rows: [], number: 1, more: false, loading: false, ready: false, error: '' })
    if (query) return load(cursors)
  }

  return {
    page, reset,
    next: () => { if (!page.loading && page.more) return load([...cursors, nextCursor]) },
    previous: () => { if (!page.loading && cursors.length > 1) return load(cursors.slice(0, -1)) },
    retry: () => load(attempted),
  }
}
