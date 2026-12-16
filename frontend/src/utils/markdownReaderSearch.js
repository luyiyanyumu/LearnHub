const blockTags = new Set('ADDRESS ARTICLE ASIDE BLOCKQUOTE BR DD DIV DL DT FIGCAPTION FIGURE H1 H2 H3 H4 H5 H6 HR LI OL P PRE SECTION TABLE TD TH TR UL'.split(' '))
const excluded = '[hidden], [data-translation-ignore], button, script, style, textarea, .katex-mathml'

// Build the same text runs for detached HTML and mounted pages. Inline formatting
// can split one word over several DOM nodes; a table cell or paragraph ends a run.
export function markdownTextRuns(root) {
  const runs = []
  let nodes = []
  function flush() {
    if (nodes.length) {
      const text = nodes.map(node => node.data).join('')
      if (text.trim()) runs.push({ text, nodes })
      nodes = []
    }
  }
  function visit(node) {
    if (node.nodeType === 3) {
      if (node.data) nodes.push(node)
      return
    }
    if (node.nodeType !== 1 && node.nodeType !== 11) return
    if (node.matches?.(excluded)) { flush(); return }
    const block = blockTags.has(node.tagName)
    if (block) flush()
    for (const child of node.childNodes) visit(child)
    if (block) flush()
  }
  visit(root)
  flush()
  return runs
}

export function markdownMatchRange(run, start, length) {
  if (!run) return null
  let offset = 0
  let range = null
  for (const node of run.nodes) {
    const end = offset + node.data.length
    if (!range && start < end) {
      range = node.ownerDocument.createRange()
      range.setStart(node, start - offset)
    }
    if (range && start + length <= end) {
      range.setEnd(node, start + length - offset)
      return range
    }
    offset = end
  }
  return null
}

export function markdownSearchPattern(query) {
  return new RegExp(query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'giu')
}

export function addMarkdownMatches(result, section, texts, pattern) {
  texts.forEach((text, group) => {
    const starts = []
    for (const match of text.matchAll(pattern)) starts.push(match.index)
    if (starts.length) {
      result.groups.push({ section, group, first: result.total, starts })
      result.total += starts.length
    }
  })
}

export function markdownMatchAt(result, index) {
  if (index < 0 || index >= result.total) return null
  let low = 0, high = result.groups.length - 1
  while (low < high) {
    const middle = Math.ceil((low + high) / 2)
    if (result.groups[middle].first <= index) low = middle
    else high = middle - 1
  }
  const { section, group, first, starts } = result.groups[low]
  return { section, group, start: starts[index - first] }
}
