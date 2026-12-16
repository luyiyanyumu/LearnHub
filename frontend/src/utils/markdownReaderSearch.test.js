import assert from 'node:assert/strict'
import test from 'node:test'
import domino from '@mixmark-io/domino'
import { addMarkdownMatches, markdownMatchAt, markdownMatchRange, markdownSearchPattern, markdownTextRuns } from './markdownReaderSearch.js'

test('preview searches inline markup as continuous text and ignores generated controls and hidden math duplicates', () => {
  const doc = domino.createWindow().document
  const root = doc.createElement('div')
  root.innerHTML = '<p>示例<strong>API</strong><em>.v2</em>。</p><button>API.v2</button><table><tr><td>API</td><td>.v2</td></tr></table><p><span class="katex-mathml">API.v2</span><span>API.v2</span></p>'
  const runs = markdownTextRuns(root)
  assert.deepEqual(runs.map(run => run.text), ['示例API.v2。', 'API', '.v2', 'API.v2'])
  const matches = { total: 0, groups: [] }
  addMarkdownMatches(matches, 37, runs.map(run => run.text), markdownSearchPattern('aPi.v2'))
  assert.equal(matches.total, 2)
  assert.deepEqual(markdownMatchAt(matches, 0), { section: 37, group: 0, start: 2 })
  assert.deepEqual(markdownMatchAt(matches, 1), { section: 37, group: 3, start: 0 })
  const position = {}
  doc.createRange = () => ({
    setStart(node, offset) { position.start = [node.data, offset] },
    setEnd(node, offset) { position.end = [node.data, offset] },
  })
  markdownMatchRange(runs[0], 2, 6)
  assert.deepEqual(position, { start: ['API', 0], end: ['.v2', 3] })
})

test('source searches literal Markdown with stable UTF-16 offsets across chapters and empty sections', () => {
  const result = { total: 0, groups: [] }
  const pattern = markdownSearchPattern('C++[n]')
  for (let index = 0; index < 50; index++) {
    const source = index === 0 ? '😀c++[N] C++[n]' : index === 49 ? '**C++[n]**' : '示例章节'
    addMarkdownMatches(result, index, [source], pattern)
  }
  assert.equal(result.total, 3)
  assert.deepEqual([0, 1, 2, 3].map(index => markdownMatchAt(result, index)), [
    { section: 0, group: 0, start: 2 }, { section: 0, group: 0, start: 9 },
    { section: 49, group: 0, start: 2 }, null,
  ])
})
