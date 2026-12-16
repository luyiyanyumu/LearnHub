// Compatibility path for ?editor=md. The default editor uses model marks.
// Keep semantic nodes (particularly links, KaTeX and code) out of insertHTML.
const tags = { bold: 'strong,b', italic: 'em,i', underline: 'u', strike: 'del,s,strike', sup: 'sup', sub: 'sub' }
const styles = { color: 'color', bg: 'background-color', size: 'font-size' }
const protectedNodes = 'pre,code,kbd,.md-editor-code,.katex,math,[contenteditable=false]'

export function previewAppearance(el) {
  const result = {}
  for (const [key, selector] of Object.entries(tags)) result[key] = !!el?.closest(selector)
  for (const [key, property] of Object.entries(styles)) {
    let value
    for (let node = el; node && !node.matches('.md-editor-preview'); node = node.parentElement) {
      value = node.style.getPropertyValue(property)
      if (value) break
    }
    result[key] = key === 'size' ? parseFloat(value) || null : value || ''
  }
  if (!result.bg && el?.closest('mark')) result.bg = '#fff3a3'
  return result
}

// Split only inline ancestors of a selected text leaf. Its unselected siblings
// retain their wrappers, and we never serialize or replace the entire paragraph.
function styleLeaf(node, patch) {
  let part = node
  while (part.parentElement?.matches('strong,b,em,i,u,s,del,strike,sup,sub,font,span,mark,a')) {
    const outer = part.parentElement
    const left = outer.cloneNode(false)
    const right = outer.cloneNode(false)
    while (outer.firstChild !== part) left.append(outer.firstChild)
    while (part.nextSibling) right.append(part.nextSibling)
    if (left.firstChild) outer.before(left)
    if (right.firstChild) outer.after(right)
    const remove = Object.entries(tags).some(([key, selector]) => key in patch && outer.matches(selector))
      || ('bg' in patch && outer.matches('mark'))
    if (remove) outer.replaceWith(part)
    else {
      for (const key in styles) if (key in patch) outer.style.removeProperty(styles[key])
      if (outer.matches('font,span') && !outer.style.length && !outer.className) outer.replaceWith(part)
      else part = outer
    }
  }
  function wrap(tag) {
    const wrapper = document.createElement(tag)
    node.replaceWith(wrapper)
    wrapper.append(node)
    return wrapper
  }
  for (const key in tags) if (patch[key]) wrap(tags[key].split(',')[0])
  if (Object.keys(styles).some(key => patch[key])) {
    const font = wrap('font')
    for (const key in styles) {
      if (patch[key]) font.style.setProperty(styles[key], key === 'size' ? patch.size + 'px' : patch[key])
    }
  }
}

export function applyPreviewAppearance(root, range, patch, beforeChange) {
  if (!root || !range || range.collapsed || !root.contains(range.commonAncestorContainer)) return false
  const parent = range.commonAncestorContainer
  const walker = document.createTreeWalker(parent, NodeFilter.SHOW_TEXT)
  const leaves = []
  for (let node = parent.nodeType === Node.TEXT_NODE ? parent : walker.nextNode(); node; node = walker.nextNode()) {
    if (!range.intersectsNode(node) || node.parentElement.closest(protectedNodes)) continue
    const start = node === range.startContainer ? range.startOffset : 0
    const end = node === range.endContainer ? range.endOffset : node.length
    if (start < end) leaves.push({ node, start, end })
  }
  if (!leaves.length) return false
  beforeChange()
  const selected = leaves.map(({ node, start, end }) => {
    if (end < node.length) node.splitText(end)
    const leaf = start ? node.splitText(start) : node
    styleLeaf(leaf, patch)
    return leaf
  })
  range.setStart(selected[0], 0)
  range.setEnd(selected.at(-1), selected.at(-1).length)
  return true
}
