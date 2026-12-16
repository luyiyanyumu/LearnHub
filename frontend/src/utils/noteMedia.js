// Only formats served inline with an image MIME type by fileApi.rawUrl.
const extensions = {
  'image/png': 'png',
  'image/jpeg': 'jpg',
  'image/gif': 'gif',
  'image/webp': 'webp',
  'image/svg+xml': 'svg',
}

export const noteImageTypes = Object.keys(extensions)
export function imageFile(blob) {
  if (!blob?.size) throw new Error('图片为空，请重新选择图片。')
  const name = blob.name || ''
  const ext = name.split('.').pop().toLowerCase().replace(/^jpeg$/, 'jpg')
  const type = blob.type || noteImageTypes.find(mime => extensions[mime] === ext)
  if (!Object.hasOwn(extensions, type)) throw new Error('请选择 PNG、JPG、GIF、WebP 或 SVG 图片。')
  // Clipboard blobs may be unnamed, or carry a generic name unrelated to
  // their MIME type. A matching extension is needed for the persistent URL.
  if (name.includes('.') && extensions[type] === ext && blob.type) return blob
  const base = name.replace(/\.[^.]*$/, '') || '粘贴图片'
  return new File([blob], base + '.' + extensions[type], { type })
}

export function pastedImage(clipboard) {
  for (const file of Array.from(clipboard?.files || [])) {
    if (file.type.startsWith('image/')) return file
  }
  for (const item of Array.from(clipboard?.items || [])) {
    if (item.kind === 'file' && item.type.startsWith('image/')) return item.getAsFile()
  }
  return null
}

export function imageAddress(value) {
  const text = String(value || '').trim()
  if (!/^(?:https?:\/\/[^/]|\/(?!\/))/i.test(text) || /[\\<>"\x00-\x1f]/.test(text)) return ''
  try {
    const url = new URL(text, 'https://learnhub.invalid')
    if (!url.hostname || url.username || url.password) return ''
    if (!text.startsWith('/')) return url.href
    // URL normalisation can turn a site path into a protocol-relative URL.
    if (url.pathname.startsWith('//')) return ''
    return url.pathname + url.search + url.hash
  } catch { return '' }
}

export function diagramSelection(value) {
  const text = String(value || '').replace(/\r\n?/g, '\n')
  const lines = text.trim().split('\n')
  const start = /^(`{3,}|~{3,})\s*mermaid\s*$/i.exec(lines[0])
  if (!start) return text
  const end = /^ {0,3}(`{3,}|~{3,})\s*$/.exec(lines.at(-1))
  if (!end || !end[1].startsWith(start[1])) return text
  // Unwrap exactly one complete fence. Mixed prose or multiple blocks must
  // never silently disappear during a selection-to-diagram conversion.
  if (lines.slice(1, -1).some(line => line.trimStart().startsWith(start[1]))) return text
  return lines.slice(1, -1).join('\n')
}
