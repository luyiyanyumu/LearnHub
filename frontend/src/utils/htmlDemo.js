// Only the sandboxed HTML preview uses this document. Stored notes keep the original code.
const policy = [
  "default-src 'none'", "base-uri 'none'", "form-action 'none'",
  "script-src 'unsafe-inline'", "style-src 'unsafe-inline'",
  'img-src data: blob:', 'media-src data: blob:', 'font-src data:',
  "connect-src 'none'", "frame-src 'none'", "worker-src 'none'", "object-src 'none'",
].join('; ')

export function unwrapHtmlDemo(text = '') {
  const source = text.replace(/\r\n?/g, '\n')
  const lines = source.trim().split('\n')
  const fence = lines[0].match(/^([\x60]{3,}|~{3,})[ \t]*html?$/i)?.[1]
  if (!fence) return source
  const closing = new RegExp('^ {0,3}' + fence[0] + '{' + fence.length + ',}[ \\t]*$')
  const end = lines.findIndex((line, i) => i > 0 && closing.test(line))
  return end === lines.length - 1 ? lines.slice(1, end).join('\n') : source
}

// This script runs only inside an opaque-origin sandbox. No editor operations or note data
// are exposed to a demo. The only messages accepted in the host are size and status hints.
const monitor = `<script>
(() => {
  const send = data => parent.postMessage({type: 'learnhub:html-preview', ...data}, '*')
  addEventListener('error', e => send({error: String(e.message || '脚本运行出错').slice(0,180)}))
  addEventListener('unhandledrejection', e => send({error: String(e.reason).slice(0,180)}))
  addEventListener('securitypolicyviolation', () => send({blocked: true}))
  document.addEventListener('click', e => {
    const href = e.target.closest?.('a')?.getAttribute('href')
    if (href && !href.startsWith('#')) { e.preventDefault(); send({blocked: true}) }
  }, true)
  addEventListener('DOMContentLoaded', () => {
    const measure = () => send({height: Math.ceil(document.body.getBoundingClientRect().height)})
    new ResizeObserver(measure).observe(document.body)
    measure()
  }, {once: true})
})()
</script>`

export function htmlDemoDocument(source, dark = false) {
  const prefix = `<!doctype html><html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="${policy}">
<meta name="referrer" content="no-referrer">
<meta http-equiv="x-dns-prefetch-control" content="off">
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>
:where(:root) {
  color-scheme: ${dark ? 'dark' : 'light'};
  --background: ${dark ? '#192224' : '#ffffff'};
  --foreground: ${dark ? '#eef4f2' : '#192c2a'};
  --viz-series-1: ${dark ? '#53d9ba' : '#008571'};
  --viz-series-2: ${dark ? '#97b9ff' : '#436fca'};
  --font-mono: ui-monospace, 'Cascadia Code', Consolas, monospace;
}
:where(body) { margin:0; padding:16px; display:flow-root; box-sizing:border-box; background:var(--background); color:var(--foreground); font:15px/1.6 system-ui,sans-serif; overflow-wrap:anywhere; }
:where(.text-small) { font-size:.875em; }
:where(.tabular-nums) { font-variant-numeric:tabular-nums; }
:where(.viz-controls) { display:flex; flex-wrap:wrap; align-items:center; gap:8px; }
:where(.btn) { border:1px solid color-mix(in srgb,var(--foreground) 24%,transparent); border-radius:8px; background:transparent; color:inherit; padding:6px 12px; font:inherit; cursor:pointer; }
:where(.btn-primary) { background:var(--viz-series-1); color:var(--background); border-color:transparent; }
:where(.btn:disabled) { cursor:default; opacity:.45; }
:where(.btn:focus-visible) { outline:2px solid var(--viz-series-2); outline-offset:2px; }
@media (max-width:480px) { :where(body) { padding:10px; font-size:14px; } }
</style>${monitor}`
  // Keep the parser in the head for full documents. Fragments can use document.body immediately.
  return prefix + (/^\s*<(?:!doctype\s+html|html|head)\b/i.test(source) ? '' : '</head><body>') + source
}

export function previewReport(event, frame) {
  if (!frame || event.source !== frame || event.origin !== 'null' || event.data?.type !== 'learnhub:html-preview') return null
  const { height, error, blocked } = event.data
  if (blocked === true) return { error: '已拦截外部资源或受限操作。请使用内嵌样式、脚本和图片。' }
  if (typeof error === 'string' && error) return { error: error.slice(0, 180) }
  if (Number.isFinite(height)) return { height: Math.max(96, Math.min(860, Math.ceil(height))) }
  return null
}
