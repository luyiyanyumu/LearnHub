import { numberedHeadingLevel } from './outlineHeading.js'

const keyOf = text => text.normalize('NFKC').replace(/\s+/g, '').toLowerCase()
const contentsHeading = /^(?:目录|contents|tableofcontents)$/i
const leaders = /(?:[.．·•]\s*){3,}|[…⋯]/

// PDF.js may split a heading into individual characters or use a separate
// font for its chapter number. Keep baseline changes and explicit line breaks.
function pageLines(page, items) {
  const viewport = page.getViewport?.({ scale: 1 })
  const lines = []
  let text = '', size = 0, y, right
  function flush() {
    const title = text.trim().replace(/\s+/g, ' ')
    if (title) {
      const ratio = y / viewport?.height
      lines.push({ title, size, margin: ratio < 0.08 || ratio > 0.93 })
    }
    text = ''
    size = 0
    y = right = undefined
  }
  for (const item of items) {
    if (typeof item.str !== 'string') continue
    if (item.str.trim()) {
      const t = item.transform
      const height = item.height || (t && Math.hypot(t[2], t[3])) || 0
      const [x, baseline] = t
        ? viewport?.convertToViewportPoint?.(t[4], t[5]) || [t[4], t[5]]
        : []
      if (text && Math.abs(y - baseline) > Math.max(2, height * 0.35)) flush()
      if (text && x - right > height * 0.18) text += ' '
      y = baseline
      right = x + item.width
      size = Math.max(size, Math.round(height * 2) / 2)
    }
    text += item.str
    if (item.hasEOL || !item.transform) flush()
  }
  flush()
  return lines
}

// Printed page numbers need not equal PDF page numbers (covers, prefaces, …).
// Only use printed entries as hints and link to the actual matching text.
function readContents(lines, hints) {
  const labelled = lines.some(line => contentsHeading.test(keyOf(line.title)))
  const entries = []
  for (const { title } of lines) {
    if (title.length > 180 || (!labelled && !leaders.test(title))) continue
    const match = title.match(/^(.+?)[\s.．·•…⋯]+\d{1,5}$/)
    if (match) entries.push(match[1].trim())
  }
  if (!labelled && entries.length < 2) return false
  for (const title of entries) hints.set(keyOf(title), numberedHeadingLevel(title) || 1)
  return true
}

function plausibleTitle(title) {
  return title.length <= 80 && /\p{L}.*\p{L}/u.test(title)
    && !leaders.test(title) && !contentsHeading.test(keyOf(title))
    && !/[。；;!?！？=<>≤≥∑∫±×\\^{}$]/.test(title)
    && !/^(?:\p{L}\s*[-+*/]\s*)+\p{L}$/u.test(title)
    && !/[.,，、：:]$/.test(title)
    && !/^(?:图|表|例|习题|例题|公式|figure|fig\.?|table|equation)\s*\d/i.test(title)
    && !/^(?:https?:|www\.|def |class |import |[•●◆])/i.test(title)
}

function bodySize(counts) {
  let mode = 0, max = 0
  for (const [size, count] of counts) {
    if (count > max || (count === max && size < mode)) {
      mode = size
      max = count
    }
  }
  return mode
}

function checkAbort(signal) {
  if (signal?.aborted) throw signal.reason ?? new DOMException('已取消生成目录', 'AbortError')
}

/**
 * Extract a flat, one-based outline from an already open PDF.js document.
 * Only keep potential headings and font statistics across pages. The reader
 * owns the page proxies and can be rendering them while this runs.
 */
export async function generatePdfOutline(pdf, { signal, onProgress } = {}) {
  const candidates = [], hints = new Map(), margins = new Map(), counts = new Map()
  const total = pdf.numPages
  let failed = 0, lastError, sampleChars = 0
  let lastYield = performance.now()
  for (let page = 1; page <= total; page++) {
    checkAbort(signal)
    let source, content
    try {
      source = await pdf.getPage(page)
      checkAbort(signal)
      content = await source.getTextContent()
    } catch (error) {
      // A damaged text stream should not hide the other chapters.
      failed++
      lastError = error
    }
    checkAbort(signal)
    const lines = content ? pageLines(source, content.items) : []
    if (!readContents(lines, hints)) {
      for (const { title, size, margin } of lines) {
        if (size && !margin) counts.set(size, (counts.get(size) || 0) + title.length)
      }
      const body = bodySize(counts)
      const seen = new Map()
      for (const { title, size, margin } of lines) {
        // Save a small initial sample until normal paragraph text outweighs
        // the first title page. Re-evaluate it against the final size below.
        const styled = size && (sampleChars < 512 || size > 1.2 * body)
        if (size) sampleChars += title.length
        if (!plausibleTitle(title)) continue
        const key = keyOf(title)
        const label = margin && size + ':' + key.replace(/^\d+|\d+$/g, '')
        if (margin && margins.get(label) !== page) {
          margins.set(label, margins.has(label) ? 0 : page)
        }
        const level = numberedHeadingLevel(title) || hints.get(key)
        if ((level || styled) && (!seen.has(key) || seen.get(key).label)) {
          seen.set(key, { title, size, page, level, label })
        }
      }
      candidates.push(...seen.values())
    }
    onProgress?.(page, total)
    if (performance.now() - lastYield > 20) {
      await new Promise(resolve => setTimeout(resolve, 0))
      lastYield = performance.now()
    }
  }
  checkAbort(signal)
  if (total && failed === total) throw lastError
  const body = bodySize(counts)
  const headings = candidates.filter(({ label, size, level }) => {
    if (label && margins.get(label) === 0) return false
    return level || (body && size > 1.2 * body)
  })
  const sizes = [...new Set(headings.map(row => row.size))].sort((a, b) => b - a)
  return headings.map(({ title, page, level, size }) => ({
    title, page, level: level || Math.min(6, sizes.indexOf(size) + 1),
  }))
}
