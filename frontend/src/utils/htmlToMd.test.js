import assert from 'node:assert/strict'
import test from 'node:test'
import domino from '@mixmark-io/domino'
import MarkdownIt from 'markdown-it'
import { findUnsupported, previewHtmlToMd } from './htmlToMd.js'
import { mdMath, renderMathToHtml } from './mdMath.js'
import mdCallout from './mdCallout.js'

const md = new MarkdownIt({ html: true, breaks: true }).use(mdMath)
const biEncoder = String.raw`s(q,d)\;=\;\big\langle E_q(q),\;E_d(d)\big\rangle`
const crossEncoder = String.raw`s(q,d)\;=\;\text{Transformer}\big([\text{CLS}]\; q\; [\text{SEP}]\; d\; [\text{SEP}]\big)_{\text{[CLS]}}`
const aligned = String.raw`\begin{aligned}
a_{1} &= \frac{x}{2} \\


b_{2} &= \left\langle u,v\right\rangle \\
c &= \begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}
\end{aligned}`

function withDocument(operation) {
  const previous = globalThis.document
  const document = domino.createWindow().document
  const collection = Object.getPrototypeOf(document.createElement('div').children)
  if (!collection[Symbol.iterator]) Object.defineProperty(collection, Symbol.iterator, { value: Array.prototype[Symbol.iterator] })
  const createElement = document.createElement.bind(document)
  Object.defineProperty(document, 'createElement', { value: tag => {
    const element = createElement(tag)
    const queryAll = element.querySelectorAll.bind(element)
    Object.defineProperty(element, 'querySelectorAll', { value: selector => Array.from(queryAll(selector)) })
    return element
  } })
  globalThis.document = document
  try { return operation(document) } finally { globalThis.document = previous }
}

function mathShell(document, tex, display = false) {
  const node = document.createElement(display ? 'div' : 'span')
  node.className = display ? 'math-block' : 'math-inline'
  node.setAttribute('data-tex', tex)
  return node.outerHTML
}

function formulas(document, html) {
  const box = document.createElement('div')
  box.innerHTML = html
  return box.querySelectorAll('.math-block[data-tex],.math-inline[data-tex]')
    .map(node => node.getAttribute('data-tex'))
}

function assertRenderedMathCount(document, html, count) {
  const box = document.createElement('div')
  box.innerHTML = html
  assert.equal(box.querySelectorAll('.katex').length, count)
  assert.equal(box.querySelectorAll('annotation[encoding="application/x-tex"]').length, count)
  assert.equal(box.querySelectorAll('.katex .katex,.math-inline .math-inline,.math-block .math-block').length, 0)
}

function assertNoPlaceholders(source) {
  assert.ok(!source.includes('data-lh-math-token'), 'temporary math DOM must never reach saved Markdown')
  assert.ok(!/LEARNHUBMATHTOKEN\d+END/.test(source), 'temporary math text must never reach saved Markdown')
}

test('empty data-tex shells serialize inline and display TeX without escaping commands or subscripts', () => withDocument(document => {
  const html = `<p>Similarity ${mathShell(document, biEncoder)}.</p>${mathShell(document, crossEncoder, true)}`
  const markdown = previewHtmlToMd(html)
  assert.equal(markdown, `Similarity $${biEncoder}$.\n\n$$\n${crossEncoder}\n$$`)
  const rendered = md.render(markdown)
  assert.deepEqual(formulas(document, rendered), [biEncoder, crossEncoder])
  assert.ok(!rendered.includes('katex-error'))
  assertNoPlaceholders(markdown)
}))

test('editing and saving rendered math repeatedly never increases escapes or duplicates formulas', () => withDocument(document => {
  const original = `Bi: $${biEncoder}$\n\n$$\n${crossEncoder}\n$$`
  let markdown = original
  for (let save = 0; save < 5; save++) {
    markdown = previewHtmlToMd(md.render(markdown))
    assert.equal(markdown, original)
    assert.deepEqual(formulas(document, md.render(markdown)), [biEncoder, crossEncoder])
    assertNoPlaceholders(markdown)
  }
}))

test('aligned equations retain real row separators, matrices, blank lines and whitespace byte for byte', () => withDocument(document => {
  const original = `$$\n${aligned}\n$$`
  let markdown = original
  for (let save = 0; save < 4; save++) {
    markdown = previewHtmlToMd(md.render(markdown))
    assert.equal(markdown, original)
    const rendered = md.render(markdown)
    assert.deepEqual(formulas(document, rendered), [aligned])
    assert.ok(!rendered.includes('katex-error'))
  }
}))

test('inline TeX preserves literal escapes, braces, ampersands, quotes and internal newlines', () => withDocument(document => {
  const tex = String.raw`\text{a & "b"}\; x\_y + \{z\} + \$` + '\n  q+\tq'
  const markdown = previewHtmlToMd(`<p>${mathShell(document, tex)}</p>`)
  assert.equal(markdown, `$${tex}$`)
  assert.deepEqual(formulas(document, md.render(markdown)), [tex])
}))

test('KaTeX clipboard HTML extracts annotation once for inline and display formulas', () => withDocument(document => {
  const html = `<p>${renderMathToHtml(biEncoder)}</p>${renderMathToHtml(aligned, { display: true })}`
  const markdown = previewHtmlToMd(html)
  assert.equal(markdown, `$${biEncoder}$\n\n$$\n${aligned}\n$$`)
  assert.deepEqual(formulas(document, md.render(markdown)), [biEncoder, aligned])
  assertNoPlaceholders(markdown)
}))

test('md-editor source and rendered wrappers retain TeX and display mode', () => withDocument(document => {
  const plainInline = document.createElement('span')
  plainInline.className = 'md-editor-katex-inline'
  plainInline.textContent = biEncoder
  const plainBlock = document.createElement('div')
  plainBlock.className = 'md-editor-katex-block'
  plainBlock.textContent = aligned
  const markdown = previewHtmlToMd(`<p>${plainInline.outerHTML}</p>${plainBlock.outerHTML}`)
  assert.equal(markdown, `$${biEncoder}$\n\n$$\n${aligned}\n$$`)
  const renderedWrapper = `<div class="md-editor-katex-block">${renderMathToHtml(crossEncoder, { display: true })}</div>`
  assert.equal(previewHtmlToMd(renderedWrapper), `$$\n${crossEncoder}\n$$`)
}))

test('raw metadata paragraphs retain real rendered math HTML through repeated saves', () => withDocument(document => {
  const tex = biEncoder + '\n\n  + q'
  let html = `<p id="block-formula" data-block-indent="1" style="margin-left: 2em">Score ${renderMathToHtml(tex)}.</p>`
  for (let save = 0; save < 4; save++) {
    const markdown = previewHtmlToMd(html)
    assert.match(markdown, /^<p id="block-formula"/)
    assert.ok(markdown.includes('class="math-inline"'))
    assert.ok(markdown.includes('class="katex"'), 'raw HTML retains the rendered formula for HTML readers')
    assert.ok(!markdown.includes(`$${tex}$`), 'math delimiters are not reparsed inside raw HTML paragraphs')
    assertNoPlaceholders(markdown)
    html = md.render(markdown)
    assert.deepEqual(formulas(document, html), [tex])
    assertRenderedMathCount(document, html, 1)
  }
}))

test('sized and merged tables preserve inline and display math as real HTML without marker leaks', () => withDocument(document => {
  let html = `<table><colgroup><col style="width: 180px"><col></colgroup><tbody><tr><th colspan="2"><p>${renderMathToHtml(biEncoder)}</p></th></tr><tr><td rowspan="2">Left</td><td>${renderMathToHtml(aligned, { display: true })}</td></tr><tr><td>Right</td></tr></tbody></table>`
  for (let save = 0; save < 3; save++) {
    const markdown = previewHtmlToMd(html)
    assert.match(markdown, /^<table>/)
    assert.ok(markdown.includes('colspan="2"'))
    assert.ok(markdown.includes('rowspan="2"'))
    assertNoPlaceholders(markdown)
    html = md.render(markdown)
    assert.deepEqual(formulas(document, html), [biEncoder, aligned])
    assertRenderedMathCount(document, html, 2)
  }
}))

test('even ordinary tables keep math HTML when TeX contains pipe characters', () => withDocument(document => {
  const tex = String.raw`\left| x_{1} \right| + \|v\|`
  const html = `<table><thead><tr><th>Formula</th></tr></thead><tbody><tr><td>${mathShell(document, tex)}</td></tr></tbody></table>`
  const markdown = previewHtmlToMd(html)
  assert.match(markdown, /^<table>/)
  assert.deepEqual(formulas(document, md.render(markdown)), [tex])
  assertNoPlaceholders(markdown)
}))

test('kept inline formatting wrappers restore canonical math HTML rather than literal dollars', () => withDocument(document => {
  const html = `<p><span style="color: red">Score ${mathShell(document, biEncoder)}</span></p>`
  const markdown = previewHtmlToMd(html)
  assert.ok(markdown.includes('style="color: red"'))
  assert.ok(markdown.includes('class="math-inline"'))
  assert.deepEqual(formulas(document, md.render(markdown)), [biEncoder])
  assertNoPlaceholders(markdown)
}))

test('placeholder-like user text and formula text remain untouched', () => withDocument(document => {
  const literal = 'LEARNHUBMATHTOKEN0END LEARNHUBMATHTOKENX0END'
  const tex = String.raw`\text{LEARNHUBMATHTOKENXX0END}`
  assert.equal(previewHtmlToMd(`<p>${literal} ${mathShell(document, tex)}</p>`), `${literal} $${tex}$`)
}))

test('normal text escaping and code contents still follow their existing Markdown rules', () => withDocument(() => {
  assert.equal(previewHtmlToMd('<p>x_y \\alpha [literal]</p>'), String.raw`x\_y \\alpha \[literal\]`)
  const code = String.raw`$$\begin{matrix} a \\ b \end{matrix}$$`
  assert.equal(previewHtmlToMd(`<pre><code class="language-tex">${code}</code></pre>`), `\`\`\`tex\n${code}\n\`\`\``)
}))

test('rendered md-editor Mermaid restores only retained source, excluding SVG labels and actions', () => withDocument(document => {
  const source = 'flowchart TD\n  A["合成 & <开始>"] --> B["引用 `code`"]\n\n\n  B --> C[结束]'
  const wrapper = document.createElement('p')
  wrapper.className = 'md-editor-mermaid'
  wrapper.setAttribute('data-content', source)
  wrapper.innerHTML = '<svg id="mermaid-synthetic"><text>不是源码</text></svg><span class="md-editor-mermaid-copy">复制</span>'
  assert.deepEqual(findUnsupported(wrapper.outerHTML), [])
  const markdown = previewHtmlToMd(`<p>前文</p>${wrapper.outerHTML}<p>后文</p>`)
  assert.equal(markdown, `前文\n\n\`\`\`mermaid\n${source}\n\`\`\`\n\n后文`)
  assert.ok(!markdown.includes('不是源码'))
  assert.ok(!markdown.includes('复制'))
}))

test('offline Mermaid export restores a single source fence rather than frames or duplicate hidden code', () => withDocument(document => {
  const source = 'flowchart LR\n  A[合成输入] --> B[合成结果]'
  const wrapper = document.createElement('div')
  wrapper.className = 'note-mermaid-export'
  wrapper.setAttribute('data-mermaid-source', source)
  wrapper.innerHTML = '<iframe sandbox="" srcdoc="&lt;svg&gt;&lt;/svg&gt;"></iframe><pre hidden><code class="language-mermaid">duplicate</code></pre>'
  assert.equal(previewHtmlToMd(wrapper.outerHTML), `\`\`\`mermaid\n${source}\n\`\`\``)
  assert.deepEqual(findUnsupported(wrapper.outerHTML), [])
}))

test('pending or failed md-editor Mermaid tokens keep their source fence before an SVG exists', () => withDocument(document => {
  const source = 'flowchart TD\n  A[合成输入] --> B[合成结果]'
  const token = document.createElement('div')
  token.className = 'md-editor-mermaid'
  token.setAttribute('data-closed', 'true')
  token.textContent = source
  assert.deepEqual(findUnsupported(token.outerHTML), [])
  assert.equal(previewHtmlToMd(token.outerHTML), `\`\`\`mermaid\n${source}\n\`\`\``)
}))

test('source-free Mermaid SVG is rejected while plain source code remains supported', () => withDocument(() => {
  for (const html of [
    '<p class="md-editor-mermaid"><svg id="synthetic"><text>labels</text></svg></p>',
    '<p class="md-editor-mermaid" data-content=" "><svg id="mermaid-synthetic"></svg></p>',
    '<svg id="learnhub-mermaid-synthetic"></svg>',
  ]) assert.deepEqual(findUnsupported(html), ['Mermaid 图表'])
  assert.deepEqual(findUnsupported('<pre><code class="language-mermaid">flowchart TD\nA --> B</code></pre>'), [])
}))

test('Mermaid source containing fences chooses a longer safe fence and retains blank lines', () => withDocument(document => {
  const source = 'flowchart TD\n  A["``` synthetic ```"] --> B[结果]\n\n\n  B --> C[结束]'
  const wrapper = document.createElement('p')
  wrapper.className = 'md-editor-mermaid'
  wrapper.setAttribute('data-content', source)
  assert.equal(previewHtmlToMd(wrapper.outerHTML), `\`\`\`\`mermaid\n${source}\n\`\`\`\``)
}))

test('table rows and cell text round-trip even when cells are empty or contain pipe symbols', () => withDocument(document => {
  const rows = [['A|B', 'C'], ['', ''], ['d|e', '']]
  const table = '<table><tbody>' + rows.map((row, index) => {
    const tag = index === 0 ? 'th' : 'td'
    return '<tr>' + row.map(value => '<' + tag + '><p>' + value + '</p></' + tag + '>').join('') + '</tr>'
  }).join('') + '</tbody></table>'
  const markdown = previewHtmlToMd(table)
  const box = document.createElement('div')
  box.innerHTML = md.render(markdown)
  const values = box.querySelectorAll('tr').map(row => Array.from(row.querySelectorAll('th,td'), cell => cell.textContent))
  assert.deepEqual(values, rows)
  assert.equal(box.querySelectorAll('p').length, 0)
}))

test('saving a code fence keeps final blank lines without adding one on every save', () => withDocument(() => {
  const content = '   one\n\n\tsecond\n\n\n'
  let html = '<pre><code class="language-python">' + content + '</code></pre>'
  for (let index = 0; index < 3; index++) {
    const markdown = previewHtmlToMd(html)
    assert.equal(markdown, '\x60\x60\x60python\n' + content + '\x60\x60\x60')
    html = md.render(markdown)
  }
}))

test('titled and legacy callouts preserve their type and title across three edit cycles', () => withDocument(() => {
  const renderer = new MarkdownIt({ html: true }).use(mdCallout)
  for (const opener of [':::', ':::tip', ':::note', ':::error', ':::attention', ':::example-kind', ':::tip 提示',
    ':::warning 注意 <示例> & "标题" **非粗体**', ':::success <span>结果</span>']) {
    const original = opener + '\n内容 **加粗**\n\n第二段\n:::'
    let source = original
    for (let i = 0; i < 3; i++) {
      source = previewHtmlToMd(renderer.render(source))
      assert.equal(source, original)
    }
  }
}))

test('only explicit titles are persisted even for empty callouts and externally supplied labels', () => withDocument(() => {
  const empty = '<div class="md-callout md-callout-info" data-callout-title="自定义标题" role="note"><p></p></div>'
  assert.equal(previewHtmlToMd(empty), ':::info 自定义标题\n\n:::')
  assert.equal(previewHtmlToMd('<div class="md-callout md-callout-warning" aria-label="注意"><p>正文</p></div>'), ':::warning\n正文\n:::')
  const pasted = '<div class="md-callout md-callout-note" data-callout-title="示例&#10;:::&#13;另起一行">内容</div>'
  assert.equal(previewHtmlToMd(pasted), ':::note 示例 ::: 另起一行\n内容\n:::')
}))
