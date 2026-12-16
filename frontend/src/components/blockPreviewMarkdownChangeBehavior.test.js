import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import { parse, compileScript } from '@vue/compiler-sfc'
import * as vue from 'vue'
import domino from '@mixmark-io/domino'
import { getSchema } from '@tiptap/core'
import StarterKit from '@tiptap/starter-kit'
import { DOMParser, DOMSerializer } from '@tiptap/pm/model'
import { EditorState, NodeSelection, TextSelection } from '@tiptap/pm/state'
import { history, undo, undoDepth } from '@tiptap/pm/history'
import { MathInline, MathBlock } from '../utils/mathNodes.js'
import { Details, Summary } from '../utils/detailsNode.js'
import { Callout } from '../utils/calloutNode.js'
import { previewHtmlToMd } from '../utils/htmlToMd.js'

// Exercise the actual exposed SFC methods with real ProseMirror state/history.
// Editor mounting and viewport UI are unnecessary for programmatic edits.
const sourceUrl = new URL('./BlockPreview.vue', import.meta.url)
const compiled = compileScript(parse(readFileSync(sourceUrl, 'utf8')).descriptor, { id: 'block-preview-change-test' }).content
const importPattern = /^import\s+([\s\S]*?)\s+from\s+['"]([^'"]+)['"]\s*;?\r?$/gm
const modules = {}
for (const match of compiled.matchAll(importPattern)) {
  const from = match[2]
  if (from.endsWith('.vue') || from.endsWith('/codeBlockCm')) { modules[from] = {}; continue }
  modules[from] = from.startsWith('.')
    ? await import(new URL(from.endsWith('.js') ? from : `${from}.js`, sourceUrl))
    : await import(from)
}
const factory = new Function('modules', compiled
  .replace(importPattern, (_, names, from) => {
    const target = `modules[${JSON.stringify(from)}]`
    const binding = names.trim()
    if (binding.startsWith('{')) return `const ${binding.replace(/\bas\b/g, ':')} = ${target}`
    const [main, rest] = binding.split(/,\s*(?=\{)/)
    return `const ${main} = ${target}.default\n${rest ? `const ${rest.replace(/\bas\b/g, ':')} = ${target}` : ''}`
  })
  .replace('export default', 'return'))

function harness(options = {}) {
  const previousDocument = globalThis.document
  const previousWindow = globalThis.window
  globalThis.window = domino.createWindow()
  globalThis.document = window.document
  for (const collection of [document.createElement('div').children, document.createElement('div').classList]) {
    const proto = Object.getPrototypeOf(collection)
    if (!proto[Symbol.iterator]) Object.defineProperty(proto, Symbol.iterator, { value: Array.prototype[Symbol.iterator] })
  }
  const events = [], transactions = [], unmounts = []
  const props = vue.reactive({ content: '', active: true, visible: false, readonly: false, sourceLinesActive: true, ...options })
  const scopedModules = { ...modules, vue: { ...vue, onMounted() {}, onBeforeUnmount: callback => unmounts.push(callback) } }
  const component = factory(scopedModules)
  const scope = vue.effectScope()
  let exposed
  const setup = scope.run(() => component.setup(props, { expose: value => { exposed = value }, emit: (...args) => events.push(args) }))
  const schema = getSchema([StarterKit, MathInline, MathBlock, Details, Summary, Callout, setup.InlineImage])
  const initial = schema.node('doc', null, [schema.node('paragraph', null, schema.text('原始笔记'))])
  let state = EditorState.create({ schema, doc: initial, selection: TextSelection.create(initial, 3), plugins: [history()] })
  const editor = { isDestroyed: false, get schema() { return schema }, get state() { return state },
    setEditable(value) { this.isEditable = value },
    getHTML() {
      const box = document.createElement('div')
      box.appendChild(DOMSerializer.fromSchema(schema).serializeFragment(state.doc.content, { document }))
      return box.innerHTML
    },
    view: { composing: false, get state() { return state }, hasFocus: () => false, focus() {},
      dispatch(transaction) { transaction.doc.check(); transactions.push(transaction); state = state.apply(transaction) } },
  }
  setup.editor.value = editor
  return { props, editor, setup, exposed, events, transactions,
    cleanup() { setup.editor.value = null; unmounts.forEach(callback => callback()); scope.stop(); globalThis.document = previousDocument; globalThis.window = previousWindow },
  }
}

test('the exposed AI batch API works with hidden preview and preserves an independent undo event', () => {
  const h = harness()
  try {
    const original = h.editor.state.doc
    const markdown = '原始笔记\n\n$$\n\\begin{aligned}\nx &= y + 1\\\\\nz &= x^2\n\\end{aligned}\n$$\n\n补充正文'
    assert.equal(h.exposed.applyMarkdownChange(markdown), true)
    assert.equal(undoDepth(h.editor.state), 1)
    assert.equal(h.transactions.filter(transaction => transaction.docChanged).length, 1)
    assert.deepEqual(h.events.filter(([event]) => event === 'update'), [['update', markdown]])
    assert.equal(h.exposed.flushContent(markdown), markdown)
    assert.equal(undo(h.editor.state, h.editor.view.dispatch), true)
    assert.ok(h.editor.state.doc.eq(original))
  } finally { h.cleanup() }
})

test('cursor insertion uses the stored caret, emits the new source and preserves surrounding text', () => {
  const h = harness()
  try {
    assert.equal(h.exposed.insertMarkdownAtCursor('新内容'), true)
    assert.equal(h.editor.state.doc.textContent, '原始新内容笔记')
    assert.ok(h.events.some(([event, value]) => event === 'update' && value.includes('原始新内容笔记')))
    assert.equal(undoDepth(h.editor.state), 1)
  } finally { h.cleanup() }
})

test('inactive, read-only and composing editors reject both mutation APIs without any dispatch', () => {
  for (const options of [{ active: false }, { readonly: true }, { composing: true }]) {
    const h = harness(options)
    h.editor.view.composing = Boolean(options.composing)
    try {
      assert.equal(h.exposed.applyMarkdownChange('改动'), false)
      assert.equal(h.exposed.insertMarkdownAtCursor('插入'), false)
      assert.equal(h.transactions.length, 0)
      assert.equal(h.events.length, 0)
      assert.equal(h.editor.state.doc.textContent, '原始笔记')
    } finally { h.cleanup() }
  }
})

test('ordinary queued source synchronization is excluded from preview undo history', () => {
  const h = harness({ content: '初次同步' })
  let resets = 0
  h.editor.chain = () => {
    let transaction = h.editor.state.tr, html
    const chain = {
      command(operation) { operation({ tr: transaction }); return chain },
      setContent(value) { html = value; return chain },
      run() {
        resets++
        const box = document.createElement('div')
        box.innerHTML = html
        const next = DOMParser.fromSchema(h.editor.schema).parse(box)
        h.editor.view.dispatch(transaction.replaceWith(0, transaction.doc.content.size, next.content))
        return true
      },
    }
    return chain
  }
  try {
    // flushContent(current) handles a parent source update before Vue patches props.
    assert.equal(h.exposed.flushContent('最新源码'), '最新源码')
    h.setup.externalSync.setAvailable(true)
    assert.equal(resets, 1)
    assert.equal(h.editor.state.doc.textContent, '最新源码')
    assert.equal(undoDepth(h.editor.state), 0)
  } finally { h.cleanup() }
})

test('a formula dialog follows a mapped selection after focus moves, and cancel restores selection without editing', () => {
  const h = harness({ visible: true })
  try {
    const { editor, setup, exposed } = h
    const dispatch = editor.view.dispatch
    editor.view.dispatch = transaction => { dispatch(transaction); setup.handleTransaction({ transaction }) }
    let focused = 0
    editor.view.focus = () => { focused++ }
    const select = (from, to = from) => editor.view.dispatch(editor.state.tr.setSelection(TextSelection.create(editor.state.doc, from, to)))
    select(4, 2)
    const target = exposed.captureToolbarTarget()
    assert.equal(target.selectedText, '始笔')
    assert.equal(exposed.toolbarState().hasSelection, true)
    select(1)
    editor.view.dispatch(editor.state.tr.insertText('前'))
    assert.equal(target.valid, true)
    const before = editor.state.doc
    assert.equal(target.insertMath('x^2', false), true)
    assert.equal(target.valid, false)
    assert.equal(editor.state.doc.firstChild.child(0).text, '前原始笔')
    assert.equal(editor.state.doc.firstChild.child(1).attrs.tex, 'x^2')
    assert.equal(editor.state.doc.firstChild.child(2).text, '记')
    assert.ok(h.events.some(([event]) => event === 'toolbar-change'))
    assert.equal(focused, 1)
    assert.equal(undo(editor.state, editor.view.dispatch), true)
    assert.ok(editor.state.doc.eq(before))
    assert.equal(exposed.toolbarState().canRedo, true)
    const cancel = exposed.captureToolbarTarget()
    select(1)
    assert.equal(cancel.restore(), true)
    assert.equal(editor.state.selection.anchor, 5)
    assert.equal(editor.state.selection.head, 3)
    assert.equal(focused, 2)
    assert.equal(cancel.restore(), false)
    assert.equal(exposed.toolbarState().canRedo, true)
  } finally { h.cleanup() }
})

test('an old dialog cannot insert a formula or restore focus after switching notes', async () => {
  const h = harness({ visible: true })
  try {
    const first = h.exposed.captureToolbarTarget()
    const second = h.exposed.captureToolbarTarget()
    h.props.active = false
    await vue.nextTick()
    assert.equal(h.exposed.toolbarState(), null)
    h.props.active = true
    await vue.nextTick()
    assert.equal(first.valid, false)
    assert.equal(first.insertMath('x', true), false)
    assert.equal(second.restore(), false)
    assert.equal(h.transactions.length, 0)
  } finally { h.cleanup() }
})

test('captured link editing and removal use the entire original link range after the caret moves', () => {
  const h = harness({ visible: true })
  try {
    const { editor, exposed } = h
    const select = (from, to = from) => editor.view.dispatch(editor.state.tr.setSelection(TextSelection.create(editor.state.doc, from, to)))
    select(2, 4)
    assert.equal(exposed.runTool('noteLink', { href: '/notes/2', text: '始笔' }), true)
    select(3)
    const target = exposed.captureToolbarTarget()
    assert.deepEqual(target.link, { href: '/notes/2', text: '始笔' })
    select(1)
    assert.equal(target.runTool('noteLink', { href: '/notes/3', text: '链接' }), true)
    assert.equal(editor.state.doc.textContent, '原链接记')
    select(3)
    const updated = exposed.captureToolbarTarget()
    assert.deepEqual(updated.link, { href: '/notes/3', text: '链接' })
    select(5)
    assert.equal(updated.runTool('unlink'), true)
    assert.equal(editor.state.doc.firstChild.firstChild.text, '原链接记')
  } finally { h.cleanup() }
})

test('editing an existing formula keeps the original display mode and is one independently undoable change', async () => {
  for (const display of [false, true]) {
    const h = harness({ visible: true })
    try {
      const { editor, setup } = h
      assert.equal(h.exposed.insertMath('x', display), true)
      const before = editor.state.doc
      let pos
      before.descendants((node, offset) => { if (node.type.name === (display ? 'mathBlock' : 'mathInline')) pos = offset })
      assert.equal(setup.openNodeEditor(editor.view, before.nodeAt(pos), pos), true)
      assert.equal(setup.formulaVisible.value, true)
      assert.equal(setup.saveNodeProperty({ tex: 'x + y', display: !display }), true)
      assert.equal(editor.state.doc.nodeAt(pos).attrs.tex, 'x + y')
      assert.equal(editor.state.doc.nodeAt(pos).type, before.nodeAt(pos).type)
      assert.equal(undo(editor.state, editor.view.dispatch), true)
      assert.ok(editor.state.doc.eq(before))
      assert.equal(setup.openNodeEditor(editor.view, before.nodeAt(pos), pos), true)
      h.props.active = false
      await vue.nextTick()
      assert.equal(setup.formulaVisible.value, false)
      assert.equal(setup.saveNodeProperty({ tex: 'stale' }), false)
      assert.ok(editor.state.doc.eq(before))
    } finally { h.cleanup() }
  }
})

test('edited image alt, summary title and callout type round-trip through saved Markdown', () => {
  const cases = [
    ['image', { src: '/example.png', alt: '' }, 'image', 'alt', '图片 [A] *'],
    ['details', { title: '初始标题' }, 'summary', 'title', '更新 <例子>'],
    ['callout', { type: 'warning' }, 'callout', 'type', 'success'],
  ]
  for (const [tool, arg, name, key, value] of cases) {
    const h = harness({ visible: true })
    try {
      const { editor, setup } = h
      assert.equal(h.exposed.runTool(tool, arg), true)
      const before = editor.state.doc
      let pos
      before.descendants((node, offset) => { if (node.type.name === name) pos = offset })
      assert.equal(setup.openNodeEditor(editor.view, before.nodeAt(pos), pos), true)
      setup.propertyValue.value = value
      assert.equal(setup.saveNodeProperty(name === 'callout' ? { type: value, title: '任务 <A> & "B"' } : undefined), true)
      const markdown = previewHtmlToMd(editor.getHTML())
      const reopened = setup.parseMarkdownDocument(markdown)
      let edited
      reopened.descendants(node => { if (node.type.name === name) edited = node })
      assert.equal(edited?.attrs[key], value, markdown)
      if (name === 'callout') assert.equal(edited.attrs.title, '任务 <A> & "B"')
      assert.equal(reopened.textContent, before.textContent)
      assert.equal(undo(editor.state, editor.view.dispatch), true)
      assert.ok(editor.state.doc.eq(before))
    } finally { h.cleanup() }
  }
})

test('callout header double click and F2 edit both properties without touching the body or its selection', () => {
  const h = harness({ visible: true })
  try {
    const { editor, setup } = h
    const { view } = editor
    view.dispatch(editor.state.tr.setSelection(TextSelection.create(editor.state.doc, 1, 5)))
    assert.equal(h.exposed.runTool('callout', { type: 'info', title: '  标题示例  ' }), true)
    const before = editor.state.doc
    assert.equal(before.firstChild.attrs.title, '标题示例')
    view.dispatch(editor.state.tr.setSelection(TextSelection.create(before, 2, 4)))
    const selected = editor.state.selection
    const host = document.createElement('div')
    host.innerHTML = editor.getHTML()
    const el = host.firstElementChild
    assert.equal(el.getAttribute('aria-label'), '标题示例')
    assert.equal(el.getAttribute('role'), 'note')
    assert.equal(el.getAttribute('data-callout-title'), '标题示例')
    el.firstElementChild.getBoundingClientRect = () => ({ top: 40 })
    view.posAtDOM = target => target === el ? 1 : -1
    view.nodeDOM = pos => pos === 0 ? el : null
    const event = { target: el, clientY: 15, preventDefault() { this.defaultPrevented = true } }
    assert.equal(setup.openNodeEditor(view, before.firstChild, 0, { detail: 2 }), false)
    assert.equal(setup.editCalloutHeading(view, { ...event, target: el.firstElementChild }), false)
    assert.equal(setup.editCalloutHeading(view, { ...event, clientY: 41 }), false)
    assert.equal(setup.editCalloutHeading(view, event), true)
    assert.equal(event.defaultPrevented, true)
    assert.equal(setup.propertyVisible.value, true)
    assert.equal(setup.saveNodeProperty({ type: 'unknown', title: '拒绝' }), false)
    assert.equal(setup.saveNodeProperty({ type: 'warning', title: '新的\r\n标题' }), true)
    const after = editor.state.doc.firstChild
    assert.equal(after.attrs.type, 'warning')
    assert.equal(after.attrs.title, '新的 标题')
    assert.ok(after.content.eq(before.firstChild.content))
    assert.ok(editor.state.selection.eq(selected))
    assert.equal(undoDepth(editor.state), 2)
    assert.equal(undo(editor.state, view.dispatch), true)
    assert.ok(editor.state.doc.eq(before))
    view.dispatch(editor.state.tr.setSelection(NodeSelection.create(editor.state.doc, 0)))
    assert.equal(setup.editAtSelection(view, { key: 'F2' }), true)
    assert.equal(setup.saveNodeProperty({ type: 'info', title: ' ' }), true)
    assert.equal(editor.state.selection.node, editor.state.doc.firstChild)
    assert.equal(setup.editAtSelection(view, { key: 'F2' }), true)
    assert.equal(setup.saveNodeProperty({ type: 'info', title: '' }), true)
    assert.equal(undoDepth(editor.state), 2)
    host.innerHTML = editor.getHTML()
    assert.equal(host.firstElementChild.getAttribute('aria-label'), '说明')
    assert.equal(host.firstElementChild.hasAttribute('data-callout-title'), false)
    const markdown = previewHtmlToMd(editor.getHTML())
    assert.match(markdown, /^:::info\n/)
    assert.equal(setup.parseMarkdownDocument(markdown).firstChild.attrs.title, '')
  } finally { h.cleanup() }
})

test('callout dialog rejects changes after target replacement, read-only mode or tab deactivation', async () => {
  const h = harness({ visible: true })
  try {
    const { editor, setup } = h
    const { view } = editor
    view.dispatch(editor.state.tr.setSelection(TextSelection.create(editor.state.doc, 1, 5)))
    assert.ok(h.exposed.runTool('callout', { title: '标题甲' }))
    const edit = () => setup.openNodeEditor(view, editor.state.doc.firstChild, 0)
    const save = () => setup.saveNodeProperty({ type: 'warning', title: '过期修改' })
    assert.ok(edit())
    view.dispatch(editor.state.tr.setNodeMarkup(0, undefined, { type: 'tip', title: '标题乙' }))
    assert.equal(save(), false)
    assert.ok(edit())
    h.props.readonly = true
    await vue.nextTick()
    assert.equal(edit(), false)
    assert.equal(save(), false)
    h.props.readonly = false
    await vue.nextTick()
    assert.ok(edit())
    h.props.active = false
    await vue.nextTick()
    assert.equal(setup.propertyVisible.value, false)
    assert.equal(save(), false)
    assert.equal(editor.state.doc.firstChild.attrs.title, '标题乙')
  } finally { h.cleanup() }
})

test('a disclosure ignores only its own native open-state changes, never content or selection', () => {
  const h = harness({ visible: true })
  try {
    const makeView = Details.config.addNodeView()
    const view = makeView({ HTMLAttributes: { 'data-line': '3' } })
    assert.equal(view.dom, view.contentDOM)
    assert.equal(view.dom.tagName, 'DETAILS')
    assert.equal(view.dom.getAttribute('data-line'), '3')
    const toggle = { type: 'attributes', attributeName: 'open', target: view.dom }
    assert.equal(view.ignoreMutation(toggle), true)
    assert.equal(view.ignoreMutation({ ...toggle, target: document.createElement('details') }), false)
    assert.equal(view.ignoreMutation({ ...toggle, attributeName: 'data-line' }), false)
    for (const type of ['selection', 'childList', 'characterData']) assert.equal(view.ignoreMutation({ type, target: view.dom }), false)
  } finally { h.cleanup() }
})

test('separate summary clicks stay native while a double-click or F2 edits the title', () => {
  const h = harness({ visible: true })
  try {
    const { editor, setup } = h
    assert.equal(h.exposed.runTool('details', { title: '折叠示例' }), true)
    const before = editor.state.doc
    let pos
    before.descendants((node, offset) => { if (node.type.name === 'summary') pos = offset })
    assert.equal(setup.openNodeEditor(editor.view, before.nodeAt(pos), pos, { detail: 1 }), false)
    assert.equal(setup.propertyVisible.value, false)
    assert.equal(setup.openNodeEditor(editor.view, before.nodeAt(pos), pos, { detail: 2 }), true)
    assert.equal(setup.propertyValue.value, '折叠示例')
    setup.closeNodeEditor()
    assert.equal(setup.editAtSelection(editor.view, { key: 'F2' }), true)
    assert.equal(setup.propertyValue.value, '折叠示例')
    assert.equal(undoDepth(editor.state), 1)
  } finally { h.cleanup() }
})
