import test from 'node:test'
import assert from 'node:assert/strict'
import domino from '@mixmark-io/domino'
import { extractedAssetUrl, extractedBlockAssetUrl, extractedImageDimensions, renderExtractedMarkdown, verifiedSourcePage } from './extractedMarkdown.js'

const hash = 'b'.repeat(64), revision = 'a'.repeat(64)
const artifact = { fileId: 41, sourceSha256: revision, assets: [{ name: `${hash}.png`, mediaType: 'image/png', sha256: hash, bytes: 512 }] }
function render(source, changes = {}, options) {
  const document = domino.createWindow().document
  const result = renderExtractedMarkdown(source, { ...artifact, ...changes }, document, options)
  const root = document.createElement('div')
  root.innerHTML = result.html
  return { ...result, root }
}

test('structured Markdown preserves headings, lists, tables, code and validated LaTeX', () => {
  const output = render('# 合成标题\n\n- 第一项\n- 第二项\n\n|公式|含义|\n|---|---|\n|$QK^\\top$|相关性|\n\n$$\n\\frac{a}{b}\n$$\n\n```js\nconst price = "$5"\n```')
  assert.equal(output.root.querySelector('h1').textContent, '合成标题')
  assert.equal(output.root.querySelectorAll('li').length, 2)
  assert.ok(output.root.querySelector('table math'))
  assert.ok(output.root.querySelector('mfrac'))
  assert.match(output.root.querySelector('pre code').textContent, /\$5/)
  assert.deepEqual(output.errors, [])
})

test('mixed recognition previews keep extra arithmetic cells and following prose', () => {
  const latex = [
    '\\begin{array}{r@{\\quad}cc}',
    '-2\\longrightarrow & 1 & 0 \\\\[-2pt]',
    '\\hline \\chi & 1 & 0 & 1',
    '\\end{array}',
  ].join('\n')
  const output = render('$$\n' + latex + '\n$$\n\n合成说明：保留已有数位。')
  assert.deepEqual(output.errors, [])
  assert.equal(output.root.querySelector('.structured-math-block .katex-hline').nodeType, 1)
  assert.deepEqual(Array.from(output.root.querySelectorAll('mtr:last-child mtd'), cell => cell.textContent),
    ['χ', '1', '0', '1'])
  assert.equal(output.root.querySelector('p').textContent, '合成说明：保留已有数位。')
})

test('escaped brackets in stored simple Python type annotations remain literal', () => {
  const source = String.raw`参数 values: list\[int\]，索引 dict\[str, int\]，返回 typing.Optional\[int | None\]。`
  const output = render(source)
  assert.equal(output.root.querySelector('p').textContent, '参数 values: list[int]，索引 dict[str, int]，返回 typing.Optional[int | None]。')
  assert.equal(output.root.querySelectorAll('math').length, 0)
  assert.deepEqual(output.errors, [])
})

test('preserving Python type brackets leaves genuine display math and fenced code unchanged', () => {
  const literalCode = String.raw`list\[int\]`
  const source = [String.raw`\[\frac{a}{b}\]`, String.raw`上下文：list \[int\]，list\[x_i\]，以及 \(y+1\)。`,
    '$$z^2$$', '```python\n' + literalCode + '\n```'].join('\n\n')
  const output = render(source)
  assert.deepEqual(Array.from(output.root.querySelectorAll('math annotation'), node => node.textContent), [
    String.raw`\frac{a}{b}`, 'int', 'x_i', 'y+1', 'z^2',
  ])
  assert.equal(output.root.querySelector('pre > code').textContent, `${literalCode}\n`)
  assert.deepEqual(output.errors, [])
})

test('structured Markdown highlights terminal scripts without modifying or interpreting their content', () => {
  const scripts = [
    ['cmd', '@echo off\nset SAMPLE=42\necho %SAMPLE%'],
    ['bash', '# sample\nexport SAMPLE="<tag>"\necho "$SAMPLE"'],
    ['powershell', '$Sample = "<tag>"\nWrite-Output $Sample'],
    ['batch', 'rem sample\necho sample'],
    ['sh', '# sample\necho "$HOME"'],
    ['ps1', '$Sample = 42\nWrite-Output $Sample'],
  ]
  for (const [language, script] of scripts) {
    const output = render('```' + language + '\n' + script + '\n' + '```')
    const code = output.root.querySelector(`pre.structured-terminal-code > code.language-${language}`)
    assert.equal(code.textContent, script + '\n')
    assert.ok(code.querySelector('span[class^="hljs-"]'), language)
    assert.equal(code.querySelectorAll('tag').length, 0)
  }
})

test('structured Markdown detects only unlabelled terminal snippets', () => {
  const code = 'Write-Output $env:SAMPLE'
  const markdown = (language, source) => '```' + language + '\n' + source + '\n```'
  const result = render([markdown('', code), markdown('plaintext', code), markdown('', 'echo hello')].join('\n\n'))
  const blocks = [...result.root.querySelectorAll('pre code')]
  assert.equal(blocks[0].className, 'language-powershell')
  assert.equal(blocks[0].textContent, code + '\n')
  assert.ok(blocks[0].querySelector('span'))
  assert.equal(blocks[1].className, 'language-plaintext')
  assert.equal(blocks[1].querySelectorAll('span').length, 0)
  assert.equal(blocks[2].querySelectorAll('span').length, 0)
})

test('structured Markdown renders formulas after the former document-wide limit', () => {
  const output = render(`${'合成 $x^2$\n\n'.repeat(1000)}最后一项 $y^3$`)
  assert.equal(output.root.querySelectorAll('math').length, 1001)
  assert.deepEqual(output.errors, [])
})

test('pipe and merged tables scroll independently with surrounding structured content', () => {
  const source = [
    '3. **合成步骤**\n   - 子项',
    '> 样例解释[^note]',
    '| 变量 | 含义 |\n| --- | ---: |\n| `total` | $x_1$ |',
    '<table><tr><th colspan="2">合成记录</th></tr><tr><td rowspan="2">分组</td><td>第一行<br>第二行</td></tr><tr><td>~~旧值~~</td></tr></table>',
    '---',
    '[^note]: 脚注合成内容。',
  ].join('\n\n')
  const output = render(source)
  const regions = Array.from(output.root.querySelectorAll('.structured-table-scroll'))
  assert.equal(regions.length, 2)
  for (const region of regions) {
    assert.equal(region.getAttribute('role'), 'region')
    assert.equal(region.getAttribute('aria-label'), '表格')
    assert.equal(region.getAttribute('tabindex'), '0')
    assert.equal(region.firstElementChild.tagName, 'TABLE')
  }
  assert.equal(regions[0].querySelector('thead th').textContent, '变量')
  assert.equal(regions[0].querySelector('tbody code').textContent, 'total')
  assert.ok(regions[0].querySelector('tbody math'))
  assert.equal(regions[1].querySelector('th').getAttribute('colspan'), '2')
  assert.equal(regions[1].querySelector('td').getAttribute('rowspan'), '2')
  assert.ok(regions[1].querySelector('td br'))
  assert.equal(regions[1].querySelector('td s').textContent, '旧值')
  assert.equal(output.root.querySelector('ol').getAttribute('start'), '3')
  assert.equal(output.root.querySelector('ol li ul li').textContent, '子项')
  assert.ok(output.root.querySelector('blockquote .footnote-ref'))
  assert.match(output.root.querySelector('.footnote-item').textContent, /脚注合成内容/)
  assert.ok(output.root.querySelector('.structured-table-scroll + hr'))
  assert.deepEqual(output.errors, [])
})

test('only current-file manifest PNGs receive version-bound request URLs', () => {
  const output = render(`![原图](assets/${hash}.png)\n\n![远程](https://example.invalid/track.png) ![本机](file:///private.png) ![任意相对](other.png) ![穿越](assets/../${hash}.png)`)
  assert.equal(output.root.querySelectorAll('img').length, 1)
  const image = output.root.querySelector('img')
  assert.equal(image.getAttribute('src'), `/api/files/41/extracted-assets/${hash}.png?sourceRevision=${revision}`)
  assert.equal(image.getAttribute('alt'), '原图')
  assert.ok(output.blockedImages >= 2)
  for (const changes of [{ sourceSha256: '' }, { fileId: '../42' }, { assets: [] }, { assets: null }, { assets: [{ ...artifact.assets[0], sha256: 'c'.repeat(64) }] }]) {
    assert.equal(extractedAssetUrl(`assets/${hash}.png`, { ...artifact, ...changes }), '')
  }
  assert.equal(extractedBlockAssetUrl({ src: `assets/${hash}.png` }, artifact), image.getAttribute('src'))
  assert.equal(extractedBlockAssetUrl({ markdown: `![原图](assets/${hash}.png)` }, artifact), image.getAttribute('src'))
})

test('raw HTML is text, unsafe links and TeX never become active resources', () => {
  const output = render('<script>alert(1)</script><img src="https://example.invalid/x" onerror="alert(1)">\n\n[相对](/private) [凭据](https://name:pass@example.invalid) [安全](https://example.invalid/page)\n\n$\\href{javascript:alert(1)}{x}$')
  assert.equal(output.root.querySelectorAll('script,img,iframe,svg').length, 0)
  assert.match(output.root.textContent, /<script>/)
  assert.equal(output.root.querySelectorAll('a').length, 1)
  assert.equal(output.root.querySelector('a').getAttribute('rel'), 'noopener noreferrer')
  assert.ok(output.errors.length)
  assert.equal(output.root.querySelectorAll('[onclick],[onerror],math a').length, 0)
})

test('merged HTML tables retain only bounded spans and validate formulas and manifest images inside cells', () => {
  const output = render(`<table style="background:url(https://example.invalid)" onclick="alert(1)"><tbody><tr><th colspan="2">合成注意力</th></tr><tr><td rowspan="2" data-secret="x">$QK^\\top$</td><td>![区域](assets/${hash}.png)</td></tr><tr><td colspan="0"><img src="https://example.invalid/x" onerror="alert(1)"><script>alert(1)</script>$$\\frac{a}{b}$$</td></tr></tbody></table>`)
  assert.equal(output.root.querySelector('th').getAttribute('colspan'), '2')
  assert.equal(output.root.querySelector('td').getAttribute('rowspan'), '2')
  assert.equal(output.root.querySelectorAll('[style],[onclick],[onerror],[data-secret],[colspan="0"],script').length, 0)
  assert.equal(output.root.querySelectorAll('img').length, 1)
  assert.equal(output.root.querySelectorAll('math').length, 2)
  assert.ok(output.root.querySelector('mfrac'))
  assert.ok(output.blockedImages > 0)
  assert.deepEqual(output.errors, [])
})

test('inline source PNGs retain bounded dimensions and position without accepting resource-bearing attributes', () => {
  const output = render(`前文 <img src="assets/${hash}.png" width="16" height="12" alt="小图" style="width:100vw" onerror="bad()"> 后文。\n\n<img src="assets/${hash}.png" width="360" height="180" alt="大图">\n\n![自然尺寸](assets/${hash}.png)`)
  const images = output.root.querySelectorAll('img')
  assert.equal(images.length, 3)
  assert.equal(images[0].getAttribute('width'), '16')
  assert.equal(images[0].getAttribute('height'), '12')
  assert.equal(images[0].parentNode.textContent, '前文  后文。')
  assert.equal(images[1].getAttribute('width'), '360')
  assert.equal(images[2].hasAttribute('width'), false)
  assert.equal(output.root.querySelectorAll('[style],[onerror]').length, 0)
  assert.deepEqual(extractedImageDimensions({ widthPx: 22.666666, heightPx: 12 }), { width: 22.667, height: 12 })
  for (const width of ['-1', '100%', '4097', 'NaN', 0, Infinity]) assert.equal(extractedImageDimensions({ width }).width, null)
})

test('soft lines stay soft while Markdown hard breaks and strict br/sup/sub work in text and cells', () => {
  const output = render('软换行\n仍在同段  \n硬换行<br>明确换行，x<sup onclick="bad()">2</sup>和a<sub>1</sub>。\n\n<table><tr><td>单元格\n软换行<br>硬换行<sup>3</sup></td></tr></table>')
  assert.equal(output.root.querySelectorAll('br').length, 3)
  assert.equal(output.root.querySelectorAll('sup').length, 2)
  assert.equal(output.root.querySelector('sub').textContent, '1')
  assert.equal(output.root.querySelectorAll('[onclick]').length, 0)
  assert.match(output.root.querySelector('p').textContent, /软换行\n仍在同段/)
  const escaped = render('&lt;img src="assets/' + hash + '.png"&gt;')
  assert.equal(escaped.root.querySelectorAll('img').length, 0)
})

test('mature footnotes retain labels, repeated-reference back links and body/table reading order', () => {
  const output = render('<table><tr><td>表格先引用[^fn-a]</td></tr></table>\n\n正文引用[^en-b]，再次引用[^fn-a]。\n\n[^fn-a]: 脚注第一段。\n\n    第二段含 $x_1$。\n\n[^en-b]: 尾注与[安全链接](https://example.invalid/)。')
  const notes = output.root.querySelectorAll('.footnote-item')
  assert.equal(notes.length, 2)
  assert.match(notes[0].textContent, /脚注第一段/)
  assert.match(notes[0].textContent, /第二段含/)
  assert.ok(notes[0].querySelector('math'))
  assert.equal(output.root.querySelectorAll('.footnote-ref').length, 3)
  for (const link of Array.from(output.root.querySelectorAll('.footnote-ref a,.footnote-backref'))) {
    const id = link.getAttribute('href').slice(1)
    assert.ok(/^lh-fn(?:ref)?-/.test(id))
    assert.ok(output.root.querySelector(`[id="${id}"]`), id)
  }
  assert.equal(output.root.querySelector('table .footnote-ref').textContent, '[1]')
})

test('only restricted bookmarks survive and physical-page actions require a matching source revision and actual page', () => {
  const source = '<a id="word-bookmark-Chapter_1" onclick="bad()"></a>\n\n[跳转](#word-bookmark-Chapter_1)\n\n<a id="source-page-2"></a>\n\n###### 印刷页码 iv · 原件第2页\n\n<a id="arbitrary-dom-id"></a>'
  const pages = [{ page: 2, coordinateUnit: 'pt', label: 'iv' }]
  const output = render(source, { pages, report: { totalPages: 3 } })
  assert.ok(output.root.querySelector('#word-bookmark-Chapter_1'))
  assert.ok(!output.root.querySelector('#arbitrary-dom-id'))
  assert.equal(output.root.querySelector('[data-source-page]').getAttribute('data-source-page'), '2')
  assert.match(output.root.querySelector('.structured-page-marker').textContent, /印刷页码 iv/)
  for (const changed of [{ sourceSha256: '' }, { pages: [] }, { pages: [{ page: 2, coordinateUnit: 'none' }] }, { pages, report: { totalPages: 1 } }]) {
    assert.equal(render(source, changed).root.querySelectorAll('[data-source-page]').length, 0)
  }
  assert.equal(verifiedSourcePage(2, { sourceSha256: revision, pages }), true)
})

test('nested tables, incomplete HTML and code fences preserve adjacent document content', () => {
  const nested = render('<table><tr><td>外层<table><tr><td>$x_1$</td></tr></table></td></tr></table>\n\n## 后续章节')
  assert.equal(nested.root.querySelectorAll('table').length, 2)
  assert.equal(nested.root.querySelector('h2').textContent, '后续章节')
  const incomplete = render('<table><tr><td>未闭合\n\n## 保留章节')
  assert.equal(incomplete.root.querySelectorAll('table').length, 0)
  assert.equal(incomplete.root.querySelector('h2').textContent, '保留章节')
  const code = render('```html\n<table><tr><td>$x$</td></tr></table>\n```')
  assert.equal(code.root.querySelectorAll('table,math').length, 0)
  assert.match(code.root.querySelector('code').textContent, /<table>/)
})

test('recognized Java, HTML and SQL remain literal code with their original indentation', () => {
  const samples = [
    ['java', '    List<String> items = List.of("原样");\n\treturn items.size() > 0;\n'],
    ['html', '  <script type="text/plain">合成示例</script>\n    <img src="https://example.invalid/fixture.png" alt="合成图片">\n'],
    ['sql', '    SELECT sku\n      FROM products\n    WHERE enabled = 1;\n'],
  ]
  const source = samples.map(([language, code]) => '```' + language + '\n' + code + '```').join('\n\n')
  const output = render(source)
  const blocks = Array.from(output.root.querySelectorAll('pre code'))
  assert.deepEqual(blocks.map(block => [block.className, block.textContent]),
    samples.map(([language, code]) => [`language-${language}`, code]))
  assert.equal(output.root.querySelectorAll('script,img,a').length, 0)
  assert.equal(output.blockedImages, 0)
  assert.deepEqual(output.errors, [])
})

function reviewBlock(source, text, changes = {}) {
  return { id: 'review-1', page: 1, type: 'text', quality: 'low_confidence', indexed: false,
    markdown: text, markdownStart: source.indexOf(text), markdownEnd: source.indexOf(text) + text.length, ...changes }
}

test('standalone figures pair their original image with the exact saved question span', () => {
  const firstImage = `<img src="assets/${hash}.png" width="360" height="120" alt="合成图">`
  const secondImage = `![旧图](assets/${hash}.png)`
  const question = '已知 $x_1=3$，求结果。\n\n- 计算数值\n- 写出推导'
  const pair = `${firstImage}\n\n${question}`
  const source = `${pair}\n\n普通正文。\n\n${secondImage}\n\n## 清洗后的下一节`
  const blocks = [
    reviewBlock(source, pair, { id: 'pair', type: 'figure', quality: 'accepted', indexed: true,
      src: `assets/${hash}.png`, presentation: { placement: 'block', questionText: question } }),
    reviewBlock(source, secondImage, { id: 'old', type: 'figure', quality: 'non_text', src: `assets/${hash}.png` }),
  ]
  const output = render(source, { pages: [{ page: 1, blocks }] }, { figureQuestions: true })
  const cards = output.root.querySelectorAll('.structured-figure')
  assert.equal(cards.length, 1)
  assert.equal(cards[0].children[0].className, 'structured-figure-image')
  assert.equal(cards[0].children[1].className, 'structured-figure-question')
  assert.equal(cards[0].querySelector('img').getAttribute('width'), '360')
  assert.equal(cards[0].querySelectorAll('figcaption li').length, 2)
  assert.ok(cards[0].querySelector('figcaption math'))
  assert.match(cards[0].textContent, /写出推导/)
  assert.doesNotMatch(cards[0].textContent, /普通正文/)
  const original = output.root.querySelector('img[alt="旧图"]')
  assert.equal(original.parentElement.tagName, 'P')
  assert.equal(original.parentElement.nextElementSibling.tagName, 'H2')
  assert.doesNotMatch(output.root.textContent, /未提取到图内题目/)
  assert.equal(output.root.querySelectorAll('img').length, 2)
  assert.equal(render(source, { pages: [{ page: 1, blocks }] }).root.querySelectorAll('figure').length, 0)
})

test('figure questions leave stale spans, formula crops, inline images and unbound assets untouched', () => {
  const image = `![合成图](assets/${hash}.png)`
  const source = `${image}\n\n安全问题`
  const metadata = { id: 'choice', type: 'figure', quality: 'accepted', src: `assets/${hash}.png`,
    presentation: { placement: 'block', questionText: '<img src="https://example.invalid/fixture.png">' } }
  const block = reviewBlock(source, source, metadata)
  const view = (value, changes = {}, markdown = source) =>
    render(markdown, { ...changes, pages: [{ page: 1, blocks: [value] }] }, { figureQuestions: true }).root

  const valid = view(block)
  assert.equal(valid.querySelector('figcaption').textContent.trim(), '安全问题')
  assert.equal(valid.querySelectorAll('img').length, 1)
  assert.equal(valid.querySelectorAll('[src^="https:"]').length, 0)
  for (const changes of [
    { markdownEnd: block.markdownEnd - 1 },
    { type: 'formula' },
    { presentation: { ...metadata.presentation, placement: 'inline' } },
    { src: 'https://example.invalid/fixture.png' },
  ]) assert.equal(view({ ...block, ...changes }).querySelectorAll('figure').length, 0)
  assert.equal(view(block, { assets: [] }).querySelectorAll('figure,img').length, 0)

  const nested = `<table><tr><td>${image}</td></tr></table>\n\n安全问题`
  assert.equal(view(reviewBlock(nested, nested, metadata), {}, nested).querySelectorAll('figure').length, 0)
  const inline = `前文 ${image} 后文。\n\n安全问题`
  assert.equal(view(reviewBlock(inline, inline, metadata), {}, inline).querySelectorAll('figure').length, 0)
})

test('review marks remain adjacent to exact selected-artifact blocks without splitting tables or math', () => {
  const table = '|合成值|说明|\n|---|---|\n|$x_1$|待核对文字|'
  const formula = `![公式原图](assets/${hash}.png)\n\n[公式待核对]`
  const source = `## 合成资料\n\n普通正文。\n\n${table}\n\n${formula}\n\n可靠结尾。`
  const output = render(source, { pages: [{ page: 1, blocks: [
    reviewBlock(source, table, { id: 'table-1', type: 'table' }),
    reviewBlock(source, formula, { id: 'formula-1', type: 'formula', quality: 'uncertain_formula', latexStatus: 'needs_review' }),
    reviewBlock(source, '可靠结尾。', { id: 'accepted', quality: 'accepted', indexed: true }),
  ] }] })
  assert.equal(output.reviewCount, 2)
  assert.deepEqual(output.reviewItems.map(item => item.blockId), ['table-1', 'formula-1'])
  assert.equal(output.root.querySelectorAll('table').length, 1)
  assert.ok(output.root.querySelector('table math'))
  assert.equal(output.root.querySelectorAll('img').length, 1)
  const buttons = output.root.querySelectorAll('.structured-review-button')
  assert.equal(buttons[0].getAttribute('data-review-block'), 'table-1')
  assert.equal(buttons[0].getAttribute('data-source-revision'), revision)
  assert.match(buttons[1].textContent, /待核对：公式转写/)
  const reviewedTableRegion = buttons[0].parentNode.nextElementSibling
  assert.ok(reviewedTableRegion.classList.contains('structured-table-scroll'))
  assert.equal(reviewedTableRegion.querySelector('table').tagName, 'TABLE')
  assert.match(output.root.textContent, /可靠结尾/)
})

test('review marks reject stale ranges and unbound artifacts and do not label intentional exclusions', () => {
  const source = '合成前文。\n\n可靠正文。'
  for (const changes of [{ markdown: '不同版本' }, { markdownStart: -1 }, { markdownEnd: 999 },
    { quality: 'page_furniture' }, { quality: 'non_text' }, { quality: 'superseded_by_formula' }, { quality: 'review_decorative' },
    { quality: 'review_in_original_image' }]) {
    assert.equal(render(source, { pages: [{ page: 1, blocks: [reviewBlock(source, '可靠正文。', changes)] }] }).reviewCount, 0)
  }
  assert.equal(render(source, { sourceSha256: '', pages: [{ page: 1, blocks: [reviewBlock(source, '可靠正文。')] }] }).reviewCount, 0)
})

test('plain images with a retained original show without review notices while doubtful evidence is still marked', () => {
  const source = `![合成原图](assets/${hash}.png)`
  const block = reviewBlock(source, source, { id: 'photo', type: 'figure', src: `assets/${hash}.png` })
  const view = (changes = {}, artifactChanges = {}) =>
    render(source, { ...artifactChanges, pages: [{ page: 1, blocks: [{ ...block, ...changes }] }] }, { figureQuestions: true })
  for (const quality of ['non_text', 'vision_unavailable', 'vision_uncertain', 'pending', 'failed']) {
    const output = view({ quality })
    assert.equal(output.reviewCount, 0)
    assert.equal(output.root.querySelectorAll('img').length, 1)
    assert.equal(output.root.querySelectorAll('figure, figcaption').length, 0)
  }
  const unsupported = view({ quality: 'non_text' }, { assets: [] })
  assert.equal(unsupported.reviewItems[0].label, '原图不可用')
  assert.equal(unsupported.root.querySelectorAll('img').length, 0)
  for (const extra of [{ rawText: '合成文字' }, { presentation: { questionText: '合成问题' } }, { latexStatus: 'needs_review' }])
    assert.equal(view({ quality: 'vision_uncertain', ...extra }).reviewCount, 1)
})

test('hidden image scan review is marked at the source image and attributes stay escaped', () => {
  const source = `合成图片：![样例](assets/${hash}.png)`
  const imageBlock = reviewBlock(source, source, { id: 'image-1', type: 'image', quality: 'non_text', src: `assets/${hash}.png` })
  const marker = { id: 'scan-" onclick="bad()', page: 1, type: 'text', quality: 'local_scan_review',
    src: `assets/${hash}.png`, markdown: '', markdownStart: -1, markdownEnd: -1 }
  const output = render(source, { pages: [{ page: 1, blocks: [imageBlock, marker] }] })
  assert.equal(output.reviewCount, 1)
  assert.equal(output.root.querySelector('.structured-review-button').getAttribute('data-review-block'), marker.id)
  assert.equal(output.root.querySelectorAll('[onclick]').length, 0)
  assert.equal(output.root.querySelectorAll('img').length, 1)
  assert.equal(render(source, { pages: [{ page: 2, blocks: [{ ...marker, page: 2 }, imageBlock] }] }).reviewCount, 0)
})

test('EPUB code review links point to the fenced OCR candidate next to its retained image', () => {
  const src = `assets/${hash}.png`
  const figureMarkdown = `![合成截图](${src})`
  const code = '~~~c\nif (ready) {\n    run();\n}\n~~~'
  const source = figureMarkdown + '\n\n' + code
  const figure = reviewBlock(source, figureMarkdown, { id: 'screenshot', type: 'figure', quality: 'non_text', src })
  const candidate = reviewBlock(source, code, { id: 'screenshot-local-scan', type: 'code', quality: 'local_scan_review', src,
    indexed: false, presentation: { placement: 'block', sourceRef: 'local-scan:epub-image-v1:' + src },
    latexMessage: '图片识别；结果：needs_review；尝试次数：1' })
  const output = render(source, { pages: [{ page: 1, blocks: [figure, candidate] }] })
  assert.equal(output.reviewItems[0].blockId, candidate.id)
  assert.equal(output.reviewItems[0].label, '图片代码')
  assert.equal(output.root.querySelectorAll('img').length, 1)
  assert.match(output.root.querySelector('pre code').textContent, /\n    run\(\)/)
})

test('indexed image-scan review marks follow each parent ID when two Word images share one PNG', () => {
  const src = `assets/${hash}.png`
  const firstMarkup = `![合成图甲](${src})`, secondMarkup = `![合成图乙](${src})`
  const source = `${firstMarkup}\n\n合成间隔\n\n${secondMarkup}`
  const figure = (id, markup) => reviewBlock(source, markup, { id, type: 'figure', quality: 'non_text', src })
  const scan = id => ({ id: `${id}-local-scan`, type: 'para', page: 1, indexed: true, quality: 'accepted', src,
    cleanText: '保留已识别合成内容', markdown: '', markdownStart: -1, markdownEnd: -1,
    presentation: { placement: 'annotation', sourceRef: `local-scan:high-quality-v2:${src}` },
    latexMessage: '本地高精度扫描：high-quality-v2；结果：needs_review；待核对块：1' })
  const first = figure('image-a', firstMarkup), second = figure('image-b', secondMarkup)
  const firstScan = scan(first.id), secondScan = scan(second.id)
  const view = blocks => render(source, { pages: [{ page: 1, coordinateUnit: 'chapter', blocks }] })
  const output = view([first, secondScan, second, firstScan])
  assert.deepEqual(output.reviewItems.map(({ blockId, label }) => [blockId, label]), [
    [firstScan.id, '图片文字'], [secondScan.id, '图片文字'],
  ])
  assert.deepEqual(Array.from(output.root.querySelectorAll('.structured-review-notice'), notice => [
    notice.querySelector('button').getAttribute('data-review-block'),
    notice.nextElementSibling.querySelector('img').getAttribute('alt'),
  ]), [[firstScan.id, '合成图甲'], [secondScan.id, '合成图乙']])

  const withoutMatch = view([{ ...first, id: 'unrelated' }, firstScan, { ...second, markdownStart: 0 }, secondScan])
  assert.equal(withoutMatch.reviewCount, 0)
  for (const decision of ['已人工核对', '已保留原图与已收录文字']) {
    const decided = view([first, { ...firstScan, latexMessage: `${firstScan.latexMessage}；${decision}` }])
    assert.equal(decided.reviewCount, 0)
  }
})

test('a requested accepted formula maps only to its saved range among repeated formulas and untrusted markup', () => {
  const formula = '$$a^2$$'
  const spoof = '<span hidden data-md-range-block="formula-2"></span>'
  const source = [spoof, formula, '第二处', formula].join('\n\n')
  const block = reviewBlock(source, formula, { id: 'formula-2', type: 'formula', quality: 'recognized', indexed: true,
    markdownStart: source.lastIndexOf(formula), markdownEnd: source.length })
  const artifactRevision = 'c'.repeat(64)
  const location = { sourceRevision: revision, artifactRevision, page: 1, blockId: block.id }
  const view = (blocks, request) => render(source, { artifactRevision, pages: [{ page: 1, blocks }] }, { reviewLocation: request })
  const output = view([block], location)
  assert.equal(output.reviewCount, 0)
  const markers = output.root.querySelectorAll('[data-md-range-block]')
  assert.equal(markers.length, 1)
  assert.equal(markers[0].previousElementSibling.textContent, '第二处')
  assert.equal(markers[0].nextElementSibling.querySelector('math annotation').textContent, 'a^2')
  for (const other of [view([block], null), view([block], { ...location, artifactRevision: 'd'.repeat(64) }),
    view([block, block], location), view([{ ...block, markdown: '过期' }], location)]) {
    assert.equal(other.root.querySelectorAll('[data-md-range-block]').length, 0)
  }
})

test('a resolved OCR annotation locates only its own parent image when another figure uses the same PNG', () => {
  const src = `assets/${hash}.png`
  const first = `![图甲](${src})`, second = `![图乙](${src})`
  const source = [first, second].join('\n\n')
  const figure = (id, markup) => reviewBlock(source, markup, { id, type: 'figure', quality: 'non_text', src })
  const parent = figure('image-b', second)
  const block = { id: 'image-b-local-scan', type: 'para', quality: 'accepted', indexed: true, src,
    presentation: { placement: 'annotation', sourceRef: `local-scan:epub-image-v1:${src}` }, markdownStart: -1, markdownEnd: -1 }
  const artifactRevision = 'c'.repeat(64)
  const reviewLocation = { sourceRevision: revision, artifactRevision, page: 1, blockId: block.id }
  const view = blocks => render(source, { artifactRevision, pages: [{ page: 1, blocks }] }, { reviewLocation })
  const output = view([figure('image-a', first), block, parent])
  assert.equal(output.reviewCount, 0)
  assert.equal(output.root.querySelector('[data-md-range-block]').nextElementSibling.querySelector('img').getAttribute('alt'), '图乙')
  assert.equal(view([figure('image-a', first), block]).root.querySelectorAll('[data-md-range-block]').length, 0)
  const unbound = { ...block, id: 'legacy', quality: 'local_scan_review', type: 'text', indexed: false, presentation: {} }
  assert.equal(view([figure('image-a', first), unbound, parent]).reviewCount, 0)
})
