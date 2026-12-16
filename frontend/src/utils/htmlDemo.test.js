import test from 'node:test'
import assert from 'node:assert/strict'
import { htmlDemoDocument, previewReport, unwrapHtmlDemo } from './htmlDemo.js'

test('keeps literal markup including whitespace and unwraps only a whole HTML fence', () => {
  const source = '  <script>const markdown = "```"</script>\n<svg />\n'
  assert.equal(unwrapHtmlDemo(source), source)
  assert.equal(unwrapHtmlDemo('````HTML\r\n' + source + '\n````'), source)
  assert.equal(unwrapHtmlDemo('~~~htm\n' + source + '\n~~~'), source)
  for (const raw of ['```html\nx', '```js\nx\n```', '```html\nx\n```\n\n```html\ny\n```']) {
    assert.equal(unwrapHtmlDemo(raw), raw)
  }
})

test('places restrictions before any demo code and supplies light and dark host styles', () => {
  for (const source of ['<script>document.body.append("示例")</script>', '<!doctype html><html><head><style>p{color:red}</style></head><body>文档</body></html>']) {
    const result = htmlDemoDocument(source)
    assert.ok(result.endsWith(source))
    const prefix = result.slice(0, -source.length)
    assert.match(prefix, /Content-Security-Policy.*default-src 'none'.*script-src 'unsafe-inline'.*connect-src 'none'/)
    assert.match(prefix, /color-scheme: light;/)
    assert.match(htmlDemoDocument(source, true), /color-scheme: dark;/)
    assert.match(prefix, /--viz-series-1:/)
  }
})

test('accepts only bounded height or text from this specific sandbox window', () => {
  const frame = {}
  const event = { origin: 'null', source: frame, data: { type: 'learnhub:html-preview', height: 200 } }
  const read = data => previewReport({ ...event, data: { ...event.data, ...data } }, frame)
  assert.equal(previewReport(event, null), null)
  assert.equal(previewReport(event, {}), null)
  assert.equal(previewReport({ ...event, origin: 'https://example.org' }, frame), null)
  assert.equal(read({ type: 'other' }), null)
  assert.equal(read({ height: Infinity }), null)
  assert.equal(read({ height: '100vh' }), null)
  assert.deepEqual(read({ height: 1 }), { height: 96 })
  assert.deepEqual(read({ height: 99999 }), { height: 860 })
  assert.deepEqual(read({ cmd: 'save' }), { height: 200 })
  assert.equal(read({ error: 'a'.repeat(500) }).error.length, 180)
  assert.match(read({ blocked: true }).error, /已拦截/)
})
