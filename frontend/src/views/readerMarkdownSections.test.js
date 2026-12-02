import test from 'node:test'
import assert from 'node:assert/strict'
import domino from '@mixmark-io/domino'
import { renderExtractedMarkdown } from '../utils/extractedMarkdown.js'
import { readerMarkdownSections, readerMarkdownSlice } from './readerMarkdownSections.js'

function generatePages(total, content) {
  let markdown = ''
  const pages = []
  for (let page = 1; page <= total; page++) {
    if (markdown) markdown += '\n\n'
    markdown += '<a id="source-page-' + page + '"></a>\n\n###### 原件第 ' + page + ' 页\n\n'
    const block = content(page)
    const markdownStart = markdown.length
    markdown += block.markdown
    pages.push({ page, coordinateUnit: 'pt', blocks: [{ ...block, page, markdownStart, markdownEnd: markdown.length }] })
  }
  return { markdown, pages, fileId: 2, sourceSha256: 'a'.repeat(64), report: { totalPages: total } }
}

test('a 431-page generated PDF previews only one complete section and keeps every saved character', () => {
  const artifact = generatePages(431, page => ({ id: 'block-' + page, markdown: '合成页 ' + page + '\n\n$$x^2 + y = z$$' }))
  const sections = readerMarkdownSections(artifact, true)
  assert.equal(sections.length, 54)
  assert.ok(sections.every(section => section.pages.length <= 8))
  const first = readerMarkdownSlice(artifact, sections[0])
  const final = readerMarkdownSlice(artifact, sections.at(-1))
  assert.equal(sections.map(section => artifact.markdown.slice(section.offset, section.end)).join(''), artifact.markdown)
  assert.deepEqual(first.pages.map(page => page.page), [1, 2, 3, 4, 5, 6, 7, 8])
  assert.deepEqual(final.pages.map(page => page.page), [425, 426, 427, 428, 429, 430, 431])
  const view = renderExtractedMarkdown(first.markdown, first, domino.createWindow().document)
  assert.equal((view.html.match(/data-source-page=/g) || []).length, 8)
  assert.match(view.html, /structured-math-block/)
  assert.doesNotMatch(view.html, /合成页 431/)
})

test('tables, fenced code and exact review offsets remain intact after moving to a later section', () => {
  const table = '| 列一 | 列二 |\n| --- | --- |\n| 表格甲 | 表格乙 |'
  const code = '~~~js\nconsole.log("合成代码")\n~~~'
  const artifact = generatePages(10, page => page === 9
    ? { id: 'formula-9', type: 'formula', markdown: '$$x^2 + y = z$$', latexStatus: 'needs_review' }
    : { id: 'text-' + page, markdown: page === 10 ? table + '\n\n' + code : '合成文本 🌱' })
  const sections = readerMarkdownSections(artifact, true)
  const selected = readerMarkdownSlice(artifact, sections[1])
  const formula = selected.pages[0].blocks[0]
  assert.equal(selected.markdown.slice(formula.markdownStart, formula.markdownEnd), formula.markdown)
  assert.notEqual(formula.markdownStart, artifact.pages[8].blocks[0].markdownStart)
  const view = renderExtractedMarkdown(selected.markdown, selected)
  assert.match(view.html, /data-review-block="formula-9"[^>]+data-review-page="9"/)
  assert.match(view.html, /<table>/)
  assert.match(view.html, /<code class="language-js">console.log/)
})

test('large pages use smaller groups while unverifiable boundaries and cross-page references stay whole', () => {
  const artifact = generatePages(3, page => ({ id: 'para-' + page, markdown: '合'.repeat(17000) }))
  assert.deepEqual(readerMarkdownSections(artifact, true).map(section => section.pages.length), [1, 1, 1])
  assert.deepEqual(readerMarkdownSections(artifact, false), [])
  assert.deepEqual(readerMarkdownSections({ ...artifact, markdown: artifact.markdown + '\n\n[^example]: 合成脚注' }, true), [])
  assert.deepEqual(readerMarkdownSections({ ...artifact, markdown: artifact.markdown + '\n\n> - [ref]: https://example.test' }, true), [])
  assert.equal(readerMarkdownSections({ ...artifact, markdown: artifact.markdown + '\n\n正文中的 count [1]: 2' }, true).length, 3)
  assert.deepEqual(readerMarkdownSections({ ...artifact, markdown: artifact.markdown.replace('source-page-2', 'source-page-7') }, true), [])
  assert.equal(readerMarkdownSlice(artifact, null), artifact)
})
