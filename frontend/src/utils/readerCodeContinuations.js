const CONTINUATION_ID = /^code-continuation-[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}$/i
export const MAX_CODE_PARTS = 4

// A saved continuation joins code blocks while their source ranges stay on their original pages.
export function readerCodeContinuations(pages) {
  const groups = new Map()
  for (const page of Array.isArray(pages) ? pages : []) {
    const number = Number(page.page)
    for (const block of page.blocks || []) {
      const groupId = block.presentation?.groupId
      if (!CONTINUATION_ID.test(groupId)) continue
      if (!groups.has(groupId)) groups.set(groupId, [])
      groups.get(groupId).push({ page: number, unit: page.coordinateUnit, block })
    }
  }
  return [...groups.values()].filter(parts => parts.length >= 2 && parts.length <= MAX_CODE_PARTS
    && ['pt', 'px', 'chapter'].includes(parts[0].unit)
    && parts.every(({ page, unit, block }, index) =>
      Number.isSafeInteger(page) && page > 0 && unit === parts[0].unit && block.type === 'code'
      && block.presentation.placement === 'block' && typeof block.id === 'string' && block.id
      && (!index || page === parts[index - 1].page + 1 || unit === 'chapter' && page === parts[index - 1].page))
    && new Set(parts.map(part => `${part.page}:${part.block.id}`)).size === parts.length)
}
