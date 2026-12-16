import test from 'node:test'
import assert from 'node:assert/strict'
import { agentSelectionMessage, selectionActions, selectionLayout, selectionMenu, selectionPosition, selectionTools } from './noteSelection.js'

test('selection commands keep a single entry and fit narrow reading panes', () => {
  for (let width = 240; width <= 520; width++) {
    const { row, more, barWidth, ai } = selectionLayout(width)
    assert.ok(barWidth + 16 <= width, 'overflow at ' + width)
    const keys = row.flat()
    assert.ok(keys.includes('ai'))
    assert.deepEqual([...keys.filter(k => k !== 'more'), ...more].sort(),
      ['para', 'bold', 'italic', 'underline', 'color', 'bg', 'link', 'ai'].sort())
    assert.deepEqual(ai, [...selectionActions, 'agent', 'codeBlock', 'formula'])
    for (const key of [...keys, ...more, ...ai]) assert.ok(selectionTools[key].icon && selectionTools[key].label)
  }
})

test('selection toolbar avoids the selected line and stays inside the visual viewport', () => {
  const viewport = { top: 25, bottom: 570, left: 30, right: 420 }
  const bounds = { top: 160, bottom: 610 }
  const pos = (rect, tail = rect, backward = false) => selectionPosition(rect, tail, viewport, bounds, 300, 42, backward)
  const head = { top: 161, bottom: 191, left: 33, right: 85 }
  const tail = { top: 502, bottom: 530, left: 300, right: 409 }
  assert.deepEqual(pos(head), { left: 38, top: 199, above: false })
  assert.deepEqual(pos(tail), { left: 112, top: 452, above: true })
  assert.equal(pos(head, tail).top, 160)
  assert.equal(pos(head, tail, true).top, 520)
  assert.equal(pos({ ...head, top: 34, bottom: 72 }), null)
  assert.equal(pos({ ...head, top: 610, bottom: 622 }), null)
})

test('a flipped AI menu leaves room for the selected lines', () => {
  const viewport = { top: 0, bottom: 800 }
  const point = { top: 130, above: true }
  const menu = selectionMenu(point, { top: 180 }, { bottom: 230 }, viewport, 42)
  assert.equal(menu.placement, 'bottom-start')
  assert.equal(point.top + 42 + menu.offset, 237)
  assert.ok(menu.maxHeight + 237 < viewport.bottom)
})

test('agent draft identifies the current note and quotes every line', () => {
  assert.equal(agentSelectionMessage(' 结构 ', '第一行\r\n第二行'), '来自笔记《结构》的选文\n\n> 第一行\n> 第二行')
  assert.equal(agentSelectionMessage(' ', '示例'), '来自笔记《无标题笔记》的选文\n\n> 示例')
})
