import test from 'node:test'
import assert from 'node:assert/strict'
import { pdfPageSearchText, pdfTextLayerOffset } from './pdfReaderSearch.js'

test('wrapped Latin phrases use searchable spaces that map back to the two PDF text spans', () => {
  const first = '😀 Demo', second = 'phrase', last = 'again'
  const { text, spaces } = pdfPageSearchText([
    { str: first, hasEOL: true }, { type: 'endMarkedContent' }, { str: '' },
    { str: second, hasEOL: true }, { str: last },
  ])
  assert.equal(text, '😀 Demo phrase again')
  const start = text.indexOf('Demo')
  assert.equal(pdfTextLayerOffset(spaces, start), 3)
  assert.equal(pdfTextLayerOffset(spaces, start + 'Demo phrase'.length), first.length + second.length)
  assert.equal(pdfTextLayerOffset(spaces, text.length), first.length + second.length + last.length)
})

test('CJK soft line breaks and empty text layers do not invent searchable spaces', () => {
  const { text, spaces } = pdfPageSearchText([
    { str: '原文', hasEOL: true }, { str: '搜索' }, { str: ' UTF-8 ', hasEOL: true }, { str: 'text' },
  ])
  assert.equal(text, '原文搜索 UTF-8 text')
  assert.deepEqual(spaces, [])
  assert.deepEqual(pdfPageSearchText([{ type: 'beginMarkedContent' }, { str: '', hasEOL: true }]), { text: '', spaces: [] })
})
