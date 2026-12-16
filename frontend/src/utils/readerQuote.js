import { READER_SELECTION_IGNORE } from './readerTranslation.js'

// An element boundary or offset zero on the next page may include only its label.
// Use the first and last selected characters that survive the reader's filtering.
function selectedEdges(range) {
  const { startContainer: start, endContainer: end, commonAncestorContainer: root } = range
  const hasText = node => node.nodeType === 3 && node.data.slice(
    node === start ? range.startOffset : 0, node === end ? range.endOffset : undefined,
  ).trim()
  if (hasText(start) && hasText(end)) return [start, end]
  const { NodeFilter } = root.ownerDocument.defaultView
  const walker = root.ownerDocument.createTreeWalker(root, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT, {
    acceptNode(node) {
      if (!range.intersectsNode(node)) return NodeFilter.FILTER_REJECT
      if (node.nodeType === 1) return node.matches(READER_SELECTION_IGNORE) ? NodeFilter.FILTER_REJECT : NodeFilter.FILTER_SKIP
      return hasText(node) ? NodeFilter.FILTER_ACCEPT : NodeFilter.FILTER_REJECT
    },
  })
  const first = walker.firstChild()
  walker.currentNode = root
  return [first, walker.lastChild()]
}

function sourcePosition(node, chapter) {
  const element = node?.parentElement
  if (!element) return
  const page = element.closest('.pdf-page-box[data-page]')
  if (page) return { number: page.getAttribute('data-page'), unit: '页' }
  const section = element.closest('[data-reader-chapter]')
  if (section) return { number: section.getAttribute('data-reader-chapter'), unit: '节' }

  // Merged code and relocated footnotes need not belong to the preceding page.
  const preview = element.closest('[data-md-scroll-section]')
  if (!preview || element.closest('.structured-continued-code, .footnote-item')) return
  let number
  for (const marker of preview.querySelectorAll('button[data-source-page]')) {
    if (!(marker.compareDocumentPosition(node) & node.DOCUMENT_POSITION_FOLLOWING)) break
    number = marker.getAttribute('data-source-page')
  }
  return { number, unit: chapter ? '节' : '页' }
}

function quoteLocation(selection, chapter) {
  if (selection?.rangeCount !== 1 || selection.isCollapsed) return ''
  const [first, last] = selectedEdges(selection.getRangeAt(0)).map(node => sourcePosition(node, chapter))
  if (!first || !last || first.unit !== last.unit) return ''
  const valid = value => /^[1-9]\d*$/.test(value) && Number.isSafeInteger(Number(value))
  if (!valid(first.number) || !valid(last.number) || Number(first.number) > Number(last.number)) return ''
  const span = first.number === last.number ? first.number : `${first.number}–${last.number}`
  return ` · 第 ${span} ${first.unit}`
}

export function readerQuote(selection, text, { filename, chapter = false } = {}) {
  if (!text?.trim()) return ''
  const name = filename?.replace(/[\r\n]+/g, ' ').trim() || '未命名资料'
  const body = text.replace(/\r\n?|\n/g, '\n> ')
  return `> ${body}\n> \n> ——《${name}》${quoteLocation(selection, chapter)}`
}
