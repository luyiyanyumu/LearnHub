/** The toolbar offers five types. Legacy Markdown retains its original type. */
export const calloutLabels = Object.freeze({
  tip: '提示', info: '说明', success: '成功', warning: '注意', danger: '警告',
})

const labels = { ...calloutLabels, note: '说明', attention: '注意', error: '警告' }

export function calloutType(value) {
  const type = String(value ?? '').toLowerCase()
  return /^[a-z][\w-]*$/.test(type) ? type : 'tip'
}

export function normalizeCalloutTitle(value) {
  // Titles are plain text on the same line as the block opener. A pasted
  // newline must never be able to close the block or create new Markdown.
  return String(value ?? '').replace(/[\u0000-\u001f\u007f-\u009f\u2028\u2029]+/g, ' ').trim()
}

export function calloutAttrs(type, title) {
  const name = calloutType(type)
  const text = normalizeCalloutTitle(title)
  return {
    class: 'md-callout md-callout-' + name,
    role: 'note',
    'aria-label': text || (Object.hasOwn(labels, name) ? labels[name] : labels.tip),
    ...(text ? { 'data-callout-title': text } : {}),
  }
}

export function calloutOpener(type, title) {
  const name = calloutType(type)
  const text = normalizeCalloutTitle(title)
  return name === 'default' && !text ? ':::' : ':::' + name + (text ? ' ' + text : '')
}
