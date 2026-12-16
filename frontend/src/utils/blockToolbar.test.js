import assert from 'node:assert/strict'
import test from 'node:test'
import { Schema } from '@tiptap/pm/model'
import { AllSelection, EditorState, NodeSelection, TextSelection } from '@tiptap/pm/state'
import { history, undo } from '@tiptap/pm/history'
import { applyBlockFormat, readBlockToolbarState, runBlockTool, selectedBlockLink } from './blockToolbar.js'
import { DEFAULT_FLOWCHART_SOURCE } from './flowchart.js'

const meta = { blockId: { default: null }, dataLine: { default: null }, textAlign: { default: null }, indent: { default: 0 } }
const schema = new Schema({
  nodes: {
    doc: { content: 'block+' },
    paragraph: { group: 'block', content: 'inline*', attrs: meta },
    heading: { group: 'block', content: 'inline*', attrs: { ...meta, level: { default: 2 } } },
    blockquote: { group: 'block', content: 'block+' },
    callout: { group: 'block', content: 'block+', attrs: { type: { default: 'tip' }, title: { default: '' } } },
    details: { group: 'block', content: 'summary block*' },
    summary: { group: 'block', atom: true, attrs: { title: { default: '' } } },
    bulletList: { group: 'block', content: 'listItem+' },
    orderedList: { group: 'block', content: 'listItem+', attrs: { start: { default: 1 } } },
    listItem: { content: 'paragraph block*' },
    taskList: { group: 'block', content: 'taskItem+' },
    taskItem: { content: 'paragraph block*', attrs: { checked: { default: false } } },
    codeBlock: { group: 'block', atom: true, attrs: { code: { default: '' }, language: { default: null } } },
    horizontalRule: { group: 'block', atom: true },
    table: { group: 'block', content: 'tableRow+' },
    tableRow: { content: '(tableHeader|tableCell)+' },
    tableHeader: { content: 'block+' },
    tableCell: { content: 'block+' },
    image: { inline: true, group: 'inline', atom: true, attrs: { src: {}, alt: { default: null } } },
    mathInline: { inline: true, group: 'inline', atom: true, attrs: { tex: {} } },
    mathBlock: { group: 'block', atom: true, attrs: { tex: {} } },
    hardBreak: { inline: true, group: 'inline' },
    text: { group: 'inline' },
  },
  marks: {
    bold: {}, italic: {}, underline: {}, strike: {}, code: { excludes: '_' },
    link: { attrs: { href: {} } }, fontStyle: { attrs: { style: { default: '' } } },
    superscript: {}, subscript: {}, highlight: {},
  },
})
const text = (value, marks = []) => value ? schema.text(value, marks) : null
const p = (value, attrs, marks) => schema.node('paragraph', attrs, text(value, marks))
const doc = (...nodes) => schema.node('doc', null, nodes)
const item = (...nodes) => schema.node('listItem', null, nodes)
function harness(content, from = 1, to = from, nodeSelection = false) {
  let state = EditorState.create({ schema, doc: content, selection: nodeSelection ? NodeSelection.create(content, from) : TextSelection.create(content, from, to), plugins: [history()] })
  const transactions = []
  const editor = {
    get state() { return state }, schema,
    view: { dispatch(tr) { tr.doc.check(); transactions.push(tr); state = state.apply(tr) } },
  }
  return { editor, transactions }
}
function types(node) { return Array.from({ length: node.childCount }, (_, i) => node.child(i).type.name) }
function undoOnce(editor, before) {
  assert.equal(undo(editor.state, tr => editor.view.dispatch(tr)), true)
  assert.equal(editor.state.doc.eq(before), true)
}

test('block insertion at paragraph start, middle and end uses the cursor and keeps later blocks', () => {
  for (const at of [1, 3, 5]) {
    const bold = schema.marks.bold.create()
    const original = doc(p('ABCD', { blockId: 'block-original', indent: 2 }, [bold]), p('Later'))
    const { editor, transactions } = harness(original, at)
    assert.equal(runBlockTool(editor, 'codeBlock', 'javascript'), true)
    assert.equal(transactions.filter(tr => tr.docChanged).length, 1)
    const nodes = Array.from({ length: editor.state.doc.childCount }, (_, i) => editor.state.doc.child(i))
    const codeIndex = nodes.findIndex(node => node.type.name === 'codeBlock')
    assert.notEqual(codeIndex, -1)
    assert.equal(nodes[codeIndex].attrs.language, 'javascript')
    assert.equal(nodes[codeIndex].attrs.code, '')
    assert.equal(nodes.slice(0, codeIndex).map(node => node.textContent).join(''), 'ABCD'.slice(0, at - 1))
    assert.equal(nodes.slice(codeIndex + 1, -1).map(node => node.textContent).join(''), 'ABCD'.slice(at - 1))
    assert.equal(nodes.at(-1).textContent, 'Later')
    const ids = nodes.filter(node => node.attrs.blockId === 'block-original')
    assert.equal(ids.length, 1)
    for (const node of nodes.filter(node => node.isTextblock && node.textContent !== 'Later')) {
      assert.equal(node.attrs.indent, 2)
      if (node.firstChild) assert.equal(node.firstChild.marks[0].type.name, 'bold')
    }
    assert.equal(editor.state.selection.node.type.name, 'codeBlock')
    undoOnce(editor, original)
  }
})

test('block insertion replaces a selected range and preserves marked prefixes and suffixes', () => {
  const bold = schema.marks.bold.create()
  const original = doc(p('ABCDEF', null, [bold]), p('Later'))
  const { editor, transactions } = harness(original, 3, 5)
  assert.equal(runBlockTool(editor, 'codeBlock', 'python'), true)
  assert.deepEqual(types(editor.state.doc), ['paragraph', 'codeBlock', 'paragraph', 'paragraph'])
  assert.equal(editor.state.doc.child(0).textContent, 'AB')
  assert.equal(editor.state.doc.child(1).attrs.code, 'CD')
  assert.equal(editor.state.doc.child(2).textContent, 'EF')
  assert.equal(editor.state.doc.child(2).firstChild.marks[0].type.name, 'bold')
  assert.equal(transactions.filter(tr => tr.docChanged).length, 1)
  undoOnce(editor, original)
})

test('flowchart insertion uses the current caret, preserves marked text and is undone in one step', () => {
  for (const at of [1, 3, 5]) {
    const bold = schema.marks.bold.create()
    const original = doc(p('ABCD', { blockId: 'flowchart-paragraph' }, [bold]), p('Later'))
    const { editor, transactions } = harness(original, at)
    assert.equal(runBlockTool(editor, 'flowchart'), true)
    assert.equal(transactions.filter(tr => tr.docChanged).length, 1)
    const nodes = Array.from({ length: editor.state.doc.childCount }, (_, i) => editor.state.doc.child(i))
    const index = nodes.findIndex(node => node.type.name === 'codeBlock')
    assert.equal(nodes[index].attrs.language, 'mermaid')
    assert.equal(nodes[index].attrs.code, DEFAULT_FLOWCHART_SOURCE)
    assert.equal(nodes.slice(0, index).map(node => node.textContent).join(''), 'ABCD'.slice(0, at - 1))
    assert.equal(nodes.slice(index + 1, -1).map(node => node.textContent).join(''), 'ABCD'.slice(at - 1))
    assert.equal(nodes.at(-1).textContent, 'Later')
    for (const node of nodes.filter(node => node.isTextblock && node.textContent !== 'Later')) {
      if (node.firstChild) assert.equal(node.firstChild.marks[0].type.name, 'bold')
    }
    assert.equal(editor.state.selection.node.attrs.language, 'mermaid')
    undoOnce(editor, original)
    assert.equal(editor.state.selection.from, at)
    assert.equal(editor.state.selection.to, at)
    assert.equal(undo(editor.state, tr => editor.view.dispatch(tr)), false)
  }
})

test('HTML demos insert an editable HTML code node and only replace text on explicit conversion', () => {
  const original = doc(p('ABCDEF'), p('Later'))
  const source = '  <style>p {color: red}</style>\n<p>demo &amp; test</p>\n'
  for (const replaceSelection of [undefined, true]) {
    const { editor, transactions } = harness(original, 3, 5)
    assert.equal(runBlockTool(editor, 'htmlDemo', { source, replaceSelection }), true)
    assert.deepEqual(types(editor.state.doc), ['paragraph', 'codeBlock', 'paragraph', 'paragraph'])
    assert.equal(editor.state.doc.firstChild.textContent, replaceSelection ? 'AB' : 'ABCD')
    assert.equal(editor.state.doc.child(1).attrs.language, 'html')
    assert.equal(editor.state.doc.child(1).attrs.code, source)
    assert.equal(editor.state.doc.child(2).textContent, 'EF')
    assert.equal(editor.state.doc.lastChild.textContent, 'Later')
    assert.equal(transactions.filter(tr => tr.docChanged).length, 1)
    undoOnce(editor, original)
    assert.equal(editor.state.selection.from, 3)
    assert.equal(editor.state.selection.to, 5)
  }
})

test('HTML demos reject blank input and conversion of existing objects or empty selections', () => {
  const original = doc(schema.node('codeBlock', { language: 'js', code: 'demo()' }), p('Later'))
  for (const { editor, transactions } of [harness(original, 0, 0, true), harness(original, 2)]) {
    assert.equal(runBlockTool(editor, 'htmlDemo', { source: '  ' }), false)
    assert.equal(runBlockTool(editor, 'htmlDemo', { source: '<p>demo</p>', replaceSelection: true }), false)
    assert.equal(transactions.length, 0)
  }
})

test('flowcharts follow the selection and keep another editor draft intact', () => {
  const original = doc(p('ABCDEF'), p('Later'))
  const { editor, transactions } = harness(original, 3, 5)
  const other = harness(doc(p('Independent draft'))).editor
  const otherBefore = other.state
  assert.equal(runBlockTool(editor, 'flowchart'), true)
  assert.deepEqual(types(editor.state.doc), ['paragraph', 'codeBlock', 'paragraph', 'paragraph'])
  assert.equal(editor.state.doc.child(0).textContent, 'ABCD')
  assert.equal(editor.state.doc.child(1).attrs.code, DEFAULT_FLOWCHART_SOURCE)
  assert.equal(editor.state.doc.child(2).textContent, 'EF')
  assert.equal(editor.state.doc.lastChild.textContent, 'Later')
  assert.equal(other.state, otherBefore)
  assert.equal(transactions.filter(tr => tr.docChanged).length, 1)
  undoOnce(editor, original)
  assert.equal(editor.state.selection.from, 3)
  assert.equal(editor.state.selection.to, 5)
})

test('a flowchart inserted from an existing code node keeps that code and its following paragraph', () => {
  const original = doc(schema.node('codeBlock', { language: 'js', code: 'keepSynthetic()' }), p('Later'))
  const { editor } = harness(original, 0, 0, true)
  assert.equal(runBlockTool(editor, 'flowchart'), true)
  assert.deepEqual(types(editor.state.doc), ['codeBlock', 'codeBlock', 'paragraph'])
  assert.equal(editor.state.doc.firstChild.attrs.code, 'keepSynthetic()')
  assert.equal(editor.state.doc.child(1).attrs.code, DEFAULT_FLOWCHART_SOURCE)
  assert.equal(editor.state.doc.child(1).attrs.language, 'mermaid')
  assert.equal(editor.state.doc.lastChild.textContent, 'Later')
  undoOnce(editor, original)
})

test('details, callout and todo keep selected inline formatting in their editable body', () => {
  for (const name of ['details', 'callout', 'todo']) {
    const italic = schema.marks.italic.create()
    const original = doc(p('ABCDEF', null, [italic]))
    const { editor } = harness(original, 3, 5)
    assert.equal(runBlockTool(editor, name), true)
    const inserted = editor.state.doc.child(1)
    const body = name === 'details' ? inserted.child(1) : name === 'todo' ? inserted.firstChild.firstChild : inserted.firstChild
    assert.equal(body.textContent, 'CD')
    assert.equal(body.firstChild.marks[0].type.name, 'italic')
    assert.equal(editor.state.selection.$from.parent.type.name, 'paragraph')
    if (name === 'details') assert.equal(inserted.firstChild.attrs.title, '点击展开')
    if (name === 'todo') assert.equal(inserted.firstChild.attrs.checked, false)
    undoOnce(editor, original)
  }
})

test('a table inserted in a paragraph is a 2x2 model block with its cursor in the first cell', () => {
  const original = doc(p('ABCD'), p('Later'))
  const { editor } = harness(original, 3)
  assert.equal(runBlockTool(editor, 'table'), true)
  assert.deepEqual(types(editor.state.doc), ['paragraph', 'table', 'paragraph', 'paragraph'])
  const table = editor.state.doc.child(1)
  assert.equal(table.childCount, 2)
  assert.equal(table.firstChild.childCount, 2)
  assert.equal(table.firstChild.firstChild.type.name, 'tableHeader')
  assert.equal(table.firstChild.firstChild.textContent, '列A')
  assert.equal(editor.state.selection.$from.node(1).type.name, 'table')
  undoOnce(editor, original)
})

test('inserting into a list or table cell retains the container and its adjacent content', () => {
  const list = schema.node('bulletList', null, [item(p('ABCD')), item(p('Next item'))])
  const cell = schema.node('tableCell', null, p('ABCD'))
  const table = schema.node('table', null, schema.node('tableRow', null, [cell, schema.node('tableCell', null, p('Other cell'))]))
  for (const original of [doc(list, p('Later')), doc(table, p('Later'))]) {
    let cursor
    original.descendants((node, pos) => { if (node.isTextblock && node.textContent === 'ABCD') cursor = pos + 3 })
    const { editor } = harness(original, cursor)
    assert.equal(runBlockTool(editor, 'hr'), true)
    assert.equal(editor.state.doc.firstChild.type.name, original.firstChild.type.name)
    assert.equal(editor.state.doc.textContent, original.textContent)
    assert.equal(editor.state.doc.lastChild.textContent, 'Later')
    let rules = 0
    editor.state.doc.descendants(node => { if (node.type.name === 'horizontalRule') rules++ })
    assert.equal(rules, 1)
    undoOnce(editor, original)
  }
})

test('a selected code atom is retained when another block is inserted at its boundary', () => {
  const code = schema.node('codeBlock', { code: 'keep()', language: 'python' })
  const original = doc(code, p('Later'))
  const { editor } = harness(original, 0, 0, true)
  assert.equal(runBlockTool(editor, 'table'), true)
  assert.deepEqual(types(editor.state.doc), ['codeBlock', 'table', 'paragraph'])
  assert.equal(editor.state.doc.firstChild.eq(code), true)
  undoOnce(editor, original)
  for (const name of ['inlineCode', 'link', 'image', 'bold']) assert.equal(runBlockTool(editor, name, 'https://example.com'), false)
  assert.equal(applyBlockFormat(editor, { kind: 'color', value: '#f00' }), false)
  assert.equal(editor.state.doc.eq(original), true)
})

test('images follow selected text, links wrap it, and both insert at an empty cursor', () => {
  for (const [from, to] of [[3, 3], [3, 5]]) {
    const original = doc(p('ABCDEF'), p('Later'))
    const { editor } = harness(original, from, to)
    assert.equal(runBlockTool(editor, 'image', 'https://example.com/image.png'), true)
    assert.equal(editor.state.doc.firstChild.child(0).text, 'ABCDEF'.slice(0, to - 1))
    assert.equal(editor.state.doc.firstChild.child(1).type.name, 'image')
    assert.equal(editor.state.doc.firstChild.child(2).text, to === from ? 'CDEF' : 'EF')
    undoOnce(editor, original)
    assert.equal(runBlockTool(editor, 'link', 'https://example.com'), true)
    const linked = editor.state.doc.firstChild.child(1)
    assert.equal(linked.text, to === from ? 'https://example.com' : 'CD')
    assert.equal(linked.marks[0].attrs.href, 'https://example.com')
    undoOnce(editor, original)
  }
})

test('note links retain mixed inline formatting when the label matches selected words', () => {
  const bold = schema.marks.bold.create()
  const italic = schema.marks.italic.create()
  const font = schema.marks.fontStyle.create({ style: 'color: #f00; font-size: 18px' })
  const original = doc(schema.node('paragraph', { blockId: 'block-stable' }, [
    text('前'), text('目', [bold]), text('标', [italic, font]), text('后'),
  ]), p('Later'))
  const { editor, transactions } = harness(original, 2, 4)
  const href = '/notes/12#section=%E7%AB%A0%E8%8A%82&occurrence=2'
  assert.equal(runBlockTool(editor, 'noteLink', { href, text: '目标' }), true)
  assert.equal(transactions.filter(tr => tr.docChanged).length, 1)
  const paragraph = editor.state.doc.firstChild
  assert.equal(paragraph.textContent, '前目标后')
  assert.equal(paragraph.attrs.blockId, 'block-stable')
  assert.equal(schema.marks.bold.isInSet(paragraph.child(1).marks), bold)
  assert.equal(schema.marks.italic.isInSet(paragraph.child(2).marks), italic)
  assert.equal(schema.marks.fontStyle.isInSet(paragraph.child(2).marks), font)
  for (const index of [1, 2]) assert.equal(schema.marks.link.isInSet(paragraph.child(index).marks).attrs.href, href)
  for (const index of [0, 3]) assert.equal(schema.marks.link.isInSet(paragraph.child(index).marks), undefined)
  assert.equal(editor.state.doc.lastChild.textContent, 'Later')
  undoOnce(editor, original)
})

test('note links insert literal labels at the caret or replace a selected range and undo once', () => {
  const label = '<章节>[1] *重点* \\ “中文”'
  const href = '/notes/99#section=A%26B&occurrence=1'
  for (const [from, to] of [[3, 3], [3, 5]]) {
    const bold = schema.marks.bold.create()
    const original = doc(p('ABCDEF', null, [bold]), p('Later'))
    const { editor, transactions } = harness(original, from, to)
    assert.equal(runBlockTool(editor, 'noteLink', { href, text: label }), true)
    assert.equal(transactions.filter(tr => tr.docChanged).length, 1)
    const paragraph = editor.state.doc.firstChild
    assert.equal(paragraph.textContent, 'AB' + label + (from === to ? 'CDEF' : 'EF'))
    const inserted = paragraph.child(1)
    assert.equal(inserted.isText, true)
    assert.equal(inserted.text, label)
    assert.equal(schema.marks.link.isInSet(inserted.marks).attrs.href, href)
    assert.equal(schema.marks.bold.isInSet(inserted.marks), bold)
    assert.equal(editor.state.selection.from, from + label.length)
    assert.equal(editor.state.selection.empty, true)
    undoOnce(editor, original)
    assert.equal(editor.state.selection.from, from)
    assert.equal(editor.state.selection.to, to)
  }
})

test('note links use selected words or their href as fallback and reject unsafe targets without editing', () => {
  const original = doc(p('ABCD'))
  for (const [from, to, expected] of [[2, 4, 'BC'], [3, 3, '/notes/12']]) {
    const { editor } = harness(original, from, to)
    assert.equal(runBlockTool(editor, 'noteLink', { href: '/notes/12', text: '' }), true)
    const linked = editor.state.doc.firstChild.child(1)
    assert.equal(linked.text, expected)
    assert.equal(schema.marks.link.isInSet(linked.marks).attrs.href, '/notes/12')
    undoOnce(editor, original)
  }
  const { editor, transactions } = harness(original, 2, 4)
  for (const href of ['', 'javascript:alert(1)', 'data:text/html,<b>x</b>', '//example.com', '/notes/\n12', '/notes\\12']) {
    assert.equal(runBlockTool(editor, 'noteLink', { href, text: '目标' }), false, href)
  }
  const atom = harness(doc(schema.node('codeBlock', { code: 'keep()' }), p('Later')), 0, 0, true)
  assert.equal(runBlockTool(atom.editor, 'noteLink', { href: '/notes/12', text: '目标' }), false)
  assert.equal(transactions.length, 0)
  assert.equal(editor.state.doc.eq(original), true)
  assert.equal(atom.transactions.length, 0)
})

test('marks and font settings target only the current selection and retain other font styles', () => {
  const font = schema.marks.fontStyle.create({ style: 'font-size: 18px; background-color: #fff' })
  const original = doc(p('ABCDEF', null, [font]))
  const { editor } = harness(original, 3, 5)
  assert.equal(runBlockTool(editor, 'bold'), true)
  assert.equal(editor.state.doc.firstChild.child(1).text, 'CD')
  assert.equal(applyBlockFormat(editor, { kind: 'color', value: '#f00' }), true)
  const marks = editor.state.doc.firstChild.child(1).marks
  assert.equal(schema.marks.bold.isInSet(marks).type.name, 'bold')
  assert.equal(schema.marks.fontStyle.isInSet(marks).attrs.style, 'font-size: 18px; background-color: #fff; color: #f00')
  assert.equal(applyBlockFormat(editor, { kind: 'clear' }), true)
  assert.equal(editor.state.doc.firstChild.child(1).marks.length, 0)
  assert.deepEqual(editor.state.doc.firstChild.child(0).marks, [font])
})

test('empty caret font settings use stored marks and upper/lower scripts exclude each other', () => {
  const original = doc(p('ABCD'))
  const { editor } = harness(original, 3)
  assert.equal(applyBlockFormat(editor, { kind: 'size', value: 20 }), true)
  assert.equal(editor.state.doc.eq(original), true)
  assert.equal(editor.state.storedMarks[0].attrs.style, 'font-size: 20px')
  assert.equal(applyBlockFormat(editor, { kind: 'sup' }), true)
  assert.equal(applyBlockFormat(editor, { kind: 'sub' }), true)
  assert.equal(Boolean(schema.marks.superscript.isInSet(editor.state.storedMarks)), false)
  assert.equal(Boolean(schema.marks.subscript.isInSet(editor.state.storedMarks)), true)
})

test('paragraph formats and alignment preserve identity and do not affect adjacent blocks', () => {
  const original = doc(p('ABCD', { blockId: 'block-stable' }), p('Later'))
  const { editor } = harness(original, 3)
  assert.equal(applyBlockFormat(editor, { kind: 'align', value: 'center' }), true)
  assert.equal(editor.state.doc.firstChild.attrs.textAlign, 'center')
  assert.equal(editor.state.doc.child(1).attrs.textAlign, null)
  assert.equal(runBlockTool(editor, 'h3'), true)
  assert.equal(editor.state.doc.firstChild.type.name, 'heading')
  assert.equal(editor.state.doc.firstChild.attrs.level, 3)
  // Schema-level block changes should preserve the paragraph's permanent link.
  assert.equal(editor.state.doc.firstChild.attrs.blockId, 'block-stable')
  assert.equal(applyBlockFormat(editor, { kind: 'align', value: 'left' }), true)
  assert.equal(editor.state.doc.firstChild.attrs.textAlign, null)
})

test('unknown tools and absent schema nodes reject rather than falling back to document end', () => {
  const original = doc(p('ABCD'), p('Later'))
  const { editor, transactions } = harness(original, 3)
  assert.equal(runBlockTool(editor, 'unknown'), false)
  assert.equal(runBlockTool(editor, 'link', 'javascript:alert(1)'), false)
  assert.equal(runBlockTool(editor, 'image', ''), false)
  assert.equal(applyBlockFormat(editor, { kind: 'size', value: NaN }), false)
  assert.equal(transactions.length, 0)
  assert.equal(editor.state.doc.eq(original), true)
})

test('successive toolbar insertions are separate undo actions', () => {
  const original = doc(p('ABCD'))
  const { editor } = harness(original, 3)
  assert.equal(runBlockTool(editor, 'table'), true)
  const afterTable = editor.state.doc
  assert.equal(runBlockTool(editor, 'codeBlock', 'java'), true)
  undoOnce(editor, afterTable)
  undoOnce(editor, original)
})

test('toolbar reads caret marks, mixed ranges, container types and undo availability from this editor', () => {
  const bold = schema.marks.bold.create()
  const font = schema.marks.fontStyle.create({ style: 'color: #a34; font-size: 18px' })
  const original = doc(
    schema.node('heading', { level: 3, textAlign: 'center' }, text('AB', [bold, font])),
    schema.node('orderedList', null, item(p('CD'))),
  )
  const { editor } = harness(original, 2)
  const at = readBlockToolbarState(editor)
  assert.equal(at.para, 'h3')
  assert.equal(at.align, 'center')
  assert.equal(at.list, '')
  assert.equal(at.bold, true)
  assert.equal(at.color, '#a34')
  assert.equal(at.size, 18)
  assert.equal(at.hasSelection, false)
  assert.equal(at.canUndo, false)
  assert.equal(runBlockTool(editor, 'italic'), true)
  assert.equal(readBlockToolbarState(editor).italic, true)
  editor.view.dispatch(editor.state.tr.setSelection(TextSelection.create(original, 8)))
  assert.equal(readBlockToolbarState(editor).list, 'ol')
  editor.view.dispatch(editor.state.tr.setSelection(TextSelection.create(original, 1, 9)))
  const mixed = readBlockToolbarState(editor)
  for (const key of ['para', 'align', 'list', 'bold', 'color', 'size']) assert.equal(mixed[key], 'mixed', key)
  assert.equal(mixed.hasSelection, true)
  assert.equal(mixed.italic, false)
  assert.equal(runBlockTool(editor, 'bold'), true)
  assert.equal(readBlockToolbarState(editor).bold, true)
  assert.equal(readBlockToolbarState(editor).canUndo, true)
  undoOnce(editor, original)
  assert.equal(readBlockToolbarState(editor).canRedo, true)
})

test('painting and clearing affect only appearance, keeping text, links, code and math intact', () => {
  const link = schema.marks.link.create({ href: '/notes/12' })
  const code = text('CODE', [schema.marks.code.create()])
  const formula = schema.node('mathInline', { tex: 'a+b' })
  const original = doc(schema.node('paragraph', null, [
    text('AB', [link, schema.marks.italic.create(), schema.marks.highlight.create(), schema.marks.subscript.create()]),
    code, formula, text('CD'),
  ]))
  const { editor, transactions } = harness(original, 1, original.content.size - 1)
  const value = {
    color: '#123456', size: 16, bg: '', bold: true, sup: true, italic: 'mixed', underline: true,
    link: 'https://example.com/other', inlineCode: true,
  }
  assert.equal(applyBlockFormat(editor, { kind: 'paint', value }), true)
  const painted = editor.state.doc
  assert.equal(transactions.filter(tr => tr.docChanged).length, 1)
  assert.equal(painted.textContent, original.textContent)
  const paragraph = painted.firstChild
  assert.ok(paragraph.child(1).eq(code))
  assert.ok(paragraph.child(2).eq(formula))
  assert.equal(schema.marks.link.isInSet(paragraph.firstChild.marks), link)
  assert.equal(schema.marks.link.isInSet(paragraph.lastChild.marks), undefined)
  assert.ok(schema.marks.italic.isInSet(paragraph.firstChild.marks))
  assert.equal(schema.marks.italic.isInSet(paragraph.lastChild.marks), undefined)
  for (const { marks } of [paragraph.firstChild, paragraph.lastChild]) {
    for (const kind of ['bold', 'superscript', 'underline']) assert.ok(schema.marks[kind].isInSet(marks))
    for (const kind of ['subscript', 'highlight', 'code']) assert.equal(schema.marks[kind].isInSet(marks), undefined)
    assert.equal(schema.marks.fontStyle.isInSet(marks).attrs.style, 'color: #123456; font-size: 16px')
  }
  assert.equal(applyBlockFormat(editor, { kind: 'clear' }), true)
  const cleared = editor.state.doc.firstChild
  assert.deepEqual(cleared.firstChild.marks, [link])
  assert.deepEqual(cleared.lastChild.marks, [])
  assert.ok(cleared.child(1).eq(code))
  assert.ok(cleared.child(2).eq(formula))
  undoOnce(editor, painted)
  undoOnce(editor, original)
  for (const kind of ['codeBlock', 'inlineCode', 'link', 'noteLink']) assert.ok(readBlockToolbarState(editor).disabled.includes(kind))
  assert.equal(runBlockTool(editor, 'codeBlock', 'python'), false)
  assert.ok(editor.state.doc.eq(original))
})

test('font resets are independent and the last reset removes empty style marks', () => {
  const font = schema.marks.fontStyle.create({ style: 'color: #f00; font-size: 21px; background-color: #fff' })
  const { editor } = harness(doc(p('ABCD', null, [font])), 2, 4)
  for (const [kind, expected] of [['color', 'font-size: 21px; background-color: #fff'], ['size', 'background-color: #fff'], ['bg', undefined]]) {
    assert.equal(applyBlockFormat(editor, { kind, value: null }), true)
    const paragraph = editor.state.doc.firstChild
    assert.equal(schema.marks.fontStyle.isInSet(paragraph.child(1).marks)?.attrs.style, expected)
    assert.deepEqual(paragraph.firstChild.marks, [font])
    assert.deepEqual(paragraph.lastChild.marks, [font])
  }
})

test('task conversion splits paragraphs and hard breaks while retaining inline markup', () => {
  const first = schema.node('paragraph', null, [text('AB'), schema.node('hardBreak'), text('CD', [schema.marks.bold.create()])])
  const second = schema.node('paragraph', null, [text('EF'), schema.node('mathInline', { tex: 'x' })])
  const original = doc(first, second, p('Later'))
  const { editor } = harness(original, 1, first.nodeSize + second.nodeSize - 1)
  assert.equal(runBlockTool(editor, 'todo'), true)
  const tasks = editor.state.doc.firstChild
  assert.equal(tasks.type.name, 'taskList')
  assert.deepEqual(tasks.content.content.map(node => node.textContent), ['AB', 'CD', 'EF'])
  assert.equal(tasks.child(1).firstChild.firstChild.marks[0].type.name, 'bold')
  assert.equal(tasks.lastChild.firstChild.lastChild.attrs.tex, 'x')
  assert.equal(editor.state.doc.lastChild.textContent, 'Later')
  undoOnce(editor, original)
})

test('inline and display math, tables and dividers follow selected text and preserve undo selection', () => {
  const original = doc(p('ABCDEF'), p('Later'))
  for (const [name, display, type] of [['formula', false, 'mathInline'], ['formula', true, 'mathBlock'], ['table', false, 'table'], ['hr', false, 'horizontalRule']]) {
    const { editor } = harness(original, 5, 3)
    assert.equal(runBlockTool(editor, name, { tex: ' x^2 ', display }), true)
    const nodes = editor.state.doc
    const container = type === 'mathInline' ? nodes.firstChild : nodes
    assert.equal(container.child(0).textContent, 'ABCD')
    assert.equal(container.child(1).type.name, type)
    if (name === 'formula') assert.equal(container.child(1).attrs.tex, 'x^2')
    assert.equal(container.child(2).textContent, 'EF')
    assert.equal(nodes.lastChild.textContent, 'Later')
    undoOnce(editor, original)
    assert.equal(editor.state.selection.anchor, 5)
    assert.equal(editor.state.selection.head, 3)
  }
})

test('immediate typing before and after a toolbar action remains independently undoable', () => {
  const original = doc(p('ABCD'))
  const { editor } = harness(original, 3)
  editor.view.dispatch(editor.state.tr.insertText('1'))
  const typed = editor.state.doc
  assert.equal(runBlockTool(editor, 'formula', { tex: 'a+b' }), true)
  const inserted = editor.state.doc
  editor.view.dispatch(editor.state.tr.insertText('2'))
  undoOnce(editor, inserted)
  undoOnce(editor, typed)
  undoOnce(editor, original)
})

test('unavailable formatting is disabled on a code atom and read-only views reject edits', () => {
  const original = doc(schema.node('codeBlock', { code: 'example()' }), p('After'))
  const { editor } = harness(original, 0, 0, true)
  const current = readBlockToolbarState(editor)
  assert.equal(current.hasSelection, false)
  for (const key of ['color', 'clear', 'painter', 'para', 'list', 'align', 'formula', 'link', 'image']) assert.ok(current.disabled.includes(key), key)
  assert.equal(current.disabled.includes('table'), false)
  editor.isEditable = false
  assert.equal(readBlockToolbarState(editor), null)
  assert.equal(runBlockTool(editor, 'table'), false)
  assert.ok(editor.state.doc.eq(original))
})

test('reapplying identical appearance succeeds without making an undo event', () => {
  const original = doc(p('ABCD'))
  for (const [from, to] of [[2, 2], [2, 4]]) {
    const { editor, transactions } = harness(original, from, to)
    assert.equal(applyBlockFormat(editor, { kind: 'paint', value: readBlockToolbarState(editor) }), true)
    assert.equal(applyBlockFormat(editor, { kind: 'clear' }), true)
    assert.equal(applyBlockFormat(editor, { kind: 'align', value: 'left' }), true)
    assert.equal(runBlockTool(editor, 'para'), true)
    assert.equal(transactions.length, 0)
    assert.equal(readBlockToolbarState(editor).canUndo, false)
  }
})

test('select-all formatting changes text only and keeps standalone code and equations', () => {
  const original = doc(
    p('Before', null, [schema.marks.bold.create()]),
    schema.node('codeBlock', { code: 'example()' }),
    schema.node('mathBlock', { tex: 'x^2' }),
    p('After', null, [schema.marks.italic.create()]),
  )
  const { editor } = harness(original)
  editor.view.dispatch(editor.state.tr.setSelection(new AllSelection(original)))
  assert.equal(readBlockToolbarState(editor).disabled.includes('clear'), false)
  assert.equal(applyBlockFormat(editor, { kind: 'clear' }), true)
  assert.equal(editor.state.doc.firstChild.firstChild.marks.length, 0)
  assert.equal(editor.state.doc.lastChild.firstChild.marks.length, 0)
  for (const index of [1, 2]) assert.ok(editor.state.doc.child(index).eq(original.child(index)))
  undoOnce(editor, original)
})

test('headings 1–4 clear only the inline font size of complete paragraphs, including an unselected prefix', () => {
  const link = schema.marks.link.create({ href: '/notes/20' })
  const font = schema.marks.fontStyle.create({ style: 'font-size: 22px; color: #f00; background-color: #ffc' })
  const size = schema.marks.fontStyle.create({ style: 'font-size: 28px' })
  const original = doc(schema.node('paragraph', { blockId: 'block-original' }, [text('AB', [link, font]), text('CD', [size])]), p('Later', {}, [font]))
  for (let level = 1; level <= 4; level++) {
    const { editor } = harness(original, 4)
    assert.equal(runBlockTool(editor, 'h' + level), true)
    const heading = editor.state.doc.firstChild
    assert.equal(heading.type.name, 'heading')
    assert.equal(heading.attrs.level, level)
    assert.equal(heading.attrs.blockId, 'block-original')
    assert.equal(schema.marks.link.isInSet(heading.firstChild.marks), link)
    assert.equal(schema.marks.fontStyle.isInSet(heading.firstChild.marks).attrs.style, 'color: #f00; background-color: #ffc')
    assert.deepEqual(heading.lastChild.marks, [])
    assert.ok(editor.state.doc.lastChild.eq(original.lastChild))
    assert.equal(readBlockToolbarState(editor).size, null)
    undoOnce(editor, original)
  }
})

test('paragraphs, headings and quotes switch cleanly, keeping quoted neighbors untouched', () => {
  const original = doc(schema.node('blockquote', null, [p('AA'), p('BB'), p('CC')]), p('After'))
  const { editor } = harness(original, 7)
  assert.equal(readBlockToolbarState(editor).para, 'quote')
  assert.equal(runBlockTool(editor, 'h2'), true)
  const heading = editor.state.doc
  assert.deepEqual(types(heading), ['blockquote', 'heading', 'blockquote', 'paragraph'])
  assert.equal(heading.child(1).textContent, 'BB')
  assert.equal(readBlockToolbarState(editor).para, 'h2')
  assert.equal(runBlockTool(editor, 'quote'), true)
  const quoted = editor.state.doc
  assert.equal(quoted.child(1).type.name, 'blockquote')
  assert.equal(quoted.child(1).firstChild.type.name, 'paragraph')
  assert.equal(readBlockToolbarState(editor).para, 'quote')
  assert.equal(runBlockTool(editor, 'para'), true)
  assert.deepEqual(types(editor.state.doc), ['blockquote', 'paragraph', 'blockquote', 'paragraph'])
  undoOnce(editor, quoted)
  undoOnce(editor, heading)
  undoOnce(editor, original)
})

test('multi-line lists split hard breaks, toggle off and keep independent text and identities', () => {
  const first = schema.node('paragraph', { blockId: 'block-original' }, [text('AB'), schema.node('hardBreak'), text('CD')])
  const original = doc(first, p('EF'), p('Later'))
  for (const [name, type] of [['ol', 'orderedList'], ['ul', 'bulletList'], ['todo', 'taskList']]) {
    const { editor } = harness(original, 1, first.nodeSize + 3)
    assert.equal(runBlockTool(editor, name), true)
    const changed = editor.state.doc
    assert.equal(changed.firstChild.type.name, type)
    assert.equal(changed.firstChild.childCount, 3)
    assert.equal(changed.firstChild.child(0).firstChild.attrs.blockId, 'block-original')
    assert.equal(changed.firstChild.child(1).firstChild.attrs.blockId, null)
    assert.equal(readBlockToolbarState(editor).list, name)
    assert.equal(runBlockTool(editor, name), true)
    assert.deepEqual(types(editor.state.doc), ['paragraph', 'paragraph', 'paragraph', 'paragraph'])
    assert.equal(editor.state.doc.textContent, original.textContent)
    undoOnce(editor, changed)
    undoOnce(editor, original)
  }
})

test('changing one list item preserves nested lists, ordered tail numbering and selection', () => {
  const nested = schema.node('bulletList', null, [item(p('Child'))])
  const original = doc(schema.node('orderedList', { start: 5 }, [item(p('AA')), item(p('BB'), nested), item(p('CC'))]))
  for (const kind of ['ul', 'todo']) {
    const { editor } = harness(original, 11, 9)
    assert.equal(runBlockTool(editor, kind), true)
    const changed = editor.state.doc
    assert.deepEqual(types(changed), ['orderedList', kind === 'ul' ? 'bulletList' : 'taskList', 'orderedList'])
    assert.equal(changed.child(0).attrs.start, 5)
    assert.equal(changed.child(2).attrs.start, 7)
    assert.ok(changed.child(1).firstChild.lastChild.eq(nested))
    assert.equal(editor.state.selection.$from.parent.textContent, 'BB')
    assert.equal(editor.state.selection.anchor, 13)
    assert.equal(editor.state.selection.head, 11)
    undoOnce(editor, original)
  }
  const { editor } = harness(original, 16)
  assert.equal(readBlockToolbarState(editor).list, 'ul')
  assert.equal(runBlockTool(editor, 'ul'), true)
  assert.equal(editor.state.doc.firstChild.childCount, 4)
  assert.equal(editor.state.doc.firstChild.child(2).textContent, 'Child')
  assert.equal(readBlockToolbarState(editor).list, 'ol')
  undoOnce(editor, original)
})

test('table preset includes header and clipboard cells stay literal with embedded line breaks', () => {
  const original = doc(p('ABCDEF'))
  const { editor } = harness(original, 2, 5)
  const cells = [['A', 'B', 'C'], ['<b>text</b>', '', '1|2'], ['one\ntwo', '**raw**', 'x']]
  assert.equal(runBlockTool(editor, 'table', { rows: 3, cols: 3, cells }), true)
  const table = editor.state.doc.child(1)
  assert.equal(editor.state.doc.firstChild.textContent, 'ABCD')
  assert.equal(editor.state.doc.lastChild.textContent, 'EF')
  assert.equal(table.childCount, 3)
  assert.equal(table.firstChild.childCount, 3)
  assert.equal(table.firstChild.lastChild.type.name, 'tableHeader')
  assert.equal(table.child(1).firstChild.textContent, '<b>text</b>')
  assert.equal(table.lastChild.child(1).textContent, '**raw**')
  assert.equal(table.lastChild.firstChild.firstChild.child(1).type.name, 'hardBreak')
  assert.ok(readBlockToolbarState(editor).disabled.includes('table'))
  assert.equal(runBlockTool(editor, 'table'), false)
  undoOnce(editor, original)
  for (const arg of [{ rows: 201 }, { cols: 51 }, { rows: 101, cols: 50 }, { cells: [['x'], []] }]) {
    assert.equal(runBlockTool(editor, 'table', arg), false)
    assert.ok(editor.state.doc.eq(original))
  }
})

test('confirmed selection rewrites preserve shared marks and support one-step undo', () => {
  const original = doc(p('ABCDEF', null, [schema.marks.bold.create()]))
  const { editor } = harness(original, 2, 5)
  assert.equal(runBlockTool(editor, 'replaceSelectionText', '原文'), true)
  assert.equal(editor.state.doc.textContent, 'A原文EF')
  assert.equal(editor.state.doc.firstChild.firstChild.marks[0].type.name, 'bold')
  undoOnce(editor, original)
  assert.equal(runBlockTool(harness(original).editor, 'replaceSelectionText', '文本'), false)
  const passages = doc(p('第一段'), p('第二段'))
  const multi = harness(passages, 1, 9).editor
  assert.equal(runBlockTool(multi, 'replaceSelectionText', '段落甲\n\n段落乙'), true)
  assert.ok(multi.state.doc.eq(doc(p('段落甲'), p('段落乙'))))
  undoOnce(multi, passages)
  const mixed = doc(p('前文'), schema.nodes.codeBlock.create({ code: 'x=1' }), p('后文'))
  const protectedEditor = harness(mixed, 1, mixed.content.size - 1).editor
  assert.equal(runBlockTool(protectedEditor, 'replaceSelectionText', '文本'), false)
  assert.ok(protectedEditor.state.doc.eq(mixed))
})

test('paste as plain text replaces only the selection, preserving tabs, blank lines and source delimiters', () => {
  const original = doc(p('ABCDEF'))
  const { editor } = harness(original, 2, 5)
  const value = 'a\tb\n\n**bold**\t<x>'
  assert.equal(runBlockTool(editor, 'pasteText', value), true)
  const changed = editor.state.doc
  assert.equal(changed.textBetween(0, changed.content.size, '\n', '\n'), 'A' + value + 'EF')
  assert.equal(changed.firstChild.lastChild.marks.length, 0)
  undoOnce(editor, original)
})

test('only an explicit formula or Mermaid conversion replaces the source selection', () => {
  const original = doc(p('leftx^2right'))
  for (const display of [true, false]) {
    const { editor } = harness(original, 5, 8)
    assert.equal(runBlockTool(editor, 'formula', { tex: 'x^{2}', display, replaceSelection: true }), true)
    assert.equal(editor.state.doc.textContent, 'leftright')
    assert.equal((display ? editor.state.doc : editor.state.doc.firstChild).child(1).attrs.tex, 'x^{2}')
    undoOnce(editor, original)
  }
  const source = 'flowchart LR\n  A --> B'
  const diagram = doc(schema.node('paragraph', null, [text('flowchart LR'), schema.node('hardBreak'), text('  A --> B')]), p('After'))
  const { editor } = harness(diagram, 1, diagram.firstChild.nodeSize - 1)
  assert.equal(runBlockTool(editor, 'flowchart', { replaceSelection: true, source: '' }), false)
  assert.equal(runBlockTool(editor, 'flowchart', { replaceSelection: true, source }), true)
  assert.deepEqual(types(editor.state.doc), ['codeBlock', 'paragraph'])
  assert.equal(editor.state.doc.firstChild.attrs.language, 'mermaid')
  assert.equal(editor.state.doc.firstChild.attrs.code, source)
  assert.equal(editor.state.doc.lastChild.textContent, 'After')
  undoOnce(editor, diagram)
})

test('code conversion keeps indentation and empty lines across hard breaks and paragraphs', () => {
  const first = schema.node('paragraph', null, [text('start'), schema.node('hardBreak'), text('    next')])
  const original = doc(first, p(''), p('\tend'), p('After'))
  const { editor } = harness(original, 1, original.content.size - original.lastChild.nodeSize - 1)
  assert.equal(runBlockTool(editor, 'codeBlock', 'python'), true)
  assert.equal(editor.state.doc.firstChild.attrs.code, 'start\n    next\n\n\tend')
  assert.equal(editor.state.doc.lastChild.textContent, 'After')
  undoOnce(editor, original)
})

test('custom and deliberately empty alt text survive image insertion without replacing text', () => {
  const original = doc(p('ABC'))
  const { editor } = harness(original, 1, 3)
  for (const alt of ['a[b]', '', undefined]) {
    const src = '/images/sample.png'
    assert.equal(runBlockTool(editor, 'image', { src, alt }), true)
    const image = editor.state.doc.firstChild.child(1)
    assert.equal(image.attrs.src, src)
    assert.equal(image.attrs.alt, alt ?? '图片描述')
    assert.equal(editor.state.doc.textContent, 'ABC')
    undoOnce(editor, original)
  }
  for (const src of ['javascript:alert(1)', '//example.com/image', '']) assert.equal(runBlockTool(editor, 'image', { src }), false)
})

test('details and callouts retain paragraphs, heading, math, links and emphasis', () => {
  const link = schema.marks.link.create({ href: '/notes/33' })
  const first = schema.node('heading', { level: 2 }, text('Example', [schema.marks.bold.create()]))
  const second = schema.node('paragraph', null, [text('linked', [link]), schema.node('mathInline', { tex: 'x' })])
  const original = doc(first, second, p('After'))
  const { editor } = harness(original, 1, first.nodeSize + second.nodeSize - 1)
  for (const [name, arg] of [['details', { title: '更多 <信息>' }], ['callout', { type: 'warning', title: '提醒 <A> & B' }]]) {
    assert.equal(runBlockTool(editor, name, arg), true)
    const wrapper = editor.state.doc.firstChild
    assert.equal(wrapper.type.name, name)
    if (name === 'details') assert.equal(wrapper.firstChild.attrs.title, arg.title)
    else {
      assert.equal(wrapper.attrs.type, arg.type)
      assert.equal(wrapper.attrs.title, arg.title)
    }
    assert.ok(wrapper.child(wrapper.childCount - 2).eq(first))
    assert.ok(wrapper.lastChild.eq(second))
    assert.equal(editor.state.doc.lastChild.textContent, 'After')
    undoOnce(editor, original)
  }
  assert.equal(runBlockTool(editor, 'callout', { type: 'other' }), false)
})

test('callout titles are optional single-line text and never injected into the editable body', () => {
  const original = doc(p('正文'))
  const { editor } = harness(original, 1, 3)
  for (const [title, expected] of [[undefined, ''], ['   ', ''], ['  A\r\n:::danger\nB ', 'A :::danger B']]) {
    assert.equal(applyBlockFormat(editor, { kind: 'callout', value: { type: 'info', title } }), true)
    const block = editor.state.doc.firstChild
    assert.equal(block.attrs.type, 'info')
    assert.equal(block.attrs.title, expected)
    assert.equal(block.textContent, '正文')
    undoOnce(editor, original)
  }
})

test('editing at a link caret covers only that link and unlink keeps every other mark', () => {
  const old = schema.marks.link.create({ href: '/notes/1' })
  const other = schema.marks.link.create({ href: '/notes/2' })
  const original = doc(schema.node('paragraph', null, [
    text('a'), text('bo', [old, schema.marks.bold.create()]), text('dy', [old, schema.marks.italic.create()]), text('end', [other]),
  ]))
  const { editor } = harness(original, 4)
  assert.equal(readBlockToolbarState(editor).link, true)
  assert.deepEqual(selectedBlockLink(editor.state), { href: '/notes/1', text: 'body' })
  assert.equal(runBlockTool(editor, 'noteLink', { href: '/notes/3', text: 'body' }), true)
  const changed = editor.state.doc
  const paragraph = changed.firstChild
  for (const index of [1, 2]) assert.equal(schema.marks.link.isInSet(paragraph.child(index).marks).attrs.href, '/notes/3')
  assert.equal(schema.marks.link.isInSet(paragraph.lastChild.marks), other)
  assert.equal(runBlockTool(editor, 'unlink'), true)
  const unlinked = editor.state.doc.firstChild
  assert.equal(unlinked.textContent, 'abodyend')
  assert.deepEqual(unlinked.child(1).marks.map(mark => mark.type.name), ['bold'])
  assert.deepEqual(unlinked.child(2).marks.map(mark => mark.type.name), ['italic'])
  assert.equal(schema.marks.link.isInSet(unlinked.lastChild.marks), other)
  assert.equal(readBlockToolbarState(editor).link, false)
  undoOnce(editor, changed)
  undoOnce(editor, original)
  assert.equal(runBlockTool(editor, 'noteLink', { href: '/notes/4', text: 'new' }), true)
  assert.equal(editor.state.doc.textContent, 'anewend')
  assert.ok(schema.marks.bold.isInSet(editor.state.doc.firstChild.child(1).marks))
  undoOnce(editor, original)
  assert.equal(runBlockTool(editor, 'noteLink', { href: '/notes/4', text: 'bo🔥dy' }), true)
  assert.equal(editor.state.doc.textContent, 'abo🔥dyend')
  assert.ok(schema.marks.bold.isInSet(editor.state.doc.firstChild.child(1).marks))
  assert.ok(schema.marks.italic.isInSet(editor.state.doc.firstChild.child(2).marks))
  undoOnce(editor, original)
})

test('wrapping a whole selection preserves distinct code and display math blocks', () => {
  const original = doc(p('A'), schema.node('codeBlock', { code: '  test()' }), schema.node('mathBlock', { tex: 'x' }), p('B'))
  const { editor } = harness(original)
  editor.view.dispatch(editor.state.tr.setSelection(new AllSelection(original)))
  assert.equal(runBlockTool(editor, 'callout', { type: 'info' }), true)
  assert.ok(editor.state.doc.firstChild.content.eq(original.content))
  undoOnce(editor, original)
})
