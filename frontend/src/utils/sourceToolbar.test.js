import assert from 'node:assert/strict'
import test from 'node:test'
import MarkdownIt from 'markdown-it'
import { EditorState } from '@codemirror/state'
import { history, undo } from '@codemirror/commands'
import { createSourceInsert, runSourceCommand, sourceLinkAtSelection, sourceToolbarState } from './sourceToolbar.js'
import { DEFAULT_FLOWCHART_SOURCE, DEFAULT_FLOWCHART_MARKDOWN, DEFAULT_MINDMAP_SOURCE } from './flowchart.js'

const markdown = new MarkdownIt({ html: true })
function apply(source, edit) {
  const { from, to, insert } = edit.changes
  return source.slice(0, from) + insert + source.slice(to)
}
function selectedText(source, edit) {
  const result = apply(source, edit)
  return result.slice(edit.selection.anchor, edit.selection.head)
}

test('block insertion splits at the caret and preserves both paragraph halves', () => {
  const source = '前半段后半段\n\n下一段'
  for (const name of ['hr', 'codeBlock', 'table', 'details', 'callout']) {
    const edit = createSourceInsert(source, { from: 3, to: 3 }, name, name === 'codeBlock' ? 'python' : undefined)
    const result = apply(source, edit)
    assert.deepEqual({ from: edit.changes.from, to: edit.changes.to }, { from: 3, to: 3 })
    assert.ok(result.startsWith('前半段\n\n'), name)
    assert.ok(result.endsWith('\n\n后半段\n\n下一段'), name)
    assert.equal(result.split('下一段').length, 2, name)
  }
})

test('existing blank lines stay intact without redundant separators', () => {
  const source = '前文\n\n后文'
  const edit = createSourceInsert(source, { from: 4, to: 4 }, 'hr')
  assert.equal(apply(source, edit), '前文\n\n---\n\n后文')
  const sourceAtSingleNewline = '前文\n后文'
  const single = createSourceInsert(sourceAtSingleNewline, { from: 3, to: 3 }, 'hr')
  assert.equal(apply(sourceAtSingleNewline, single), '前文\n\n---\n\n后文')
})

test('empty and document-boundary insertions do not gain unnecessary leading blank lines', () => {
  const empty = createSourceInsert('', { from: 0, to: 0 }, 'codeBlock', 'java')
  assert.equal(apply('', empty), '```java\n\n```')
  assert.equal(empty.selection.anchor, 8)
  assert.equal(empty.selection.head, 8)
  assert.equal(apply('正文', createSourceInsert('正文', { from: 0, to: 0 }, 'hr')), '---\n\n正文')
  assert.equal(apply('正文', createSourceInsert('正文', { from: 2, to: 2 }, 'hr')), '正文\n\n---')
})

test('an inserted code fence renders between the original paragraph halves and focuses its empty body', () => {
  const source = 'BeforeAfter'
  const edit = createSourceInsert(source, { from: 6, to: 6 }, 'codeBlock', 'javascript')
  const result = apply(source, edit)
  assert.equal(markdown.render(result), '<p>Before</p>\n<pre><code class="language-javascript">\n</code></pre>\n<p>After</p>\n')
  assert.equal(result.slice(edit.selection.anchor - 1, edit.selection.anchor + 1), '\n\n')
  assert.equal(edit.selection.anchor, edit.selection.head)
})

test('selected code is moved into a fence that cannot be closed by embedded backticks', () => {
  const source = 'Before```x```After'
  const edit = createSourceInsert(source, { from: 6, to: 13 }, 'codeBlock', 'text')
  const result = apply(source, edit)
  assert.equal(selectedText(source, edit), '```x```')
  assert.ok(result.includes('````text\n```x```\n````'))
  assert.equal(result.split('```x```').length, 2)
  assert.ok(markdown.render(result).includes('```x```\n</code>'))
})

test('flowcharts insert the shared Mermaid fence at the caret or after the selected range', () => {
  const source = 'BeforeSelectedAfter\n\nLater'
  for (const [from, to] of [[6, 6], [6, 14]]) {
    const edit = createSourceInsert(source, { from, to }, 'flowchart')
    const result = apply(source, edit)
    assert.equal(result, source.slice(0, to) + '\n\n' + DEFAULT_FLOWCHART_MARKDOWN + '\n\n' + source.slice(to))
    assert.equal(selectedText(source, edit), DEFAULT_FLOWCHART_SOURCE)
    const fence = markdown.parse(result, {}).find(token => token.type === 'fence')
    assert.equal(fence.info, 'mermaid')
    assert.equal(fence.content, DEFAULT_FLOWCHART_SOURCE + '\n')
  }
  const empty = createSourceInsert('', { from: 0, to: 0 }, 'flowchart')
  assert.equal(apply('', empty), DEFAULT_FLOWCHART_MARKDOWN)
  assert.equal(selectedText('', empty), DEFAULT_FLOWCHART_SOURCE)
})

test('a mind map inserted in source mode keeps the selected prose and does not become a flowchart', () => {
  const source = '前言与总结'
  const edit = createSourceInsert(source, { from: 0, to: 2 }, 'flowchart', { source: DEFAULT_MINDMAP_SOURCE, replaceSelection: false })
  const result = apply(source, edit)
  assert.ok(result.startsWith('前言\n\n'))
  assert.ok(result.endsWith('与总结'))
  assert.equal(selectedText(source, edit), DEFAULT_MINDMAP_SOURCE)
  assert.equal(markdown.parse(result, {}).find(token => token.type === 'fence').content, DEFAULT_MINDMAP_SOURCE + '\n')
})

test('flowchart source insertion and its editable selection undo together without touching another draft', () => {
  const source = 'BeforeSelectedAfter'
  let state = EditorState.create({ doc: source, selection: { anchor: 6, head: 14 }, extensions: [history()] })
  const other = EditorState.create({ doc: 'Independent synthetic draft', extensions: [history()] })
  const edit = createSourceInsert(state.doc.toString(), state.selection.main, 'flowchart')
  state = state.update(edit).state
  assert.equal(state.doc.sliceString(state.selection.main.from, state.selection.main.to), DEFAULT_FLOWCHART_SOURCE)
  assert.equal(other.doc.toString(), 'Independent synthetic draft')
  const view = { get state() { return state }, dispatch(tr) { state = tr.state } }
  assert.equal(undo(view), true)
  assert.equal(state.doc.toString(), source)
  assert.equal(state.selection.main.anchor, 6)
  assert.equal(state.selection.main.head, 14)
  assert.equal(undo(view), false)
})

test('table insertion isolates the table and places the caret in the first empty data cell', () => {
  const source = 'LeftRight'
  const edit = createSourceInsert(source, { from: 4, to: 4 }, 'table')
  const result = apply(source, edit)
  assert.ok(markdown.render(result).includes('<table>'))
  assert.equal(result.slice(edit.selection.anchor - 2, edit.selection.anchor + 2), '|  |')
  assert.equal(edit.selection.anchor, edit.selection.head)
})

test('details and callout move selected text into the inserted block without duplication', () => {
  const source = '前文目标文字后文'
  for (const name of ['details', 'callout']) {
    const edit = createSourceInsert(source, { from: 2, to: 6 }, name)
    const result = apply(source, edit)
    assert.ok(result.startsWith('前文\n\n'), name)
    assert.ok(result.endsWith('\n\n后文'), name)
    assert.equal(result.split('目标文字').length, 2, name)
    assert.equal(selectedText(source, edit), '目标文字', name)
  }
})

test('details and callout select only their placeholder at an empty caret', () => {
  assert.equal(selectedText('', createSourceInsert('', { from: 0, to: 0 }, 'details')), '折叠内容')
  assert.equal(selectedText('', createSourceInsert('', { from: 0, to: 0 }, 'callout')), '提示内容')
})

test('inline code replaces the selection while preserving surrounding text and literal backticks', () => {
  const source = '前文a`b后文'
  const edit = createSourceInsert(source, { from: 2, to: 5 }, 'inlineCode')
  assert.equal(apply(source, edit), '前文``a`b``后文')
  assert.equal(selectedText(source, edit), 'a`b')
  assert.ok(markdown.render(apply(source, edit)).includes('<code>a`b</code>'))
  assert.equal(selectedText('前后', createSourceInsert('前后', { from: 1, to: 1 }, 'inlineCode')), '代码')
})

test('inline links retain selected labels and escaped Markdown punctuation at the original caret', () => {
  const source = '前文[a]后文'
  const edit = createSourceInsert(source, { from: 2, to: 5 }, 'link', 'https://example.com/a(b)')
  assert.equal(apply(source, edit), '前文[\\[a\\]](<https://example.com/a(b)>)后文')
  assert.ok(markdown.render(apply(source, edit)).includes('href="https://example.com/a(b)"'))
  assert.ok(markdown.render(apply(source, edit)).includes('>[a]</a>'))
  const empty = createSourceInsert('前后', { from: 1, to: 1 }, 'link', 'https://example.com')
  assert.equal(selectedText('前后', empty), 'https://example.com')
})

test('note links insert the supplied label at the caret and escape literal Markdown and HTML characters', () => {
  const source = '前文后文'
  const label = '<b>章节</b> [1] *重点* _下划线_ `代码` \\ 中文'
  const href = '/notes/12#section=A%26B&occurrence=2'
  const edit = createSourceInsert(source, { from: 2, to: 2 }, 'noteLink', { href, text: label })
  const result = apply(source, edit)
  const tokens = markdown.parseInline(result, {})[0].children
  const opened = tokens.findIndex(token => token.type === 'link_open')
  assert.notEqual(opened, -1)
  assert.equal(tokens[opened].attrGet('href'), href)
  assert.equal(tokens[opened + 1].type, 'text')
  assert.equal(tokens[opened + 1].content, label)
  assert.equal(tokens[opened + 2].type, 'link_close')
  assert.ok(result.startsWith('前文['))
  assert.ok(result.endsWith('>)后文'))
  assert.equal(edit.selection.anchor, result.length - 2)
  assert.equal(edit.selection.head, edit.selection.anchor)
  assert.equal(markdown.render(result).includes('<b>'), false)
})

test('note links replace only the captured range and restore source and selection with one undo', () => {
  const source = '前文旧内容后文'
  for (const [from, to] of [[2, 2], [2, 5]]) {
    let state = EditorState.create({ doc: source, selection: { anchor: from, head: to }, extensions: [history()] })
    const edit = createSourceInsert(state.doc.toString(), state.selection.main, 'noteLink', { href: '/notes/8', text: '新章节' })
    state = state.update(edit).state
    assert.equal(state.doc.toString(), source.slice(0, from) + '[新章节](</notes/8>)' + source.slice(to))
    const view = { get state() { return state }, dispatch(tr) { state = tr.state } }
    assert.equal(undo(view), true)
    assert.equal(state.doc.toString(), source)
    assert.equal(state.selection.main.anchor, from)
    assert.equal(state.selection.main.head, to)
    assert.equal(undo(view), false)
  }
})

test('note links fall back to selected text or href and invalid targets produce no source edit', () => {
  const source = '前目标后'
  const selected = createSourceInsert(source, { from: 1, to: 3 }, 'noteLink', { href: '/notes/8' })
  assert.equal(apply(source, selected), '前[目标](</notes/8>)后')
  const caret = createSourceInsert(source, { from: 1, to: 1 }, 'noteLink', { href: '/notes/8', text: '' })
  assert.equal(apply(source, caret), '前[/notes/8](</notes/8>)目标后')
  for (const href of ['', 'javascript:alert(1)', '//example.com', '/notes/\n12', '/notes\\12']) {
    assert.equal(createSourceInsert(source, { from: 1, to: 3 }, 'noteLink', { href, text: '章节' }), null)
  }
})

test('images remain inline and select the alt text without changing surrounding content', () => {
  const source = '前半后半'
  const edit = createSourceInsert(source, { from: 2, to: 2 }, 'image', 'https://example.com/image.png')
  assert.equal(apply(source, edit), '前半![图片描述](<https://example.com/image.png>)后半')
  assert.equal(selectedText(source, edit), '图片描述')
  assert.ok(markdown.render(apply(source, edit)).startsWith('<p>前半<img'))
})

test('task insertion moves selected text to the task without affecting text on either side', () => {
  const source = '前文待办事项后文'
  const edit = createSourceInsert(source, { from: 2, to: 6 }, 'todo')
  assert.equal(apply(source, edit), '前文\n\n- [ ] 待办事项\n\n后文')
  assert.equal(selectedText(source, edit), '待办事项')
  assert.equal(selectedText('', createSourceInsert('', { from: 0, to: 0 }, 'todo')), '任务')
})

test('Markdown template insertion preserves the supplied text and leaves the caret at its end', () => {
  const source = 'BeforeAfter'
  const template = '## 标题\n\n正文\n'
  const edit = createSourceInsert(source, { from: 6, to: 6 }, 'markdown', template)
  const result = apply(source, edit)
  assert.equal(result, 'Before\n\n## 标题\n\n正文\n\nAfter')
  assert.equal(edit.selection.anchor, result.indexOf('\nAfter'))
  assert.equal(edit.selection.anchor, edit.selection.head)
  assert.equal(createSourceInsert('', { from: 0, to: 0 }, 'markdown', ''), null)
})

test('the edit and its caret form one CodeMirror history step that restores the original selection', () => {
  const source = '前文目标内容后文'
  let state = EditorState.create({ doc: source, selection: { anchor: 2, head: 6 }, extensions: [history()] })
  const edit = createSourceInsert(state.doc.toString(), state.selection.main, 'details')
  state = state.update(edit).state
  assert.equal(state.doc.sliceString(state.selection.main.from, state.selection.main.to), '目标内容')
  assert.equal(undo({ get state() { return state }, dispatch(tr) { state = tr.state } }), true)
  assert.equal(state.doc.toString(), source)
  assert.equal(state.selection.main.anchor, 2)
  assert.equal(state.selection.main.head, 6)
  assert.equal(undo({ get state() { return state }, dispatch(tr) { state = tr.state } }), false)
})

test('invalid operations produce no edit and selection offsets remain inside the resulting document', () => {
  assert.equal(createSourceInsert('abc', { from: 1, to: 1 }, 'unknown'), null)
  assert.equal(createSourceInsert('abc', { from: NaN, to: 1 }, 'hr'), null)
  assert.equal(createSourceInsert('abc', { from: 1, to: 1 }, 'link', ''), null)
  assert.equal(createSourceInsert('abc', { from: 1, to: 1 }, 'image'), null)
  const reversed = createSourceInsert('abc', { from: 99, to: -3 }, 'callout')
  assert.deepEqual({ from: reversed.changes.from, to: reversed.changes.to }, { from: 0, to: 3 })
  assert.equal(selectedText('abc', reversed), 'abc')
})

test('callouts keep an optional single-line title separate from selected body text', () => {
  const v = testView('甲**示例**乙', 3, 5)
  assert.ok(v.run('callout', { type: 'warning', title: ' 注意 & 说明\r\n第二行 ' }))
  assert.equal(v.text, '甲\n\n:::warning 注意 & 说明 第二行\n**示例**\n:::\n\n乙')
  assert.equal(v.selected, '**示例**')
  assert.ok(v.run('undo'))
  assert.equal(v.text, '甲**示例**乙')
  assert.equal(v.selected, '示例')
  assert.ok(v.run('callout', { type: 'tip', title: '   ' }))
  assert.equal(v.text, '甲\n\n:::tip\n**示例**\n:::\n\n乙')
})

test('wrapping decorated selections balances both sides and retains headings and links inside', () => {
  const v = testView('**甲乙丙**', 3, 4)
  assert.ok(v.run('callout', { type: 'info' }))
  assert.equal(v.text, '**甲**\n\n:::info\n**乙**\n:::\n\n**丙**')
  assert.equal(v.selected, '**乙**')
  assert.ok(v.run('undo'))
  assert.equal(v.selected, '乙')
  const heading = testView('## [**正文**](/notes/6)', 6, 8)
  assert.ok(heading.run('details', { title: '展开' }))
  assert.equal(heading.selected, '## [**正文**](/notes/6)')
  assert.ok(heading.run('undo'))
  assert.equal(heading.selected, '正文')
})

test('partially covered or unclosed fences cannot be wrapped, but ordinary paste remains available', () => {
  for (const doc of ['开头\n~~~txt\ncode\n~~~', '开头\n~~~txt\ncode']) {
    const v = testView(doc, 0, doc.indexOf('code') + 4)
    assert.equal(v.run('details'), false)
    assert.equal(v.run('callout'), false)
    assert.equal(v.text, doc)
    assert.ok(v.run('pasteText', '原文'))
    v.run('undo')
    assert.equal(v.text, doc)
  }
})

test('table dimensions include the header and reject oversized or ragged data without changes', () => {
  const v = testView('甲正文乙', 1, 3)
  assert.ok(v.run('table', { rows: 3, cols: 3 }))
  assert.equal(v.text, '甲正文\n\n| 列A | 列B | 列C |\n| --- | --- | --- |\n|  |  |  |\n|  |  |  |\n\n乙')
  assert.equal(v.text.slice(v.state.selection.main.head - 2, v.state.selection.main.head + 2), '|  |')
  assert.ok(v.run('undo'))
  assert.equal(v.text, '甲正文乙')
  for (const arg of [{ rows: 0, cols: 1 }, { rows: 200, cols: 50 }, { rows: 1, cols: 51 },
    { cells: [['甲', '乙'], ['丙']] }, { cells: [[]] }]) assert.equal(v.run('table', arg), false)
  assert.equal(v.toolbar.canUndo, false)
  assert.ok(v.run('table', { rows: 1, cols: 1 }))
  assert.ok(v.text.includes('| 列A |\n| --- |'))
})

test('pasted table cells retain literal pipes, line breaks and special characters', () => {
  const v = testView('')
  assert.ok(v.run('table', { cells: [['甲', '乙'], ['A|B\nC', '<u>**文**</u>']] }))
  const html = markdown.render(v.text)
  assert.equal(html.match(/<td>/g).length, 2)
  assert.match(html, /A\|B<br>C/)
  assert.ok(html.includes('&lt;u&gt;**文**&lt;/u&gt;'))
  assert.equal(v.text.split('\n')[2].split('|').length, 4)
})

test('plain paste replaces only the captured range and forms its own undo step', () => {
  const v = testView('前旧内容后', 1, 4)
  assert.ok(v.run('pasteText', 'A\tB\r\nC\tD'))
  assert.equal(v.text, '前A\tB\nC\tD后')
  assert.equal(v.state.selection.main.from, 8)
  v.type('!')
  assert.ok(v.run('undo'))
  assert.equal(v.text, '前A\tB\nC\tD后')
  assert.ok(v.run('undo'))
  assert.equal(v.selected, '旧内容')
  assert.equal(v.run('pasteText', ''), false)
  assert.equal(v.toolbar.canUndo, false)
})

test('source image objects escape alt text without losing the original range', () => {
  const v = testView('保留选文')
  assert.ok(v.run('image', { src: 'https://example.test/a(b).png', alt: '图[1] <示意>' }))
  assert.match(markdown.render(v.text), /保留选文<img [^>]*alt="图\[1\] &lt;示意&gt;"/)
  v.run('undo')
  assert.ok(v.run('image', { src: '/assets/a.png', alt: '' }))
  assert.equal(v.text, '保留选文![](</assets/a.png>)')
  v.run('undo')
  assert.equal(v.run('image', { src: 'javascript:alert(1)' }), false)
  assert.equal(v.text, '保留选文')
})

test('HTML demos keep literal source inside a long enough fence and preserve the selection unless converted', () => {
  const source = '  <pre>\n\x60\x60\x60\n</pre>\n'
  for (const replaceSelection of [false, true]) {
    const v = testView('前**示例**后', 3, 5)
    assert.ok(v.run('htmlDemo', { source, replaceSelection }))
    assert.equal(v.selected, source)
    assert.equal(v.text, (replaceSelection ? '前' : '前**示例**') + '\n\n\x60\x60\x60\x60html\n' + source + '\n\x60\x60\x60\x60\n\n后')
    const fences = markdown.parse(v.text, {}).filter(t => t.type === 'fence')
    assert.equal(fences.length, 1)
    assert.equal(fences[0].info, 'html')
    assert.equal(fences[0].content, source + '\n')
    assert.ok(v.run('undo'))
    assert.equal(v.text, '前**示例**后')
    assert.equal(v.selected, '示例')
  }
})

test('HTML demos refuse blank input, empty conversions and insertion inside a code fence', () => {
  const v = testView('前后', 1, 1)
  assert.equal(v.run('htmlDemo', { source: '  ' }), false)
  assert.equal(v.run('htmlDemo', { source: '<p>demo</p>', replaceSelection: true }), false)
  assert.ok(v.run('htmlDemo', { source: '<p>demo</p>' }))
  assert.equal(v.run('htmlDemo', { source: '<p>nested</p>' }), false)
  assert.ok(v.run('undo'))
  assert.equal(v.text, '前后')
})

test('formula and validated Mermaid conversions replace exactly one selection and undo in one step', () => {
  for (const display of [false, true]) {
    const v = testView('前x^2后', 1, 4)
    assert.ok(v.run('formula', { tex: 'x^2', display, replaceSelection: true }))
    assert.equal(v.text, display ? '前\n\n$$\nx^2\n$$\n\n后' : '前$x^2$后')
    v.run('undo')
    assert.equal(v.selected, 'x^2')
  }
  const source = 'flowchart LR\n  A-->B'
  const v = testView('前' + source + '后', 1, 1 + source.length)
  assert.ok(v.run('flowchart', { source, replaceSelection: true }))
  assert.equal(v.selected, source)
  assert.equal(v.text, '前\n\n\x60\x60\x60mermaid\n' + source + '\n\x60\x60\x60\n\n后')
  assert.ok(v.run('undo'))
  assert.equal(v.text, '前' + source + '后')
  assert.equal(v.run('flowchart', { source: '', replaceSelection: true }), false)
})

test('multiline source code keeps leading indentation, tabs, empty rows and the exact trailing line break', () => {
  const code = '  def demo():\n\n\treturn 42\n'
  const v = testView('开头\n' + code + '结尾', 3, 3 + code.length)
  assert.ok(v.run('codeBlock', 'python'))
  assert.equal(v.selected, code)
  assert.equal(markdown.parse(v.text, {}).find(t => t.type === 'fence').content, code)
  assert.ok(v.run('undo'))
  assert.equal(v.selected, code)
})

test('custom details and every supported callout wrap a multi-block selection and retain Markdown', () => {
  const body = '## 标题\n\n- **第一条**\n- [第二条](/notes/2)\n\n~~~txt\nliteral\n~~~'
  const v = testView(body)
  assert.ok(v.run('details', { title: '阅读 <注意> & 说明' }))
  assert.equal(v.selected, body)
  assert.ok(v.text.startsWith('<details>\n<summary>阅读 &lt;注意&gt; &amp; 说明</summary>\n\n'))
  v.run('undo')
  for (const type of ['tip', 'warning', 'info', 'danger', 'success']) {
    assert.ok(v.run('callout', { type }))
    assert.equal(v.text, ':::' + type + '\n' + body + '\n:::')
    assert.equal(v.selected, body)
    v.run('undo')
  }
  assert.equal(v.run('callout', { type: 'tip\n:::' }), false)
  assert.equal(v.text, body)
})

test('editing or removing an existing link preserves emphasis, titles and adjacent links', () => {
  const doc = '前[**标签**](https://example.test/a(b) "标题")后 [别的](/notes/2)'
  const v = testView(doc, 5, 5)
  assert.equal(v.toolbar.link, true)
  assert.deepEqual(sourceLinkAtSelection(v), { text: '标签', href: 'https://example.test/a(b)' })
  assert.ok(v.run('noteLink', { text: '新[1]', href: '/notes/3' }))
  assert.equal(v.text, '前[**新\\[1\\]**](</notes/3> "标题")后 [别的](/notes/2)')
  assert.deepEqual(sourceLinkAtSelection(v), { text: '新[1]', href: '/notes/3' })
  assert.equal(v.run('noteLink', { text: '不应替换', href: 'javascript:alert(1)' }), false)
  assert.ok(v.run('unlink'))
  assert.equal(v.text, '前**新\\[1\\]**后 [别的](/notes/2)')
  assert.equal(v.toolbar.link, false)
  assert.ok(v.run('undo'))
  assert.equal(v.toolbar.link, true)
  assert.ok(v.run('undo'))
  assert.equal(v.text, doc)
  assert.equal(v.state.selection.main.head, 5)
})

test('destination editing works from the URL and retains mixed marks in unchanged link labels', () => {
  const v = testView('## [甲**乙** &amp; 丙](</notes/1>)', 26, 26)
  assert.deepEqual(sourceLinkAtSelection(v), { text: '甲乙 & 丙', href: '/notes/1' })
  assert.ok(v.run('noteLink', { text: '甲乙 & 丙', href: '/notes/9' }))
  assert.equal(v.text, '## [甲**乙** &amp; 丙](</notes/9>)')
  assert.ok(v.run('unlink'))
  assert.equal(v.text, '## 甲**乙** &amp; 丙')
})

test('literal examples, image syntax and multi-link selections are not editable as one link', () => {
  for (const doc of ['![图片](/assets/pic.png)', '\x60[示例](/notes/1)\x60', '~~~\n[示例](/notes/1)\n~~~', '[甲](a) [乙](b)']) {
    const v = testView(doc)
    assert.equal(sourceLinkAtSelection(v), null)
    assert.equal(v.toolbar.link, false)
    assert.equal(v.run('unlink'), false)
    assert.equal(v.run('noteLink', { href: '/notes/1', text: '甲' }), false)
    assert.equal(v.text, doc)
  }
})

test('a partial formatting change within a link never duplicates its destination', () => {
  const v = testView('**[甲乙丙](/notes/3)**', 4, 5)
  assert.ok(v.run('clear'))
  assert.equal(v.selected, '乙')
  assert.equal(markdown.renderInline(v.text), '<a href="/notes/3"><strong>甲</strong>乙<strong>丙</strong></a>')
})

test('block insertion leaves paired markup intact inside and at the end of formatted text', () => {
  const inner = testView('**甲乙丙**', 3, 4)
  assert.ok(inner.run('hr'))
  assert.equal(inner.text, '**甲乙**\n\n---\n\n**丙**')
  const end = testView('**甲乙丙**其余', 2, 5)
  assert.ok(end.run('hr'))
  assert.equal(end.text, '**甲乙丙**\n\n---\n\n其余')
})

test('changing headings preserves CSS examples and repeated font sizes do not add history', () => {
  const code = '\x60<font style="font-size: 15px">example</font>\x60'
  const v = testView('甲 ' + code, 0, 1)
  assert.ok(v.run('size', 16))
  assert.ok(v.run('size', 16))
  assert.ok(v.run('undo'))
  assert.equal(v.text, '甲 ' + code)
  assert.equal(v.toolbar.canUndo, false)
  assert.ok(v.run('h2'))
  assert.equal(v.text, '## 甲 ' + code)
})

test('fence boundaries across many text tree leaves remain accurate after edits', () => {
  const doc = '开头\n'.repeat(81) + '~~~js\n' + '中间\n'.repeat(90) + '~~~\n结尾'
  const anchor = doc.indexOf('中间') + 180
  const v = testView(doc, anchor, anchor + 1)
  assert.equal(v.run('bold'), false)
  v.dispatch({ selection: { anchor: 0 } })
  v.type('测试\n')
  v.dispatch({ selection: { anchor: anchor + 3, head: anchor + 4 } })
  assert.equal(v.run('bold'), false)
  v.dispatch({ selection: { anchor: v.text.length - 2, head: v.text.length } })
  assert.ok(v.run('bold'))
  assert.ok(v.text.endsWith('**结尾**'))
})

function testView(doc, anchor = 0, head = doc.length, extensions = []) {
  let state = EditorState.create({ doc, selection: { anchor, head }, extensions: [history(), ...extensions] })
  return {
    get state() { return state },
    get text() { return state.doc.toString() },
    get selected() { return state.sliceDoc(state.selection.main.from, state.selection.main.to) },
    get toolbar() { return sourceToolbarState(this) },
    dispatch(tr) { state = tr.state || state.update(tr).state },
    run(name, arg) { return runSourceCommand(this, name, arg) },
    type(text) { this.dispatch({ ...state.replaceSelection(text), userEvent: 'input.type' }) },
  }
}

test('inline commands toggle Markdown and HTML from inside the wrappers', () => {
  for (const [name, output] of [['bold', '**单词**'], ['italic', '*单词*'], ['strike', '~~单词~~'],
    ['underline', '<u>单词</u>'], ['sup', '<sup>单词</sup>'], ['sub', '<sub>单词</sub>'], ['inlineCode', '\x60单词\x60']]) {
    const v = testView('甲单词乙', 1, 3)
    assert.ok(v.run(name), name)
    assert.equal(v.text, '甲' + output + '乙')
    assert.equal(v.selected, '单词')
    assert.equal(v.toolbar[name], true)
    assert.ok(v.run(name))
    assert.equal(v.text, '甲单词乙')
    assert.equal(v.toolbar[name], false)
  }
  for (const doc of ['__粗体__', '<strong>粗体</strong>', '<b>粗体</b>']) {
    const v = testView(doc)
    assert.equal(v.toolbar.bold, true)
    v.run('bold')
    assert.equal(v.text, '粗体')
  }
})

test('partial clear respects outside text, undo restores reverse selection and redo revives it', () => {
  const v = testView('正文 **abcdef** 末尾', 9, 7)
  assert.equal(v.toolbar.canUndo, false)
  assert.ok(v.run('clear'))
  assert.equal(v.text, '正文 **ab**cd**ef** 末尾')
  assert.equal(v.selected, 'cd')
  assert.equal(v.toolbar.canUndo, true)
  assert.ok(v.run('undo'))
  assert.equal(v.text, '正文 **abcdef** 末尾')
  assert.equal(v.state.selection.main.head, 7)
  assert.equal(v.state.selection.main.anchor, 9)
  assert.ok(v.toolbar.canRedo)
  assert.ok(v.run('redo'))
  assert.equal(v.selected, 'cd')
  v.run('bold')
  assert.equal(v.text, '正文 **abcdef** 末尾')
})

test('clear keeps links, inline and fenced code, TeX and non-visual HTML metadata', () => {
  const protectedText = '\x60**code**\x60 $a*b*c$ \\(a_b\\)\n~~~html\n<u>代码</u>\n~~~\n$$\nx ** y ** z\n$$'
  const v = testView([
    '**[链接](https://example.com/a_b)** <u>下划线</u> <font style="color: red">文字</font>',
    protectedText, '<span id="ref" style="color:blue; font-family: sans-serif">标记</span>', '~~尾段~~',
  ].join('\n'))
  assert.ok(v.run('clear'))
  assert.equal(v.text, [
    '[链接](https://example.com/a_b) 下划线 文字',
    protectedText, '<span id="ref" style="font-family: sans-serif">标记</span>', '尾段',
  ].join('\n'))
  assert.ok(v.run('undo'))
  assert.equal(v.toolbar.canUndo, false)
})

test('paint copies individual traits, ignores mixed ones, and unifies existing style spans', () => {
  const source = testView('**<u><font style="color: #abc; font-size: 16px">样式</font></u>**')
  const v = testView('[<s><font style="color:red">文字</font></s>](/notes/3)')
  assert.ok(v.run('paint', { ...source.toolbar, strike: 'mixed' }))
  assert.equal(v.toolbar.color, '#abc')
  assert.equal(v.toolbar.size, 16)
  assert.equal(v.toolbar.strike, true)
  assert.equal(v.toolbar.bold, true)
  assert.equal(v.toolbar.underline, true)
  assert.equal(v.text.match(/<font/g).length, 1)
  assert.ok(v.text.endsWith('](/notes/3)'))
  assert.ok(v.run('color', null))
  assert.equal(v.toolbar.size, 16)
  assert.equal(v.toolbar.color, '')
  assert.ok(v.run('size', null))
  assert.equal(v.text.includes('<font'), false)
  assert.ok(v.run('bg', '#ffeeaa'))
  assert.ok(v.run('bg', '#eeffff'))
  assert.equal(v.toolbar.bg, '#eeffff')
  assert.equal(v.text.match(/<font/g).length, 1)
  assert.equal(v.run('paint', { color: 'red"><script>' }), false)
  assert.equal(v.run('size', -4), false)
})

test('mixed styles normalize once and superscript/subscript are exclusive', () => {
  const v = testView('**甲**乙')
  assert.equal(v.toolbar.bold, 'mixed')
  v.run('bold')
  assert.equal(v.text, '**甲乙**')
  v.run('sup')
  v.run('sub')
  assert.equal(v.text, '**<sub>甲乙</sub>**')
  assert.equal(v.toolbar.sup, false)
  assert.equal(v.toolbar.sub, true)
})

test('empty commands defer appearance to typing, reset on movement and stay scoped to the editor', () => {
  const v = testView('甲乙', 1, 1)
  const other = testView('', 0, 0)
  assert.ok(v.run('bold'))
  assert.ok(v.run('underline'))
  assert.equal(v.text, '甲乙')
  assert.equal(v.toolbar.canUndo, false)
  assert.equal(v.toolbar.bold, true)
  other.type('丙')
  assert.equal(other.text, '丙')
  v.type('字')
  assert.equal(markdown.renderInline(v.text), '甲<strong><u>字</u></strong>乙')
  assert.equal(v.toolbar.bold, true)
  assert.equal(v.toolbar.underline, true)
  assert.ok(v.run('undo'))
  assert.equal(v.text, '甲乙')
  v.run('italic')
  v.dispatch({ selection: { anchor: 0 } })
  v.type('字')
  assert.equal(v.text, '字甲乙')
  const off = testView('**甲乙**', 3, 3)
  off.run('bold')
  off.type('不加粗')
  assert.equal(off.text, '**甲**不加粗**乙**')
})

test('selected lists retain checked status, skip blank lines and ignore the next line boundary', () => {
  const text = '  - [x] 甲\n\n  乙\n丙'
  const v = testView(text, 0, text.indexOf('丙'))
  assert.equal(v.toolbar.list, 'mixed')
  v.run('todo')
  assert.equal(v.text, '  - [x] 甲\n\n  - [ ] 乙\n丙')
  assert.equal(v.toolbar.list, 'todo')
  v.run('todo')
  assert.equal(v.text, '  甲\n\n  乙\n丙')
  v.run('ol')
  assert.equal(v.text, '  1. 甲\n\n  2. 乙\n丙')
  v.run('ul')
  assert.equal(v.text, '  - 甲\n\n  - 乙\n丙')
  assert.equal(apply('一\n二', createSourceInsert('一\n二', { from: 0, to: 3 }, 'todo')), '- [ ] 一\n- [ ] 二')
})

test('heading levels clear stale font size and alignment changes in place', () => {
  const v = testView('<font style="font-size:12px;color:red">标题</font>')
  v.run('h2')
  assert.equal(v.text, '## <font style="color:red">标题</font>')
  assert.equal(v.toolbar.para, 'h2')
  v.run('align', 'center')
  v.run('align', 'right')
  assert.equal(v.text, '<h2 style="text-align: right"><font style="color:red">标题</font></h2>')
  assert.equal(v.toolbar.align, 'right')
  v.run('align', 'left')
  assert.equal(v.text, '## <font style="color:red">标题</font>')
  v.run('quote')
  assert.equal(v.toolbar.para, 'quote')
  v.run('para')
  assert.equal(v.text, '<font style="color:red">标题</font>')
})

test('new images, formulas and standalone inserts preserve selected words and one undo restores them', () => {
  for (const [name, arg] of [['formula', { tex: 'x^2', display: true }], ['formula', { tex: 'x', display: false }],
    ['image', 'https://example.com/image.png'], ['hr'], ['table'], ['flowchart']]) {
    const v = testView('甲正文乙', 1, 3)
    assert.ok(v.run(name, arg), name)
    assert.ok(v.text.startsWith('甲正文'), name)
    assert.ok(v.text.endsWith('乙'), name)
    v.run('undo')
    assert.equal(v.text, '甲正文乙')
    assert.equal(v.selected, '正文')
    assert.equal(v.toolbar.canUndo, false)
  }
})

test('fenced code and read-only editors cannot receive accidental markup', () => {
  for (const v of [testView('~~~js\n**字**\n~~~', 8, 9), testView('字', 0, 1, [EditorState.readOnly.of(true)])]) {
    for (const name of ['bold', 'color', 'h1', 'ul', 'clear', 'hr', 'table', 'htmlDemo']) {
      assert.ok(v.toolbar.disabled.includes(name))
      assert.equal(v.run(name), false)
    }
    assert.equal(v.toolbar.canUndo, false)
    assert.equal(v.run('unknown'), undefined)
  }
})
