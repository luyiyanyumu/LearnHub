// A PDF.js line may contain many separately transformed spans. A Range can
// report both a span's box and its text box, with slightly different baselines.
export function pdfSelectionLines(rects, page) {
  const fragments = []
  for (const box of rects) {
    const left = Math.max(box.left, page.left), right = Math.min(box.right, page.right)
    const top = Math.max(box.top, page.top), bottom = Math.min(box.bottom, page.bottom)
    if (right > left && bottom > top) fragments.push({ left, right, top, bottom })
  }
  fragments.sort((a, b) => a.top - b.top || a.left - b.left)
  const bands = []
  for (const part of fragments) {
    const band = bands.at(-1)
    // Require substantial vertical overlap. A tall glyph must not bridge rows.
    if (band && band.bottom - part.top >= 0.6 * Math.max(band.bottom - band.top, part.bottom - part.top)) {
      band.bottom = Math.max(band.bottom, part.bottom)
      band.parts.push(part)
    } else bands.push({ top: part.top, bottom: part.bottom, parts: [part] })
  }
  const lines = []
  for (const { top, bottom, parts } of bands) {
    const height = bottom - top
    let line
    for (const { left, right } of parts.sort((a, b) => a.left - b.left)) {
      const x = left - page.left
      // Allow for word spacing and font substitution, but leave column gutters clear.
      if (!line || x - line.left - line.width > height * 0.8) {
        line = { left: x, top: top - page.top, width: right - left, height }
        lines.push(line)
      } else line.width = Math.max(line.width, right - page.left - line.left)
    }
  }
  return lines
}

// Work in page coordinates so scrolling needs no measurements or DOM updates.
// Restrict each subrange to the text layer, excluding canvas, controls and page labels.
export function pdfSelectionPages(root, selection) {
  if (!root || !selection || selection.isCollapsed || selection.rangeCount !== 1) return null
  const range = selection.getRangeAt(0)
  if (!root.contains(range.startContainer) || !root.contains(range.endContainer)) return null
  const common = range.commonAncestorContainer
  const layer = (common.nodeType === 1 ? common : common.parentElement)?.closest('.pdf-textlayer')
  const layers = layer ? [layer] : root.querySelectorAll('.pdf-page-box[data-done="1"] .pdf-textlayer')
  const pages = new Map()
  for (const host of layers) {
    if (!range.intersectsNode(host)) continue
    const part = range.cloneRange()
    if (!host.contains(part.startContainer)) part.setStart(host, 0)
    if (!host.contains(part.endContainer)) part.setEnd(host, host.childNodes.length)
    const page = host.closest('.pdf-page-box')
    const lines = pdfSelectionLines(part.getClientRects(), page.getBoundingClientRect())
    if (lines.length) pages.set(Number(page.dataset.page), lines)
  }
  return pages.size ? pages : null
}
