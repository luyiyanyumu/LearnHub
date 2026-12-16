// Only for unstyled, standalone text. An explicit heading already carries its level.
export function numberedHeadingLevel(title) {
  const raw = title?.trim()
  if (!raw || raw.length > 80 || /[\r\n]|\t\s*\d+$/.test(raw)) return 0
  const text = raw.normalize('NFKC')
  if (/[。.!?;,，、]["'’”)]?$|(?:\.{2,}|·{2,})\s*\d+$/.test(text) || text.split(/\s+/).length > 12) return 0

  const chapter = /^第\s*[零〇一二三四五六七八九十百千两\d]+\s*(部分|[章篇卷部节節])/.exec(text)
  if (chapter) return /[节節]/.test(chapter[1]) ? 2 : 1
  if (/^[一二三四五六七八九十百]+[、.]\s*\p{L}/u.test(text)) return 1
  if (/^\([一二三四五六七八九十百]+\)\s*\p{L}/u.test(text)) return 2
  const english = /^(chapter|part|section)\s+(?:\d{1,3}|[ivxlcdm]+)(?=$|[\s.:–—-])/i.exec(text)
  if (english) return /^section$/i.test(english[1]) ? 2 : 1

  // Bound the section number and require a title word to avoid dates, axis ticks and equations.
  const section = /^(\d{1,2}(?:\.\d{1,2}){0,5})(?:[.、]\s*|\s+)(?=[\p{Lu}\p{Script=Han}])/u.exec(text)
  if (!section) return 0
  const parts = section[1].split('.')
  return Number(parts[0]) <= 30 ? parts.length : 0
}
