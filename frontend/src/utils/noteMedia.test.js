import assert from 'node:assert/strict'
import test from 'node:test'
import { diagramSelection, imageAddress, imageFile, pastedImage } from './noteMedia.js'

test('image addresses allow HTTP(S) and site paths without treating relative paths as external hosts', () => {
  assert.equal(imageAddress(' https://example.org/图 1.png '), 'https://example.org/%E5%9B%BE%201.png')
  assert.equal(imageAddress('http://example.org/a?b=c#d'), 'http://example.org/a?b=c#d')
  assert.equal(imageAddress('/api/files/4/raw'), '/api/files/4/raw')
  for (const value of ['', 'img.png', 'data:image/png;base64,AA', 'file:///a', 'blob:x', 'javascript:alert(1)',
    '//example.org/image', '/..//example.org/x', '/\\example.org/x', 'https://', 'https://user:pass@example.org/a.png',
    'https://example.org/a\nb', '/"><i>']) {
    assert.equal(imageAddress(value), '', value)
  }
})

test('image files keep the original when possible and give clipboard blobs a matching extension', () => {
  const png = new File(['image'], 'sample.png', { type: 'image/png' })
  assert.equal(imageFile(png), png)
  const blob = new Blob(['image'], { type: 'image/webp' })
  assert.equal(imageFile(blob).name, '粘贴图片.webp')
  assert.equal(imageFile(new File(['image'], 'sample.txt', { type: 'image/jpeg' })).name, 'sample.jpg')
  assert.equal(imageFile(new File(['image'], 'photo.JPEG')).type, 'image/jpeg')
  assert.throws(() => imageFile(new File([], 'empty.png')), /为空/)
  assert.throws(() => imageFile(new File(['text'], 'note.md', { type: 'text/plain' })), /PNG/)
})

test('paste accepts literal files and clipboard image items, leaving plain text to the input', () => {
  const png = new File(['image'], 'sample.png', { type: 'image/png' })
  const item = { type: 'image/png', kind: 'file', getAsFile: () => png }
  assert.equal(pastedImage({ files: [png] }), png)
  assert.equal(pastedImage({ items: [item] }), png)
  assert.equal(pastedImage({ items: [{ type: 'text/plain', kind: 'string' }] }), null)
  assert.equal(pastedImage(null), null)
})

test('Mermaid unwrapping retains source and recognizes only a single complete fence', () => {
  const code = 'flowchart TD\n  A --> B'
  assert.equal(diagramSelection(code), code)
  assert.equal(diagramSelection('```mermaid\r\n' + code + '\r\n```'), code)
  assert.equal(diagramSelection('~~~~ Mermaid\n' + code + '\n~~~~~'), code)
  for (const raw of ['~~~mermaid\nA --> B', '~~~mermaid\nA\n~~~\n说明\n~~~mermaid\nB\n~~~',
    '~~~mermaid\nA\n~~~\n后文', '前文\n~~~mermaid\nA\n~~~', '~~~python\nabc\n~~~']) {
    assert.equal(diagramSelection(raw), raw)
  }
})
