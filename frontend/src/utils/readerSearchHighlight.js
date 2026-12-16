// Use a named highlight so searching does not change the user's text selection.
export function highlightReaderRange(range, scopeElement, name = 'learnhub-original-search') {
  const document = range.startContainer.ownerDocument
  const view = document.defaultView
  let clear
  if (view.CSS?.highlights && view.Highlight) {
    const mark = new view.Highlight(range)
    view.CSS.highlights.set(name, mark)
    clear = () => {
      if (view.CSS.highlights.get(name) === mark) view.CSS.highlights.delete(name)
    }
  } else {
    const common = range.commonAncestorContainer
    const nodes = []
    if (common.nodeType === 3) nodes.push(common)
    else {
      const walker = document.createTreeWalker(common, view.NodeFilter.SHOW_TEXT)
      for (let node = walker.nextNode(); node; node = walker.nextNode()) {
        if (range.intersectsNode(node)) nodes.push(node)
      }
    }
    const parts = nodes.map(node => ({
      node, from: node === range.startContainer ? range.startOffset : 0,
      to: node === range.endContainer ? range.endOffset : node.length,
    }))
    const marks = []
    for (const { node, from, to } of parts) {
      if (to <= from) continue
      const fragment = document.createRange()
      fragment.setStart(node, from)
      fragment.setEnd(node, to)
      const mark = document.createElement('mark')
      mark.className = 'md-search-match'
      fragment.surroundContents(mark)
      marks.push(mark)
    }
    if (marks.length) {
      range.setStartBefore(marks[0])
      range.setEndAfter(marks.at(-1))
    }
    clear = () => {
      for (const mark of marks) {
        const parent = mark.parentNode
        mark.replaceWith(...mark.childNodes)
        parent?.normalize()
      }
    }
  }
  for (let parent = range.startContainer.parentElement; scopeElement?.contains(parent); parent = parent.parentElement) {
    if (parent.scrollWidth <= parent.clientWidth || !/auto|scroll/.test(view.getComputedStyle(parent).overflowX)) continue
    const box = parent.getBoundingClientRect(), rect = range.getBoundingClientRect()
    if (rect.left < box.left || rect.right > box.right) parent.scrollLeft += rect.left - box.left
  }
  return { range, clear }
}
