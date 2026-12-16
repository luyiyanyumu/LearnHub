import { getMarkRange } from '@tiptap/core'
import { Fragment, Mark, Slice } from '@tiptap/pm/model'
import { AllSelection, NodeSelection, Selection, TextSelection } from '@tiptap/pm/state'
import { toggleMark } from '@tiptap/pm/commands'
import { liftListItem, wrapRangeInList } from '@tiptap/pm/schema-list'
import { findWrapping, liftTarget } from '@tiptap/pm/transform'
import { closeHistory, redo, redoDepth, undo, undoDepth } from '@tiptap/pm/history'
import { validateLinkHref } from './noteLinks.js'
import { DEFAULT_FLOWCHART_SOURCE } from './flowchart.js'
import { tableCells } from './noteTable.js'
import { calloutLabels, normalizeCalloutTitle } from './callout.js'

export { calloutLabels }

const visualMarks = { bold: 'bold', italic: 'italic', strike: 'strike', underline: 'underline', sup: 'superscript', sub: 'subscript' }
const fontProperties = { color: 'color', bg: 'background-color', size: 'font-size' }
const listNames = { bulletList: 'ul', orderedList: 'ol', taskList: 'todo' }
const listTypes = Object.fromEntries(Object.entries(listNames).map(([node, name]) => [name, node]))
const visualTools = [...Object.keys(visualMarks), ...Object.keys(fontProperties), 'mark', 'clear', 'painter']
const insertTools = ['flowchart', 'htmlDemo', 'hr', 'table', 'formula']
const convertSelection = (name, arg) => ['flowchart', 'htmlDemo', 'formula'].includes(name) && arg?.replaceSelection === true

function ready(editor) {
  return Boolean(editor && !editor.isDestroyed && editor.isEditable !== false && editor.state?.doc && editor.view?.dispatch)
}

function finishHistory(editor) {
  // Keep typing immediately after the command out of the command's undo event.
  editor.view.dispatch(closeHistory(editor.state.tr).setMeta('addToHistory', false))
}

function dispatch(editor, transaction) {
  if (!transaction.docChanged && !transaction.storedMarksSet && transaction.selection.eq(editor.state.selection)) return false
  transaction.doc.check()
  editor.view.dispatch(closeHistory(transaction).scrollIntoView())
  if (transaction.docChanged) finishHistory(editor)
  return true
}

function command(editor, operation) {
  return Boolean(operation(editor.state, transaction => dispatch(editor, transaction), editor.view))
}

function inlineSelection(editor) {
  const { selection } = editor.state
  // A code block is an atom containing a separate CodeMirror editor. Formatting
  // its outer NodeSelection would replace the complete code block with prose.
  return !(selection instanceof NodeSelection && selection.node.isBlock)
    && selection.$from.parent.inlineContent && selection.$to.parent.inlineContent
}

function selectedText(state) {
  if (state.selection instanceof NodeSelection && state.selection.node.isBlock) return ''
  return state.doc.textBetween(state.selection.from, state.selection.to, '\n', '\n')
}

function selectedLines(state, fallback) {
  const { selection, schema } = state
  if (selection.empty || selection instanceof NodeSelection) return [[schema.text(fallback)]]
  const lines = []
  state.doc.nodesBetween(selection.from, selection.to, (node, pos) => {
    if (!node.isTextblock) return
    const from = Math.max(0, selection.from - pos - 1)
    const to = Math.min(node.content.size, selection.to - pos - 1)
    if (from >= to) return false
    lines.push([])
    node.content.cut(from, to).forEach(child => {
      if (child.type.name === 'hardBreak') lines.push([])
      else lines.at(-1).push(child)
    })
    return false
  })
  return lines
}

function wrapperBody(state, fallback) {
  const { selection, schema, doc } = state
  const { from, to, $from, $to } = selection
  const paragraph = schema.nodes.paragraph
  if (selection.empty || selection instanceof NodeSelection) return [paragraph.create(null, schema.text(fallback))]
  const content = doc.slice(from, to).content
  if (selection instanceof AllSelection) return content.content
  if ($from.sameParent($to)) {
    const whole = $from.parentOffset === 0 && $to.parentOffset === $to.parent.content.size
    return [whole ? $from.parent.copy(content) : paragraph.create(null, content)]
  }
  // Keep separate paragraphs, headings, lists and their inline marks. A slice
  // spanning items of a single list needs the common list wrapper as well.
  if (content.firstChild?.type.isInGroup('block')) return content.content
  const parent = $from.node($from.sharedDepth(to))
  return [parent.copy(content)]
}

function textWithBreaks(schema, value) {
  const content = []
  value.split(/\r\n?|\n/).forEach((part, index) => {
    if (index) content.push(schema.nodes.hardBreak.create())
    if (part) content.push(schema.text(part))
  })
  return content
}

function blockFor(state, name, arg) {
  const { schema } = state
  const paragraph = content => schema.nodes.paragraph?.create(null, content)
  switch (name) {
    case 'formula': return schema.nodes.mathBlock?.create({ tex: arg.tex }) || null
    case 'htmlDemo':
    case 'flowchart':
    case 'codeBlock': {
      const type = schema.nodes.codeBlock
      if (!type) return null
      let code, language
      if (name === 'htmlDemo') {
        if (typeof arg?.source !== 'string' || !arg.source.trim()) return null
        code = arg.source.replace(/\r\n?/g, '\n')
        language = 'html'
      } else if (name === 'flowchart') {
        code = arg?.source || DEFAULT_FLOWCHART_SOURCE
        language = 'mermaid'
      } else {
        code = selectedText(state)
        language = typeof arg === 'string' ? arg : null
      }
      return type.isLeaf ? type.create({ code, language }) : type.create({ language }, code ? schema.text(code) : null)
    }
    case 'hr': return schema.nodes.horizontalRule?.create() || null
    case 'table': {
      const { table, tableRow, tableHeader, tableCell } = schema.nodes
      if (!table || !tableRow || !tableHeader || !tableCell || !schema.nodes.paragraph) return null
      const rows = tableCells(arg)
      if (!rows) return null
      return table.create(null, rows.map((row, index) => {
        const cell = index === 0 ? tableHeader : tableCell
        return tableRow.create(null, row.map(text => cell.create(null, paragraph(textWithBreaks(schema, text)))))
      }))
    }
    case 'todo': {
      const { taskList, taskItem } = schema.nodes
      if (!taskList || !taskItem) return null
      const lines = selectedLines(state, '任务').filter(line => line.length)
      if (!lines.length) return null
      return taskList.create(null, lines.map(line => taskItem.create({ checked: false }, paragraph(line))))
    }
    case 'details': {
      const { details, summary } = schema.nodes
      if (!details || !summary) return null
      const title = String(arg?.title ?? '').replace(/[\r\n]+/g, ' ').trim() || '点击展开'
      return details.create(null, [summary.create({ title }), ...wrapperBody(state, '折叠内容')])
    }
    case 'callout': {
      const type = arg?.type || 'tip'
      if (typeof type !== 'string' || !Object.hasOwn(calloutLabels, type)) return null
      const title = normalizeCalloutTitle(arg?.title)
      return schema.nodes.callout?.create({ type, title }, wrapperBody(state, '提示内容')) || null
    }
    default: return null
  }
}

/** ProseMirror may copy paragraph attrs when fitting a block into its middle. */
function clearSplitIdentities(transaction) {
  const seen = new Set()
  const duplicates = []
  transaction.doc.descendants((node, pos) => {
    if (!node.isTextblock || !node.attrs.blockId) return
    if (seen.has(node.attrs.blockId)) duplicates.push({ node, pos })
    else seen.add(node.attrs.blockId)
  })
  for (const { node, pos } of duplicates) {
    transaction.setNodeMarkup(pos, undefined, { ...node.attrs, blockId: null, dataLine: null })
  }
}

function insertedPosition(transaction, node, from, to) {
  const start = transaction.mapping.map(from, -1)
  const ranges = []
  transaction.mapping.maps.forEach((map, index) => {
    const later = transaction.mapping.slice(index + 1)
    map.forEach((_oldFrom, _oldTo, newFrom, newTo) => {
      ranges.push({ from: later.map(newFrom, -1), to: later.map(newTo, 1) })
    })
  })
  const matches = []
  transaction.doc.descendants((candidate, pos) => {
    if (ranges.some(range => pos >= range.from && pos < range.to) && candidate.eq(node)) matches.push(pos)
  })
  return matches.length ? matches.reduce((best, pos) => Math.abs(pos - start) < Math.abs(best - start) ? pos : best) : null
}

function selectInserted(transaction, node, pos) {
  let textPosition = null
  if (node.isTextblock) textPosition = pos + 1
  else node.descendants((child, offset) => {
    if (textPosition != null) return false
    if (child.isTextblock) { textPosition = pos + 1 + offset + 1; return false }
    return true
  })
  if (textPosition != null) transaction.setSelection(TextSelection.create(transaction.doc, textPosition))
  else if (NodeSelection.isSelectable(node)) transaction.setSelection(NodeSelection.create(transaction.doc, pos))
  else transaction.setSelection(Selection.near(transaction.doc.resolve(pos + node.nodeSize), 1))
}

function insertBlock(editor, name, arg) {
  const convert = convertSelection(name, arg)
  if (convert && (editor.state.selection.empty || editor.state.selection instanceof NodeSelection)) return false
  if (convert && name === 'flowchart' && !arg.source?.trim()) return false
  if (convert && name === 'htmlDemo' && !selectedText(editor.state).trim()) return false
  const node = blockFor(editor.state, name, arg)
  if (!node) return false
  node.check()
  const { selection } = editor.state
  const transaction = editor.state.tr
  let from = selection.from
  let to = selection.to
  // New content follows the selection. Only explicit conversions such as
  // "code block" may replace prose, and never replace an existing atom.
  if (selection instanceof NodeSelection || (!convert && !selection.empty && insertTools.includes(name))) {
    from = to = selection.to
    transaction.insert(to, node)
  } else {
    transaction.replaceSelectionWith(node, false)
  }
  if (!transaction.docChanged) return false
  const pos = insertedPosition(transaction, node, from, to)
  // No fallback to document end: an unfittable insertion leaves content intact.
  if (pos == null) return false
  clearSplitIdentities(transaction)
  selectInserted(transaction, transaction.doc.nodeAt(pos), pos)
  return dispatch(editor, transaction)
}

function selectedList({ $from, $to }) {
  return $from.blockRange($to, node => Boolean(listNames[node.type.name]))
}

/** Lift just the selected paragraphs. A quote before or after them must stay
 * quoted. Process from the end and remap positions after splitting wrappers. */
function unwrapQuotes(tr) {
  const start = tr.steps.length
  const starts = []
  tr.doc.nodesBetween(tr.selection.from, tr.selection.to, (node, pos) => {
    if (node.isTextblock) starts.push(pos + 1)
  })
  for (const pos of starts.reverse()) {
    let $pos = tr.doc.resolve(tr.mapping.slice(start).map(pos))
    while ($pos.depth > 1 && $pos.node(-1).type.name === 'blockquote') {
      const range = $pos.blockRange($pos)
      const depth = range && liftTarget(range)
      if (depth == null) break
      tr.lift(range, depth)
      $pos = tr.doc.resolve(tr.mapping.slice(start).map(pos))
    }
  }
}

function paragraph(editor, name, current) {
  const { state } = editor
  const { nodes, marks } = state.schema
  const heading = /^h[1-6]$/.test(name)
  const type = heading ? nodes.heading : nodes.paragraph
  if (!type) return false
  let tr = state.tr
  const list = selectedList(state.selection)
  if (list && !liftListItem(list.parent.firstChild.type)(state, lifted => { tr = lifted })) return false
  if (current.para === 'quote' || current.para === 'mixed') unwrapQuotes(tr)
  tr.setBlockType(tr.selection.from, tr.selection.to, type, node => ({
    ...node.attrs, ...(heading ? { level: Number(name.slice(1)) } : {}),
  }))
  if (name === 'quote' && current.para !== 'quote') {
    const range = tr.selection.$from.blockRange(tr.selection.$to)
    const wrapping = range && nodes.blockquote && findWrapping(range, nodes.blockquote)
    if (!wrapping) return false
    tr.wrap(range, wrapping)
  }
  if (heading && marks.fontStyle) {
    // A heading owns its size, including text outside the partial selection.
    // Strip only font-size and keep colors, highlights and semantic marks.
    const clearSize = new Map([['font-size', null]])
    tr.doc.nodesBetween(tr.selection.from, tr.selection.to, (node, pos) => {
      if (node.type !== type) return
      node.forEach((child, offset) => {
        if (!child.isText) return
        const from = pos + offset + 1
        const after = withFontChanges(marks.fontStyle, child.marks, clearSize)
        replaceMarks(tr, from, from + child.nodeSize, child.marks, after)
      })
      return false
    })
    if (state.storedMarks) tr.setStoredMarks(withFontChanges(marks.fontStyle, state.storedMarks, clearSize))
  }
  return (!tr.docChanged && !tr.storedMarksSet && current.para === name) || dispatch(editor, tr)
}

function changeListType(editor, range, type) {
  const { state } = editor
  const { parent, startIndex, endIndex, depth } = range
  const itemType = type.name === 'taskList' ? state.schema.nodes.taskItem : state.schema.nodes.listItem
  const selected = parent.content.cutByIndex(startIndex, endIndex)
  const items = []
  selected.forEach(item => items.push(itemType.create(item.attrs, item.content)))
  // Split around only the selected items. An item's nested lists stay attached
  // and the ordered tail continues with its original number.
  const blocks = []
  if (startIndex) blocks.push(parent.copy(parent.content.cutByIndex(0, startIndex)))
  blocks.push(type.create(null, items))
  if (endIndex < parent.childCount) {
    const attrs = { ...parent.attrs }
    if (parent.type.name === 'orderedList') attrs.start += endIndex
    blocks.push(parent.type.create(attrs, parent.content.cutByIndex(endIndex, parent.childCount)))
  }
  const { $from, anchor, head } = state.selection
  const tr = state.tr.replaceWith($from.before(depth), $from.after(depth), blocks)
  const offset = startIndex ? 2 : 0
  tr.setSelection(TextSelection.create(tr.doc, anchor + offset, head + offset))
  return dispatch(editor, tr)
}

function toggleList(editor, name, current) {
  const { state } = editor
  const { selection, schema: { nodes } } = state
  const type = nodes[listTypes[name]]
  if (!type) return false
  const list = selectedList(selection)
  if (list) return list.parent.type === type
    ? command(editor, liftListItem(list.parent.firstChild.type))
    : changeListType(editor, list, type)
  // A task created from part of a line wraps only the chosen words.
  if (name === 'todo' && !selection.empty && selection.$from.sameParent(selection.$to)
    && (selection.$from.parentOffset || selection.$to.parentOffset < selection.$to.parent.content.size)) {
    return insertBlock(editor, name)
  }
  const tr = state.tr
  if (current.para === 'quote' || current.para === 'mixed') unwrapQuotes(tr)
  tr.setBlockType(tr.selection.from, tr.selection.to, nodes.paragraph, node => node.attrs)
  // Markdown single newlines are hardBreak nodes, double newlines paragraphs.
  // Make each selected line an independently editable list item in both cases.
  const breaks = []
  tr.doc.nodesBetween(tr.selection.from, tr.selection.to, (node, pos) => {
    if (node.type === nodes.hardBreak) breaks.push(pos)
  })
  for (const pos of breaks.reverse()) tr.delete(pos, pos + 1).split(pos)
  if (breaks.length) clearSplitIdentities(tr)
  const range = tr.selection.$from.blockRange(tr.selection.$to)
  if (!range || !wrapRangeInList(tr, range, type)) return false
  return dispatch(editor, tr)
}

function link(editor, value) {
  if (!inlineSelection(editor)) return false
  const href = String(value || '').trim()
  if (!href || /[<>\s]/.test(href) || !/^(https?:\/\/|mailto:|tel:|\/|#)/i.test(href)) return false
  const mark = editor.state.schema.marks.link
  if (!mark) return false
  const { selection } = editor.state
  const transaction = editor.state.tr
  if (selection.empty) transaction.replaceSelectionWith(editor.state.schema.text(href, [mark.create({ href })]), false)
  else transaction.addMark(selection.from, selection.to, mark.create({ href }))
  return dispatch(editor, transaction)
}

function linkRange(state) {
  const { selection, doc, schema: { marks: { link } } } = state
  if (!link || !(selection instanceof TextSelection) || !selection.$from.sameParent(selection.$to)) return null
  const range = getMarkRange(selection.$from, link)
  if (!range || selection.to > range.to) return null
  const text = doc.textBetween(range.from, range.to)
  // Replacing a label must never remove an image, math or hard break.
  if (text.length !== range.to - range.from) return null
  const mark = link.isInSet(doc.nodeAt(range.from)?.marks || [])
  return mark ? { ...range, text, mark } : null
}

export function selectedBlockLink(state) {
  const range = linkRange(state)
  return range && { href: range.mark.attrs.href, text: range.text }
}

function unlink(editor) {
  const range = linkRange(editor.state)
  if (!range) return false
  return dispatch(editor, editor.state.tr.removeMark(range.from, range.to, range.mark))
}

/** Keep mixed emphasis on the unchanged parts of a renamed link. Compare
 * code points, then convert to ProseMirror's UTF-16 offsets for the edit. */
function renameLink(state, range, label, mark) {
  const before = Array.from(range.text), after = Array.from(label)
  let first = 0, last = 0
  while (first < Math.min(before.length, after.length) && before[first] === after[first]) first++
  while (last < Math.min(before.length, after.length) - first && before.at(-1 - last) === after.at(-1 - last)) last++
  const from = range.from + before.slice(0, first).join('').length
  const to = range.to - before.slice(before.length - last).join('').length
  const text = after.slice(first, after.length - last).join('')
  const marks = state.doc.nodeAt(Math.min(from, range.to - 1)).marks
  const tr = state.tr.replaceWith(from, to, text ? state.schema.text(text, marks) : Fragment.empty)
  const end = range.from + label.length
  tr.addMark(range.from, end, mark)
  return tr.setSelection(TextSelection.create(tr.doc, end))
}

function noteLink(editor, value) {
  if (!inlineSelection(editor) || !validateLinkHref(value?.href)) return false
  const { state } = editor
  const type = state.schema.marks.link
  if (!type) return false
  const href = value.href.trim()
  const existing = linkRange(state)
  const { from, to } = existing || state.selection
  const original = existing?.text ?? selectedText(state)
  const label = String(value.text ?? '') || original || href
  const mark = type.create({ ...existing?.mark.attrs, href })
  if (existing && label !== original) return dispatch(editor, renameLink(state, existing, label, mark))
  const transaction = state.tr
  if (from !== to && label === original) {
    // Applying a link to the same words must retain bold, color and mixed marks.
    if (existing?.mark.eq(mark)) return true
    transaction.addMark(from, to, mark)
  } else {
    const currentMarks = state.storedMarks || state.selection.$from.marks()
    const marks = mark.addToSet(currentMarks)
    // Some marks (for example inline code) explicitly exclude links.
    if (!type.isInSet(marks)) return false
    transaction.replaceSelectionWith(state.schema.text(label, marks), false)
  }
  return dispatch(editor, transaction)
}

function image(editor, value) {
  if (!inlineSelection(editor)) return false
  const src = String(typeof value === 'string' ? value : value?.src || '').trim()
  const alt = String(value?.alt ?? '图片描述').replace(/[\r\n]+/g, ' ')
  const type = editor.state.schema.nodes.image
  if (!type?.isInline || !src || /[<>\s\\]/.test(src) || !/^(https?:\/\/|data:image\/|blob:|\/(?!\/))/i.test(src)) return false
  return insertInline(editor, type.create({ src, alt }))
}

function insertInline(editor, node) {
  const { selection, tr } = editor.state
  tr.insert(selection.to, node)
  if (!tr.doc.nodeAt(selection.to)?.eq(node)) return false
  tr.setSelection(TextSelection.create(tr.doc, selection.to + node.nodeSize))
  return dispatch(editor, tr)
}

function formula(editor, arg) {
  const tex = String(arg?.tex ?? '').trim()
  if (!tex) return false
  if (arg.display) return insertBlock(editor, 'formula', { tex, replaceSelection: arg.replaceSelection })
  const type = editor.state.schema.nodes.mathInline
  if (!type?.isInline || !inlineSelection(editor)) return false
  const node = type.create({ tex })
  return arg.replaceSelection === true
    ? dispatch(editor, editor.state.tr.replaceSelectionWith(node, false))
    : insertInline(editor, node)
}

// An AI edit replaces only ordinary selected prose. Don't flatten cells, lists,
// embedded objects or a whole code block, even if a stale dialog submits.
function replaceSelectionText(editor, text) {
  const { selection, schema, doc, tr } = editor.state
  if (!(selection instanceof TextSelection) || selection.empty || typeof text !== 'string' || !text.trim()) return false
  const { $from, $to, from, to } = selection
  const multi = !$from.sameParent($to)
  let marks, unsafe = false
  doc.nodesBetween(from, to, node => {
    if (node.isText) marks = marks ? marks.filter(mark => mark.isInSet(node.marks)) : node.marks
    else if (node.isAtom && node.type.name !== 'hardBreak') unsafe = true
    else if (multi && node.isBlock && node.type.name !== 'paragraph') unsafe = true
  })
  if (!marks || unsafe) return false
  const content = part => textWithBreaks(schema, part).map(node => node.isText ? node.mark(marks) : node)
  const lines = text.replace(/\r\n?/g, '\n').split(/\n{2,}/)
  const replacement = multi && lines.length > 1
    ? new Slice(Fragment.fromArray(lines.map(line => schema.nodes.paragraph.create(null, content(line)))), 1, 1)
    : new Slice(Fragment.fromArray(content(text)), 0, 0)
  return dispatch(editor, tr.replaceSelection(replacement))
}

function pasteText(editor, text) {
  if (!inlineSelection(editor) || typeof text !== 'string' || !text) return false
  const content = Fragment.fromArray(textWithBreaks(editor.state.schema, text))
  return dispatch(editor, editor.state.tr.replaceSelection(new Slice(content, 0, 0)))
}

/** Toolbar commands always use the current model selection, never DOM insertion. */
export function runBlockTool(editor, name, arg) {
  if (!ready(editor)) return false
  try {
    if (name === 'undo' || name === 'redo') return (name === 'undo' ? undo : redo)(editor.state, tr => editor.view.dispatch(tr))
    const current = readBlockToolbarState(editor)
    if (current.disabled.includes(/^h[1-6]$/.test(name) ? 'para' : name)) return false
    if (convertSelection(name, arg)
      && (!current.hasSelection || current.disabled.includes('codeBlock'))) return false
    if (Object.hasOwn(visualMarks, name)) return applyAppearance(editor, { [name]: current[name] !== true })
    if (name === 'inlineCode') return command(editor, toggleMark(editor.state.schema.marks.code))
    if (name === 'link') return link(editor, arg)
    if (name === 'noteLink') return noteLink(editor, arg)
    if (name === 'unlink') return unlink(editor)
    if (name === 'pasteText') return pasteText(editor, arg)
    if (name === 'replaceSelectionText') return !current.disabled.includes('replaceSelectionText') && replaceSelectionText(editor, arg)
    if (name === 'image') return image(editor, arg)
    if (name === 'formula') return formula(editor, arg)
    if (Object.hasOwn(listTypes, name)) return toggleList(editor, name, current)
    if (['codeBlock', 'flowchart', 'htmlDemo', 'table', 'hr', 'details', 'callout'].includes(name)) return insertBlock(editor, name, arg)
    if (name === 'para' || name === 'quote' || /^h[1-6]$/.test(name)) return paragraph(editor, name, current)
    return false
  } catch { return false }
}

function stylesOf(value) {
  const styles = new Map()
  for (const declaration of String(value || '').split(';')) {
    const colon = declaration.indexOf(':')
    if (colon > 0) styles.set(declaration.slice(0, colon).trim().toLowerCase(), declaration.slice(colon + 1).trim())
  }
  return styles
}

function containingList($pos) {
  for (let depth = $pos.depth; depth > 0; depth--) {
    const list = listNames[$pos.node(depth).type.name]
    if (list) return list
  }
  return ''
}

function paragraphState($pos) {
  const { parent } = $pos
  let para = parent.type.name === 'heading' ? 'h' + parent.attrs.level : 'para'
  for (let depth = $pos.depth - 1; depth > 0; depth--) {
    if ($pos.node(depth).type.name === 'blockquote') { para = 'quote'; break }
  }
  return { para, align: parent.attrs.textAlign || 'left', list: containingList($pos) }
}

function markState(types, marks) {
  const styles = stylesOf(types.fontStyle?.isInSet(marks)?.attrs.style)
  const size = styles.get('font-size')?.match(/^(\d+(?:\.\d+)?)px$/i)
  const result = {
    inlineCode: Boolean(types.code?.isInSet(marks)),
    color: styles.get('color') || '',
    bg: styles.get('background-color') || (types.highlight?.isInSet(marks) ? '#fff3a3' : ''),
    size: size ? Number(size[1]) : null,
  }
  for (const [key, name] of Object.entries(visualMarks)) result[key] = Boolean(types[name]?.isInSet(marks))
  return result
}

function combine(previous, current) {
  if (!previous) return current
  for (const key of Object.keys(current)) if (previous[key] !== current[key]) previous[key] = 'mixed'
  return previous
}

/** Read the model, including pending marks at a caret. Never infer style from a
 * floating dialog's DOM selection or scan an entire note on a cursor move. */
export function readBlockToolbarState(editor) {
  if (!ready(editor)) return null
  const { state } = editor
  const { selection, doc, schema: { marks, nodes } } = state
  const { $from, empty, from, to } = selection
  const disabled = new Set()
  const disable = (...keys) => keys.forEach(key => disabled.add(key))
  let block, inline
  if (empty) {
    inline = markState(marks, state.storedMarks || $from.marks())
    block = paragraphState($from)
  } else {
    doc.nodesBetween(from, to, (node, pos) => {
      if (!$from.sameParent(selection.$to) && node.isBlock && node.type.name !== 'paragraph') disable('replaceSelectionText')
      if (node.isTextblock) block = combine(block, paragraphState(doc.resolve(pos + 1)))
      else if (node.isText) inline = combine(inline, markState(marks, node.marks))
      else if (node.isAtom && node.type.name !== 'hardBreak' && !(selection instanceof NodeSelection)) {
        // A plain-text conversion would flatten an embedded object to a line break.
        disable('codeBlock', 'noteLink', 'link', 'inlineCode', 'replaceSelectionText')
        if (node.isBlock) disable('todo')
      }
    })
  }
  const canEditInline = inlineSelection(editor)
  if (!canEditInline) {
    disable('para', 'align', 'list', 'ul', 'ol', 'todo', 'quote', 'image', 'formula', 'link', 'noteLink')
    if (!(selection instanceof NodeSelection)) {
      disable(...insertTools, 'codeBlock')
      if (!(selection instanceof AllSelection)) disable('details', 'callout')
    }
  }
  if ((!canEditInline && !(selection instanceof AllSelection)) || !inline || inline.inlineCode === true) disable(...visualTools, 'link', 'noteLink')
  if (!canEditInline || !inline) disable('inlineCode')
  if (!nodes.mathInline || !nodes.mathBlock) disable('formula')
  if (!nodes.image) disable('image')
  if (!nodes.table || $from.blockRange($from, node => node.type === nodes.table)
    || selection.$to.blockRange(selection.$to, node => node.type === nodes.table)) disable('table')
  if (!nodes.codeBlock) disable('codeBlock', 'flowchart', 'htmlDemo')
  for (const [key, name] of Object.entries({ ...visualMarks, inlineCode: 'code', link: 'link' })) if (!marks[name]) disable(key)
  if (!marks.fontStyle) disable('color', 'bg', 'size')
  return {
    ...(block || { para: 'para', align: 'left', list: '' }),
    ...(inline || markState(marks, [])),
    link: Boolean(linkRange(state)),
    disabled: [...disabled], hasSelection: !empty && Boolean(inline),
    canUndo: undoDepth(state) > 0, canRedo: redoDepth(state) > 0,
  }
}

const clearAppearance = {
  bold: false, italic: false, underline: false, strike: false, sup: false, sub: false,
  color: null, bg: null, size: null,
}

function fontPatch(patch) {
  const changes = new Map()
  for (const [kind, property] of Object.entries(fontProperties)) {
    const value = patch[kind]
    if (value === undefined || value === 'mixed') continue
    if (value === null || value === '') changes.set(property, null)
    else if (kind === 'size') {
      const size = Number(value)
      if (!(size > 0 && size <= 256)) return null
      changes.set(property, size + 'px')
    } else {
      if (typeof value !== 'string' || !value.trim() || /[;{}<>]/.test(value)) return null
      changes.set(property, value.trim())
    }
  }
  return changes
}

function withFontChanges(type, marks, changes) {
  const styles = stylesOf(type.isInSet(marks)?.attrs.style)
  let changed = false
  for (const [key, value] of changes) {
    if (value == null) changed = styles.delete(key) || changed
    else if (value !== styles.get(key)) { styles.set(key, value); changed = true }
  }
  if (!changed) return marks
  const style = [...styles].map(([key, value]) => key + ': ' + value).join('; ')
  return style ? type.create({ style }).addToSet(marks) : type.removeFromSet(marks)
}

function replaceMarks(tr, from, to, before, after) {
  if (Mark.sameSet(before, after)) return
  for (const mark of before) if (!mark.isInSet(after)) tr.removeMark(from, to, mark)
  for (const mark of after) if (!mark.isInSet(before)) tr.addMark(from, to, mark)
}

/** Only alter visual marks. In particular, don't clear or copy links, alter
 * inline code, or attach text decorations to embedded images and formulas. */
function applyAppearance(editor, patch) {
  if (!patch || (!inlineSelection(editor) && !(editor.state.selection instanceof AllSelection))) return false
  if (patch.sup === true) patch = { ...patch, sub: false }
  else if (patch.sub === true) patch = { ...patch, sup: false }
  const { state } = editor
  const { selection, schema: { marks } } = state
  const changes = fontPatch(patch)
  if (!changes || (changes.size && !marks.fontStyle)) return false
  const transaction = state.tr
  let editable = false
  function update(before, from, to) {
    if (marks.code?.isInSet(before)) return
    editable = true
    let after = before
    for (const [key, name] of Object.entries(visualMarks)) {
      const type = marks[name]
      if (!type) continue
      if (patch[key] === true) after = type.create().addToSet(after)
      else if (patch[key] === false) after = type.removeFromSet(after)
    }
    if (changes.has('background-color') && marks.highlight) after = marks.highlight.removeFromSet(after)
    if (changes.size) after = withFontChanges(marks.fontStyle, after, changes)
    if (!selection.empty) replaceMarks(transaction, from, to, before, after)
    else if (!Mark.sameSet(before, after)) transaction.setStoredMarks(after)
  }
  if (selection.empty) update(state.storedMarks || selection.$from.marks())
  else state.doc.nodesBetween(selection.from, selection.to, (node, pos) => {
    if (node.isText) update(node.marks, Math.max(pos, selection.from), Math.min(pos + node.nodeSize, selection.to))
  })
  return editable && ((!transaction.docChanged && !transaction.storedMarksSet) || dispatch(editor, transaction))
}

function align(editor, value) {
  if (!['left', 'center', 'right', 'justify'].includes(value)) return false
  const transaction = editor.state.tr
  const { from, to, $from } = editor.state.selection
  let editable = false
  const update = (node, pos) => {
    if (!['paragraph', 'heading'].includes(node.type.name) || !('textAlign' in node.attrs)) return
    editable = true
    const textAlign = value === 'left' ? null : value
    if (node.attrs.textAlign !== textAlign) transaction.setNodeMarkup(pos, undefined, { ...node.attrs, textAlign })
  }
  if (from === to && $from.parent.isTextblock) update($from.parent, $from.before())
  else editor.state.doc.nodesBetween(from, to, update)
  return editable && (!transaction.docChanged || dispatch(editor, transaction))
}

export function applyBlockFormat(editor, { kind, value } = {}) {
  if (!ready(editor)) return false
  try {
    if (['color', 'bg', 'size'].includes(kind)) return applyAppearance(editor, { [kind]: value })
    if (kind === 'clear' || kind === 'paint') return applyAppearance(editor, kind === 'clear' ? clearAppearance : value)
    if (kind === 'align' || kind === 'center') return align(editor, kind === 'center' ? 'center' : value)
    if (kind === 'details' || kind === 'callout') return runBlockTool(editor, kind, value)
    if (Object.hasOwn(visualMarks, kind)) return runBlockTool(editor, kind)
    if (kind === 'mark' && inlineSelection(editor)) return command(editor, toggleMark(editor.state.schema.marks.highlight))
    return false
  } catch { return false }
}
