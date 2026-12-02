import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as vue from 'vue'

const source = readFileSync(new URL('./MarkdownContinuousView.vue', import.meta.url), 'utf8')
const compiled = compileScript(parse(source).descriptor, { id: 'markdown-scroll-test' }).content
const makeComponent = new Function('vue', compiled.replace(/^import (.*) from 'vue'\s*$/m, 'const $1 = vue').replace('export default', 'return'))
const renderer = vue.createRenderer({ createElement: () => ({}), createText: () => ({}), createComment: () => ({}),
  insert() {}, remove() {}, setText() {}, setElementText() {}, patchProp() {}, parentNode: () => null, nextSibling: () => null })

function reader(sectionCount, options = {}) {
  const rendered = [], pageChanges = [], focused = [], positions = []
  const document = { activeElement: null, getSelection: () => null, removeEventListener() {} }
  const component = makeComponent(vue)
  component.render = () => null
  const key = vue.ref('initial')
  const active = vue.ref(true)
  const initialPosition = vue.shallowRef(options.initialPosition)
  const app = renderer.createApp({ render: () => vue.h(component, {
    sectionCount, contentKey: key.value, renderSection: index => { rendered.push(index); return { html: String(index) } },
    active: active.value, rememberPosition: !!options.rememberPosition, initialPosition: initialPosition.value,
    onVisibleSection: index => pageChanges.push(index),
    onReadingPosition: position => positions.push(position),
  }) })
  app.mount({})
  const { setupState: state, exposed } = app._instance.subTree.component
  const sectionHeight = options.sectionHeight || (() => 1200)
  const rowHeight = row => row.height ?? sectionHeight(row.index)
  let scrollTop = 0
  const scroller = { clientTop: 0, clientHeight: 600, clientWidth: 800, ownerDocument: document,
    getBoundingClientRect: () => ({ top: 0 }),
    get scrollHeight() { return state.rows.reduce((sum, row) => sum + rowHeight(row), 0) },
    get scrollTop() {
      // A browser clamps the position when the rendered content becomes shorter.
      scrollTop = Math.min(scrollTop, Math.max(0, this.scrollHeight - this.clientHeight))
      return scrollTop
    },
    set scrollTop(position) { scrollTop = Math.max(0, Math.min(position, this.scrollHeight - this.clientHeight)) },
  }
  const sections = () => {
    let top = -scroller.scrollTop
    return state.rows.flatMap(row => {
      const at = top
      const height = rowHeight(row)
      top += height
      if (row.index == null) return []
      const node = { nodeType: 1, dataset: { mdScrollSection: String(row.index) }, closest() { return this },
        getBoundingClientRect: () => ({ top: at, bottom: at + height, height }),
        querySelectorAll: selector => selector === 'button[data-source-page]' && options.ordinaryMarkdown ? []
          : Array.from({ length: 8 }, (_, page) => ({
          id: `source-page-${row.index * 8 + page + 1}`, dataset: { sourcePage: String(row.index * 8 + page + 1) },
          getBoundingClientRect: () => ({ top: at + page * height / 8 }),
          focus: () => { document.activeElement = node; focused.push(row.index) },
        })) }
      return [node]
    })
  }
  state.root = vue.markRaw(scroller)
  state.track = vue.markRaw({ querySelectorAll: sections, contains: node => sections().some(item => item.dataset.mdScrollSection === node.dataset.mdScrollSection),
    querySelector: selector => sections().find(item => selector.includes(`"${item.dataset.mdScrollSection}"`)),
    getBoundingClientRect: () => ({ top: -scroller.scrollTop }) })
  return { state, rendered, pageChanges, focused, positions, document, scroller, sections, key, active, initialPosition,
    jump: exposed.jumpToSection, capture: exposed.captureReadingPosition, close: () => app.unmount() }
}

test('the whole document is scrollable from the first paint and only the visible window renders', async () => {
  const h = reader(54)
  try {
    const mounted = () => h.sections().map(node => Number(node.dataset.mdScrollSection))
    const fullHeight = 54 * 1200
    assert.equal(h.scroller.scrollHeight, fullHeight)
    assert.deepEqual(mounted(), [0])
    assert.deepEqual(h.rendered, [0])

    h.scroller.scrollTop = 1100
    await h.state.updateViewport()
    assert.ok(mounted().includes(1))
    assert.equal(h.scroller.scrollHeight, fullHeight)

    // A live selection stays mounted even when a scrollbar drag skips the intervening sections.
    const first = h.sections()[0]
    h.document.getSelection = () => ({ isCollapsed: false, anchorNode: first, focusNode: first })
    h.scroller.scrollTop = 27 * 1200 + 45
    await h.state.updateViewport()
    assert.equal(h.pageChanges.at(-1), 27)
    assert.ok(mounted().includes(0) && mounted().includes(27))
    assert.ok(mounted().length <= 5)

    // Browsers implement End by scrolling to the maximum, even before the last section renders.
    h.document.getSelection = () => null
    h.document.activeElement = first
    h.scroller.scrollTop = fullHeight - h.scroller.clientHeight
    await h.state.updateViewport()
    assert.equal(h.pageChanges.at(-1), 53)
    assert.ok(mounted().includes(0) && mounted().includes(53))
    assert.ok(h.rendered.every(index => index <= 2 || index >= 26 && index <= 29 || index >= 52))
    assert.equal(h.scroller.scrollHeight, fullHeight)
    assert.equal(h.scroller.scrollTop, fullHeight - h.scroller.clientHeight)

    h.document.activeElement = null
    await h.state.updateViewport()
    assert.ok(!mounted().includes(0))
    h.scroller.scrollTop = 0
    await h.state.updateViewport()
    assert.equal(h.pageChanges.at(-1), 0)
    assert.ok(mounted().includes(0))
  } finally { h.close() }
})

for (const lastHeight of [4200, 350]) {
  test(`scrolling to the end stays at the end when the last section measures ${lastHeight}px`, async () => {
    const h = reader(54, { sectionHeight: index => index === 53 ? lastHeight : 1200 })
    try {
      await h.state.updateViewport()
      assert.ok(h.rendered.every(index => index <= 1))
      h.scroller.scrollTop = h.scroller.scrollHeight - h.scroller.clientHeight
      await h.state.updateViewport()
      await h.state.updateViewport()
      const last = h.sections().find(node => node.dataset.mdScrollSection === '53')
      assert.ok(last)
      assert.equal(last.getBoundingClientRect().bottom, h.scroller.clientHeight)
      assert.equal(h.scroller.scrollHeight, 53 * 1200 + lastHeight)
      assert.equal(h.scroller.scrollTop, h.scroller.scrollHeight - h.scroller.clientHeight)
      const endWindowStart = lastHeight < h.scroller.clientHeight ? 51 : 52
      assert.ok(h.rendered.every(index => index <= 1 || index >= endWindowStart))
    } finally { h.close() }
  })
}

test('a far source link mounts and focuses its target without parsing intervening sections', async () => {
  const h = reader(54)
  try {
    assert.equal(await h.jump(53, 'source-page-425'), true)
    assert.deepEqual(h.focused, [53])
    assert.ok(h.scroller.scrollTop > 60_000)
    assert.ok(h.rendered.every(index => index === 0 || index >= 52))
    assert.equal(await h.jump(54, 'source-page-433'), false)
    h.key.value = 'another-version'
    await vue.nextTick()
    await vue.nextTick()
    assert.equal(h.scroller.scrollTop, 0)
    assert.deepEqual(h.sections().map(node => node.dataset.mdScrollSection), ['0'])
  } finally { h.close() }
})

test('a bookmark starts at a far source page and preserves the position within it without taking focus', async () => {
  const saved = { sectionIndex: 40, anchorId: 'source-page-324', offset: 45 }
  const h = reader(54, { rememberPosition: true, initialPosition: saved, sectionHeight: index => index % 2 === 0 ? 7350 : 925 })
  try {
    assert.deepEqual(h.sections().map(node => node.dataset.mdScrollSection), ['39', '40', '41'])
    assert.deepEqual(h.rendered, [39, 40, 41])
    assert.equal(h.capture(), null)
    await h.state.updateViewport()
    assert.deepEqual(h.positions, [saved])
    assert.deepEqual(h.capture(), saved)
    assert.equal(h.scroller.scrollTop, 40 * 925 + 3 * 7350 / 8 + saved.offset)
    assert.equal(h.capture('other-artifact'), null)
    assert.deepEqual(h.focused, [])
    assert.ok(h.rendered.every(index => index >= 39 && index <= 42))

    // A close before the next frame can still read the current pixel offset.
    h.scroller.scrollTop += 40
    const latest = { ...saved, offset: 85 }
    assert.deepEqual(h.capture(), latest)
    h.active.value = false
    await vue.nextTick()
    h.scroller.scrollTop = 0
    assert.deepEqual(h.capture(), latest)

    h.key.value = 'another-version'
    h.initialPosition.value = { sectionIndex: 2, anchorId: 'source-page-18', offset: 10 }
    h.active.value = true
    await vue.nextTick()
    await vue.nextTick()
    await h.state.updateViewport()
    assert.deepEqual(h.capture(), h.initialPosition.value)
  } finally { h.close() }
})

test('ordinary Markdown keeps its section offset even when a heading resembles a source page', async () => {
  const saved = { sectionIndex: 0, offset: 377 }
  const h = reader(1, { rememberPosition: true, initialPosition: saved, ordinaryMarkdown: true })
  try {
    await h.state.updateViewport()
    assert.equal(h.scroller.scrollTop, 377)
    assert.deepEqual(h.capture(), { ...saved, anchorId: null })
  } finally { h.close() }
})
