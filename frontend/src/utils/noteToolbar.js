import {
  Undo2, Redo2, Paintbrush, Bold, Italic, Underline, Highlighter, Eraser,
  AlignLeft, AlignCenter, AlignRight, List, ListOrdered, ListTodo, Code,
  SquareCode, Radical, Table2, Link2, Plus, Ellipsis, Image, Quote, PanelTopClose,
  Info, Network, Workflow, Minus, Baseline, Strikethrough, Superscript, Subscript,
  Heading1, Heading2, Heading3, Heading4, Type, CaseSensitive, FileCode2,
} from '@lucide/vue'
import { StateEffect } from '@codemirror/state'
import { EditorView } from '@codemirror/view'

const item = (label, icon, shortcut, width = 36) => ({ label, icon, shortcut, width })
export const tools = {
  undo: item('撤销', Undo2, 'Ctrl+Z'), redo: item('重做', Redo2, 'Ctrl+Y'),
  painter: item('格式刷', Paintbrush),
  para: item('正文', Type, null, 83), size: item('字号', CaseSensitive, null, 56),
  h1: item('标题 1', Heading1), h2: item('标题 2', Heading2),
  h3: item('标题 3', Heading3), h4: item('标题 4', Heading4), quote: item('引用', Quote),
  bold: item('加粗', Bold, 'Ctrl+B'), italic: item('斜体', Italic, 'Ctrl+I'),
  underline: item('下划线', Underline, 'Ctrl+U'), strike: item('删除线', Strikethrough),
  sup: item('上标', Superscript), sub: item('下标', Subscript),
  color: item('文字颜色', Baseline, null, 48), bg: item('高亮', Highlighter, null, 48),
  clear: item('清除样式', Eraser),
  align: item('对齐', AlignLeft, null, 46), left: item('左对齐', AlignLeft),
  center: item('居中', AlignCenter), right: item('右对齐', AlignRight),
  list: item('列表', List, null, 46), ul: item('无序列表', List),
  ol: item('有序列表', ListOrdered), todo: item('待办列表', ListTodo),
  inlineCode: item('行内代码', Code), codeBlock: item('代码块', SquareCode, null, 84),
  formula: item('公式', Radical, null, 70), table: item('表格', Table2, null, 84),
  link: item('插入链接', Link2, 'Ctrl+K'), insert: item('插入', Plus, null, 84),
  more: item('更多', Ellipsis), image: item('图片', Image), flowchart: item('流程图', Workflow),
  mindmap: item('思维导图', Network), htmlDemo: item('HTML 演示', FileCode2),
  details: item('折叠块', PanelTopClose), callout: item('提示块', Info), hr: item('分隔线', Minus),
}
export const choices = {
  para: ['para', 'h1', 'h2', 'h3', 'h4', 'quote'],
  align: ['left', 'center', 'right'],
  list: ['ul', 'ol'],
}
const groups = [
  ['undo', 'redo', 'painter'], ['para', 'size'],
  ['bold', 'italic', 'underline', 'color', 'bg', 'clear'],
  ['align', 'list', 'todo'], ['inlineCode', 'codeBlock', 'formula', 'table', 'link'],
  ['insert', 'more'],
]
const collapse = ['link', 'table', 'todo', 'align', 'clear', 'color', 'size', 'inlineCode',
  'list', 'italic', 'underline', 'painter', 'formula', 'codeBlock', 'bg', 'bold', 'redo', 'undo', 'para']

// Account for padding, borders and dividers here so a resize never needs a second DOM measurement.
export function toolbarLayout(width) {
  const compact = width < 580
  const divider = width < 368 ? 5 : width >= 1000 ? 10 : 13
  const units = Object.fromEntries(Object.entries(tools).map(([k, v]) => [k, v.width]))
  if (compact) units.insert = 36
  if (width < 368) Object.assign(units, { para: 68, undo: 30, redo: 30, more: 30, insert: 30, bold: 30, bg: 44 })
  const hidden = new Set()
  let row
  for (const next of [...collapse, null]) {
    row = groups.map(g => g.filter(k => !hidden.has(k))).filter(g => g.length)
    const needed = row.flat().reduce((sum, k) => sum + units[k], (row.length - 1) * divider + 18)
    if (needed <= width || !next) break
    hidden.add(next)
  }
  return {
    row, units, divider, compact,
    insert: [...groups[4].filter(k => hidden.has(k)), 'image', 'flowchart', 'mindmap', 'htmlDemo', 'details', 'callout', 'hr'],
    more: [...groups.slice(0, 4).flat().filter(k => hidden.has(k)), 'strike', 'sup', 'sub'],
  }
}

export function disabledTool(state, key) {
  return !!state.unavailable || (key === 'undo' && !state.canUndo) || (key === 'redo' && !state.canRedo)
    || !!state.disabled?.includes(key) || (key === 'mindmap' && !!state.disabled?.includes('flowchart'))
}

export function formatSample(state) {
  const result = {}
  for (const key of ['bold', 'italic', 'underline', 'strike', 'sup', 'sub', 'color', 'bg', 'size']) {
    if (state[key] !== 'mixed' && state[key] !== undefined) result[key] = state[key]
  }
  return result
}

export function shortcutTool(event) {
  if (event.isComposing || event.altKey || event.shiftKey || !(event.ctrlKey || event.metaKey)) return
  const shortcut = 'Ctrl+' + event.key.toUpperCase()
  return Object.keys(tools).find(key => tools[key].shortcut === shortcut)
}

const observed = new WeakSet()
export function observeSourceToolbar(view, refresh) {
  if (!view?.contentDOM || observed.has(view)) return
  observed.add(view)
  view.dispatch({ effects: StateEffect.appendConfig.of(EditorView.updateListener.of(update => {
    if (update.selectionSet || update.docChanged || update.transactions.length || update.focusChanged) refresh()
  })) })
}
