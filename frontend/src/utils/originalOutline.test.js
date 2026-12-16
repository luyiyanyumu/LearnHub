import test from 'node:test'
import assert from 'node:assert/strict'
import domino from '@mixmark-io/domino'
import { renderOriginalPreview } from './originalPreviewHtml.js'
import { generateOriginalOutline, originalOutlineTarget } from './originalOutline.js'

function documentBody(payload) {
  const { document } = domino.createWindow()
  const article = document.createElement('article')
  article.innerHTML = renderOriginalPreview(payload, document, 33).html
  return article
}

test('Word headings, inline formatting and numbered paragraphs exclude auxiliary content', async () => {
  const article = documentBody({ format: 'word', html: `
    <h1>  合成   标题<sup><a href="#word-footnote-1">[1]</a></sup></h1>
    <h2><em>示例</em>一</h2>
    <p>1.1.1 <strong>样本</strong>选择</p>
    <p>1.1.2 这是正文。</p>
    <p>第3节 样本<br>正文</p>
    <p><span class="word-list-marker">1. </span>单个列表项</p>
    <p><a href="#_Toc33">第一章 样本 1</a></p>
    <table><tr><td><p>1. 文字</p></td></tr></table>
    <div class="word-notes"><h2>脚注</h2><p>一、注释</p></div>
    <div class="word-comments"><h2>批注</h2></div>
  ` })
  const original = article.innerHTML
  const progress = []
  const entries = await generateOriginalOutline(article, { onProgress: (done, total) => progress.push([done, total]) })
  assert.deepEqual(entries, [
    { title: '合成 标题', level: 1, page: null, blockIndex: 0 },
    { title: '示例一', level: 2, page: null, blockIndex: 1 },
    { title: '1.1.1 样本选择', level: 3, page: null, blockIndex: 2 },
  ])
  assert.deepEqual(progress.at(-1), [11, 11])
  assert.equal(article.innerHTML, original)
  assert.equal(originalOutlineTarget(article, entries[2]), article.querySelector('p'))
  article.querySelector('p').textContent = '另一份内容'
  assert.equal(originalOutlineTarget(article, entries[2]), null)
})

test('Markdown uses rendered headings without fenced code, quotations or duplicate MathML annotations', async () => {
  const article = documentBody({ format: 'markdown', source: [
    '# 开始', '', '## **观察** $x$', '', '~~~text', '# 代码示例', '~~~', '',
    '> ## 引文', '', '1. 列表', '', '### 示例', '', '### 示例',
  ].join('\n') })
  const entries = await generateOriginalOutline(article)
  assert.deepEqual(entries.map(({ title, level }) => [title, level]),
    [['开始', 1], ['观察 x', 2], ['示例', 3], ['示例', 3]])
  assert.equal(originalOutlineTarget(article, entries[3]), article.querySelectorAll('h3')[1])
})

test('a single-chapter EPUB can generate individual in-chapter entries and cancel indexing', async () => {
  const article = documentBody({ format: 'epub', page: 1,
    html: '<div id="epub-chapter-1"><p>第一章 合成</p><h2>阅读</h2></div>' })
  const entries = await generateOriginalOutline(article, { page: 1 })
  assert.deepEqual(entries.map(entry => [entry.page, entry.title]), [[1, '第一章 合成'], [1, '阅读']])
  const controller = new AbortController()
  await assert.rejects(generateOriginalOutline(article, {
    signal: controller.signal, onProgress: () => controller.abort(),
  }), { name: 'AbortError' })
  await assert.rejects(generateOriginalOutline(article, { signal: controller.signal }), { name: 'AbortError' })
})
