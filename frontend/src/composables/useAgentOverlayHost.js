import { onBeforeUnmount, onMounted, shallowRef } from 'vue'

// The Element Plus dialog and message-box ARIA wrappers include the backdrop.
// Their inner boxes are the actual focus traps; the drawer is its own trap.
const hosts = [
  '.el-dialog', '.el-drawer', '.el-message-box', 'dialog',
  '[role="dialog"][aria-modal="true"]:not(.el-overlay-dialog):not(.el-overlay-message-box)',
  '[role="alertdialog"][aria-modal="true"]',
].join(',')
const agentOwned = '.agent-root, .agent-owned-overlay'

function describeHost(host, doc, ancestors) {
  if (host.closest(agentOwned)) return null
  const layers = []
  let shown = true
  for (let el = host; el; el = el.parentElement) {
    ancestors.add(el)
    const style = doc.defaultView.getComputedStyle(el)
    if (el.hidden || el.hasAttribute('inert') || el.getAttribute('aria-hidden') === 'true' ||
        el.matches('.el-overlay-dialog.is-closing') ||
        (el.localName === 'dialog' && !el.hasAttribute('open')) ||
        style.display === 'none' || style.visibility === 'hidden') shown = false
    // Compare enclosing stacks first: an inline dialog can have a high local
    // z-index and still be behind a sibling overlay teleported to the body.
    const level = Number.parseInt(style.zIndex, 10)
    if (Number.isFinite(level)) layers.unshift({ el, level })
  }
  if (!shown) return null
  if (layers.at(-1)?.el !== host) layers.push({ el: host, level: 0 })
  return { host, layers }
}

function isAbove(candidate, current) {
  if (!current) return true
  for (let i = 0; i < Math.min(candidate.layers.length, current.layers.length); i++) {
    const left = candidate.layers[i]
    const right = current.layers[i]
    if (left.el === right.el) continue
    return left.level !== right.level ? left.level > right.level :
      Boolean(right.el.compareDocumentPosition(left.el) & 4) // DOCUMENT_POSITION_FOLLOWING
  }
  return candidate.layers.length > current.layers.length
}

export function observeAgentOverlayHost(doc, changed) {
  let ancestors = new Set()
  let previous
  function update() {
    const fullscreen = doc.fullscreenElement
    ancestors = new Set()
    let top = null
    for (const el of doc.querySelectorAll(hosts)) {
      if (fullscreen && !fullscreen.contains(el)) continue
      const candidate = describeHost(el, doc, ancestors)
      if (candidate && isAbove(candidate, top)) top = candidate
    }
    const next = top?.host ?? fullscreen ?? null
    if (previous !== next) {
      previous = next
      changed(next)
    }
  }

  function containsHost(node) {
    if (node.nodeType !== 1 || node.matches(agentOwned)) return false
    return node.matches(hosts) || (node.childElementCount > 0 && node.querySelector(hosts))
  }

  const observer = new doc.defaultView.MutationObserver(records => {
    // Report edits, OCR text and streamed tokens mutate large subtrees. Search
    // the document only when a modal is added/removed or its ancestry changes.
    const relevant = records.some(record => {
      if (record.target.closest?.(agentOwned)) return false
      if (record.type === 'attributes') {
        return ancestors.has(record.target) || record.target.matches(hosts)
      }
      return Array.from(record.addedNodes).some(containsHost) ||
        Array.from(record.removedNodes).some(containsHost)
    })
    if (relevant) update()
  })
  observer.observe(doc.body, {
    subtree: true, childList: true, attributes: true,
    attributeFilter: ['class', 'style', 'open', 'hidden', 'inert', 'role', 'aria-modal', 'aria-hidden'],
  })
  doc.addEventListener('fullscreenchange', update)
  update()
  return () => {
    observer.disconnect()
    doc.removeEventListener('fullscreenchange', update)
  }
}

export function useAgentOverlayHost() {
  const host = shallowRef(null)
  let stop
  onMounted(() => {
    stop = observeAgentOverlayHost(document, next => { host.value = next })
  })
  onBeforeUnmount(() => stop?.())
  return host
}
