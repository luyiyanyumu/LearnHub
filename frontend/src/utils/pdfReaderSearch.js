// PDF.js renders each text item as a span and each hasEOL as a separate <br>.
// Keep the synthetic spaces used when searching wrapped Latin words out of DOM offsets.
const eastAsian = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u

export function pdfPageSearchText(items) {
  const parts = [], spaces = []
  let length = 0
  let previous = '', newLine = false
  for (const item of items) {
    if (typeof item.str !== 'string') continue
    if (item.str) {
      const first = item.str[0]
      if (newLine && previous && !/\s/u.test(previous) && !/\s/u.test(first)
          && !eastAsian.test(previous) && !eastAsian.test(first)) {
        spaces.push(length++)
        parts.push(' ')
      }
      parts.push(item.str)
      length += item.str.length
      previous = item.str.at(-1)
      newLine = false
    }
    newLine ||= item.hasEOL
  }
  return { text: parts.join(''), spaces }
}

export function pdfTextLayerOffset(spaces, offset) {
  let low = 0, high = spaces.length
  while (low < high) {
    const mid = (low + high) >>> 1
    if (spaces[mid] < offset) low = mid + 1
    else high = mid
  }
  return offset - low
}
