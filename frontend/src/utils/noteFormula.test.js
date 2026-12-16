import test from 'node:test'
import assert from 'node:assert/strict'
import { formulaPreview, unpackFormula } from './noteFormula.js'

test('formula selection unwraps only paired delimiters and keeps literal dollars', () => {
  for (const raw of ['$$x+1$$', '\\[ x+1 \\]', '$$\nx+1\n$$']) {
    assert.deepEqual(unpackFormula(raw), { tex: 'x+1', display: true })
  }
  for (const raw of ['$x+1$', '\\( x+1 \\)', ' x+1 ']) {
    assert.deepEqual(unpackFormula(raw), { tex: 'x+1', display: false })
  }
  assert.equal(unpackFormula('$\\$5$').tex, '\\$5')
  assert.equal(unpackFormula('$a$ + $b$').tex, '$a$ + $b$')
  assert.equal(unpackFormula('x\ny').display, true)
})

test('preview validates inline versus display math and keeps malformed source for correction', () => {
  assert.match(formulaPreview('\\frac{1}{2}', true).html, /katex-display/)
  assert.doesNotMatch(formulaPreview('$x^2$', false).html, /katex-display/)
  assert.match(formulaPreview('x\ny', false).error, /独立公式/)
  for (const tex of ['\\frac{', 'x^1^2', '\\missingCommand']) {
    const result = formulaPreview(tex, true)
    assert.equal(result.tex, tex)
    assert.equal(result.html, '')
    assert.match(result.error, /有误/)
  }
  assert.equal(formulaPreview('$$ $$', true).html, '')
  assert.doesNotMatch(formulaPreview('\\href{https://example.com}{x}', false).html, /<a\s/)
})
