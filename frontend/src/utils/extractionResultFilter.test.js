import assert from 'node:assert/strict'
import test from 'node:test'
import { confidenceLabel } from './documentExtraction.js'
import { extractionResultKind, filterExtractionResults } from './extractionResultFilter.js'

test('combines result type, literal keyword and inclusive display percentages across pages', () => {
  const rows = Array.from({ length: 50 }, (_, i) => ({ page: i + 1, type: 'code', text: 'C++ sample', confidence: 0.96 }))
  rows[1].type = 'paragraph'
  rows[8].text = 'a different language'
  rows[36].confidence = 0.84918
  rows[46].confidence = 0.85
  rows[47].confidence = 0.8449
  const filters = { type: 'code', keyword: ' c++ ', minConfidence: 85, maxConfidence: 85 }
  assert.equal(confidenceLabel(rows[36].confidence), '85%')
  assert.deepEqual(filterExtractionResults(rows, filters), [rows[36], rows[46]])
  assert.equal(filterExtractionResults(rows, { ...filters, maxConfidence: 96 }).length, 47)
  assert.equal(filterExtractionResults(rows, {}), rows)
})

test('keeps unknown confidence separate from zero, full confidence and open bounds', () => {
  const rows = [0, 0.2, 1, undefined, null, NaN, '0.5', Infinity, -1, 2].map(confidence => ({ type: 'para', confidence }))
  assert.deepEqual(filterExtractionResults(rows, { maxConfidence: 0 }), rows.slice(0, 1))
  assert.deepEqual(filterExtractionResults(rows, { minConfidence: '100' }), rows.slice(2, 3))
  assert.deepEqual(filterExtractionResults(rows, { minConfidence: 0, maxConfidence: 100 }), rows.slice(0, 3))
  assert.deepEqual(filterExtractionResults(rows, { minConfidence: 95, maxConfidence: 85 }), [])
  assert.deepEqual(filterExtractionResults(rows, { unknownOnly: true, minConfidence: 95, maxConfidence: 85 }), rows.slice(3))
  for (const maxConfidence of [101, -1, 25.5, 'invalid']) assert.deepEqual(filterExtractionResults(rows, { maxConfidence }), [])
})

test('uses the displayed recognition content for typed blocks and publication formula reviews', () => {
  const rows = [
    { type: 'image', presentation: { questionText: '一个问题' } },
    { type: 'figure', markdown: '![插图](assets/hash.png)' },
    { type: 'codeblock', markdown: '~~~c\nint x;\n~~~' },
    { type: 'table', markdown: '| a |' },
    { type: 'paragraph', cleanText: '修改的文字', rawText: '旧文字' },
    { type: 'image', latexStatus: 'needs_review', latex: 'x^2' },
    { publicationFormula: { candidateLatex: 'X^3', latex: 'x^2', confidence: 0.6 } },
    { type: 'custom' },
    { type: 'figure', originalImageOnly: true, rawText: '旧文字' },
  ]
  assert.deepEqual(rows.map(extractionResultKind), ['text', 'image', 'code', 'table', 'text', 'formula', 'formula', 'other', 'image'])
  assert.deepEqual(filterExtractionResults(rows, { type: 'text', keyword: '问题' }), [rows[0]])
  assert.deepEqual(filterExtractionResults(rows, { keyword: 'assets/' }), [])
  assert.deepEqual(filterExtractionResults(rows, { keyword: '旧文字' }), [])
  assert.deepEqual(filterExtractionResults(rows, { keyword: 'INT X' }), [rows[2]])
  assert.deepEqual(filterExtractionResults(rows, { keyword: 'a |' }), [rows[3]])
  assert.deepEqual(filterExtractionResults(rows, { type: 'formula', keyword: '^2' }), rows.slice(5, 7))
  assert.deepEqual(filterExtractionResults(rows, { type: 'formula', keyword: 'x^3', minConfidence: 60 }), [rows[6]])
})
