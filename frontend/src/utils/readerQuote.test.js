import test from 'node:test'
import assert from 'node:assert/strict'
import domino from '@mixmark-io/domino'
import { readerQuote } from './readerQuote.js'

// Domino supports the tree walker and node ordering but doesn't implement Range.
function fixture(html) {
  const root = domino.createWindow(`<main>${html}</main>`).document.querySelector('main')
  return (from, to = from, overrides = {}) => {
    const startContainer = root.querySelector(from).firstChild
    const endContainer = root.querySelector(to).firstChild
    const range = {
      startContainer, endContainer, startOffset: 0, endOffset: endContainer.length,
      commonAncestorContainer: root, ...overrides,
    }
    return { rangeCount: 1, getRangeAt: () => range }
  }
}

test('quotes only the supplied filtered text and preserves line breaks and indentation', () => {
  const select = fixture('<article class="original-paper"><p>示例</p><button>翻译</button></article>')
  assert.equal(readerQuote(select('p'), '甲\r\n\r\n  乙\r丙', { filename: '合成文档.docx' }),
    '> 甲\n> \n>   乙\n> 丙\n> \n> ——《合成文档.docx》')
  assert.equal(readerQuote(null, ' \n '), '')
  assert.equal(readerQuote(null, '甲'), '> 甲\n> \n> ——《未命名资料》')
  assert.equal(readerQuote(null, '甲', { filename: '资料\r\n副本.md' }), '> 甲\n> \n> ——《资料 副本.md》')
})

test('PDF citations use text-layer page boxes and the ordered range, including backward selections', () => {
  const select = fixture(`
    <div class="pdf-page-box" data-page="3"><span><i>甲</i></span></div>
    <div class="pdf-page-box" data-page="4"><b>乙</b></div>`)
  const options = { filename: '示例.pdf' }
  assert.equal(readerQuote(select('i'), '甲', options), '> 甲\n> \n> ——《示例.pdf》 · 第 3 页')
  const selection = select('i', 'b')
  selection.anchorNode = selection.getRangeAt(0).endContainer
  selection.focusNode = selection.getRangeAt(0).startContainer
  assert.equal(readerQuote(selection, '甲\n乙', options), '> 甲\n> 乙\n> \n> ——《示例.pdf》 · 第 3–4 页')
})

test('a PDF range touching the next page without selecting its text omits that page', () => {
  const select = fixture(`
    <div class="pdf-page-box" data-page="6"><i>甲</i><span class="pdf-page-no">6 / 7</span></div>
    <div class="pdf-page-box" data-page="7"><button>操作</button><b>乙</b></div>`)
  const range = { intersectsNode: () => true }
  assert.match(readerQuote(select('i', 'b', { ...range, endOffset: 0 }), '甲'), /第 6 页$/)
  assert.match(readerQuote(select('i', 'b', { ...range, startOffset: 1 }), '乙'), /第 7 页$/)
})

test('EPUB originals use chapter numbers for one or multiple sections', () => {
  const select = fixture(`
    <section data-reader-chapter="8"><p>甲</p></section>
    <section data-reader-chapter="9"><em>乙</em></section>`)
  assert.match(readerQuote(select('p'), '甲'), /第 8 节$/)
  assert.match(readerQuote(select('p', 'em'), '甲乙'), /第 8–9 节$/)
})

test('Markdown uses the last source button preceding each endpoint in its own virtual section', () => {
  const select = fixture(`
    <article data-md-scroll-section="0">
      <button data-source-page="7">页码</button><p>甲</p>
      <h6><button data-source-page="8">页码</button></h6><p><em>乙</em></p>
    </article>
    <article data-md-scroll-section="1">
      <i>前言</i><button data-source-page="9">页码</button><b>丙</b>
    </article>`)
  assert.match(readerQuote(select('em'), '乙'), /第 8 页$/)
  assert.match(readerQuote(select('p', 'em'), '甲乙'), /第 7–8 页$/)
  assert.match(readerQuote(select('em', 'b'), '乙丙', { chapter: true }), /第 8–9 节$/)
  assert.match(readerQuote(select('i'), '前言'), /》$/)
  assert.match(readerQuote(select('i', 'b'), '前言丙'), /》$/)
})

test('plain Markdown, relocated text and invalid source markers cannot supply page numbers', () => {
  const select = fixture(`
    <article data-md-scroll-section="0">
      <span data-source-page="5">原件第 5 页</span><i>甲</i>
      <button data-source-page="2">2</button>
      <div class="structured-continued-code"><code>乙</code></div>
      <li class="footnote-item"><em>丙</em></li>
      <button data-source-page="0">0</button><b>丁</b>
    </article>`)
  for (const node of ['i', 'code', 'em', 'b']) {
    assert.equal(readerQuote(select(node), '示例', { filename: '示例.md' }), '> 示例\n> \n> ——《示例.md》')
  }
})
