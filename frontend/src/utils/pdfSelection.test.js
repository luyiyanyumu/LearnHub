import test from 'node:test'
import assert from 'node:assert/strict'
import { pdfSelectionLines, pdfSelectionPages } from './pdfSelection.js'

const rect = (left, top, width, height) => ({ left, top, right: left + width, bottom: top + height })
const page = rect(100, 200, 600, 800)

test('PDF selection joins mixed baselines, duplicate text boxes and small gaps into one band per line', () => {
  const fragments = [
    rect(186, 223, 86, 16), rect(186, 222, 86, 17), rect(154, 220, 34, 21),
    rect(277, 220, 29, 21), rect(115, 240, 60, 21), rect(174, 242, 28, 18),
  ]
  const expected = [
    { left: 54, top: 20, width: 152, height: 21 },
    { left: 15, top: 40, width: 87, height: 21 },
  ]
  assert.deepEqual(pdfSelectionLines(fragments, page), expected)
  assert.deepEqual(pdfSelectionLines(fragments.reverse(), page), expected)
})

test('PDF selection keeps columns separate, clips to each page and skips empty break boxes', () => {
  assert.deepEqual(pdfSelectionLines([
    rect(95, 199, 110, 22), rect(250, 200, 454, 21), rect(120, 240, 0, 19),
    rect(125, 985, 42, 23), rect(125, 1020, 42, 23),
  ], page), [
    { left: 0, top: 0, width: 105, height: 21 },
    { left: 150, top: 0, width: 450, height: 21 },
    { left: 25, top: 785, width: 42, height: 15 },
  ])
})

test('PDF selection leaves the native selection alone outside the reader or for unsupported ranges', () => {
  const root = { contains: () => false }
  assert.equal(pdfSelectionPages(root, null), null)
  assert.equal(pdfSelectionPages(root, { rangeCount: 1, isCollapsed: true }), null)
  assert.equal(pdfSelectionPages(root, { rangeCount: 1, getRangeAt: () => ({}) }), null)
  assert.equal(pdfSelectionPages(root, { rangeCount: 2 }), null)
})

test('cross-page ranges stop at the text layer and keep independent page offsets', () => {
  const layers = [7, 8].map(number => {
    const top = number === 7 ? -500 : 320
    const child = {}
    return {
      childNodes: [child],
      contains: node => node === child,
      closest: () => ({ dataset: { page: String(number) }, getBoundingClientRect: () => rect(20, top, 600, 800) }),
    }
  })
  const root = { contains: () => true, querySelectorAll: () => layers }
  const range = {
    startContainer: layers[0].childNodes[0], endContainer: layers[1].childNodes[0],
    commonAncestorContainer: { nodeType: 1, closest: () => null },
    intersectsNode: () => true,
    cloneRange() {
      return {
        startContainer: this.startContainer, endContainer: this.endContainer,
        setStart(node, offset) { assert.equal(offset, 0); this.startContainer = node },
        setEnd(node, offset) { assert.equal(offset, 1); this.endContainer = node },
        getClientRects() {
          if (this.endContainer === layers[0]) return [rect(45, 245, 160, 20)]
          assert.equal(this.startContainer, layers[1])
          return [rect(45, 340, 80, 20)]
        },
      }
    },
  }
  const pages = pdfSelectionPages(root, { rangeCount: 1, getRangeAt: () => range })
  assert.deepEqual([...pages], [
    [7, [{ left: 25, top: 745, width: 160, height: 20 }]],
    [8, [{ left: 25, top: 20, width: 80, height: 20 }]],
  ])
})
