const PAGE_MARKER = /^<a id="source-page-([1-9]\d*)"><\/a>\r?\n\r?\n###### (?:印刷页码 [^\r\n]+ · )?原件第 \1 页(?=\r?$)/gm
const REFERENCE_DEFINITION = /^(?:[ \t>]|[-+*](?=[ \t])|\d{1,9}[.)](?=[ \t]))*\[(?:\\[^\r\n]|[^[\]\\])+]:/m
const MAX_SECTION_PAGES = 8
const MAX_SECTION_CHARS = 30000

// Only split writer-generated physical page boundaries. Reference definitions
// may resolve across pages, so those documents still use the full renderer.
export function readerMarkdownSections(artifact, physicalPdf) {
  const source = artifact?.markdown
  const pages = artifact?.pages
  if (!physicalPdf || typeof source !== 'string' || !Array.isArray(pages) || pages.length < 2
      || pages.length <= MAX_SECTION_PAGES && source.length <= MAX_SECTION_CHARS
      || REFERENCE_DEFINITION.test(source)) return []
  const markers = Array.from(source.matchAll(PAGE_MARKER))
  if (markers.length !== pages.length || markers[0].index !== 0) return []

  const sections = []
  let first = 0
  for (let index = 0; index < pages.length; index++) {
    const page = pages[index]
    const marker = markers[index]
    const end = markers[index + 1]?.index ?? source.length
    if (String(page?.page) !== marker[1] || !['pt', 'px'].includes(page.coordinateUnit)
        || index > 0 && Number(page.page) <= Number(pages[index - 1].page)) return []
    const contentBegin = marker.index + marker[0].length
    if (page.blocks?.some(block => block.markdownStart >= 0
        && (block.markdownStart < contentBegin || block.markdownEnd > end))) return []

    if (index > first && (index - first >= MAX_SECTION_PAGES || end - markers[first].index > MAX_SECTION_CHARS)) {
      sections.push({ offset: markers[first].index, end: marker.index, pages: pages.slice(first, index) })
      first = index
    }
  }
  sections.push({ offset: markers[first].index, end: source.length, pages: pages.slice(first) })
  return sections.length > 1 ? sections : []
}

export function readerMarkdownSlice(artifact, section) {
  if (!section) return artifact
  const { offset, end, pages } = section
  return {
    ...artifact,
    markdown: artifact.markdown.slice(offset, end),
    pages: pages.map(page => ({
      ...page,
      blocks: (page.blocks || []).map(block => block.markdownStart >= offset ? {
        ...block, markdownStart: block.markdownStart - offset, markdownEnd: block.markdownEnd - offset,
      } : block),
    })),
  }
}
