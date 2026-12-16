<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { Editor, EditorContent } from '@tiptap/vue-3'
import { Extension, Node, mergeAttributes } from '@tiptap/core'
import { DOMParser as ProseMirrorDOMParser } from '@tiptap/pm/model'
import { NodeSelection, Selection, TextSelection, Plugin } from '@tiptap/pm/state'
import { closeHistory } from '@tiptap/pm/history'
import { CellSelection, TableMap, cellAround } from '@tiptap/pm/tables'
import StarterKit from '@tiptap/starter-kit'
import { TaskList, TaskItem } from '@tiptap/extension-list'
import { CodeBlockCm } from '../utils/codeBlockCm'
import { setCodeBlockViewportActivity, clearCodeBlockViewportActivity } from '../utils/codeBlockViewport.js'
import { Callout } from '../utils/calloutNode'
import { Details, Summary } from '../utils/detailsNode'
import { Superscript, Subscript, Highlight, FontStyle } from '../utils/inlineMarks'
import { Underline } from '@tiptap/extension-underline'
import markdownItSup from 'markdown-it-sup'
import { ElMessage } from 'element-plus'
import { sanitizePastedHtml } from '../utils/pasteHtml'
import { handleMarkdownPaste } from '../utils/markdownPaste.js'
import { MarkdownBold } from '../utils/markdownBold.js'
import markdownItSub from 'markdown-it-sub'
import markdownItMark from 'markdown-it-mark'
import mdDataLine from '../utils/mdDataLine'
import { DataLineAttr } from '../utils/dataLineAttr'
import { dataLineUpdates } from '../utils/dataLineRefresh'
import { TableKit } from '@tiptap/extension-table'
import MarkdownIt from 'markdown-it'
import mdCallout from '../utils/mdCallout'
import mdAnchor from '../utils/mdAnchor'
import mdMath, { renderMathInHtml } from '../utils/mdMath'
import { MathInline, MathBlock } from '../utils/mathNodes'
import { previewHtmlToMd } from '../utils/htmlToMd'
import { BlockMeta, isBlockId } from '../utils/blockMeta'
import { findActionBlock } from '../utils/blockActions'
import { runBlockTool, applyBlockFormat, readBlockToolbarState, selectedBlockLink } from '../utils/blockToolbar'
import { calloutLabels, normalizeCalloutTitle } from '../utils/callout.js'
import { nextTableCell } from '../utils/tableNavigation'
import { insertTableLineBreak } from '../utils/tableLineBreak'
import { createDeferredSync } from '../utils/deferredSync'
import { createExternalContentSync } from '../utils/externalContentSync'
import { insertEditorDocument, replaceEditorDocument } from '../utils/editorDocumentChange.js'
import { HeadingAnchorAttr, findNoteAnchor } from '../utils/headingAnchorAttr'
import BlockActionMenu from './BlockActionMenu.vue'
import NoteFormulaDialog from './NoteFormulaDialog.vue'
import NoteContainerDialog from './NoteContainerDialog.vue'

// Inline images keep the text on both sides of the caret in the same paragraph.
const InlineImage = Node.create({
  name: 'image', inline: true, group: 'inline', atom: true, draggable: true,
  addAttributes() { return { src: { default: null }, alt: { default: '' }, title: { default: null } } },
  parseHTML() { return [{ tag: 'img[src]' }] },
  renderHTML({ HTMLAttributes }) { return ['img', mergeAttributes(HTMLAttributes)] },
})
const ToolbarAttrs = Extension.create({
  name: 'toolbarAttrs',
  addGlobalAttributes() {
    return [
      { types: ['paragraph', 'heading'], attributes: { textAlign: {
        default: null,
        parseHTML: (el) => ['left', 'center', 'right', 'justify'].includes(el.style.textAlign) ? el.style.textAlign : null,
        renderHTML: (attrs) => attrs.textAlign ? { style: `text-align: ${attrs.textAlign}` } : {},
      } } },
      { types: ['taskList', 'taskItem'], attributes: { dataLine: {
        default: null, parseHTML: (el) => el.getAttribute('data-line'),
        renderHTML: (attrs) => attrs.dataLine != null ? { 'data-line': attrs.dataLine } : {},
      } } },
    ]
  },
})
// Turndown's task-list rule expects the checkbox to be a direct child of <li>.
const EditableTaskItem = TaskItem.extend({
  renderHTML({ node, HTMLAttributes }) {
    return ['li', mergeAttributes(HTMLAttributes, { 'data-type': 'taskItem' }),
      ['input', { type: 'checkbox', checked: node.attrs.checked ? 'checked' : null }], ['div', 0]]
  },
}).configure({ nested: true, a11y: { checkboxLabel: (node) => `待办：${node.textContent || '空白项目'}` } })

/** Excel-like Enter navigation: keep the column and move one table row. */
function moveExcelTableCell(editor, direction) {
  const $cell = cellAround(editor.state.selection.$from)
  if (!$cell) return false
  let tableDepth = -1
  for (let depth = $cell.depth; depth > 0; depth--) {
    if ($cell.node(depth).type.name === 'table') { tableDepth = depth; break }
  }
  if (tableDepth < 0) return false
  const table = $cell.node(tableDepth)
  const tableStart = $cell.start(tableDepth)
  const map = TableMap.get(table)
  const cellOffset = $cell.pos - tableStart
  const cellIndex = map.map.indexOf(cellOffset)
  if (cellIndex < 0) return false
  const target = nextTableCell({
    row: Math.floor(cellIndex / map.width),
    col: cellIndex % map.width,
    width: map.width,
    height: map.height,
  }, direction)
  if (!target) return false
  const targetPos = tableStart + map.positionAt(target.row, target.col, table)
  const targetCell = editor.state.doc.nodeAt(targetPos)
  const firstBlock = targetCell?.firstChild
  const transaction = editor.state.tr
  if (firstBlock?.isTextblock && firstBlock.content.size > 0) {
    const from = targetPos + 2
    transaction.setSelection(TextSelection.create(editor.state.doc, from, from + firstBlock.content.size))
  } else {
    transaction.setSelection(Selection.near(editor.state.doc.resolve(targetPos + 1), 1))
  }
  transaction.scrollIntoView()
  editor.view.dispatch(transaction)
  return true
}

function isCellSelectionValue(selection) {
  return selection instanceof CellSelection || Boolean(selection?.$anchorCell && selection?.$headCell)
}

function readTableContext(ed) {
  if (!ed || ed.isDestroyed) return null
  const selection = ed.state.selection
  const isCellSelection = isCellSelectionValue(selection)
  // A plain text caret in a table is for editing and only keeps the toolbar
  // visible while the editor still has focus. CellSelection remains visible
  // after a drag/Shift-click so the range can be acted on from the toolbar.
  const focusedToolbar = document.activeElement?.closest?.('.block-table-toolbar')
  const toolbarHasFocus = focusedToolbar && previewRoot.value?.contains(focusedToolbar)
  if (!ed.view.hasFocus() && !toolbarHasFocus) return null
  const $cell = isCellSelection ? selection.$anchorCell : cellAround(selection.$from)
  if (!$cell) return null
  let tableDepth = -1
  for (let depth = $cell.depth; depth > 0; depth--) {
    if ($cell.node(depth).type.name === 'table') { tableDepth = depth; break }
  }
  if (tableDepth < 0) return null
  const table = $cell.node(tableDepth)
  const tableStart = $cell.start(tableDepth)
  const map = TableMap.get(table)
  const index = map.map.indexOf($cell.pos - tableStart)
  if (index < 0) return null
  const anchorIndex = Math.floor(index / map.width)
  const anchorColumn = index % map.width
  const range = isCellSelection
    ? map.rectBetween(
      selection.$anchorCell.pos - tableStart,
      selection.$headCell.pos - tableStart,
    )
    : { top: anchorIndex, left: anchorColumn, bottom: anchorIndex + 1, right: anchorColumn + 1 }
  const selectedCells = isCellSelection
    ? [...new Set(selection.ranges.map((item) => item.$from.pos))].length
    : 1
  const multiple = isCellSelection && selectedCells > 1
  const canMerge = isCellSelection && selectedCells > 1 && ed.can().mergeCells()
  const canSplit = ed.can().splitCell()
  return {
    row: anchorIndex,
    col: anchorColumn,
    rows: map.height,
    cols: map.width,
    header: $cell.nodeAfter?.type.name === 'tableHeader',
    selectedCells,
    selectedRows: range.bottom - range.top,
    selectedCols: range.right - range.left,
    cellSelection: isCellSelection,
    multiple,
    canMerge,
    canSplit,
    canLineBreak: insertTableLineBreak(ed.state),
  }
}

function refreshTableContext() {
  // 只读渲染不显示表格工具栏：这里直接清空，避免只读场景还去读选区/算表格上下文
  tableContext.value = props.readonly || !props.active ? null : readTableContext(editor.value)
}

function selectCurrentCell() {
  const ed = editor.value
  if (!ed || ed.isDestroyed || isCellSelectionValue(ed.state.selection)) return false
  const $cell = cellAround(ed.state.selection.$from)
  if (!$cell) return false
  const applied = ed.commands.setCellSelection({ anchorCell: $cell.pos })
  if (!applied) return false
  refreshTableContext()
  return true
}

function runTableCommand(command) {
  const ed = editor.value
  if (!ed || !tableContext.value || typeof ed.commands[command] !== 'function') return false
  const applied = ed.chain().focus()[command]().run()
  refreshTableContext()
  return applied
}

function breakTableLine(ed = editor.value) {
  if (!ed || ed.isDestroyed) return false
  return ed.commands.command(({ state, dispatch }) => insertTableLineBreak(state, dispatch))
}

const ExcelTableNavigation = Extension.create({
  name: 'excelTableNavigation',
  priority: 110,
  addKeyboardShortcuts() {
    // Consume invalid table ranges too: falling through to the general hard-break
    // command could replace a selection spanning several cells.
    const lineBreak = () => breakTableLine(this.editor)
      || Boolean(cellAround(this.editor.state.selection.$from) || cellAround(this.editor.state.selection.$to))
    return {
      Enter: () => moveExcelTableCell(this.editor, 1),
      'Shift-Enter': lineBreak,
      'Alt-Enter': lineBreak,
      'Mod-Shift-Enter': () => moveExcelTableCell(this.editor, -1),
    }
  },
})

/**
 * readonly：只读渲染（速查卡这类"只读预览"用）。
 *   关掉编辑能力与编辑期配件（块手柄、表格工具栏、粘贴清洗、代码块的语言下拉），
 *   但保留代码块头部（语言 / 复制 / 折叠）与行号 —— 只读场景同样要能选中、复制命令。
 * compact：紧凑档排版（280px 宽的索引卡里用），整套字号与间距降一档。
 */
const props = defineProps({
  content: { type: String, default: '' },
  active: { type: Boolean, default: true },
  visible: { type: Boolean, default: true },
  linkBase: { type: String, default: '' },
  readonly: { type: Boolean, default: false },
  compact: { type: Boolean, default: false },
  autoHtmlPreview: { type: Boolean, default: false },
  sourceLinesActive: { type: Boolean, default: true },
})
const emit = defineEmits(['update', 'outline', 'change', 'layout', 'toolbar-change'])
const editor = shallowRef(null)
const previewRoot = ref(null)
const actions = ref(null)
const tableContext = ref(null)
const editingNode = shallowRef(null)
const formulaVisible = ref(false)
const propertyVisible = ref(false)
const propertyValue = ref('')
const md = new MarkdownIt({ html: true, linkify: true, breaks: true }).use(mdCallout).use(mdAnchor).use(mdMath, { renderKatex: false }).use(markdownItSup).use(markdownItSub).use(markdownItMark).use(mdDataLine)

/** 上次 emit 出去的 Markdown：用于识别"自己的回显"，避免 setContent 把光标重置 */
let lastEmitted = ''
let revealedHash = ''
const toolbarTargets = new Set()
const contentSync = createDeferredSync(syncDown)
let lastPropContent = props.content || ''
let layoutFrame = 0
const externalSync = createExternalContentSync({
  current: () => lastEmitted, apply: applyExternalContent, onExternal: contentSync.cancel,
})

function previewAvailable() { return props.active && props.visible && Boolean(editor.value) }

function queueLayoutChange() {
  if (!previewAvailable() || layoutFrame) return
  layoutFrame = requestAnimationFrame(async () => {
    layoutFrame = 0
    await nextTick()
    if (previewAvailable()) emit('layout')
  })
}

function applyExternalContent(markdown) {
  const ed = editor.value
  if (!ed || ed.isDestroyed) return
  contentSync.cancel()
  invalidateToolbarTargets()
  // Initial loads and source-editor synchronization are not AI/history edits.
  ed.chain().command(({ tr }) => { tr.setMeta('addToHistory', false); return true })
    .setContent(renderContent(markdown), { emitUpdate: false }).run()
  lastEmitted = markdown
  refreshTableContext()
  actions.value?.close()
  nextTick(revealLinkedBlock)
  queueLayoutChange()
}

function receiveExternalContent(markdown) {
  externalSync.receive(markdown)
}

function flushExternalContent() {
  externalSync.setAvailable(previewAvailable())
  return externalSync.flush()
}
function prepareExternalContent() {
  externalSync.setAvailable(previewAvailable())
  return externalSync.prepare()
}
function pauseComposition() { contentSync.pause(); externalSync.pause() }
function resumeComposition() { externalSync.resume(); contentSync.resume() }

/** Convert saved Markdown tasks back into editable checkbox nodes. */
function renderContent(markdown) {
  const html = md.render(markdown || '')
  if (!/\[[ xX]\]/.test(markdown || '')) return html
  const box = document.createElement('div')
  box.innerHTML = html
  for (const list of [...box.querySelectorAll('ul')].reverse()) {
    if (list.hasAttribute('data-type')) continue
    const items = [...list.children].filter((el) => el.tagName === 'LI')
    const starts = items.map((item) => {
      const walker = document.createTreeWalker(item, NodeFilter.SHOW_TEXT)
      let text = walker.nextNode()
      while (text && !text.textContent.trim()) text = walker.nextNode()
      const match = text?.textContent.match(/^\[([ xX])\](?:\s+|$)/)
      return match ? { text, match } : null
    })
    if (!items.length || starts.some((start) => !start)) continue
    list.setAttribute('data-type', 'taskList')
    items.forEach((item, index) => {
      const { text, match } = starts[index]
      text.textContent = text.textContent.slice(match[0].length)
      item.setAttribute('data-type', 'taskItem')
      item.setAttribute('data-checked', String(match[1].toLowerCase() === 'x'))
      const content = document.createElement('div')
      content.append(...item.childNodes)
      item.append(content)
    })
  }
  return box.innerHTML
}

function invalidateToolbarTargets() {
  for (const target of toolbarTargets) target.invalid = true
  toolbarTargets.clear()
  closeNodeEditor()
}

function mapToolbarTargets({ transaction }) {
  if (!transaction.docChanged) return
  const edit = editingNode.value
  if (edit) {
    // A blur can refresh source-line metadata without changing the edited node.
    const metadata = transaction.getMeta('preventUpdate') && transaction.getMeta('addToHistory') === false
    const mapped = metadata ? edit : transaction.mapping.mapResult(edit.pos, 1)
    const node = transaction.doc.nodeAt(mapped.pos)
    const valid = metadata
      ? node?.type === edit.node.type && node.attrs[edit.key] === edit.node.attrs[edit.key]
        && (edit.key !== 'type' || node.attrs.title === edit.node.attrs.title)
      : node?.eq(edit.node)
    if (mapped.deleted || !valid) closeNodeEditor()
    else { edit.pos = mapped.pos; edit.node = node }
  }
  for (const target of toolbarTargets) {
    const from = transaction.mapping.mapResult(target.from, 1)
    const to = transaction.mapping.mapResult(target.to, target.from === target.to ? 1 : -1)
    if (from.deletedAcross || to.deletedAcross || (target.from !== target.to && from.pos >= to.pos)) {
      target.invalid = true
      toolbarTargets.delete(target)
      continue
    }
    target.bookmark = target.bookmark.map(transaction.mapping)
    target.from = from.pos
    target.to = to.pos
  }
}

function handleTransaction(payload) {
  mapToolbarTargets(payload)
  if (props.readonly) return
  refreshTableContext()
  const { transaction } = payload
  if (previewAvailable() && (transaction.docChanged || transaction.selectionSet || transaction.storedMarksSet)) emit('toolbar-change')
}

function toolbarState() {
  if (!previewAvailable() || props.readonly) return null
  return readBlockToolbarState(editor.value)
}

function focusToolbarSelection(ed) {
  const { $from } = ed.state.selection
  for (let depth = $from.depth; depth > 0; depth--) {
    if ($from.node(depth).type.name !== 'details') continue
    const details = ed.view.nodeDOM?.($from.before(depth))
    if (details) details.open = true
  }
  ed.view.focus()
  if (ed.state.selection instanceof NodeSelection && ed.state.selection.node.type.name === 'codeBlock') {
    nextTick(() => {
      if (ed.isDestroyed || !previewAvailable() || editor.value !== ed || ed.state.selection.node?.type.name !== 'codeBlock') return
      const dom = ed.view.nodeDOM(ed.state.selection.from)
      dom?.querySelector?.('.cm-content')?.focus()
    })
  }
}

function runTool(name, arg, restored = false) {
  if (!prepareExternalContent()) return false
  const ed = editor.value
  if (!ed || ed.isDestroyed || props.readonly || !previewAvailable()) return false
  if (!restored) captureCodeFocus({ target: document.activeElement })
  let applied = false
  if (name === 'markdown') {
    // Reuse this editor's schema/parser, so templates use the current caret too.
    if (ed.state.selection instanceof NodeSelection && ed.state.selection.node.type.name === 'codeBlock') return false
    applied = ed.chain().command(({ tr }) => { closeHistory(tr); return true })
      .insertContent(renderContent(String(arg || ''))).run()
    if (applied) ed.view.dispatch(closeHistory(ed.state.tr).setMeta('addToHistory', false))
  } else applied = runBlockTool(ed, name, arg)
  if (applied && name !== 'undo' && name !== 'redo') focusToolbarSelection(ed)
  return applied
}

function applyFormat(format, restored = false) {
  if (!prepareExternalContent()) return false
  const ed = editor.value
  if (!ed || ed.isDestroyed || props.readonly || !previewAvailable()) return false
  if (!restored) captureCodeFocus({ target: document.activeElement })
  const applied = applyBlockFormat(ed, format)
  if (applied) focusToolbarSelection(ed)
  return applied
}

/** Dialogs retain a mapped selection instead of reading a caret after focus moves. */
function captureToolbarTarget(verifyContent = false) {
  if (!prepareExternalContent()) return null
  const ed = editor.value
  if (!ed || ed.isDestroyed || props.readonly || !previewAvailable()) return null
  captureCodeFocus({ target: document.activeElement })
  const selection = ed.state.selection
  const link = selectedBlockLink(ed.state)
  const selectedText = selection instanceof NodeSelection && selection.node.isBlock
    ? '' : ed.state.doc.textBetween(selection.from, selection.to, '\n', '\n')
  const original = verifyContent ? ed.state.doc.slice(selection.from, selection.to) : null
  const target = { bookmark: selection.getBookmark(), from: selection.from, to: selection.to, storedMarks: ed.state.storedMarks, invalid: false }
  toolbarTargets.add(target)
  const valid = () => {
    if (target.invalid || props.readonly || ed.isDestroyed || editor.value !== ed || !previewAvailable() || externalSync.hasPending()) return false
    try {
      const restored = target.bookmark.resolve(ed.state.doc)
      if (original && !original.eq(ed.state.doc.slice(restored.from, restored.to))) return false
      if (link) {
        const current = selectedBlockLink({ doc: ed.state.doc, schema: ed.state.schema, selection: restored })
        if (current?.href !== link.href || current?.text !== link.text) return false
      }
      return restored.from === target.from && restored.to === target.to
        && (!(selection instanceof NodeSelection) || restored instanceof NodeSelection)
    } catch { return false }
  }
  const release = () => { target.invalid = true; toolbarTargets.delete(target) }
  const apply = (operation) => {
    // A queued source replacement can invalidate this captured selection.
    if (!prepareExternalContent() || !valid()) { release(); return false }
    let restored
    try { restored = target.bookmark.resolve(ed.state.doc) } catch { release(); return false }
    // A deleted atom or selected range must not silently become a new text caret.
    if (restored.from !== target.from || restored.to !== target.to || (selection instanceof NodeSelection && !(restored instanceof NodeSelection))) {
      release()
      return false
    }
    const transaction = ed.state.tr.setSelection(restored).setMeta('addToHistory', false)
    if (restored.empty && target.storedMarks) transaction.setStoredMarks(target.storedMarks)
    release()
    ed.view.dispatch(transaction)
    return operation()
  }
  return {
    selectedText, link, get valid() { return valid() }, release,
    restore: () => apply(() => { focusToolbarSelection(ed); return true }),
    runTool: (name, arg) => apply(() => runTool(name, arg, true)),
    applyFormat: (format) => apply(() => applyFormat(format, true)),
    insertMath: (tex, display, replaceSelection = false) => apply(() => runTool('formula', { tex, display, replaceSelection }, true)),
  }
}

function captureCodeFocus(event) {
  const ed = editor.value
  if (!ed || props.readonly || !previewRoot.value?.contains(event.target) || !event.target?.closest?.('.code-block-cm')) return
  const block = findActionBlock(ed.view, event.target)
  if (!block || block.node.type.name !== 'codeBlock') return
  if (ed.state.selection instanceof NodeSelection && ed.state.selection.from === block.pos) return
  ed.view.dispatch(ed.state.tr.setSelection(NodeSelection.create(ed.state.doc, block.pos)).setMeta('addToHistory', false))
}

function revealLinkedBlock() {
  if (!previewAvailable()) return
  let hash = ''
  try { hash = decodeURIComponent(window.location.hash.slice(1)) } catch { return }
  if (!hash || hash === revealedHash) return
  const target = findNoteAnchor(editor.value?.view.dom, window.location.hash)
  const scroller = previewRoot.value?.closest('.pv-scroll')
  if (!target || !scroller) return
  revealedHash = hash
  scroller.scrollTop += target.getBoundingClientRect().top - scroller.getBoundingClientRect().top - 24
  target.animate?.([{ backgroundColor: 'rgba(30, 160, 140, .16)' }, { backgroundColor: 'transparent' }], { duration: 1800 })
}
function hashChanged() {
  if (!props.active) return
  revealedHash = ''
  nextTick(revealLinkedBlock)
}

function jumpToNoteAnchor(event) {
  if (!props.active || !previewRoot.value?.contains(event.target)) return false
  const link = event.target?.closest?.('a[href]')
  if (!previewRoot.value?.contains(link)) return false
  const href = link?.getAttribute('href')
  if (!findNoteAnchor(editor.value?.view.dom, href)) return false
  event.preventDefault()
  event.stopPropagation()
  revealedHash = ''
  if (window.location.hash !== href) window.location.hash = href
  nextTick(revealLinkedBlock)
  return true
}
function flushContent(currentMarkdown) {
  // Parent updates can precede the next Vue prop patch in this same tick.
  if (typeof currentMarkdown === 'string') receiveExternalContent(currentMarkdown)
  const source = flushExternalContent()
  if (externalSync.hasPending()) return source
  contentSync.flush()
  return lastEmitted
}
function onDocumentUpdate() {
  if (props.readonly) return
  contentSync.schedule()
  emit('change')
}
function flushOnBlur(event) {
  if (!previewRoot.value?.contains(event.relatedTarget)) flushContent()
}
/**
 * 工具栏「公式」用：在光标处插入一个数学节点（视觉由 KaTeX 渲染，存的是 LaTeX 源码）。
 * `display=true` 用块级（独立成行），否则行内。只读渲染下不插入。
 */
function insertMath(tex, display = false, replaceSelection = false) {
  return runTool('formula', { tex, display, replaceSelection })
}

function parseMarkdownDocument(markdown) {
  const container = document.createElement('div')
  container.innerHTML = renderContent(markdown)
  return ProseMirrorDOMParser.fromSchema(editor.value.schema).parse(container)
}

function prepareMarkdownChange() {
  const ed = editor.value
  if (!props.active || props.readonly || !ed || ed.isDestroyed || ed.view.composing) return false
  // Explicit edits may originate while the preview is hidden by source mode.
  // Flush that source first, while still respecting an unfinished composition.
  externalSync.setAvailable(true)
  const ready = externalSync.prepare()
  externalSync.setAvailable(previewAvailable())
  if (!ready) return false
  contentSync.flush()
  invalidateToolbarTargets()
  actions.value?.close()
  return true
}

/** Apply one complete AI batch without a setContent reset or stealing focus. */
function applyMarkdownChange(markdown) {
  if (!prepareMarkdownChange()) return false
  const source = String(markdown ?? '')
  const applied = replaceEditorDocument(editor.value, parseMarkdownDocument(source))
  if (!applied) return false
  contentSync.cancel()
  externalSync.cancel()
  lastEmitted = source
  if (previewAvailable() && props.sourceLinesActive) refreshDataLines(source)
  emit('update', source)
  refreshTableContext()
  queueLayoutChange()
  return true
}

/** Insert at the stored caret/selection; the parent keeps inactive tabs isolated. */
function insertMarkdownAtCursor(markdown) {
  const source = String(markdown ?? '')
  if (!source.trim() || !prepareMarkdownChange()) return false
  const applied = insertEditorDocument(editor.value, parseMarkdownDocument(source), { block: true })
  if (!applied) return false
  contentSync.cancel()
  syncDown()
  refreshTableContext()
  queueLayoutChange()
  return true
}

defineExpose({ runTool, applyFormat, toolbarState, captureToolbarTarget, flushContent, insertMath, applyMarkdownChange, insertMarkdownAtCursor,
  hasPendingContent: contentSync.hasPending,
  undo: () => runHistory('undo'), redo: () => runHistory('redo') })

function runHistory(command) {
  if (!prepareExternalContent()) return false
  if (!previewAvailable() || props.readonly) return false
  const ed = editor.value
  const changed = ed?.commands[command]()
  if (changed && !ed.isDestroyed) focusToolbarSelection(ed)
  return changed
}

/** Refresh source anchors without replacing content or moving the editing selection. */
function refreshDataLines(markdown) {
  const ed = editor.value
  if (!ed) return
  let renderedDoc = null
  try {
    const container = document.createElement('div')
    container.innerHTML = renderContent(markdown)
    renderedDoc = ProseMirrorDOMParser.fromSchema(ed.schema).parse(container)
  } catch {
    // Failed mappings must not leave old source-line numbers on edited blocks.
  }
  const updates = dataLineUpdates(ed.state.doc, renderedDoc)
  if (!updates.length) return
  const transaction = ed.state.tr
  for (const { pos, node, line } of updates) {
    transaction.setNodeMarkup(pos, undefined, { ...node.attrs, dataLine: line })
  }
  ed.view.dispatch(transaction.setMeta('preventUpdate', true).setMeta('addToHistory', false))
  queueLayoutChange()
}

function syncDown() {
  if (!editor.value || editor.value.isDestroyed) return
  flushExternalContent()
  if (externalSync.hasPending()) return
  const markdown = previewHtmlToMd(editor.value.getHTML())
  if (markdown === lastEmitted) return
  lastEmitted = markdown
  if (previewAvailable() && props.sourceLinesActive) refreshDataLines(markdown)
  emit('update', markdown)
}

const nodeProperties = {
  mathInline: 'tex', mathBlock: 'tex', summary: 'title', image: 'alt', callout: 'type',
}
const propertyTitles = { title: '编辑折叠标题', alt: '编辑图片替代文本' }

function closeNodeEditor() {
  formulaVisible.value = propertyVisible.value = false
  editingNode.value = null
}

function openNodeEditor(view, node, pos, event) {
  const key = nodeProperties[node?.type.name]
  if (!key || props.readonly || !previewAvailable() || editor.value.isDestroyed || editor.value.view !== view || externalSync.hasPending()) return false
  // ProseMirror also groups consecutive single clicks within 500 ms. Let the
  // browser toggle the disclosure for those; F2 has no mouse event.
  if (key === 'title' && event && event.detail !== 2) return false
  // The generic ProseMirror handler also visits a textblock's ancestors.
  // Leave double clicks on the callout body to normal word selection.
  if (key === 'type' && (event || !Object.hasOwn(calloutLabels, node.attrs.type))) return false
  editingNode.value = { view, node, pos, key }
  propertyValue.value = node.attrs[key] || ''
  if (key === 'tex') formulaVisible.value = true
  else propertyVisible.value = true
  return true
}

function editCalloutHeading(view, event) {
  // The heading is ::before. Resolve its host directly, since a coordinate
  // lookup in the generated content may point to an adjacent paragraph.
  const el = event.target
  if (!el?.classList?.contains('md-callout') || !el.firstElementChild
    || event.clientY >= el.firstElementChild.getBoundingClientRect().top) return false
  const pos = view.posAtDOM(el, 0) - 1
  if (pos < 0 || view.nodeDOM(pos) !== el) return false
  const node = view.state.doc.nodeAt(pos)
  if (node?.type.name !== 'callout' || !openNodeEditor(view, node, pos)) return false
  event.preventDefault()
  return true
}

function editAtSelection(view, event) {
  if (event.key !== 'F2' || event.isComposing) return false
  const { selection } = view.state
  if (selection instanceof NodeSelection) return openNodeEditor(view, selection.node, selection.from)
  const { $from } = selection
  for (let depth = $from.depth; depth > 0; depth--) {
    const node = $from.node(depth)
    if (node.type.name === 'details') return openNodeEditor(view, node.firstChild, $from.start(depth))
    if (node.type.name === 'callout') return openNodeEditor(view, node, $from.before(depth))
  }
  return false
}

function saveNodeProperty(input) {
  const target = editingNode.value
  if (!target || props.readonly || !previewAvailable() || editor.value.isDestroyed || editor.value.view !== target.view || externalSync.hasPending()) return false
  const { view, node, pos, key } = target
  if (!view.state.doc.nodeAt(pos)?.eq(node)) { closeNodeEditor(); return false }
  const attrs = {}
  if (key === 'type') {
    if (typeof input?.type !== 'string' || !Object.hasOwn(calloutLabels, input.type)) return false
    attrs.type = input.type
    attrs.title = normalizeCalloutTitle(input.title)
  } else {
    const text = key === 'tex' ? input?.tex : propertyValue.value
    attrs[key] = key === 'alt' ? String(text ?? '') : String(text ?? '').trim()
    if (!attrs[key] && key !== 'alt') return false
  }
  closeNodeEditor()
  // Attribute steps preserve both a selection inside the body and a selection
  // of the entire node. Group every change from the dialog into one undo.
  const tr = view.state.tr
  for (const [attr, value] of Object.entries(attrs)) {
    if (value !== node.attrs[attr]) tr.setNodeAttribute(pos, attr, value)
  }
  if (!tr.docChanged) return true
  view.dispatch(closeHistory(tr))
  view.dispatch(closeHistory(view.state.tr).setMeta('addToHistory', false))
  return true
}

watch([formulaVisible, propertyVisible], ([formula, property]) => {
  if (!formula && !property) editingNode.value = null
})

onMounted(() => {
  const initial = props.active && props.visible ? props.content || '' : ''
  editor.value = new Editor({
    editable: !props.readonly,
    extensions: [StarterKit.configure({ bold: false, codeBlock: false, underline: false, link: { openOnClick: false } }), MarkdownBold, CodeBlockCm, Callout, Details, Summary, Underline, Superscript, Subscript, Highlight, FontStyle, TableKit, ExcelTableNavigation, DataLineAttr, BlockMeta, HeadingAnchorAttr, ToolbarAttrs, InlineImage, TaskList, EditableTaskItem, MathInline, MathBlock, BlockPaste],
    content: renderContent(initial),
    editorProps: {
      // 关掉浏览器拼写检查：笔记里全是 StringBuffer / spring_factories / AutoConfiguration 这类
      // 标识符，contenteditable 默认开启拼写检查，它们会被英文词典逐条标红波浪线（中文不查，
      // 只有这些"疑似英文单词"被误报）。autocorrect/autocapitalize 同理关掉，避免移动端首字母大写。
      // 组件自带该属性，所以在笔记页之外使用也不会重新冒出来（页面根节点另有兜底，见 NoteEdit.vue）。
      attributes: { spellcheck: 'false', autocorrect: 'off', autocapitalize: 'off' },
      handleClick: (_view, _position, event) => jumpToNoteAnchor(event),
      handleDOMEvents: { dblclick: editCalloutHeading },
      handleDoubleClickOn: (view, _pos, node, nodePos, event) => openNodeEditor(view, node, nodePos, event),
      handleKeyDown: editAtSelection,
    },
    onUpdate: onDocumentUpdate,
    onTransaction: handleTransaction,
    onSelectionUpdate: refreshTableContext,
  })
  setCodeBlockViewportActivity(editor.value, props.active && props.visible, props.autoHtmlPreview)
  lastEmitted = initial
  lastPropContent = props.content || ''
  receiveExternalContent(lastPropContent)
  externalSync.setAvailable(previewAvailable())
  if (!props.readonly) refreshTableContext()
  if (previewAvailable() && !props.readonly) emit('toolbar-change')
  window.addEventListener('hashchange', hashChanged)
  nextTick(revealLinkedBlock)
})
onBeforeUnmount(() => {
  contentSync.cancel()
  externalSync.cancel()
  if (layoutFrame) cancelAnimationFrame(layoutFrame)
  window.removeEventListener('hashchange', hashChanged)
  invalidateToolbarTargets()
  clearCodeBlockViewportActivity(editor.value)
  editor.value?.destroy()
  editor.value = null
})

watch(() => props.active, active => {
  refreshTableContext()
  if (!active) { actions.value?.close(); return }
  revealedHash = ''
  nextTick(revealLinkedBlock)
})

watch([() => props.active, () => props.visible, () => props.autoHtmlPreview], () => {
  setCodeBlockViewportActivity(editor.value, props.active && props.visible, props.autoHtmlPreview)
  // Read both patched props before restoring visibility, avoiding an older queued render.
  if (props.content !== lastPropContent) {
    lastPropContent = props.content || ''
    receiveExternalContent(lastPropContent)
  }
  externalSync.setAvailable(previewAvailable())
  if (!previewAvailable()) invalidateToolbarTargets()
  else if (!props.readonly) emit('toolbar-change')
  if (!previewAvailable() && layoutFrame) { cancelAnimationFrame(layoutFrame); layoutFrame = 0 }
})

/** Recognize Markdown formatting at the paste caret and clean ordinary rich HTML. */
const BlockPaste = Extension.create({
  name: 'blockPaste',
  addProseMirrorPlugins() {
    return [new Plugin({ props: {
      handlePaste: handleMarkdownPaste,
      transformPastedHTML(html) {
        const { html: cleaned, droppedImages } = sanitizePastedHtml(html)
        if (droppedImages) {
          ElMessage.info(`已忽略粘贴内容里的 ${droppedImages} 张内嵌大图（base64 太大，会把笔记撑到几百 KB）`)
        }
        return renderMathInHtml(cleaned, { renderKatex: false })
      },
    } })]
  },
})
watch(
  () => props.content,
  (v) => {
    lastPropContent = v || ''
    receiveExternalContent(lastPropContent)
  },
)
// 只读开关中途变化（同一个组件实例被复用）时，跟着切换编辑能力，避免留下可写视图
watch(
  () => props.readonly,
  (v) => {
    const ed = editor.value
    if (!ed || ed.isDestroyed) return
    flushContent()
    ed.setEditable(!v)
    if (v) { actions.value?.close(); invalidateToolbarTargets() }
    refreshTableContext()
  },
)
// Source-line mappings are only needed for the visible source/preview pair.
// Rebuild once when opening that pair instead of reparsing on every saved draft.
watch(() => props.sourceLinesActive, (active) => {
  if (!active || !previewAvailable()) return
  flushContent()
  if (externalSync.hasPending()) return
  refreshDataLines(lastEmitted)
})
</script>

<template>
  <div
    ref="previewRoot"
    class="block-preview"
    :class="{ 'is-readonly': readonly, 'is-compact': compact }"
    @focusin.capture="flushExternalContent"
    @pointerdown.capture="flushExternalContent"
    @keydown.capture="flushExternalContent"
    @focusin="captureCodeFocus"
    @focusout="flushOnBlur"
    @compositionstart="pauseComposition"
    @compositionend="resumeComposition"
    @pointermove="readonly ? null : actions?.hover($event)"
    @pointerleave="readonly ? null : actions?.leave()"
  >
    <div v-if="tableContext" class="block-table-toolbar" role="toolbar" aria-label="表格编辑工具" @mousedown.prevent>
      <span class="block-table-label">
        {{ tableContext.cellSelection ? `已选 ${tableContext.selectedRows}×${tableContext.selectedCols}` : `单元格 ${tableContext.row + 1}/${tableContext.rows} · ${tableContext.col + 1}/${tableContext.cols}` }}
      </span>
      <button v-if="!tableContext.cellSelection" type="button" title="选择当前单元格" @click="selectCurrentCell">选中单元格</button>
      <button type="button" title="在当前光标处换行（Shift+Enter / Alt+Enter）；Enter 移到下一行单元格" :disabled="!tableContext.canLineBreak" @click="breakTableLine()">单元格换行</button>
      <button type="button" title="上方插入行" @click="runTableCommand('addRowBefore')">上方加行</button>
      <button type="button" title="下方插入行" @click="runTableCommand('addRowAfter')">下方加行</button>
      <button type="button" title="左侧插入列" @click="runTableCommand('addColumnBefore')">左侧加列</button>
      <button type="button" title="右侧插入列" @click="runTableCommand('addColumnAfter')">右侧加列</button>
      <button type="button" title="删除当前行" :disabled="tableContext.rows <= 1" @click="runTableCommand('deleteRow')">删行</button>
      <button type="button" title="删除当前列" :disabled="tableContext.cols <= 1" @click="runTableCommand('deleteColumn')">删列</button>
      <button type="button" title="切换首行为表头" @click="runTableCommand('toggleHeaderRow')">{{ tableContext.header ? '取消表头' : '设为表头' }}</button>
      <button type="button" title="合并选中的单元格" :disabled="!tableContext.canMerge" @click="runTableCommand('mergeCells')">合并单元格</button>
      <button type="button" title="拆分当前合并单元格" :disabled="!tableContext.canSplit" @click="runTableCommand('splitCell')">拆分单元格</button>
    </div>
    <EditorContent :editor="editor" />
    <BlockActionMenu v-if="editor && !readonly" ref="actions" :editor="editor" :host="previewRoot" :link-base="linkBase" @outline="emit('outline', $event)" />
    <NoteFormulaDialog v-if="editingNode?.key === 'tex'" v-model="formulaVisible" editing
                       :initial-text="editingNode.node.attrs.tex" :initial-display="editingNode.node.type.name === 'mathBlock'"
                       @insert="saveNodeProperty" />
    <NoteContainerDialog v-if="editingNode?.key === 'type'" v-model="propertyVisible" kind="callout" editing
                         :initial-type="editingNode.node.attrs.type" :initial-title="editingNode.node.attrs.title"
                         :initial-text="editingNode.node.textBetween(0, editingNode.node.content.size, '\n')"
                         @insert="saveNodeProperty" />
    <el-dialog modal-class="note-insert-overlay" v-if="editingNode && propertyTitles[editingNode.key]" v-model="propertyVisible" :title="propertyTitles[editingNode.key]"
               append-to-body width="min(410px, 92vw)" destroy-on-close>
      <el-input v-model="propertyValue" :aria-label="propertyTitles[editingNode.key]" @keydown.enter.prevent="!$event.isComposing && saveNodeProperty()" />
      <template #footer>
        <el-button @click="closeNodeEditor">取消</el-button>
        <el-button type="primary" :disabled="editingNode?.key === 'title' && !propertyValue.trim()" @click="saveNodeProperty">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
/* A4 宽度排版：内容按 A4 纸宽(210mm)居中，所见即所得，方便打印 */
.block-preview { position: relative; min-width: 0; max-width: 100%; }
.block-preview :deep(.tiptap) { position: relative; z-index: 1; }
.block-preview :deep(.tiptap) {
  outline: none;
  font-size: 15px;
  line-height: 1.8;
  color: var(--app-text-1);
  max-width: 210mm;
  min-width: 0;
  overflow-wrap: anywhere;
  margin: 0 auto;
  padding: 24px clamp(14px, 4%, 28px);
}
/* Reserve just enough room for the 28px paragraph grip outside the rule. */
.block-preview :deep(.tiptap[contenteditable="true"] .md-callout) {
  margin-inline-start: clamp(4px, 32px - 4%, 18px);
}
/* 标题字号：**与 md-editor 预览共用同一组变量**（style.css 里的 --md-h1..--md-h6）。
   块编辑器是笔记页的**默认**渲染器（只有 ?editor=md 才走 md-editor），所以这套字号必须两处都有 ——
   否则就是"预览里有字号、日常界面里没有"（实测踩过：改完 md-editor 那套，块编辑器里标题
   仍然走浏览器默认值，被粘贴带进来的行内字号压成正文大小，看起来像"转成 H2 没反应"）。
   数字只存在一处（那些变量），这里只引用。 */
.block-preview :deep(.tiptap h1) { font-size: var(--md-h1) !important; line-height: 1.35; font-weight: 700; margin: 1.6em 0 0.6em; }
.block-preview :deep(.tiptap h2) { font-size: var(--md-h2) !important; line-height: 1.4; font-weight: 650; margin: 1.5em 0 0.55em; }
.block-preview :deep(.tiptap h3) { font-size: var(--md-h3) !important; line-height: 1.45; font-weight: 650; margin: 1.4em 0 0.5em; }
.block-preview :deep(.tiptap h4) { font-size: var(--md-h4) !important; line-height: 1.5; font-weight: 650; margin: 1.3em 0 0.45em; }
/* h5/h6 与正文同号：标题不比正文小，用字重与颜色区分 */
.block-preview :deep(.tiptap h5) { font-size: var(--md-h5) !important; line-height: 1.55; font-weight: 650; letter-spacing: .01em; margin: 1.2em 0 0.4em; }
.block-preview :deep(.tiptap h6) { font-size: var(--md-h6) !important; line-height: 1.55; font-weight: 600; letter-spacing: .01em; color: var(--app-text-2); margin: 1.2em 0 0.4em; }
/* 标题字号口径："改级别清字号代码，谁最近按谁"。
   级别默认值在这里给（复用 style.css 的 --md-h*），元素自身带 !important 防止标题元素上的
   行内 style 盖掉它；但标题**内部**的显式字号不压制 —— 用户改级别时清了一次，
   之后手动改的字号属于最近的一步操作，必须生效（见 utils/fontSize.js）。
   曾经在这里加过 `:is(h1..h6) :not(sup):not(sub):not(code){font-size:inherit!important}`，
   已删除：它能修显示，但会让"后面再改"永远无效。 */
.block-preview :deep(.tiptap blockquote) { margin: 1em 0; padding-left: 14px; border-left: 3px solid var(--app-border); color: var(--app-text-2); }
/* 表格边框 */
.block-preview :deep(.tiptap table) { border-collapse: collapse; table-layout: fixed; width: 100%; margin: 1em 0; }
.block-preview :deep(.tiptap th), .block-preview :deep(.tiptap td) { border: 1px solid var(--app-border); padding: 6px 12px; text-align: left; vertical-align: top; white-space: normal; overflow-wrap: anywhere; }
.block-preview :deep(.tiptap th > p), .block-preview :deep(.tiptap td > p) { margin: 0; }
.block-preview :deep(.tiptap th > p + p), .block-preview :deep(.tiptap td > p + p) { margin-top: .35em; }
.block-preview :deep(.tiptap th) { background: color-mix(in srgb, var(--app-text-1) 6%, transparent); font-weight: 600; }
.block-preview :deep(.tiptap img) { max-width: 100%; height: auto; vertical-align: middle; }
.block-preview :deep(.tableWrapper) { max-width: 100%; overflow-x: auto; }
.block-table-toolbar { position: sticky; top: 8px; z-index: 8; display: flex; flex-wrap: wrap; align-items: center; gap: 5px; width: fit-content; max-width: calc(100% - 24px); max-height: min(136px, 28dvh); overflow: auto; scrollbar-width: thin; margin: 8px auto 12px; padding: 5px 7px; border: 1px solid var(--app-border); border-radius: 8px; background: color-mix(in srgb, var(--app-card) 94%, transparent); box-shadow: 0 4px 18px #0002; font-size: 12px; }
.block-table-toolbar button { flex-shrink: 0; min-height: 26px; white-space: nowrap; border: 1px solid var(--app-border-weak); border-radius: 5px; padding: 3px 7px; background: transparent; color: var(--app-text-1); cursor: pointer; font: inherit; }
.block-table-toolbar button:hover { background: var(--app-brand-soft); }
.block-table-toolbar button:focus-visible { outline: 2px solid var(--app-brand); outline-offset: 1px; }
.block-table-toolbar button:disabled { opacity: .45; cursor: default; }
.block-table-label { color: var(--app-text-2); margin-right: 2px; white-space: nowrap; }
.block-preview :deep(.selectedCell) { background: color-mix(in srgb, var(--app-brand) 16%, transparent); box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--app-brand) 60%, transparent); }
.block-preview :deep(.tiptap ul[data-type="taskList"]) { list-style: none; padding-left: 0; }
.block-preview :deep(.tiptap li[data-type="taskItem"]) { display: flex; align-items: flex-start; gap: 8px; }
.block-preview :deep(.tiptap li[data-type="taskItem"] > label) { flex: 0 0 auto; padding-top: 3px; user-select: none; }
.block-preview :deep(.tiptap li[data-type="taskItem"] > div) { flex: 1; min-width: 0; }
.block-preview :deep(.tiptap li[data-type="taskItem"] > div > p) { margin: 0; }
.block-preview :deep(.tiptap li[data-type="taskItem"] input[type="checkbox"]) { accent-color: var(--app-brand); cursor: pointer; }

/* ============================================================
   紧凑档（compact）：速查卡那种 280px 宽的索引卡里用。
   默认那套是给笔记页/A4 宽栏调的（15px/1.8、标题按 --md-h* 铺开、表格 100% 宽），
   放进小卡里会又挤又乱 —— 这里整体降一档、去掉页面级留白，并收紧块间距。
   与 md-editor 时代的「卡片迷你排版」保持同一套尺度，视觉上是同一个东西的两种渲染。
   ============================================================ */
.block-preview.is-compact :deep(.tiptap) {
  font-size: 12.5px;
  line-height: 1.7;
  max-width: none;
  margin: 0;
  padding: 0;
}

/* !important 是必须的：默认那套标题字号也带 !important（复用 style.css 的 --md-h*），
   紧凑档靠特异性 + !important 才能胜过它。 */
.block-preview.is-compact :deep(.tiptap h1),
.block-preview.is-compact :deep(.tiptap h2),
.block-preview.is-compact :deep(.tiptap h3),
.block-preview.is-compact :deep(.tiptap h4),
.block-preview.is-compact :deep(.tiptap h5),
.block-preview.is-compact :deep(.tiptap h6) {
  font-size: 13px !important;
  line-height: 1.4;
  margin: 0.5em 0 0.25em;
}

.block-preview.is-compact :deep(.tiptap p) { margin: 0.3em 0; }
.block-preview.is-compact :deep(.tiptap ul),
.block-preview.is-compact :deep(.tiptap ol) { margin: 0.25em 0; padding-left: 1.05em; }
.block-preview.is-compact :deep(.tiptap li) { margin: 0.1em 0; }
.block-preview.is-compact :deep(.tiptap blockquote) { margin: 0.3em 0; padding-left: 0.65em; }
.block-preview.is-compact :deep(.tiptap hr) { margin: 0.6em 0; }
.block-preview.is-compact :deep(.tiptap img) { max-width: 100%; }

/* 表格不在卡里横竖滚动，按内容撑开、被卡片裁掉即可（放大后看全） */
.block-preview.is-compact :deep(.tiptap table) {
  table-layout: auto;
  width: max-content;
  min-width: 100%;
  margin: 0.3em 0;
  font-size: 0.97em;
}
.block-preview.is-compact :deep(.tiptap th),
.block-preview.is-compact :deep(.tiptap td) {
  padding: 0.2em 0.5em;
  white-space: nowrap;
}

/* 代码块：外边距收紧；CodeMirror 的字号要写到组件内部的 .cm-editor 上 */
.block-preview.is-compact :deep(.code-block-cm) { margin: 0.4em 0; border-radius: 8px; }
.block-preview.is-compact :deep(.code-block-cm-host .cm-editor),
.block-preview.is-compact :deep(.code-block-cm-host .cm-editor .cm-scroller),
.block-preview.is-compact :deep(.code-block-cm-host .cm-editor .cm-content),
.block-preview.is-compact :deep(.code-block-cm-host .cm-editor .cm-gutters),
.block-preview.is-compact :deep(.code-block-cm-host .cm-source-placeholder) {
  font-size: 12.5px;
}
.block-preview.is-compact :deep(.code-block-cm .cm-head) { gap: 6px; padding: 3px 8px; }

@media (max-width: 520px) {
  .block-preview :deep(.tiptap) { padding: 16px 14px; }
  .block-preview :deep(.tiptap[contenteditable="true"] .md-callout) { margin-inline-start: 18px; }
  .block-preview :deep(.tiptap th), .block-preview :deep(.tiptap td) { padding: 6px 8px; }
}

</style>
