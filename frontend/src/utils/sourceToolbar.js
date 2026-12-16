import MarkdownIt from 'markdown-it'
import { createMarkdownLink, validateLinkHref } from './noteLinks.js'
import { tableCells } from './noteTable.js'
import { calloutLabels, calloutOpener } from './callout.js'
import { DEFAULT_FLOWCHART_SOURCE } from './flowchart.js'
import { EditorState, StateEffect, StateField } from '@codemirror/state'
import { isolateHistory, redo, redoDepth, undo, undoDepth } from '@codemirror/commands'
import { stripFontSizeInHtml } from './fontSize.js'
import { appearancePatch, inlineRuns, rewriteRuns, styleOf } from './sourceInline.js'

const { unescapeAll, escapeHtml } = new MarkdownIt().utils
const appendTools = ['flowchart', 'htmlDemo', 'image', 'hr', 'table', 'formula']
const convertSelection = (name, value) => ['formula', 'flowchart', 'htmlDemo'].includes(name) && value?.replaceSelection === true

// Table contents are plain text, not Markdown supplied by the document.
// Entity encoding keeps literal pipes intact even in the source table editor.
function cellText(value) {
  return escapeHtml(value).replace(/[|\\\x60*_[\]~$]/g, ch => '&#' + ch.charCodeAt(0) + ';')
    .replace(/\r\n?|\n/g, '<br>')
}

function literalLabel(text) {
  return String(text).replace(/[\r\n]+/g, ' ').replace(/[\\\x60*_[\]<>]/g, '\\$&')
}

/** Build a CodeMirror edit at the supplied selection without changing the source elsewhere. */
export function createSourceInsert(source, selection, name, arg) {
  const text = String(source ?? '')
  const range = normalizeRange(selection, text.length)
  if (!range) return null
  // Only commands that reuse the selection as their body may replace it.
  const { to } = range
  const append = appendTools.includes(name) && !convertSelection(name, arg)
  const from = append ? to : range.from
  const selected = text.slice(from, to)

  function edit(insert, anchor = insert.length, head = anchor) {
    return {
      changes: { from, to, insert },
      selection: { anchor: from + anchor, head: from + head },
    }
  }

  // Leave the original prefix and suffix intact. New blank lines isolate a block even
  // when the caret is in the middle of a paragraph rather than at a line boundary.
  function block(body, anchor = body.length, head = anchor) {
    const before = text.slice(0, from)
    const after = text.slice(to)
    const leading = before ? '\n'.repeat(Math.max(0, 2 - trailingNewlines(before) - leadingNewlines(body))) : ''
    const trailing = after ? '\n'.repeat(Math.max(0, 2 - leadingNewlines(after) - trailingNewlines(body))) : ''
    return edit(leading + body + trailing, leading.length + anchor, leading.length + head)
  }

  function fenced(source, lang) {
    const fence = '\x60'.repeat(Math.max(3, longestBackticks(source) + 1))
    const start = fence.length + lang.length + 1
    // The newline that introduces the closing fence is separate from the HTML source.
    const newline = name !== 'htmlDemo' && source.endsWith('\n') ? '' : '\n'
    return block(fence + lang + '\n' + source + newline + fence, start, start + source.length)
  }

  switch (name) {
    case 'pasteText':
      return typeof arg === 'string' && arg.length ? edit(arg.replace(/\r\n?/g, '\n')) : null
    case 'inlineCode': {
      const inner = selected || '代码'
      const delimiter = '`'.repeat(Math.max(1, longestBackticks(inner) + 1))
      const padding = /^`|`$/.test(inner) || (/^ .* $/s.test(inner) && /\S/.test(inner)) ? ' ' : ''
      const start = delimiter.length + padding.length
      return edit(delimiter + padding + inner + padding + delimiter, start, start + inner.length)
    }
    case 'link': {
      const url = String(arg ?? '').trim()
      if (!url) return null
      const label = selected || url
      const escaped = label.replace(/\\/g, '\\\\').replace(/\[/g, '\\[').replace(/\]/g, '\\]')
      return edit('[' + escaped + '](' + linkDestination(url) + ')', 1, 1 + escaped.length)
    }
    case 'noteLink': {
      const label = String(arg?.text ?? '') || selected || String(arg?.href ?? '')
      const insert = createMarkdownLink(label, arg?.href)
      return insert ? edit(insert) : null
    }
    case 'image': {
      const url = String(typeof arg === 'string' ? arg : arg?.src ?? '').trim()
      const local = /^(?:data:image\/[\w.+-]+[;,]|blob:)[^\s<>\\]+$/i.test(url)
      if (!local && (!validateLinkHref(url.replaceAll(' ', '%20')) || /^mailto:/i.test(url))) return null
      const alt = literalLabel(arg?.alt ?? '图片描述')
      return edit('![' + alt + '](' + linkDestination(url) + ')', 2, 2 + alt.length)
    }
    case 'hr':
      return block('---', 3)
    case 'formula': {
      const tex = String(arg?.tex ?? '').trim().replace(/\r\n?/g, '\n')
      if (!tex) return null
      return arg.display ? block('$$\n' + tex + '\n$$') : edit('$' + tex + '$')
    }
    case 'codeBlock': {
      const lang = String(arg ?? '').trim().replace(/[\r\n`]/g, '')
      return fenced(selected, lang)
    }
    case 'htmlDemo': {
      if (typeof arg?.source !== 'string' || !arg.source.trim() || (convertSelection(name, arg) && !selected.trim())) return null
      return fenced(arg.source.replace(/\r\n?/g, '\n'), 'html')
    }
    case 'flowchart': {
      const source = String(arg?.source ?? '').replace(/\r\n?/g, '\n')
      if (convertSelection(name, arg) && (!source.trim() || !selected.trim())) return null
      return fenced(source || DEFAULT_FLOWCHART_SOURCE, 'mermaid')
    }
    case 'table': {
      const cells = tableCells(arg)
      if (!cells) return null
      const row = values => '| ' + values.join(' | ') + ' |'
      const lines = cells.map(values => row(values.map(cellText)))
      lines.splice(1, 0, row(cells[0].map(() => '---')))
      return block(lines.join('\n'), cells.length > 1 ? lines[0].length + lines[1].length + 4 : 2)
    }
    case 'details': {
      const inner = selected || '折叠内容'
      const title = String(arg?.title ?? '').replace(/[\r\n]+/g, ' ').trim() || '点击展开'
      const prefix = '<details>\n<summary>' + escapeHtml(title) + '</summary>\n\n'
      return block(prefix + inner + '\n\n</details>', prefix.length, prefix.length + inner.length)
    }
    case 'callout': {
      const inner = selected || '提示内容'
      const type = arg?.type ?? 'tip'
      if (typeof type !== 'string' || !Object.hasOwn(calloutLabels, type) || /^\s*:::\s*$/m.test(inner)) return null
      const prefix = calloutOpener(type, arg?.title) + '\n'
      return block(prefix + inner + '\n:::', prefix.length, prefix.length + inner.length)
    }
    case 'todo': {
      if (selected.includes('\n')) return lineEdit(selectedLines(EditorState.create({ doc: text }).doc, range), range, 'todo')
      const inner = selected || '任务'
      const prefix = '- [ ] '
      return block(prefix + inner, prefix.length, prefix.length + inner.length)
    }
    case 'markdown': {
      const body = String(arg ?? '')
      if (!body) return null
      return block(body)
    }
    default:
      return null
  }
}

function normalizeRange(selection, length) {
  if (!Number.isFinite(selection?.from) || !Number.isFinite(selection?.to)) return null
  const from = Math.max(0, Math.min(length, Math.trunc(selection.from)))
  const to = Math.max(0, Math.min(length, Math.trunc(selection.to)))
  return { from: Math.min(from, to), to: Math.max(from, to) }
}

function leadingNewlines(text) { return text.match(/^\n*/)[0].length }
function trailingNewlines(text) { return text.match(/\n*$/)[0].length }
function longestBackticks(text) {
  return Math.max(0, ...Array.from(text.matchAll(/`+/g), match => match[0].length))
}
function linkDestination(url) {
  // Angle destinations keep spaces and parentheses from terminating Markdown links.
  return '<' + url.replace(/</g, '%3C').replace(/>/g, '%3E').replace(/[\r\n]/g, '') + '>'
}

const prefixCommands = ['para', 'h1', 'h2', 'h3', 'h4', 'quote', 'ul', 'ol', 'todo', 'align']
const styleCommands = ['bold', 'italic', 'underline', 'strike', 'sup', 'sub', 'color', 'bg', 'size', 'mark', 'painter', 'paint', 'clear']
const insertCommands = ['inlineCode', 'link', 'noteLink', 'unlink', 'image', 'hr', 'formula', 'codeBlock', 'flowchart', 'htmlDemo', 'table', 'details', 'callout', 'markdown']
const allCommands = [...prefixCommands, ...styleCommands, ...insertCommands, 'list', 'pasteText']

// CodeMirror reuses unchanged Text subtrees after an edit. Scan each leaf's
// fence lines once, so typing near the end never reparses the whole article.
const markerCache = new WeakMap()
function fenceMarkers(doc) {
  if (markerCache.has(doc)) return markerCache.get(doc)
  const markers = []
  if (doc.children) {
    let base = 0
    for (const child of doc.children) {
      for (const m of fenceMarkers(child)) markers.push({ ...m, from: m.from + base, to: m.to + base })
      base += child.length + 1
    }
  } else {
    for (const m of doc.toString().matchAll(/^[ \t]*(\x60{3,}|~{3,}|\$\$|\\\[|\\\])(.*)$/gm)) {
      markers.push({ token: m[1], bare: !m[2].trim(), from: m.index, to: m.index + m[0].length })
    }
  }
  markerCache.set(doc, markers)
  return markers
}

function protectedBlocks(doc) {
  const ranges = []
  let fence
  for (const { token, bare, from, to } of fenceMarkers(doc)) {
    if (fence) {
      if (token.startsWith(fence) && bare) {
        ranges.at(-1).to = to
        ranges.at(-1).closed = true
        fence = null
      }
    } else if (token !== '\\]' && (!['$$', '\\['].includes(token) || bare)) {
      fence = token === '\\[' ? '\\]' : token
      ranges.push({ from, to: doc.length })
    }
  }
  return ranges
}

function describeLine(line, selection, protectedLine) {
  const { text } = line
  const [prefix, indent, marker = ''] = /^([ \t]*)(#{1,6}[ \t]+|>[ \t]*|[-*+][ \t]+\[[ xX]\][ \t]+|[-*+][ \t]+|\d+[.)][ \t]+)?/.exec(text)
  const html = /^<(p|h[1-6])\s+style=["']text-align:\s*(left|right|center|justify);?["']>(.*)<\/\1>$/i.exec(text.slice(prefix.length))
  const para = marker.startsWith('#') ? 'h' + marker.trim().length : marker.startsWith('>') ? 'quote' : html?.[1].startsWith('h') ? html[1] : 'para'
  const list = marker.includes('[') ? 'todo' : /^\d/.test(marker) ? 'ol' : /^[-*+]/.test(marker) ? 'ul' : ''
  const align = html?.[2] || 'left'
  const body = html ? html[3] : text.slice(prefix.length)
  const start = html ? text.indexOf('>', prefix.length) + 1 : prefix.length
  const clamp = pos => Math.max(0, Math.min(body.length, pos - line.from - start))
  const from = clamp(selection.from), to = clamp(selection.to)
  const links = []
  const runs = protectedLine ? null : inlineRuns(body, from, to, link => links.push(link))
  return { line, indent, marker, para, list, align, body, start, from, to, runs, protectedLine, links }
}

function selectedLines(doc, selection) {
  const first = doc.lineAt(selection.from)
  const last = doc.lineAt(Math.max(selection.from, selection.to - 1))
  const ranges = protectedBlocks(doc).filter(r => r.to >= first.from && r.from <= last.to)
  const rows = []
  let i = 0
  for (let number = first.number; number <= last.number; number++) {
    const line = doc.line(number)
    while (ranges[i] && ranges[i].to < line.from) i++
    rows.push(describeLine(line, selection, ranges[i]?.from <= line.to))
  }
  return rows
}

function common(styles, fallback) {
  if (!styles.length) return fallback
  const merged = { ...styles[0] }
  for (const item of styles) {
    for (const key in merged) if (item[key] !== merged[key]) merged[key] = 'mixed'
  }
  return merged
}

function activeLink(rows, range) {
  if (rows.length !== 1 || !rows[0].links.length) return null
  const row = rows[0]
  const base = row.line.from + row.start
  return row.links.findLast(link => range.from >= base + link.from && range.from < base + link.to && range.to <= base + link.to) || null
}

function linkContent(row, link) {
  const href = row.body.slice(link.urlFrom, link.urlTo).replace(/^<(.*)>$/, '$1')
  const leaves = row.runs?.filter(run => run.marks.includes(link.mark)) || []
  const text = leaves.length ? leaves.map(run => run.text).join('') : row.body.slice(link.start, link.end)
  return { href: unescapeAll(href), text: unescapeAll(text) }
}

export function sourceLinkAtSelection(view) {
  const state = view?.state
  if (!state || state.selection.ranges.length !== 1) return null
  const range = state.selection.main
  const rows = selectedLines(state.doc, range)
  const link = activeLink(rows, range)
  return link ? linkContent(rows[0], link) : null
}

// Keep the exact label (including mixed emphasis) on destination-only edits.
// Renaming retains the styles common to the whole label and any link title.
function editLink(row, link, name, value) {
  const base = row.line.from + row.start
  const from = base + link.from, to = base + link.to
  let label = row.body.slice(link.start, link.end)
  if (name === 'unlink') {
    return { changes: { from, to, insert: label }, selection: { anchor: from, head: from + label.length } }
  }
  if (!validateLinkHref(value?.href)) return null
  const existing = linkContent(row, link)
  const href = value.href.trim()
  const target = href === existing.href ? row.body.slice(link.urlFrom, link.urlTo) : linkDestination(href)
  if (value.text && value.text !== existing.text) {
    const leaves = row.runs?.filter(run => run.marks.includes(link.mark)) || []
    const marks = leaves[0]?.marks || []
    const common = marks.slice(marks.indexOf(link.mark) + 1)
      .filter(m => m.kind !== 'inlineCode' && leaves.every(run => run.marks.includes(m)))
    label = literalLabel(value.text)
    for (const mark of common.reverse()) label = mark.open + label + mark.close
  }
  const insert = '[' + label + row.body.slice(link.end, link.urlFrom) + target + row.body.slice(link.urlTo, link.to)
  return { changes: { from, to, insert }, selection: { anchor: from + 1, head: from + 1 + label.length } }
}

function toolbarState(state, rows) {
  const range = state.selection.main
  const link = activeLink(rows, range)
  const selected = rows.flatMap(row => row.runs?.filter(r => r.selected) || [])
  const nonblank = selected.filter(run => run.text.trim())
  const styles = (nonblank.length ? nonblank : selected).map(styleOf)
  const visual = common(styles, styleOf())
  const paragraphs = rows.filter(r => r.line.text.trim() || rows.length === 1)
  const block = common(paragraphs.map(({ para, list, align }) => ({ para, list, align })), { para: 'para', list: '', align: 'left' })
  const disabled = new Set()
  const disable = (...items) => items.forEach(item => disabled.add(item))
  if (state.readOnly || state.selection.ranges.length !== 1 || rows.every(row => row.protectedLine)) disable(...allCommands)
  else if (rows.some(row => row.protectedLine)) disable(...prefixCommands, ...insertCommands, 'list')
  if (rows.some(row => !row.runs && !row.protectedLine)) disable(...styleCommands)
  if (selected.length && selected.every(r => r.literal)) {
    disable(...styleCommands, ...insertCommands)
    if (visual.inlineCode === true && !state.readOnly && state.selection.ranges.length === 1) disabled.delete('inlineCode')
  }
  if (!state.readOnly && state.selection.ranges.length === 1) {
    disabled.delete('pasteText')
    if (link) {
      for (const name of ['link', 'noteLink', 'unlink']) disabled.delete(name)
    } else {
      disable('unlink')
      if (rows.some(row => row.links.some(l => row.from < l.to && row.to > l.from))) disable('link', 'noteLink')
    }
    // A complete fenced block may be wrapped like any other block. Never
    // allow a selection crossing only one end of a fence to break its syntax.
    if (!range.empty && rows.some(row => row.protectedLine) &&
        protectedBlocks(state.doc).every(b => b.to < range.from || b.from >= range.to ||
          (b.closed && b.from >= range.from && b.to <= range.to))) {
      for (const name of ['details', 'callout', 'flowchart', 'htmlDemo', 'formula']) disabled.delete(name)
    }
  }
  // Markdown links, code and TeX would turn into literal source inside an HTML block.
  if (rows.some(row => row.list || row.para === 'quote' || row.runs?.some(r => r.literal || r.marks.some(m => m.kind === 'link')))) disable('align')
  return {
    ...visual, ...block, ...state.field(pendingStyles, false),
    hasSelection: !range.empty, link: !!link, disabled: [...disabled],
    canUndo: !state.readOnly && undoDepth(state) > 0, canRedo: !state.readOnly && redoDepth(state) > 0,
  }
}

export function sourceToolbarState(view) {
  const { state } = view
  return toolbarState(state, selectedLines(state.doc, state.selection.main))
}

// Replace only the selected rows. Both ends of the selection stay on the
// original text, including when the last newline or a prefix was selected.
function editRows(rows, range, transform) {
  const from = rows[0].line.from, to = rows.at(-1).line.to
  let insert = '', start, end
  for (const row of rows) {
    if (row !== rows[0]) insert += '\n'
    const result = transform(row)
    if (result && result.from != null) {
      start ??= from + insert.length + result.from
      end = from + insert.length + result.to
    }
    insert += result?.text ?? row.line.text
  }
  if (start == null) return null
  const reverse = range.anchor > range.head
  return { changes: { from, to, insert }, selection: { anchor: reverse ? end : start, head: reverse ? start : end } }
}

function headingText(row, end = row.body.length) {
  // Strip only parsed style attributes. A pasted example containing a literal
  // style="font-size: …" in inline code is source text and must stay untouched.
  const tags = new Set(row.runs?.flatMap(run => run.marks.filter(m => m.tag && m.start < end)))
  let text = row.body.slice(0, end)
  for (const tag of [...tags].reverse()) {
    if (tag.start + tag.open.length > end) continue
    text = text.slice(0, tag.start) + stripFontSizeInHtml(tag.open) + text.slice(tag.start + tag.open.length)
  }
  return text
}

function lineEdit(rows, range, name, value) {
  if (name === 'align' && !['left', 'center', 'right', 'justify'].includes(value)) return null
  const toggleOff = ['ul', 'ol', 'todo', 'quote'].includes(name)
    && rows.every(row => !row.line.text.trim() || row.list === name || row.para === name)
    && rows.some(row => row.list === name || row.para === name)
  let index = 0
  return editRows(rows, range, row => {
    if (row.protectedLine || (rows.length > 1 && !row.line.text.trim())) return null
    const kind = name === 'align' ? row.para : toggleOff ? 'para' : name
    const align = name === 'align' ? value : /^h\d$|^para$/.test(kind) ? row.align : 'left'
    const heading = /^h\d$/.test(kind)
    let body = heading && name !== 'align' ? headingText(row) : row.body
    let from = body === row.body ? row.from : headingText(row, row.from).length
    let to = body === row.body ? row.to : headingText(row, row.to).length
    let prefix = row.indent, suffix = ''
    if (align !== 'left') {
      const tag = heading ? kind : 'p'
      prefix += '<' + tag + ' style="text-align: ' + align + '">'
      suffix = '</' + tag + '>'
      if (row.runs && name === 'align' && row.align === 'left') {
        const rendered = rewriteRuns(row.runs, {}, true)
        body = rendered.text
        from = rendered.from ?? from
        to = range.empty ? from : rendered.to ?? to
      }
    } else if (heading) prefix += '#'.repeat(+kind[1]) + ' '
    else if (kind === 'quote') prefix += '> '
    else if (kind === 'ul') prefix += '- '
    else if (kind === 'ol') prefix += ++index + '. '
    else if (kind === 'todo') prefix += row.list === 'todo' ? row.marker : '- [ ] '
    return { text: prefix + body + suffix, from: prefix.length + from, to: prefix.length + to }
  })
}

function styleEdit(rows, range, patch) {
  return editRows(rows, range, row => {
    if (!row.runs || (row.from === row.to && patch.inlineCode !== false)) return null
    const result = rewriteRuns(row.runs, patch, row.align !== 'left')
    const prefix = row.line.text.slice(0, row.start)
    const suffix = row.line.text.slice(row.start + row.body.length)
    if (result.from == null) return null
    return { text: prefix + result.text + suffix, from: row.start + result.from, to: row.start + result.to }
  })
}

const openMarks = marks => marks.map(m => m.open).join('')
const closeMarks = marks => marks.map(m => m.close).reverse().join('')

// Selecting "word" inside **word** should keep its emphasis inside a
// collapsible section. Split partially selected runs at both block edges.
function replaceBlock(source, rows, range, name, value) {
  const first = rows[0], last = rows.at(-1)
  const left = first.runs?.find(r => r.selected && r.from === first.from)?.marks.slice() || []
  const right = last.runs?.find(r => r.selected && r.to === last.to)?.marks.slice() || []
  let { from, to } = range
  while (left.length && from === first.line.from + first.start + left.at(-1).start + left.at(-1).open.length) {
    from -= left.pop().open.length
  }
  while (right.length && to === last.line.from + last.start + right.at(-1).end) {
    to += right.pop().close.length
  }
  const wrapper = name === 'details' || name === 'callout'
  if (wrapper && first.marker && from === first.line.from + first.start && to >= first.line.to) from = first.line.from
  if (!left.length && !right.length && from === range.from && to === range.to) {
    return createSourceInsert(source, range, name, value)
  }
  const before = source.slice(0, from) + closeMarks(left)
  const inner = wrapper ? openMarks(left) + source.slice(from, to) + closeMarks(right) : source.slice(range.from, range.to)
  const after = openMarks(right) + source.slice(to)
  const edit = createSourceInsert(before + inner + after, { from: before.length, to: before.length + inner.length }, name, value)
  if (!edit) return null
  edit.changes = { from, to, insert: closeMarks(left) + edit.changes.insert + openMarks(right) }
  return edit
}

function insertEdit(state, rows, name, value) {
  const range = state.selection.main
  const source = state.doc.toString()
  if (name === 'unlink' || name === 'noteLink' || name === 'link') {
    const link = activeLink(rows, range)
    if (link) return editLink(rows[0], link, name, name === 'link' ? { href: value } : value)
    if (name === 'unlink') return null
  }
  if (!range.empty && (['details', 'callout', 'codeBlock'].includes(name) ||
      (convertSelection(name, value) && (name !== 'formula' || value.display)))) {
    return replaceBlock(source, rows, range, name, value)
  }
  if (convertSelection(name, value) || !appendTools.includes(name)) {
    return createSourceInsert(source, range, name, value)
  }
  // If the selection ends at a closing delimiter, insert after it instead of
  // turning the closing tag into a stray paragraph after a table or formula.
  const last = rows.at(-1)
  const run = last.runs?.find(r => r.selected && r.to === last.to)
  const marks = run?.marks.slice() || []
  let pos = range.to
  while (marks.length && last.line.from + last.start + marks.at(-1).end === pos) {
    pos += marks.pop().close.length
  }
  const block = name !== 'image' && (name !== 'formula' || value?.display)
  if (block && last.align !== 'left') pos = last.line.to
  const edit = createSourceInsert(source, { from: pos, to: pos }, name, value)
  if (!edit || !block || !marks.length || pos === last.line.to) return edit
  const close = closeMarks(marks)
  const reopen = openMarks(marks)
  edit.changes.insert = close + edit.changes.insert + reopen
  edit.selection.anchor += close.length
  edit.selection.head += close.length
  return edit
}

// Empty selections set typing styles on this editor only. No placeholders or
// document changes are made until text is actually entered.
const setPending = StateEffect.define()
const pendingStyles = StateField.define({
  create: () => null,
  update(current, tr) {
    const next = tr.effects.find(effect => effect.is(setPending))
    if (next) return next.value
    return tr.docChanged || !tr.newSelection.eq(tr.startState.selection) ? null : current
  },
})
const styledTyping = EditorState.transactionFilter.of(tr => {
  const patch = tr.startState.field(pendingStyles, false)
  if (!patch || !tr.docChanged || !tr.isUserEvent('input.type')) return tr
  const from = tr.startState.selection.main.from, to = tr.newSelection.main.to
  if (from >= to || !tr.newSelection.main.empty) return tr
  const range = { from, to }
  const edit = styleEdit(selectedLines(tr.newDoc, range), range, patch)
  if (!edit) return tr
  return [tr, { sequential: true, changes: edit.changes, selection: { anchor: edit.selection.head } }]
})

export function runSourceCommand(view, name, value) {
  if (name === 'undo' || name === 'redo') {
    if (!view?.state || view.state.readOnly) return false
    const changed = name === 'undo' ? undo(view) : redo(view)
    if (changed) view.focus?.()
    return changed
  }
  if (!allCommands.includes(name) || name === 'painter' || name === 'list') return undefined
  const state = view?.state
  if (!state || state.readOnly || state.selection.ranges.length !== 1) return false
  const range = state.selection.main
  const rows = selectedLines(state.doc, range)
  const active = toolbarState(state, rows)
  if (active.disabled.includes(name)) return false
  let edit
  if (prefixCommands.includes(name)) edit = lineEdit(rows, range, name, value)
  else if (styleCommands.includes(name)) {
    const patch = name === 'mark' ? { bg: active.bg ? '' : '#fff3a3' } : appearancePatch(name, value, active)
    if (!patch) return false
    if (range.empty) {
      const pending = state.field(pendingStyles, false)
      const effects = [setPending.of({ ...pending, ...patch })]
      if (pending === undefined) effects.unshift(StateEffect.appendConfig.of([pendingStyles, styledTyping]))
      view.dispatch({ effects })
      view.focus?.()
      return true
    }
    edit = styleEdit(rows, range, patch)
  } else if (name === 'inlineCode' && active.inlineCode === true) {
    edit = styleEdit(rows, range, { inlineCode: false })
  } else edit = insertEdit(state, rows, name, value)
  if (!edit) return false
  if (edit.changes.insert === state.doc.sliceString(edit.changes.from, edit.changes.to)) {
    if (name === 'pasteText') view.dispatch({ selection: edit.selection })
    view.focus?.()
    return true
  }
  view.dispatch({ ...edit, annotations: isolateHistory.of('full'), scrollIntoView: true })
  // CodeMirror otherwise infers redo selection by mapping the old selection
  // through the replaced range, which can reverse its ends for partial styles.
  // Record the exact result without adding another document undo event.
  view.dispatch({ selection: view.state.selection })
  view.focus?.()
  return true
}
