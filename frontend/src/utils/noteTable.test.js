import test from 'node:test'
import assert from 'node:assert/strict'
import { tableCells, parseTableText, clipboardTable, validTableSize } from './noteTable.js'

test('custom tables count the header and reject oversized and non-rectangular data', () => {
  assert.deepEqual(tableCells(), [['列A', '列B'], ['', '']])
  assert.equal(tableCells({ rows: 1, cols: 27 })[0][26], '列AA')
  assert.equal(validTableSize(100, 50), true)
  for (const value of [{ cols: 51 }, { rows: 201 }, { rows: 101, cols: 50 }, { rows: 1.5 }, { cols: 0 },
    { cells: [['x'], []] }, { cells: [[5]] }, { rows: 2, cells: [['x']] }]) {
    assert.equal(tableCells(value), null)
  }
})

test('tabular clipboard preserves blank fields, quotes and newlines without auto-intercepting CSV', () => {
  assert.deepEqual(clipboardTable('名称\t说明\t备注\r\n"A ""B"""\t"一\r\n二"\t\r\n', ''), [
    ['名称', '说明', '备注'], ['A "B"', '一\n二', ''],
  ])
  assert.equal(clipboardTable('a,b\nc,d'), null)
  assert.deepEqual(parseTableText('a,b\n"c,d",e', true), [['a', 'b'], ['c,d', 'e']])
  for (const raw of ['a\tb', 'a\tb\nc', 'a\tb\nc\t"d', 'a\tb\n"c"x\td', '\t\n\t', '普通\n文字']) {
    assert.equal(parseTableText(raw), null)
  }
})
