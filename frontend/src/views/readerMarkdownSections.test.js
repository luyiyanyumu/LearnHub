import test from 'node:test'
import assert from 'node:assert/strict'
import domino from '@mixmark-io/domino'
import { renderExtractedMarkdown } from '../utils/extractedMarkdown.js'
import { readerMarkdownSections, readerMarkdownSlice } from './readerMarkdownSections.js'

function generatePages(total, content, coordinateUnit = 'pt') {
  let markdown = ''
  const pages = []
  for (let page = 1; page <= total; page++) {
    if (markdown) markdown += '\n\n'
    const label = coordinateUnit === 'chapter' ? '原文第 ' + page + ' 节' : '原件第 ' + page + ' 页'
    markdown += '<a id="source-page-' + page + '"></a>\n\n###### ' + label + '\n\n'
    const blocks = [content(page)].flat().map((block, index) => {
      if (index) markdown += '\n\n'
      const markdownStart = markdown.length
      markdown += block.markdown
      return { ...block, page, markdownStart, markdownEnd: markdown.length }
    })
    pages.push({ page, coordinateUnit, blocks })
  }
  return { markdown, pages, fileId: 2, sourceSha256: 'a'.repeat(64), report: { totalPages: total } }
}

test('EPUB chapters can load in segments and retain clickable original-source markers', () => {
  const artifact = generatePages(10, page => ({ id: 'chapter-' + page, markdown: '# 合成章节 ' + page }), 'chapter')
  const sections = readerMarkdownSections(artifact, true)
  assert.deepEqual(sections.map(section => section.pages.length), [8, 2])
  const view = readerMarkdownSlice(artifact, sections[1])
  const html = renderExtractedMarkdown(view.markdown, view, domino.createWindow().document).html
  assert.match(html, /data-source-page="9"[^>]+>原文第 9 节<\/button>/)
  assert.doesNotMatch(html, /合成章节 1<\//)
  assert.deepEqual(readerMarkdownSections({ ...artifact, markdown: artifact.markdown.replace('原文第 1 节', '原件第 1 页') }, true), [])
})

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

const continuationId = 'code-continuation-11111111-1111-4111-8111-111111111111'
function continuedCode(page, content, language = 'python') {
  return { id: `code-${page}`, type: 'code', presentation: { groupId: continuationId, placement: 'block' },
    markdown: `\`\`\`${language}\n${content}\n\`\`\`` }
}

test('paired code at a section boundary renders one copyable fence and keeps both source pages and surrounding text', () => {
  const first = 'def synthetic(value):', second = '    return value > 0'
  const artifact = generatePages(17, page => page === 8
    ? [continuedCode(page, first), { id: 'badge-8', type: 'para', markdown: '合成代码标签' }]
    : page === 9 ? continuedCode(page, second) : { id: `para-${page}`, markdown: `合成正文 ${page}` })
  const sections = readerMarkdownSections(artifact, true)
  assert.deepEqual(sections.map(section => section.pages.length), [9, 8])
  assert.equal(sections.map(section => artifact.markdown.slice(section.offset, section.end)).join(''), artifact.markdown)

  const section = readerMarkdownSlice(artifact, sections[0])
  const document = domino.createWindow().document
  const render = renderExtractedMarkdown(section.markdown, section, document, { codeContinuations: true })
  const root = document.createElement('div')
  root.innerHTML = render.html
  const group = root.querySelector('.structured-continued-code')
  assert.ok(group)
  assert.equal(root.querySelectorAll('pre > code').length, 1)
  assert.equal(group.querySelector('code').textContent, `${first}\n${second}\n`)
  assert.equal(group.querySelector('code').className, 'language-python')
  assert.equal(group.querySelectorAll('button[data-copy-continued-code]').length, 1)
  assert.deepEqual(Array.from(group.querySelectorAll('button[data-code-source-page]'), button => [
    button.getAttribute('data-code-source-page'), button.getAttribute('data-code-source-block'), button.getAttribute('data-source-revision'),
  ]), [['8', 'code-8', artifact.sourceSha256], ['9', 'code-9', artifact.sourceSha256]])
  assert.ok(root.querySelector('[id="source-page-8"]'))
  assert.ok(root.querySelector('[id="source-page-9"]'))
  assert.match(root.textContent, /合成代码标签/)
  assert.doesNotMatch(root.textContent, /合成正文 10/)
})

test('group metadata never merges incompatible or unverifiable code fences', () => {
  const incompatible = generatePages(2, page => continuedCode(page, `synthetic${page}()`, page === 1 ? 'python' : 'java'))
  const unverifiable = generatePages(2, page => continuedCode(page, `synthetic${page}()`))
  unverifiable.pages[1].blocks[0].markdownStart += 1
  for (const artifact of [incompatible, unverifiable]) {
    const result = renderExtractedMarkdown(artifact.markdown, artifact, undefined, { codeContinuations: true })
    assert.equal((result.html.match(/<pre>/g) || []).length, 2)
    assert.doesNotMatch(result.html, /data-copy-continued-code/)
  }
})

test('three- and four-page code groups render once across a section boundary with every source link', () => {
  const lines = ['function synthetic() {', '  const number = 1;', '  return number;', '}']
  for (const count of [3, 4]) {
    const sourcePages = Array.from({ length: count }, (_, index) => 8 + index)
    const artifact = generatePages(17, page => sourcePages.includes(page)
      ? continuedCode(page, lines[page - 8], page === 9 ? 'javascript' : '')
      : { id: `para-${page}`, markdown: `合成正文 ${page}` })
    const sections = readerMarkdownSections(artifact, true)
    assert.deepEqual(sections.map(section => section.pages.length), [7 + count, 10 - count])
    const view = readerMarkdownSlice(artifact, sections[0])
    const document = domino.createWindow().document
    const container = document.createElement('div')
    container.innerHTML = renderExtractedMarkdown(view.markdown, view, document, { codeContinuations: true }).html
    const group = container.querySelector('.structured-continued-code')
    assert.equal(container.querySelectorAll('pre > code').length, 1)
    assert.equal(group.querySelector('code').textContent, `${lines.slice(0, count).join('\n')}\n`)
    assert.equal(group.querySelector('code').className, 'language-javascript')
    assert.equal(group.querySelectorAll('[data-copy-continued-code]').length, 1)
    assert.deepEqual(Array.from(group.querySelectorAll('[data-code-source-page]'), button => [
      button.getAttribute('data-code-source-page'), button.getAttribute('data-code-source-block'), button.getAttribute('data-source-revision'),
    ]), sourcePages.map(page => [String(page), `code-${page}`, artifact.sourceSha256]))
    assert.ok(sourcePages.every(page => container.querySelector(`[id="source-page-${page}"]`)))
  }
})

test('a third conflicting, stale, or nonadjacent part invalidates the entire code continuation', () => {
  const incompatible = generatePages(3, page => continuedCode(page, `synthetic${page}()`, page === 3 ? 'java' : 'python'))
  const stale = generatePages(3, page => continuedCode(page, `synthetic${page}()`))
  stale.pages[2].blocks[0].markdownEnd -= 1
  const gapped = generatePages(4, page => page === 3
    ? { id: 'para-3', markdown: '合成正文' }
    : continuedCode(page, `synthetic${page}()`))
  const repeatedPage = generatePages(2, page => page === 2
    ? [continuedCode(page, 'synthetic2()'), { ...continuedCode(page, 'synthetic3()'), id: 'duplicate-part' }]
    : continuedCode(page, 'synthetic1()'))
  for (const artifact of [incompatible, stale, gapped, repeatedPage]) {
    const result = renderExtractedMarkdown(artifact.markdown, artifact, undefined, { codeContinuations: true })
    assert.equal((result.html.match(/<pre>/g) || []).length, 3)
    assert.doesNotMatch(result.html, /data-copy-continued-code/)
  }
})

test('a reader section never joins a subset of a group with too many parts', () => {
  const artifact = generatePages(12, page => page >= 7 && page <= 11
    ? continuedCode(page, `synthetic${page}()`)
    : { id: `para-${page}`, markdown: `合成正文 ${page}` })
  const sections = readerMarkdownSections(artifact, true)
  assert.deepEqual(sections.map(section => section.pages.length), [8, 4])
  for (const [index, expectedFences] of [2, 3].entries()) {
    const view = readerMarkdownSlice(artifact, sections[index])
    const result = renderExtractedMarkdown(view.markdown, view, undefined, { codeContinuations: true })
    assert.equal((result.html.match(/<pre>/g) || []).length, expectedFences)
    assert.doesNotMatch(result.html, /data-copy-continued-code/)
  }
})

const groupId = n => 'code-continuation-11111111-2222-4333-8444-' + String(n).padStart(12, '0')
function epubScreenshot(id, language, code, group, hash) {
  const src = `assets/${hash}.png`
  return [
    { id, type: 'figure', src, markdown: `![合成截图](${src})`, indexed: false, quality: 'non_text' },
    { id: id + '-local-scan', type: 'code', src, markdown: '~~~' + language + '\n' + code + '\n~~~', indexed: false,
      quality: 'local_scan_review', latexMessage: '图片识别；结果：needs_review；尝试次数：1',
      presentation: { groupId: group, placement: 'block', sourceRef: 'local-scan:epub-image-v1:' + src } },
  ]
}
function renderedSection(artifact, section) {
  const view = readerMarkdownSlice(artifact, section)
  const document = domino.createWindow().document
  const root = document.createElement('div')
  root.innerHTML = renderExtractedMarkdown(view.markdown, view, document, { codeContinuations: true, figureQuestions: true }).html
  return root
}

test('EPUB joins linked screenshots within and across chapters, retaining every raster, review destination and blank code line', () => {
  const hashes = ['a','b','c','d'].map(value => value.repeat(64))
  const id = groupId(7)
  const parts = ['int answer(int n) {', '    int x = n;\n', '    return x;', '}']
  const artifact = generatePages(16, page => {
    if (page === 8) return [
      ...epubScreenshot('a', 'c', parts[0], id, hashes[0]), ...epubScreenshot('b', '', parts[1], id, hashes[1]),
    ]
    if (page === 9 || page === 10) return epubScreenshot(page === 9 ? 'c' : 'd', '', parts[page - 7], id, hashes[page - 7])
    if (page === 11) return [...epubScreenshot('standalone-main', 'c', 'int main() {}', null, hashes[0]),
      ...epubScreenshot('standalone-other', 'c', 'int sum() {}', null, hashes[1])]
    return { id: 'p' + page, markdown: '合成正文' }
  }, 'chapter')
  artifact.assets = hashes.map(hash => ({ name: hash + '.png', sha256: hash, mediaType: 'image/png', bytes: 128 }))
  const sections = readerMarkdownSections(artifact, true)
  assert.deepEqual(sections.map(section => section.pages.length), [10,6])
  const root = renderedSection(artifact, sections[0]), group = root.querySelector('.structured-continued-code')
  assert.equal(group.getAttribute('id'), id)
  assert.equal(root.querySelectorAll('pre code').length, 1)
  assert.equal(group.querySelector('pre code').textContent, parts.join('\n') + '\n')
  assert.equal(group.querySelector('pre code').className, 'language-c')
  assert.ok(group.querySelector('[data-copy-continued-code]'))
  assert.deepEqual([...Array.from(group.querySelectorAll('[data-code-source-page]'), node => node.textContent)], ['原文第 8 节', '原文第 9 节', '原文第 10 节'])
  assert.deepEqual(Array.from(group.querySelectorAll('[data-review-block]'), node => node.getAttribute('data-review-block')),
    ['a-local-scan', 'b-local-scan', 'c-local-scan', 'd-local-scan'])
  assert.equal(root.querySelectorAll('[data-review-block]').length, 4)
  assert.deepEqual(Array.from(group.querySelectorAll('a'), node => node.getAttribute('href')),
    Array.from(root.querySelectorAll('img'), node => node.getAttribute('src')))
  assert.ok(root.querySelector('[id="source-page-9"]'))
  const second = renderedSection(artifact, sections[1])
  assert.equal(second.querySelectorAll('pre code').length, 2)
  assert.equal(second.querySelectorAll('.structured-continued-code').length, 0)
})

test('overlapping page boundaries stay virtualized while the first slice can copy the complete crossing example', () => {
  const code = (id, group, text) => ({ id, type: 'code', markdown: '~~~c\n' + text + '\n~~~', presentation: { placement: 'block', groupId: groupId(group) } })
  const artifact = generatePages(28, page => [
    ...(page > 1 ? [code('end-' + page, page - 1, '    return ' + page + ';\n}')] : []),
    ...(page < 28 ? [code('begin-' + page, page, 'int fn' + page + '() {')] : []),
  ], 'chapter')
  const sections = readerMarkdownSections(artifact, true)
  assert.ok(sections.length >= 3 && sections.every(section => section.pages.length <= 11))
  const end = sections[0].pages.at(-1).page
  const first = renderedSection(artifact, sections[0]), next = renderedSection(artifact, sections[1])
  const crossing = first.querySelector('[id="' + groupId(end) + '"]')
  assert.equal(crossing.querySelector('pre code').textContent, `int fn${end}() {\n    return ${end + 1};\n}\n`)
  assert.equal(crossing.querySelectorAll('[data-code-source-page]').length, 2)
  assert.equal(next.querySelector('[data-continued-group="' + groupId(end) + '"]').getAttribute('data-continued-start'), String(end))
  assert.ok(!next.querySelector('[id="' + groupId(end) + '"]'))
  assert.ok(!first.querySelector('[id="source-page-15"]'))
  assert.equal(sections.map(section => artifact.markdown.slice(section.offset, section.end)).join(''), artifact.markdown)
})
