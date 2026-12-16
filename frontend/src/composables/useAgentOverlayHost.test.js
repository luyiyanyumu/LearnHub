import assert from 'node:assert/strict'
import test from 'node:test'
import domino from '@mixmark-io/domino'
import { observeAgentOverlayHost } from './useAgentOverlayHost.js'

function fixture(markup = '') {
  const view = domino.createWindow('<!doctype html><html><body>' + markup + '</body></html>')
  const doc = view.document
  const changes = []
  let notify
  let disconnected = false
  view.MutationObserver = class {
    constructor(callback) { notify = callback }
    observe() {}
    disconnect() { disconnected = true }
  }
  const stop = observeAgentOverlayHost(doc, el => changes.push(el?.id || null))
  return { doc, view, changes, stop, disconnected: () => disconnected,
    attrs: el => notify([{ type: 'attributes', target: el }]),
    children: (target, addedNodes, removedNodes) => notify([{ type: 'childList', target, addedNodes, removedNodes }]),
  }
}

test('selects the inner focus trap and follows non-teleported, nested, and body-level overlays', () => {
  const h = fixture(`
    <main><div style="z-index: 2001"><div class="el-overlay-dialog" role="dialog" aria-modal="true">
      <div class="el-dialog" id="reader">
        <div style="z-index: 8000"><div class="el-drawer" id="inner"></div></div>
      </div></div></div></main>
    <div id="box-layer" style="z-index: 2002"><div class="el-overlay-message-box" role="dialog" aria-modal="true">
      <div class="el-message-box" id="confirm"></div></div></div>`)
  assert.deepEqual(h.changes, ['confirm'])
  const box = h.doc.getElementById('box-layer')
  box.style.display = 'none'
  h.attrs(box)
  assert.deepEqual(h.changes, ['confirm', 'inner'])
  const inner = h.doc.getElementById('inner')
  const parent = inner.parentNode
  parent.removeChild(inner)
  h.children(parent, [], [inner])
  assert.equal(h.changes.at(-1), 'reader')
  const wrapper = h.doc.querySelector('.el-overlay-dialog')
  wrapper.classList.add('is-closing')
  h.attrs(wrapper)
  assert.equal(h.changes.at(-1), null)
  const group = h.doc.querySelector('main')
  group.remove()
  h.children(h.doc.body, [], [group])
  assert.equal(h.changes.at(-1), null)
})

test('ties follow painting order and agent-owned dialogs never become their own teleport target', () => {
  const h = fixture(`
    <div id="first" role="alertdialog" aria-modal="true"></div>
    <section role="dialog" aria-modal="true" id="settings">
      <div class="agent-root"><div class="el-dialog" id="save-note"></div></div>
    </section>
    <div style="z-index: 9999"><div class="el-message-box agent-owned-overlay"></div></div>`)
  assert.deepEqual(h.changes, ['settings'])
  const settings = h.doc.getElementById('settings')
  settings.setAttribute('inert', '')
  h.attrs(settings)
  assert.equal(h.changes.at(-1), 'first')
})

test('native fullscreen and closed dialog state, restore and observer cleanup', () => {
  const h = fixture('<div class="el-dialog" id="settings"></div><section id="full"><dialog id="native"></dialog></section>')
  assert.deepEqual(h.changes, ['settings'])
  h.doc.fullscreenElement = h.doc.getElementById('full')
  const changed = () => h.doc.dispatchEvent(new h.view.Event('fullscreenchange'))
  changed()
  assert.equal(h.changes.at(-1), 'full')
  const dialog = h.doc.getElementById('native')
  dialog.setAttribute('open', '')
  h.attrs(dialog)
  assert.equal(h.changes.at(-1), 'native')
  dialog.removeAttribute('open')
  h.attrs(dialog)
  h.doc.fullscreenElement = null
  changed()
  assert.deepEqual(h.changes, ['settings', 'full', 'native', 'full', 'settings'])
  h.stop()
  assert.equal(h.disconnected(), true)
  h.doc.fullscreenElement = h.doc.getElementById('full')
  changed()
  assert.equal(h.changes.at(-1), 'settings')
})

test('ordinary reading content and agent rendering do not trigger a document rescan', () => {
  const h = fixture('<div class="el-dialog" id="reader"><article id="text"></article><div class="agent-root"></div></div>')
  let queries = 0
  const queryAll = h.doc.querySelectorAll.bind(h.doc)
  Object.defineProperty(h.doc, 'querySelectorAll', { value: selector => { queries++; return queryAll(selector) } })
  const text = h.doc.getElementById('text')
  const paragraph = h.doc.createElement('p')
  paragraph.innerHTML = '<span>合成阅读段落</span>'
  text.appendChild(paragraph)
  h.children(text, [paragraph], [])
  h.attrs(paragraph)
  const agent = h.doc.querySelector('.agent-root')
  const own = h.doc.createElement('div')
  own.className = 'el-dialog'
  agent.appendChild(own)
  h.children(agent, [own], [])
  assert.equal(queries, 0)
  assert.deepEqual(h.changes, ['reader'])
})
