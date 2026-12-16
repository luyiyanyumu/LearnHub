import test from 'node:test'
import assert from 'node:assert/strict'
import domino from '@mixmark-io/domino'
import { renderExtractedMarkdown } from './extractedMarkdown.js'
import { buildMarkdownOutline } from './markdownOutline.js'
import { readerMarkdownSections, readerMarkdownSlice } from '../views/readerMarkdownSections.js'

function render(artifact) {
  const document = domino.createWindow().document
  const root = document.createElement('div')
  root.innerHTML = renderExtractedMarkdown(artifact.markdown, artifact, document).html
  return root
}

test('ATX and setext entries use rendered anchor IDs, readable inline text and original UTF-16 offsets', () => {
  const markdown = [
    '合成数据 😀', '  # **实验** &amp; [说明](https://example.invalid) ###',
    '标题\n===', '标题\n---', '### <a id="word-bookmark-a"></a>`API` 和 $x_i$',
    '###### 原件第 3 页', '###### 小结', '##',
  ].join('\n\n').replaceAll('\n', '\r\n')
  const entries = buildMarkdownOutline({ markdown })
  assert.deepEqual(entries.map(({ title, level }) => [title, level]), [
    ['实验 & 说明', 1], ['标题', 1], ['标题', 2], ['API 和 x_i', 3], ['原件第 3 页', 6], ['小结', 6],
  ])
  assert.ok(entries.every(entry => entry.page === null && entry.section === 0))
  assert.equal(entries[0].offset, markdown.indexOf('  #'))
  assert.equal(entries[2].offset, markdown.lastIndexOf('标题'))
  const root = render({ markdown })
  assert.deepEqual(entries.map(item => item.anchorId),
    Array.from(root.querySelectorAll('h1,h2,h3,h6')).slice(0, -1).map(heading => heading.id))
})

test('only real headings survive code, display formulas, tables and page dividers', () => {
  const markdown = [
    '    ## 缩进代码', '~~~md\n# 示例\n~~~', '````\n```\n## 伪标题\n````',
    '$$\n# 不是标题\n$$', '\\[\n公式\n---\n\\]', '<table><tr><td>\n## 表内\n</td></tr></table>',
    '###### DeepSeek 识别第 1 页', '正文。', '第一章 备选标题', '### 合成标题',
  ].join('\n\n')
  assert.deepEqual(buildMarkdownOutline({ markdown }).map(entry => entry.title), ['合成标题'])
  assert.deepEqual(buildMarkdownOutline(null), [])
  assert.deepEqual(buildMarkdownOutline({ markdown: '' }), [])
})

for (const unit of ['pt', 'chapter']) {
  test(`generated ${unit} markers map to real pages without becoming entries across virtual sections`, () => {
    const pages = Array.from({ length: 11 }, (_, i) => ({ page: i + 1, coordinateUnit: unit, blocks: [] }))
    const markdown = pages.map(({ page }) => {
      const label = unit === 'pt' ? `印刷页码 前言 · 原件第 ${page} 页` : `原文第 ${page} 节`
      return `<a id="source-page-${page}"></a>\n\n###### ${label}\n\n## 同名标题`
    }).join('\n\n')
    const artifact = { markdown, pages, sourceSha256: 'a'.repeat(64) }
    const sections = readerMarkdownSections(artifact, true)
    const entries = buildMarkdownOutline(artifact, sections)
    assert.equal(entries.length, 11)
    assert.deepEqual(entries.map(item => item.page), pages.map(item => item.page))
    assert.deepEqual(entries.map(item => item.section), pages.map((_, index) => Math.floor(index / 8)))
    assert.equal(entries[8].anchorId, entries[0].anchorId)
    assert.equal(entries[10].offset, markdown.lastIndexOf('## 同名标题'))
    const root = render(readerMarkdownSlice(artifact, sections[1]))
    assert.deepEqual(entries.slice(8).map(item => item.anchorId), Array.from(root.querySelectorAll('h2')).map(h => h.id))
    assert.equal(buildMarkdownOutline(artifact).at(-1).anchorId, '同名标题-10')
  })
}

test('saved heading blocks complement Markdown headings, skipping stale, hidden and non-heading records', () => {
  const markdown = '😀\n\n# 首页\n\n**分组**\n\n正文。\n\n另一个标题\n\n```\n隐藏\n```'
  const block = (type, text, extra) => ({ type, markdownStart: markdown.indexOf(text),
    markdownEnd: markdown.indexOf(text) + text.length, markdown: text, ...extra })
  const pages = [
    { page: 2, coordinateUnit: 'pt', blocks: [block('heading', '# 首页'), block('heading', '**分组**', { level: 2 }),
      block('title', '正文。', { markdown: '过期标题' }), block('heading', '正文。', { markdownStart: -1 })] },
    { page: 3, coordinateUnit: 'pt', blocks: [block('heading3', '另一个标题'), block('heading', '隐藏')] },
  ]
  const entries = buildMarkdownOutline({ markdown, pages })
  assert.deepEqual(entries.map(item => [item.title, item.level, item.page]), [
    ['首页', 1, 2], ['分组', 2, 2], ['另一个标题', 3, 3],
  ])
  const paragraphs = render({ markdown, pages }).querySelectorAll('p')
  assert.equal(paragraphs[entries[1].paragraph].textContent, '分组')
  assert.equal(paragraphs[entries[2].paragraph].textContent, '另一个标题')
})

test('numbered fallback requires unambiguous prose without explicit headings and skips virtual source units', () => {
  const markdown = ['第一章 介绍', '1.2 **过程**', 'Section 3 Results', '普通段落。', '`第一章 示例`', '- 第二章 列表',
    '1. 列表项目', '$$\n第三章 公式\n$$', '4.1 数据分析。', '~~~\n第五章 示例\n~~~'].join('\n\n')
  const pages = [{ page: 1, coordinateUnit: 'none', blocks: [{ type: 'paragraph', markdownStart: 0 }] }]
  const entries = buildMarkdownOutline({ markdown, pages })
  assert.deepEqual(entries.map(({ title, level, page }) => [title, level, page]), [
    ['第一章 介绍', 1, null], ['1.2 过程', 2, null], ['Section 3 Results', 2, null],
  ])
  assert.deepEqual(buildMarkdownOutline({ markdown: markdown + '\n\n# 题目' }).map(item => item.title), ['题目'])
})
