import test from 'node:test'
import assert from 'node:assert/strict'
import { adjustCropRectangle, drawCropRectangle, pointOnCropPage, resolveCropPageSelection } from './sourceCropGeometry.js'

test('same-page navigation uses report dimensions even when the rendered row is replaced', () => {
  const selection = { page: 2, rect: [80, 60, 150, 140], width: 300, height: 200 }
  assert.deepEqual(resolveCropPageSelection(selection, undefined), selection)
  assert.deepEqual(resolveCropPageSelection(selection, { width: 200, height: 300 }), selection)
  const { width, height, ...withoutDimensions } = selection
  assert.equal(resolveCropPageSelection(withoutDimensions, undefined), null)
  assert.deepEqual(resolveCropPageSelection(withoutDimensions, { width, height }), selection)
})

test('drag coordinates map to the displayed page dimensions at different zoom levels', () => {
  const viewport = { left: 100, top: 125, width: 1200, height: 900 }
  assert.deepEqual(pointOnCropPage(400, 350, viewport, 800, 600), [200, 150])
  assert.deepEqual(pointOnCropPage(250, 237.5, { ...viewport, width: 600, height: 450 }, 800, 600), [200, 150])
  assert.deepEqual(pointOnCropPage(90, 1050, viewport, 800, 600), [0, 600])
})

test('drawing supports either direction and ignores a click or line', () => {
  assert.deepEqual(drawCropRectangle([200, 120], [80, 30]), [80, 30, 200, 120])
  assert.equal(drawCropRectangle([15, 40], [15, 90]), null)
})

test('moving keeps the selected dimensions while resizing clamps the chosen edges', () => {
  const initial = [100, 200, 140, 216]
  assert.deepEqual(adjustCropRectangle(initial, 'move', -150, 300, 612, 400), [0, 384, 40, 400])
  assert.deepEqual(adjustCropRectangle(initial, 'se', 20, 15, 612, 400), [100, 200, 160, 231])
  assert.deepEqual(adjustCropRectangle(initial, 'nw', 110, 60, 612, 400), [139, 215, 140, 216])
  assert.deepEqual(adjustCropRectangle(initial, 'e', 700, -20, 612, 400), [100, 200, 612, 216])
})
