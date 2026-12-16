import { MAX_CODE_PARTS, readerCodeContinuations } from '../utils/readerCodeContinuations.js'

const PAGE_MARKER = /^<a id="source-page-([1-9]\d*)"><\/a>\r?\n\r?\n###### (?:(?:印刷页码 [^\r\n]+ · )?原件第 \1 页|(原文第 \1 节))(?=\r?$)/gm
const REFERENCE_DEFINITION = /^(?:[ \t>]|[-+*](?=[ \t])|\d{1,9}[.)](?=[ \t]))*\[(?:\\[^\r\n]|[^[\]\\])+]:/m
const MAX_SECTION_PAGES = 8
const MAX_SECTION_CHARS = 30000

export function readerPageMarkers(source) {
  return Array.from(source.matchAll(PAGE_MARKER))
}

// Only split writer-generated page or chapter boundaries. Reference definitions
// may resolve across pages, so those documents still use the full renderer.
export function readerMarkdownSections(artifact, useSourceMarkers) {
  const source = artifact?.markdown
  const pages = artifact?.pages
  if (!useSourceMarkers || typeof source !== 'string' || !Array.isArray(pages) || pages.length < 2
      || pages.length <= MAX_SECTION_PAGES && source.length <= MAX_SECTION_CHARS
      || REFERENCE_DEFINITION.test(source)) return []
  const markers = readerPageMarkers(source)
  if (markers.length !== pages.length || markers[0].index !== 0) return []

  const continuations = readerCodeContinuations(pages)
  const continuationPages = new Set(continuations.flatMap(parts => parts.filter((part, i) => i && part.page !== parts[i - 1].page).map(part => part.page)))
  // Keep invalid groups from becoming valid if only a subset appears in a section.
  const codeContinuationIds = new Set(continuations.map(([firstPart]) => firstPart.block.presentation.groupId))
  const sections = []
  let first = 0
  let latestBreak = null
  for (let index = 0; index < pages.length; index++) {
    const page = pages[index]
    const marker = markers[index]
    const end = markers[index + 1]?.index ?? source.length
    const matchingUnit = marker[2] ? page?.coordinateUnit === 'chapter' : ['pt', 'px'].includes(page?.coordinateUnit)
    if (String(page?.page) !== marker[1] || !matchingUnit
        || index > 0 && Number(page.page) <= Number(pages[index - 1].page)) return []
    const contentBegin = marker.index + marker[0].length
    if (page.blocks?.some(block => block.markdownStart >= 0
        && (block.markdownStart < contentBegin || block.markdownEnd > end))) return []

    // Keep every part available to the section renderer at the split boundary.
    // A series of independent examples can straddle every page break. Keep at most
    // one group's worth of extra pages in the viewport and link any crossing group.
    if (index > first && latestBreak == null && (index - first >= MAX_SECTION_PAGES || end - markers[first].index > MAX_SECTION_CHARS))
      latestBreak = index + MAX_CODE_PARTS - 1
    if (latestBreak != null && (!continuationPages.has(Number(page.page)) || index >= latestBreak)) {
      sections.push({ offset: markers[first].index, end: marker.index, pages: pages.slice(first, index), codeContinuationIds })
      first = index
      latestBreak = null
    }
  }
  sections.push({ offset: markers[first].index, end: source.length, pages: pages.slice(first), codeContinuationIds })
  if (sections.length > 1) {
    const sectionByPage = new Map(sections.flatMap(section => section.pages.map(page => [Number(page.page), section])))
    for (const group of continuations) {
      const involved = new Set(group.map(part => sectionByPage.get(part.page)))
      if (involved.size > 1) for (const section of involved) (section.crossingGroups ??= []).push(group)
    }
  }
  return sections.length > 1 ? sections : []
}

export function readerMarkdownSectionForBlock(sections, pages, page, block) {
  if (!sections.length) return 0
  const group = block.presentation?.groupId && readerCodeContinuations(pages)
    .find(parts => parts.some(part => part.page === page && part.block.id === block.id))
  const firstPage = group ? group[0].page : page
  return sections.findIndex(section => section.pages.some(item => Number(item.page) === firstPage))
}

export function readerMarkdownSlice(artifact, section) {
  if (!section) return artifact
  const { offset, end, pages, codeContinuationIds } = section
  return {
    ...artifact,
    codeContinuationIds,
    ...(section.crossingGroups && { crossingCode: { groups: section.crossingGroups, artifact, offset } }),
    markdown: artifact.markdown.slice(offset, end),
    pages: pages.map(page => ({
      ...page,
      blocks: (page.blocks || []).map(block => block.markdownStart >= offset ? {
        ...block, markdownStart: block.markdownStart - offset, markdownEnd: block.markdownEnd - offset,
      } : block),
    })),
  }
}
