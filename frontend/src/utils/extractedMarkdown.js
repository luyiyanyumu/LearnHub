import MarkdownIt from 'markdown-it'
import mdMath from './mdMath.js'
import mdAnchor from './mdAnchor.js'
import footnote from 'markdown-it-footnote'
import { renderExtractedMath } from './extractedMath.js'
import { approvedAssetHash, isImageWithoutRecognizedContent, isLocalImageScanReviewEntry, localImageScanReviewParents, localImageScanSourceParent } from './documentExtraction.js'
import { readerCodeContinuations } from './readerCodeContinuations.js'
import { highlightTerminalCode } from './terminalCodeHighlight.js'

const SHA = /^[a-f\d]{64}$/i
const ASSET = /^assets\/([a-f\d]{64})\.png$/i
const ANCHOR = /^(?:word-bookmark-[A-Za-z0-9_.:-]{1,100}|source-page-[1-9]\d*)$/
const PAGE_ANCHOR = /^source-page-[1-9]\d*$/

function dimension(value) {
  if (typeof value !== 'number' && (typeof value !== 'string' || !/^(?:\d+(?:\.\d{1,6})?|\.\d{1,6})$/.test(value))) return null
  const number = Number(value)
  return Number.isFinite(number) && number >= .1 && number <= 4096 ? Math.round(number * 1000) / 1000 : null
}

export function extractedImageDimensions(value = {}) {
  return { width: dimension(value.widthPx ?? value.width), height: dimension(value.heightPx ?? value.height) }
}

export function verifiedSourcePage(page, artifact = {}) {
  const number = Number(page)
  if (!Number.isSafeInteger(number) || number < 1 || !SHA.test(String(artifact.sourceSha256))) return false
  const found = Array.isArray(artifact.pages) ? artifact.pages.find(item => Number(item.page) === number) : null
  return !!found && ['pt', 'px', 'chapter'].includes(found.coordinateUnit)
    && (!artifact.report?.totalPages || number <= artifact.report.totalPages)
}

/** Only files declared by this artifact's manifest may become browser image requests. */
export function extractedAssetUrl(source, { fileId, sourceSha256, assets = [] } = {}) {
  const match = typeof source === 'string' && source.match(ASSET)
  if (!match || !/^[1-9]\d*$/.test(String(fileId)) || !SHA.test(String(sourceSha256))) return ''
  const hash = match[1].toLowerCase()
  const found = Array.isArray(assets) && assets.some(item => approvedAssetHash(item) === hash)
  return found ? assetUrl(fileId, sourceSha256, hash) : ''
}

function assetUrl(fileId, revision, hash) {
  return `/api/files/${fileId}/extracted-assets/${hash}.png?sourceRevision=${String(revision).toLowerCase()}`
}

function renderAssetManifest(env) {
  const { assets } = env.artifact
  return env.approvedAssets ??= new Set((Array.isArray(assets) ? assets : []).map(approvedAssetHash).filter(Boolean))
}

function renderAssetUrl(source, env) {
  const match = typeof source === 'string' && source.match(ASSET)
  const { fileId, sourceSha256 } = env.artifact
  if (!match || !/^[1-9]\d*$/.test(String(fileId)) || !SHA.test(String(sourceSha256))) return ''
  const hash = match[1].toLowerCase()
  return renderAssetManifest(env).has(hash) ? assetUrl(fileId, sourceSha256, hash) : ''
}

export function extractedBlockAssetUrl(block, artifact) {
  const direct = extractedAssetUrl(block?.src, artifact)
  if (direct) return direct
  const source = String(block?.markdown || '').match(/!\[[^\]]*\]\((assets\/[a-f\d]{64}\.png)\)/i)?.[1]
  if (source) return extractedAssetUrl(source, artifact)
  const html = String(block?.markdown || '').match(/<img\b[^>]*>/i)?.[0]
  const src = html?.match(/\bsrc\s*=\s*["'](assets\/[a-f\d]{64}\.png)["']/i)?.[1]
  return src ? extractedAssetUrl(src, artifact) : ''
}

function safeLink(value) {
  const source = String(value || '')
  if (!source || /[\u0000-\u0020\u007f\\]/.test(source)) return ''
  if (source.startsWith('#')) return source
  try {
    const url = new URL(source)
    return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password ? url.href : ''
  } catch { return '' }
}

const md = new MarkdownIt({
  html: false, linkify: false, breaks: false,
  highlight(code, language) {
    const highlighted = highlightTerminalCode(code, language)
    if (!highlighted) return ''
    const label = md.utils.escapeHtml(language || highlighted.language)
    return `<pre class="structured-terminal-code"><code class="language-${label}">${highlighted.html}</code></pre>`
  },
}).use(mdMath).use(mdAnchor).use(footnote)
function math(tokens, index, options, env, display, inline = false) {
  const source = tokens[index].content
  env.formulas ??= new Map()
  const key = (display ? 'display:' : 'inline:') + source
  let result = env.formulas.get(key)
  if (!result) {
    result = renderExtractedMath(source, { display })
    if (env.formulas.size < 128 && source.length < 512) env.formulas.set(key, result)
  }
  if (!result.ok) {
    env.errors.add(result.error)
    return `<code class="structured-math-error">${md.utils.escapeHtml(source)}</code>`
  }
  const tag = display && !inline ? 'div' : 'span'
  return `<${tag} class="structured-math${display ? '-block' : '-inline'}">${result.html}</${tag}>`
}
md.renderer.rules.math_inline = (tokens, index, options, env) => math(tokens, index, options, env, false)
md.renderer.rules.math_block = (tokens, index, options, env) => math(tokens, index, options, env, true)
const PYTHON_GENERIC_PREFIX = /(?:^|[^\w.])(?:typing\.)?(?:list|dict|tuple|set|frozenset|type|List|Dict|Tuple|Set|FrozenSet|Type|Optional|Union|Sequence|Mapping|Iterable|Iterator|Collection)$/
const SIMPLE_PYTHON_TYPE = '(?:int|str|float|bool|bytes|bytearray|complex|object|None|Any|Self|Never|NoReturn)'
const SIMPLE_PYTHON_TYPE_ARGS = new RegExp(`^[ \\t]*${SIMPLE_PYTHON_TYPE}(?:[ \\t]*[,|][ \\t]*${SIMPLE_PYTHON_TYPE})*[ \\t]*$`)

md.inline.ruler.before('math_inline', 'structured_display_math', (state, silent) => {
  const opening = state.src.slice(state.pos, state.pos + 2)
  if (!['$$', '\\['].includes(opening)) return false
  const closing = opening === '$$' ? '$$' : '\\]'
  const start = state.pos + 2
  const end = state.src.indexOf(closing, start)
  if (end <= start || end >= state.posMax) return false
  const content = state.src.slice(start, end)
  // Saved OCR prose may escape brackets in Python types. Let Markdown's normal
  // escape rule consume them only for a tightly matched generic annotation.
  if (opening === '\\[' && content.length <= 160 && SIMPLE_PYTHON_TYPE_ARGS.test(content)
      && PYTHON_GENERIC_PREFIX.test(state.src.slice(Math.max(0, state.pos - 40), state.pos))) return false
  if (!silent) {
    const token = state.push('structured_display_math', '', 0)
    token.content = content
  }
  state.pos = end + 2
  return true
})
md.renderer.rules.structured_display_math = (tokens, index, options, env) => math(tokens, index, options, env, true, true)

const TABLE_TAGS = new Set('table thead tbody tfoot tr td th caption colgroup col'.split(' '))
const INLINE_TAGS = new Set(['img', 'br', 'sup', 'sub', 'a'])
const TABLE_SCROLL_OPEN = '<div class="structured-table-scroll" role="region" aria-label="表格" tabindex="0">'
const TABLE_SCROLL_CLOSE = '</div>\n'

function renderImage(source, alt, sizes, env) {
  const url = renderAssetUrl(source, env)
  const label = md.utils.escapeHtml(alt || '原文图片')
  if (!url) { env.blockedImages++; return `<span class="structured-image-blocked">[图片未加载：${label}]</span>` }
  const { width, height } = extractedImageDimensions(sizes)
  return `<img src="${md.utils.escapeHtml(url)}" alt="${label}"${width ? ` width="${width}"` : ''}${height ? ` height="${height}"` : ''} loading="lazy" decoding="async">`
}

function prepareHtml(source, env, allowTable = false) {
  if (!env.document?.createElement) return null
  const template = env.document.createElement('template')
  template.innerHTML = source
  const anchors = []
  function prepare(node) {
    if (node.nodeType === 3) {
      const tokens = []
      const previous = env.disableStructuredHtml
      env.disableStructuredHtml = true
      try { md.inline.parse(node.textContent || '', md, env, tokens) }
      finally { env.disableStructuredHtml = previous }
      return { tokens }
    }
    if (node.nodeType !== 1) return { text: '' }
    const tag = node.tagName.toLowerCase()
    if (!(INLINE_TAGS.has(tag) || allowTable && TABLE_TAGS.has(tag))) return { text: md.utils.escapeHtml(node.outerHTML || node.textContent || '') }
    let attributes = ''
    if (tag === 'td' || tag === 'th') {
      for (const key of ['rowspan', 'colspan']) {
        const value = node.getAttribute(key)
        if (/^[1-9]\d{0,2}$/.test(value || '')) attributes += ` ${key}="${value}"`
      }
    }
    if (tag === 'img') return { image: { src: node.getAttribute('src'), alt: node.getAttribute('alt'), width: node.getAttribute('width'), height: node.getAttribute('height') } }
    if (tag === 'br' || tag === 'col') return { text: `<${tag}>` }
    if (tag === 'a') {
      const id = node.getAttribute('id') || ''
      const validId = ANCHOR.test(id) ? id : ''
      if (validId) anchors.push(validId)
      const href = node.getAttribute('href') || ''
      let fragment = ''
      try { if (href.startsWith('#') && ANCHOR.test(decodeURIComponent(href.slice(1)))) fragment = href } catch { /* keep text */ }
      return { anchor: validId, href: fragment, children: Array.from(node.childNodes).map(prepare) }
    }
    return { tag, attributes, children: Array.from(node.childNodes).map(prepare) }
  }
  return { nodes: Array.from(template.content?.childNodes || template.childNodes).map(prepare), anchors }
}

function renderHtml(tree, env) {
  if (!tree) return ''
  function render(node) {
    if (node.text !== undefined) return node.text
    if (node.tokens) return md.renderer.renderInline(node.tokens, md.options, env)
    if (node.image) return renderImage(node.image.src, node.image.alt, node.image, env)
    const children = node.children.map(render).join('')
    if (node.anchor !== undefined) {
      const anchor = node.anchor ? `<a id="${md.utils.escapeHtml(node.anchor)}" tabindex="-1"></a>` : ''
      return anchor + (node.href ? `<a href="${md.utils.escapeHtml(node.href)}">${children}</a>` : children)
    }
    return `<${node.tag}${node.attributes}>${children}</${node.tag}>`
  }
  return tree.nodes.map(render).join('')
}

// Tokenize only this small HTML vocabulary; quoted attributes cannot terminate a tag early.
function htmlTagAt(source, start) {
  const match = source.slice(start).match(/^<(\/?)\s*(img|br|sup|sub|a)(?=[\s/>])/i)
  if (!match) return null
  let quote = ''
  for (let index = start + match[0].length; index < Math.min(source.length, start + 8192); index++) {
    const char = source[index]
    if (quote) { if (char === quote) quote = '' }
    else if (char === '"' || char === "'") quote = char
    else if (char === '>') return { tag: match[2].toLowerCase(), closing: !!match[1], end: index + 1 }
  }
  return null
}

md.inline.ruler.before('html_inline', 'structured_inline_html', (state, silent) => {
  if (state.env.disableStructuredHtml || state.src[state.pos] !== '<') return false
  const opening = htmlTagAt(state.src, state.pos)
  if (!opening || opening.closing) return false
  let end = opening.end
  if (!['img', 'br'].includes(opening.tag)) {
    let depth = 1, position = end
    while (position < state.posMax && position - state.pos < 50000) {
      const next = state.src.indexOf('<', position)
      if (next < 0) return false
      const tag = htmlTagAt(state.src, next)
      if (!tag) { position = next + 1; continue }
      if (tag.tag === opening.tag) depth += tag.closing ? -1 : 1
      position = tag.end
      if (!depth) { end = tag.end; break }
    }
    if (depth) return false
  }
  if (end > state.posMax) return false
  if (!silent) {
    const token = state.push('structured_inline_html', '', 0)
    token.content = state.src.slice(state.pos, end)
    token.meta = prepareHtml(token.content, state.env)
  }
  state.pos = end
  return true
})
md.renderer.rules.structured_inline_html = (tokens, index, options, env) => tokens[index].meta
  ? renderHtml(tokens[index].meta, env) : md.utils.escapeHtml(tokens[index].content)

md.block.ruler.before('html_block', 'structured_table', (state, startLine, endLine, silent) => {
  if (state.sCount[startLine] - state.blkIndent >= 4) return false
  const start = state.bMarks[startLine] + state.tShift[startLine]
  if (!/^<table(?:\s|>)/i.test(state.src.slice(start, state.eMarks[startLine]))) return false
  const source = state.src.slice(start, Math.min(state.bMarks[endLine] ?? state.src.length, start + 500001))
  let depth = 0
  for (const match of source.matchAll(/<!--[\s\S]*?-->|<(\/?)table\b(?:[^"'<>]|"[^"]*"|'[^']*')*>/gi)) {
    if (match[0].startsWith('<!--')) continue
    depth += match[1] ? -1 : 1
    if (depth < 0 || depth > 20) return false
    if (depth !== 0) continue
    const close = start + match.index + match[0].length
    let line = startLine
    while (line < endLine && state.eMarks[line] < close) line++
    if (line >= endLine || state.src.slice(close, state.eMarks[line]).trim()) return false
    if (silent) return true
    const token = state.push('structured_table', '', 0)
    token.block = true
    token.content = state.src.slice(start, close)
    token.map = [startLine, line + 1]
    state.line = line + 1
    return true
  }
  return false
}, { alt: ['paragraph'] })
// Preserve normal inline ordering so the mature footnote plugin sees table references too.
md.core.ruler.at('inline', state => {
  for (const token of state.tokens) {
    if (token.type === 'inline') {
      token.children = []
      state.md.inline.parse(token.content, state.md, state.env, token.children)
    }
    else if (token.type === 'structured_table') token.meta = prepareHtml(token.content, state.env, true)
  }
})
md.renderer.rules.table_open = (tokens, index, options, env, renderer) =>
  TABLE_SCROLL_OPEN + renderer.renderToken(tokens, index, options)
md.renderer.rules.table_close = (tokens, index, options, env, renderer) =>
  renderer.renderToken(tokens, index, options) + TABLE_SCROLL_CLOSE
md.renderer.rules.structured_table = (tokens, index, options, env) => tokens[index].meta
  ? TABLE_SCROLL_OPEN + renderHtml(tokens[index].meta, env) + TABLE_SCROLL_CLOSE
  : md.utils.escapeHtml(tokens[index].content)
md.renderer.rules.image = (tokens, index, options, env) => {
  const token = tokens[index]
  return renderImage(token.attrGet('src'), token.content, {}, env)
}
md.renderer.rules.link_open = (tokens, index, options, env) => {
  const href = safeLink(tokens[index].attrGet('href'))
  env.links.push(!!href)
  return href ? `<a href="${md.utils.escapeHtml(href)}"${href.startsWith('#') ? '' : ' target="_blank" rel="noopener noreferrer"'}>` : '<span class="structured-link-blocked">'
}
md.renderer.rules.link_close = (tokens, index, options, env) => env.links.pop() ? '</a>' : '</span>'

function footnoteKey(tokens, index, env, reference = false) {
  const meta = tokens[index].meta
  return `${env.anchorScope}-${Number(meta.id) + 1}${reference && meta.subId > 0 ? `-${meta.subId}` : ''}`
}
md.renderer.rules.footnote_ref = (tokens, index, options, env) => {
  const number = Number(tokens[index].meta.id) + 1
  return `<sup class="footnote-ref"><a href="#lh-fn-${footnoteKey(tokens, index, env)}" id="lh-fnref-${footnoteKey(tokens, index, env, true)}" aria-label="脚注 ${number}">[${number}]</a></sup>`
}
md.renderer.rules.footnote_open = (tokens, index, options, env) => `<li id="lh-fn-${footnoteKey(tokens, index, env)}" class="footnote-item" tabindex="-1">`
md.renderer.rules.footnote_anchor = (tokens, index, options, env) => ` <a href="#lh-fnref-${footnoteKey(tokens, index, env, true)}" class="footnote-backref" aria-label="返回脚注引用">↩</a>`

md.core.ruler.after('inline', 'structured_source_pages', state => {
  let sourcePages
  for (let index = 3; index < state.tokens.length - 1; index++) {
    const heading = state.tokens[index], inline = state.tokens[index + 1]
    if (heading.type !== 'heading_open' || heading.tag !== 'h6' || inline.type !== 'inline') continue
    const previous = state.tokens[index - 2]
    const anchor = previous?.type === 'inline' && previous.children?.flatMap(token => token.type === 'structured_inline_html' ? token.meta?.anchors || [] : []).find(id => PAGE_ANCHOR.test(id))
    const page = anchor ? anchor.slice('source-page-'.length) : ''
    if (!page) continue
    if (!sourcePages) {
      sourcePages = new Set()
      const artifact = state.env.artifact
      if (SHA.test(String(artifact.sourceSha256)) && Array.isArray(artifact.pages)) {
        const seen = new Set()
        for (const item of artifact.pages) {
          const n = Number(item.page)
          if (seen.has(n)) continue
          seen.add(n)
          if (Number.isSafeInteger(n) && n > 0 && ['pt', 'px', 'chapter'].includes(item.coordinateUnit)
              && (!artifact.report?.totalPages || n <= artifact.report.totalPages)) sourcePages.add(n)
        }
      }
    }
    if (!sourcePages.has(Number(page))) continue
    heading.attrJoin('class', 'structured-page-marker')
    const open = new state.Token('structured_page_button_open', '', 1)
    open.meta = { page, revision: state.env.artifact.sourceSha256 }
    inline.children.unshift(open)
    inline.children.push(new state.Token('structured_page_button_close', '', -1))
  }
})
md.renderer.rules.structured_page_button_open = (tokens, index) => `<button type="button" class="structured-page-button" data-source-page="${tokens[index].meta.page}" data-source-revision="${md.utils.escapeHtml(tokens[index].meta.revision)}">`
md.renderer.rules.structured_page_button_close = () => '</button>'

function reviewLabel(block) {
  if (['review_excluded', 'review_original', 'review_decorative', 'review_in_original_image', 'review_scan_artifact'].includes(block.quality)) return ''
  if (block.latexStatus === 'needs_review' || block.quality === 'uncertain_formula'
      || block.type === 'formula' && block.indexed !== true
      && !['empty', 'page_furniture', 'superseded_by_formula'].includes(block.quality)) return '公式转写'
  return ({ low_confidence: '识别置信度较低', garbled: '可能含乱码', rejected: '识别质量未通过',
    vision_uncertain: '图像识别结果', local_scan_review: '图片扫描结果', local_scan_failed: '图片扫描失败',
    vision_unavailable: '图片尚未识别', pending: '尚未处理', ocr_required: '尚未扫描',
    character_limit: '正文未完整处理', failed: '识别失败' })[block.quality]
    || (['partial', 'failed', 'error'].includes(block.latexStatus) ? '识别结果' : '')
    || (block.indexed === false && block.type !== 'page_break'
      && !['accepted', 'legacy', 'recognized', 'empty', 'non_text', 'page_furniture', 'superseded_by_formula'].includes(block.quality) ? '识别结果' : '')
}

function currentMarkdownRange(source, block) {
  return Number.isInteger(block.markdownStart) && Number.isInteger(block.markdownEnd)
    && block.markdownStart >= 0 && block.markdownEnd > block.markdownStart && block.markdownEnd <= source.length
    && typeof block.markdown === 'string' && source.slice(block.markdownStart, block.markdownEnd) === block.markdown
}

// Bind annotations to exact saved UTF-16 ranges, never guessed text matches. Hidden
// Office image annotations can point to the visible image in the same artifact.
function reviewRanges(source, env) {
  const { artifact } = env
  if (!SHA.test(String(artifact.sourceSha256))) return []
  const imageRanges = new Map()
  const ranges = []
  const manifest = renderAssetManifest(env)
  for (const page of Array.isArray(artifact.pages) ? artifact.pages : []) {
    const localScanParents = localImageScanReviewParents(page, manifest)
    for (const block of Array.isArray(page.blocks) ? page.blocks : []) {
      const number = block.page || page.page
      if (isLocalImageScanReviewEntry(block)) {
        const parent = localScanParents.get(block)
        if (parent && block.id.length <= 250 && renderAssetUrl(parent.src, env) && currentMarkdownRange(source, parent)
            && parent.markdown.includes(parent.src)) {
          const target = block.type === 'code' && currentMarkdownRange(source, block) ? block : parent
          ranges.push({ start: target.markdownStart, end: target.markdownEnd, blockId: block.id, page: number, label: block.type === 'code' ? '图片代码' : '图片文字' })
        }
        continue
      }
      const imageOnly = isImageWithoutRecognizedContent(block)
      const retained = imageOnly && renderAssetUrl(block.src, env)
      const label = retained ? '' : reviewLabel(block) || (imageOnly && ASSET.test(block.src || '') ? '原图不可用' : '')
      const marksReview = label && typeof block.id === 'string' && block.id && block.id.length <= 250
      const hasImage = typeof block.markdown === 'string' && /assets\//i.test(block.markdown)
      if (!marksReview && !hasImage) continue
      if (currentMarkdownRange(source, block)) {
        if (hasImage) for (const match of block.markdown.matchAll(/assets\/[a-f\d]{64}\.png/gi)) {
          const key = `${number}:${match[0].toLowerCase()}`
          // A legacy annotation with just a PNG name cannot distinguish two occurrences on one page.
          imageRanges.set(key, imageRanges.has(key) ? null : block)
        }
        if (marksReview) ranges.push({ start: block.markdownStart, end: block.markdownEnd, blockId: block.id, page: number, label })
      } else if (marksReview && ASSET.test(block.src || '')) {
        ranges.push({ key: `${number}:${block.src.toLowerCase()}`, blockId: block.id, page: number, label })
      }
    }
  }
  return ranges.flatMap(range => {
    if (!range.key) return [range]
    const target = imageRanges.get(range.key)
    if (!target) return []
    const { key, ...item } = range
    return [{ ...item, start: target.markdownStart, end: target.markdownEnd }]
  }).sort((a, b) => a.start - b.start)
}

function sourceLineOffsets(state) {
  if (state.env.lineOffsets) return state.env.lineOffsets
  const lines = [0]
  for (let index = 0; index < state.src.length; index++) if (state.src[index] === '\n') lines.push(index + 1)
  return state.env.lineOffsets = lines
}

md.core.ruler.after('structured_source_pages', 'structured_review_marks', state => {
  if (state.inlineMode) return
  const ranges = reviewRanges(state.src, state.env)
  if (!ranges.length) return
  const lines = sourceLineOffsets(state)
  const roots = state.tokens.map((token, index) => ({ token, index }))
    .filter(({ token }) => token.level === 0 && token.map && token.nesting !== -1)
  const insertions = new Map()
  let cursor = 0
  for (const range of ranges) {
    while (cursor < roots.length && (lines[roots[cursor].token.map[1]] ?? state.src.length) <= range.start) cursor++
    const root = roots[cursor]
    if (!root || lines[root.token.map[0]] >= range.end) continue
    if (!insertions.has(root.index)) insertions.set(root.index, [])
    insertions.get(root.index).push(range)
    if (root.token.nesting === 1) root.token.attrJoin('class', 'structured-needs-review')
    state.env.reviewItems.push({ blockId: range.blockId, page: range.page, label: range.label })
  }
  state.tokens = state.tokens.flatMap((token, index) => {
    const reviews = insertions.get(index)
    if (!reviews) return [token]
    const marker = new state.Token('structured_review_notice', '', 0)
    marker.meta = reviews
    return [marker, token]
  })
})
md.renderer.rules.structured_review_notice = (tokens, index, options, env) => {
  const escape = md.utils.escapeHtml
  return `<div class="structured-review-notice" data-translation-ignore>${tokens[index].meta.map(item =>
    `<button type="button" class="structured-review-button" data-review-block="${escape(item.blockId)}" data-review-page="${escape(String(item.page))}" data-source-revision="${escape(env.artifact.sourceSha256)}">待核对：${escape(item.label)}</button>`).join('')}</div>\n`
}

// At a bounded virtual-section break, parse just the saved fence across the break.
// Its UTF-16 range is still checked against the original, unsliced Markdown.
function remoteCodeFence(part, source) {
  const { block } = part
  if (block.markdownStart && source[block.markdownStart - 1] !== '\n') return null
  const nextLine = source.indexOf('\n', block.markdownEnd)
  if (source.slice(block.markdownEnd, nextLine < 0 ? source.length : nextLine).trim()) return null
  const tokens = []
  md.block.parse(block.markdown, md, {}, tokens)
  return tokens.length === 1 && tokens[0].type === 'fence' && tokens[0].map[0] === 0 ? tokens[0] : null
}

md.core.ruler.after('structured_review_marks', 'structured_code_continuations', state => {
  if (state.inlineMode || !state.env.codeContinuations) return
  const { artifact } = state.env
  const crossing = artifact.crossingCode
  const crossingIds = new Set(crossing?.groups.map(parts => parts[0].block.presentation.groupId))
  const groups = readerCodeContinuations(artifact.pages).filter(parts => !crossingIds.has(parts[0].block.presentation.groupId))
  if (crossing) groups.push(...crossing.groups)
  if (!groups.length) return
  const lines = sourceLineOffsets(state)
  const fences = new Map()
  for (const token of state.tokens) {
    if (token.type === 'fence' && token.level === 0 && token.map) fences.set(lines[token.map[0]], token)
  }
  const replacements = new Map()
  const groupedReviewKeys = new Set()
  const parentReviews = new Map()
  for (const parts of groups) {
    const groupId = parts[0].block.presentation.groupId
    if (artifact.codeContinuationIds instanceof Set && !artifact.codeContinuationIds.has(groupId)) continue
    const across = crossingIds.has(groupId)
    const original = across ? crossing.artifact : artifact
    const source = across ? original.markdown : state.src
    const offset = across ? crossing.offset : 0
    if (!parts.every(({ page, block }, index) => verifiedSourcePage(page, original) && currentMarkdownRange(source, block)
      && (!index || block.markdownStart > parts[index - 1].block.markdownEnd))) continue
    const local = parts.map(({ block }) => block.markdownStart >= offset && block.markdownStart < offset + state.src.length)
    const tokens = parts.map((part, index) => local[index] ? fences.get(part.block.markdownStart - offset) : remoteCodeFence(part, source))
    if (!tokens.every((token, index) => {
      if (!token || !local[index]) return !!token
      const end = parts[index].block.markdownEnd - offset
      const fenceEnd = lines[token.map[1]] ?? state.src.length
      return end <= fenceEnd && !state.src.slice(end, fenceEnd).trim()
    })) continue
    const languages = new Set(tokens.map(token => token.info.trim()).filter(Boolean))
    if (languages.size > 1) continue
    const merged = new state.Token('fence', tokens[0].tag, 0)
    merged.content = tokens.map(token => token.content).join('')
    merged.info = languages.values().next().value || ''
    const firstLocal = local.indexOf(true)
    const wrapper = new state.Token(firstLocal === 0 ? 'structured_continued_code' : 'structured_continued_reference', '', 0)
    const sources = parts.map(({ page, unit, block }) => {
      const image = unit === 'chapter' && renderAssetUrl(block.src, state.env)
      let review = false
      if (image && isLocalImageScanReviewEntry(block)) {
        const originalPage = original.pages.find(item => Number(item.page) === page)
        if (!parentReviews.has(originalPage)) parentReviews.set(originalPage, localImageScanReviewParents(originalPage, renderAssetManifest(state.env)))
        review = parentReviews.get(originalPage).has(block)
      }
      if (review && firstLocal === 0) groupedReviewKeys.add(`${page}:${block.id}`)
      return { page, unit, blockId: block.id, image, review }
    })
    wrapper.meta = { fence: merged, sources, groupId }
    tokens.forEach((token, index) => { if (local[index]) replacements.set(token, index === firstLocal ? wrapper : null) })
  }
  if (replacements.size) state.tokens = state.tokens.flatMap(token => {
    if (replacements.has(token)) return replacements.get(token) || []
    if (token.type === 'structured_review_notice') {
      token.meta = token.meta.filter(item => !groupedReviewKeys.has(`${item.page}:${item.blockId}`))
      if (!token.meta.length) return []
    }
    return token
  })
})
md.renderer.rules.structured_continued_reference = (tokens, index) => {
  const { groupId, sources } = tokens[index].meta
  return `<button type="button" class="structured-page-button" data-continued-group="${groupId}" data-continued-start="${sources[0].page}">查看完整代码</button>\n`
}
md.renderer.rules.structured_continued_code = (tokens, index, options, env, renderer) => {
  const { fence, sources, groupId } = tokens[index].meta
  const escape = md.utils.escapeHtml
  const revision = escape(env.artifact.sourceSha256)
  const links = sources.map(({ page, unit, blockId, image, review }, i) => {
    const block = escape(blockId)
    const original = sources[i - 1]?.page === page ? '' : `<button type="button" class="structured-page-button" data-code-source-page="${page}" data-code-source-block="${block}" data-source-revision="${revision}">原文第 ${page} ${unit === 'chapter' ? '节' : '页'}</button>`
    const picture = image ? `<a href="${escape(image)}" target="_blank" rel="noopener noreferrer">第 ${i + 1} 片原图</a>` : ''
    const check = review ? `<button type="button" class="structured-review-button" data-review-block="${block}" data-review-page="${page}" data-source-revision="${revision}">核对第 ${i + 1} 片代码</button>` : ''
    return original + picture + check
  }).join('')
  return `<div id="${groupId}" tabindex="-1" class="structured-continued-code"><div class="structured-code-actions" data-translation-ignore>${links}<button type="button" class="structured-page-button" data-copy-continued-code>复制代码</button></div>${renderer.rules.fence([fence], 0, options, env, renderer)}</div>\n`
}

function standaloneImageSource(token) {
  const [child] = token?.children || []
  if (token?.children?.length !== 1) return ''
  if (child.type === 'image') return child.attrGet('src')
  if (child.type === 'structured_inline_html' && child.meta?.nodes?.length === 1)
    return child.meta.nodes[0].image?.src || ''
  return ''
}

// Use the stored block range for the pairing when the image has a question.
md.core.ruler.after('structured_review_marks', 'structured_figure_questions', state => {
  if (state.inlineMode || !state.env.figureQuestions) return
  const { artifact } = state.env
  if (!SHA.test(String(artifact.sourceSha256)) || !Array.isArray(artifact.pages)) return

  const figures = new Map()
  for (const page of artifact.pages) for (const block of Array.isArray(page?.blocks) ? page.blocks : []) {
    if (!['figure', 'image'].includes(block.type)
      || ['inline', 'annotation', 'resolver_only'].includes(block.presentation?.placement)
      || typeof block.presentation?.questionText !== 'string' || !block.presentation.questionText.trim()
      || !currentMarkdownRange(state.src, block)) continue
    const url = renderAssetUrl(block.src, state.env)
    if (url) figures.set(block.markdownStart, { end: block.markdownEnd, url })
  }
  if (!figures.size) return

  const lines = sourceLineOffsets(state)
  const roots = state.tokens.map((token, index) => ({ token, index }))
    .filter(({ token }) => token.level === 0 && token.map && token.nesting !== -1)
  const before = new Map(), after = new Map()
  const marker = type => new state.Token(type, '', 0)
  for (let current = 0; current < roots.length; current++) {
    const { token, index } = roots[current]
    if (token.type !== 'paragraph_open') continue
    const figure = figures.get(lines[token.map[0]])
    if (!figure || renderAssetUrl(standaloneImageSource(state.tokens[index + 1]), state.env) !== figure.url
      || state.tokens[index + 2]?.type !== 'paragraph_close') continue

    let last = current
    while (last + 1 < roots.length && lines[roots[last + 1].token.map[0]] < figure.end) last++
    const finalRoot = roots[last]
    const finalLineEnd = lines[finalRoot.token.map[1]] ?? state.src.length
    if (last === current || figure.end > finalLineEnd
      || state.src.slice(figure.end, finalLineEnd).trim()) continue
    let finalIndex = finalRoot.index
    if (finalRoot.token.nesting === 1) {
      do { finalIndex++ } while (finalIndex < state.tokens.length
        && !(state.tokens[finalIndex].level === 0 && state.tokens[finalIndex].nesting === -1))
      if (finalIndex === state.tokens.length) continue
    }

    token.attrJoin('class', 'structured-figure-image')
    before.set(index, marker('structured_figure_open'))
    after.set(index + 2, [marker('structured_figure_question_open')])
    after.set(finalIndex, [marker('structured_figure_close')])
    current = last
  }
  if (before.size) state.tokens = state.tokens.flatMap((token, index) =>
    [before.get(index), token, ...(after.get(index) || [])].filter(Boolean))
})
md.renderer.rules.structured_figure_open = () => '<figure class="structured-figure">\n'
md.renderer.rules.structured_figure_question_open = () => '<figcaption class="structured-figure-question">\n'
md.renderer.rules.structured_figure_close = () => '</figcaption>\n</figure>\n'

md.core.ruler.after('structured_code_continuations', 'structured_requested_location', state => {
  const { reviewLocation: location, artifact } = state.env
  if (!location || state.inlineMode || !SHA.test(String(location.sourceRevision)) || !SHA.test(String(location.artifactRevision))
    || location.sourceRevision !== artifact.sourceSha256 || location.artifactRevision !== artifact.artifactRevision
    || !Number.isSafeInteger(location.page) || location.page < 1 || typeof location.blockId !== 'string' || !location.blockId) return

  // Merged fences carry the verified identities of remote parts even at a virtual section boundary.
  let index = state.tokens.findIndex(token => token.type === 'structured_continued_code'
    && token.meta.sources.some(part => part.blockId === location.blockId && part.page === location.page))
  if (index < 0) {
    const pages = artifact.pages?.filter(page => Number(page.page) === location.page) || []
    if (pages.length !== 1) return
    const blocks = pages[0].blocks?.filter(block => block.id === location.blockId && Number(block.page ?? location.page) === location.page) || []
    if (blocks.length !== 1) return
    let block = blocks[0]
    if (!currentMarkdownRange(state.src, block)) {
      const parent = localImageScanSourceParent(pages[0], block, renderAssetManifest(state.env))
      if (!parent || !currentMarkdownRange(state.src, parent) || !parent.markdown.includes(parent.src)) return
      block = parent
    }
    const lines = sourceLineOffsets(state)
    index = state.tokens.findIndex(token => {
      if (token.level !== 0 || !token.map || token.nesting === -1 || token.hidden) return false
      const start = lines[token.map[0]], end = lines[token.map[1]] ?? state.src.length
      return start < block.markdownEnd && end > block.markdownStart
        && !state.src.slice(Math.min(start, block.markdownStart), Math.max(start, block.markdownStart)).trim()
    })
  }
  if (index >= 0) state.tokens.splice(index, 0, new state.Token('structured_range_marker', '', 0))
})
md.renderer.rules.structured_range_marker = (tokens, index, options, env) => {
  const { sourceRevision, page, blockId } = env.reviewLocation
  return `<span hidden data-md-range-block="${md.utils.escapeHtml(blockId)}" data-md-range-page="${page}" data-source-revision="${md.utils.escapeHtml(sourceRevision)}"></span>`
}

export function renderExtractedMarkdown(markdown, artifact = {}, document = globalThis.document, { inline = false, figureQuestions = false, codeContinuations = false, reviewLocation = null } = {}) {
  const scope = /^[A-Za-z0-9_-]{1,100}$/.test(String(artifact.renderScope || '')) ? artifact.renderScope : String(artifact.fileId || 'document').replace(/[^\w-]/g, '') || 'document'
  const env = { artifact, document, figureQuestions, codeContinuations, reviewLocation, errors: new Set(), blockedImages: 0, links: [], anchorScope: scope, reviewItems: [] }
  const html = inline ? md.renderInline(String(markdown ?? ''), env) : md.render(String(markdown ?? ''), env)
  return { html, errors: [...env.errors], blockedImages: env.blockedImages, reviewCount: env.reviewItems.length, reviewItems: env.reviewItems }
}
