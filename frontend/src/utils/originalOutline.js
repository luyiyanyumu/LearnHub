import { numberedHeadingLevel } from './outlineHeading.js'

const blocks = 'h1,h2,h3,h4,h5,h6,p'
const ignored = 'table,li,pre,blockquote,.md-callout,.word-notes,.word-comments,[data-translation-ignore]'

function outlineEntry(node, blockIndex, page) {
  if (!node || node.closest(ignored)) return null
  const paragraph = node.localName === 'p'
  if (paragraph && node.querySelector('br,code,math,.word-list-marker,.word-equation,a[href^="#original-_Toc"]')) return null

  // The preview includes the original TeX alongside MathML and links to Word notes.
  // Read the visible heading once, leaving the actual document and its IDs intact.
  const omitted = 'annotation,.original-image-blocked,sup a'
  if (node.querySelector(omitted)) {
    node = node.cloneNode(true)
    for (const child of node.querySelectorAll(omitted)) child.remove()
  }
  const raw = node.textContent.trim()
  const level = paragraph ? numberedHeadingLevel(raw) : Number(node.localName[1])
  return level && raw ? { page, title: raw.replace(/\s+/g, ' '), level, blockIndex } : null
}

export async function generateOriginalOutline(article, { page = null, signal, onProgress } = {}) {
  signal?.throwIfAborted()
  const nodes = article.querySelectorAll(blocks)
  const entries = []
  let started = performance.now()
  for (let index = 0; index < nodes.length; index++) {
    const entry = outlineEntry(nodes[index], index, page)
    if (entry) entries.push(entry)
    if (performance.now() - started > 12) {
      onProgress?.(index + 1, nodes.length)
      await new Promise(resolve => setTimeout(resolve, 0))
      signal?.throwIfAborted()
      started = performance.now()
    }
  }
  onProgress?.(nodes.length, nodes.length)
  signal?.throwIfAborted()
  return entries
}

// Block order disambiguates repeated headings even in Word, which can lack anchors.
export function originalOutlineTarget(article, entry) {
  if (!Number.isSafeInteger(entry?.blockIndex) || entry.blockIndex < 0) return null
  const node = article.querySelectorAll(blocks)[entry.blockIndex]
  const current = outlineEntry(node, entry.blockIndex, entry.page)
  return current && current.title === entry.title && current.level === entry.level ? node : null
}
