import MarkdownIt from 'markdown-it'
import footnote from 'markdown-it-footnote'
import mdAnchor from './mdAnchor.js'
import mdMath from './mdMath.js'
import { numberedHeadingLevel } from './outlineHeading.js'

// Match the reader's heading IDs, including collisions, without rendering HTML,
// typesetting math or requesting images for sections outside the viewport.
const parser = new MarkdownIt({ html: true }).use(mdMath).use(mdAnchor).use(footnote)
// Block parsing is sufficient for mdAnchor. Parse inline markup only in
// possible titles to keep generation fast for books with many links or formulas.
parser.core.ruler.disable('inline')

// Allow Markdown wrappers before the number. The shared heading rules check
// the resulting plain text for a valid chapter number and title.
const NUMBERED_START = /^(?:[第零〇一二三四五六七八九十百（(\p{N}*_~<\[\\]|chapter\b|part\b|section\b)/iu
const NON_PROSE = new Set(['code', 'codeblock', 'formula', 'table'])

function inlineText(token) {
  return token.children.map(child => {
    if (child.type === 'softbreak' || child.type === 'hardbreak') return '\n'
    if (child.type === 'html_inline') return /^<br\b/i.test(child.content) ? ' ' : ''
    if (child.type === 'image') return inlineText(child)
    return child.content
  }).join('')
}

function titleText(inline, env) {
  parser.inline.parse(inline.content, parser, env, inline.children)
  return inlineText(inline).trim()
}

function blockLocations(artifact, pages) {
  const locations = new Map()
  for (const [page, item] of pages) {
    for (const block of Array.isArray(item.blocks) ? item.blocks : []) {
      const start = block?.markdownStart
      if (!Number.isInteger(start) || start < 0 || start >= artifact.markdown.length
        || block.page != null && Number(block.page) !== page
        || block.markdown != null && (!block.markdown || !artifact.markdown.startsWith(block.markdown, start)
          || block.markdownEnd != null && start + block.markdown.length !== block.markdownEnd)) continue
      const type = String(block.type || '')
      const heading = /^(?:title|heading[1-6]?|h[1-6])$/.test(type)
      const level = /^[1-6]$/.test(block.level) ? Number(block.level) : Number(type.at(-1)) || 1
      locations.set(start, { page: sourcePage(item), level: heading ? level : 0, type })
    }
  }
  return locations
}

function sourcePage(item) {
  return item && !['none', 'normalized'].includes(item.coordinateUnit) ? Number(item.page) : null
}

function pageMarker(tokens, i) {
  if (tokens[i].tag !== 'h6') return null
  const label = tokens[i + 1].content
  const anchor = /^<a id="source-page-([1-9]\d*)"><\/a>$/.exec(tokens[i - 2]?.content)
  if (!anchor) return null
  const number = /^(?:印刷页码 .+ · )?原件第\s*(\d+)\s*页$/.exec(label) || /^原文第\s*(\d+)\s*节$/.exec(label)
  const page = Number(anchor[1])
  return number?.[1] === anchor[1] && Number.isSafeInteger(page) ? page : null
}

export function buildMarkdownOutline(artifact, sections = []) {
  const source = artifact?.markdown
  if (typeof source !== 'string' || !source) return []
  const pages = new Map()
  for (const item of Array.isArray(artifact.pages) ? artifact.pages : []) {
    const page = Number(item?.page)
    if (Number.isSafeInteger(page) && page > 0 && (!artifact.report?.totalPages || page <= artifact.report.totalPages))
      pages.set(page, item)
  }
  const blocks = blockLocations(artifact, pages)
  const headings = [], numbered = []
  // The renderer creates a fresh slug namespace for each virtual section.
  const slices = sections.length ? sections : [{ offset: 0, end: source.length }]
  for (const [section, { offset, end }] of slices.entries()) {
    const text = source.slice(offset, end)
    const lines = [offset]
    for (const match of text.matchAll(/\r\n?|\n/g)) lines.push(offset + match.index + match[0].length)
    const env = {}
    const tokens = parser.parse(text, env)
    let page = null, paragraph = -1
    for (let i = 0; i < tokens.length; i++) {
      const token = tokens[i]
      if (token.type === 'paragraph_open' && !token.hidden) paragraph++
      if (token.level !== 0 || !token.map || !['heading_open', 'paragraph_open'].includes(token.type)) continue
      const inline = tokens[i + 1]
      const marker = pageMarker(tokens, i)
      if (marker) {
        page = artifact.pages?.length ? sourcePage(pages.get(marker)) : marker
        continue
      }
      if (token.tag === 'h6' && /^DeepSeek 识别第 \d+ 页$/.test(inline.content)) continue
      const start = lines[token.map[0]]
      const block = blocks.get(start)
      if (NON_PROSE.has(block?.type)) continue
      const location = { page: block?.page ?? page, section, offset: start }
      if (token.type === 'heading_open' || block?.level) {
        const title = titleText(inline, env).replace(/\s+/g, ' ')
        if (!title) continue
        if (token.type === 'heading_open') {
          headings.push({ title, level: Number(token.tag.slice(1)), ...location, anchorId: token.attrGet('id') })
        } else headings.push({ title, level: block.level, ...location, paragraph })
      } else if (!headings.length && NUMBERED_START.test(inline.content) && !inline.content.includes('\n')) {
        const title = titleText(inline, env)
        const level = numberedHeadingLevel(title)
        if (level && inline.children.some(child => child.type === 'text' && child.content.trim()))
          numbered.push({ title, level, ...location, paragraph })
      }
    }
  }
  return headings.length ? headings : numbered
}
