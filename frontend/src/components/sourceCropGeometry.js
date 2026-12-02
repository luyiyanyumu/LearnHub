const clamp = (value, min, max) => Math.max(min, Math.min(value, max))

// Same-page navigation can replace rendered rows while retaining the canvas.
// Geometry belongs to the selected report or the PDF page, so neither depends on the row.
export function resolveCropPageSelection(selection, pageDimensions) {
  if (!selection) return null
  const width = selection.width || pageDimensions?.width
  const height = selection.height || pageDimensions?.height
  return width > 0 && height > 0 ? { ...selection, width, height } : null
}

export function pointOnCropPage(clientX, clientY, bounds, width, height) {
  return [clamp((clientX - bounds.left) / bounds.width * width, 0, width),
    clamp((clientY - bounds.top) / bounds.height * height, 0, height)]
}

export function drawCropRectangle(start, end) {
  const left = Math.min(start[0], end[0]), right = Math.max(start[0], end[0])
  const top = Math.min(start[1], end[1]), bottom = Math.max(start[1], end[1])
  return right - left >= 1 && bottom - top >= 1 ? [left, top, right, bottom] : null
}

export function adjustCropRectangle(rect, handle, dx, dy, width, height) {
  const [left, top, right, bottom] = rect
  if (handle === 'move') {
    const x = clamp(dx, -left, width - right), y = clamp(dy, -top, height - bottom)
    return [left + x, top + y, right + x, bottom + y]
  }
  return [
    handle.includes('w') ? clamp(left + dx, 0, right - Math.min(right - left, 1)) : left,
    handle.includes('n') ? clamp(top + dy, 0, bottom - Math.min(bottom - top, 1)) : top,
    handle.includes('e') ? clamp(right + dx, left + Math.min(right - left, 1), width) : right,
    handle.includes('s') ? clamp(bottom + dy, top + Math.min(bottom - top, 1), height) : bottom,
  ]
}
