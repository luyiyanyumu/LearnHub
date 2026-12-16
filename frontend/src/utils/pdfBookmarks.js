// A destination may be named, an object reference, or a zero-based page index.
export async function readPdfBookmarks(pdf) {
  const entries = []
  async function visit(items, level) {
    for (const item of items || []) {
      let page = null
      try {
        const dest = typeof item.dest === 'string' ? await pdf.getDestination(item.dest) : item.dest
        const target = dest?.[0]
        if (target != null) {
          const index = Number.isInteger(target) ? target : await pdf.getPageIndex(target)
          if (Number.isInteger(index) && index >= 0 && index < pdf.numPages) page = index + 1
        }
      } catch { /* Keep the group label even if the destination is broken. */ }
      const title = item.title?.trim()
      if (title) entries.push({ title, page, level })
      if (item.items?.length) await visit(item.items, title ? level + 1 : level)
    }
  }
  try { await visit(await pdf.getOutline(), 1) } catch { return [] }
  return entries.some(entry => entry.page) ? entries : []
}

// Multiple headings can share a page. A heading can also span several PDF
// text runs. Only refine the page destination if the text is unambiguous.
export function pdfHeadingTarget(spans, title) {
  const normalize = value => value.normalize('NFKC').replace(/\s+/g, '').toLowerCase()
  const needle = normalize(title)
  if (!needle) return null
  const runs = Array.from(spans, span => normalize(span.textContent))
  const text = runs.join('')
  let offset = text.indexOf(needle)
  if (offset < 0 || offset !== text.lastIndexOf(needle)) return null
  for (let i = 0; i < runs.length; i++) {
    if (offset < runs[i].length) return spans[i]
    offset -= runs[i].length
  }
  return null
}

// Only cache generated headings. PDF bookmarks and cleaned text are versioned separately.
export function pdfOutlineCache(fileId, pdf) {
  const fingerprint = pdf.fingerprints?.filter(Boolean).join(':')
  const key = 'lh-pdf-outline:v1:' + fileId
  const valid = ({ title, page, level }) => typeof title === 'string' && title.trim()
    && Number.isInteger(page) && page > 0 && page <= pdf.numPages
    && Number.isInteger(level) && level >= 1
  return {
    read() {
      if (!fingerprint) return []
      try {
        const saved = JSON.parse(globalThis.localStorage?.getItem(key) ?? 'null')
        if (saved?.fingerprint === fingerprint && saved.pages === pdf.numPages
            && Array.isArray(saved.entries) && saved.entries.every(valid)) return saved.entries
      } catch { /* Unavailable or stale browser storage. */ }
      return []
    },
    write(entries) {
      if (!fingerprint || !entries.length || !entries.every(valid)) return
      try {
        const data = JSON.stringify({ fingerprint, pages: pdf.numPages, entries: entries.map(({ title, page, level }) => ({ title, page, level })) })
        if (data.length <= 250000) globalThis.localStorage?.setItem(key, data)
      } catch { /* An open reader can still use the in-memory result. */ }
    },
  }
}
