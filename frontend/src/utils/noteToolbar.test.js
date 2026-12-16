import test from 'node:test'
import assert from 'node:assert/strict'
import { choices, disabledTool, formatSample, shortcutTool, toolbarLayout, tools } from './noteToolbar.js'

test('every supported width has one row with one route to each command', () => {
  const options = Object.values(choices).flat().filter(key => key !== 'para')
  const commands = Object.keys(tools).filter(k => !options.includes(k)).sort()
  for (let width = 210; width <= 1600; width++) {
    const { row, insert, more, units, divider } = toolbarLayout(width)
    const needed = row.flat().reduce((sum, key) => sum + units[key], 18 + (row.length - 1) * divider)
    assert.ok(needed <= width, 'overflow at ' + width)
    assert.deepEqual([...row.flat(), ...insert, ...more].sort(), commands)
    assert.deepEqual(row.at(-1), ['insert', 'more'])
  }
})

test('collapse moves block tools to insert, appearance to more, and keeps quick actions visible', () => {
  const desktop = toolbarLayout(1116)
  assert.equal(desktop.row.flat().length, 21)
  assert.deepEqual(desktop.more, ['strike', 'sup', 'sub'])
  assert.ok(desktop.insert.includes('htmlDemo'))
  const split = toolbarLayout(790)
  for (const key of ['codeBlock', 'inlineCode', 'formula', 'list', 'painter']) assert.ok(split.row.flat().includes(key))
  assert.ok(split.more.includes('size'))
  assert.ok(split.insert.includes('table'))
  for (const width of [308, 320, 378]) {
    const phone = toolbarLayout(width)
    assert.deepEqual(phone.row.flat(), ['undo', 'redo', 'para', 'bold', 'bg', 'insert', 'more'])
    assert.ok(phone.insert.includes('codeBlock') && phone.insert.includes('formula'))
    assert.ok(phone.insert.includes('htmlDemo'))
    assert.ok(phone.more.includes('clear') && phone.more.includes('painter'))
  }
})

test('paint copies only uniform appearance including explicit resets', () => {
  assert.deepEqual(formatSample({
    color: 'mixed', bold: true, underline: false, italic: 'mixed', inlineCode: true, link: 'https://example.org',
    size: null, bg: '', align: 'center', list: 'ul', para: 'h2', text: '合成正文',
  }), { bold: true, underline: false, size: null, bg: '' })
})

test('shortcuts respect IME, platform modifiers and editor command availability', () => {
  assert.equal(shortcutTool({ ctrlKey: true, key: 'b' }), 'bold')
  assert.equal(shortcutTool({ metaKey: true, key: 'k' }), 'link')
  for (const extra of [{ isComposing: true }, { shiftKey: true }, { altKey: true }]) {
    assert.equal(shortcutTool({ ctrlKey: true, key: 'b', ...extra }), undefined)
  }
  const state = { canUndo: true, canRedo: false, disabled: ['bold', 'painter'] }
  assert.equal(disabledTool(state, 'redo'), true)
  assert.equal(disabledTool(state, 'undo'), false)
  assert.equal(disabledTool(state, 'bold'), true)
  assert.equal(disabledTool(state, 'italic'), false)
})
