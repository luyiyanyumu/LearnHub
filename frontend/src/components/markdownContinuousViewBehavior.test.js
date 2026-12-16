import assert from 'node:assert/strict'
import test from 'node:test'
import { readFileSync } from 'node:fs'
import { compileScript, parse } from '@vue/compiler-sfc'
import * as vue from 'vue'
import { buildMarkdownOutline } from '../utils/markdownOutline.js'

const source = readFileSync(new URL('./MarkdownContinuousView.vue', import.meta.url), 'utf8')
const compiled = compileScript(parse(source).descriptor, { id: 'markdown-scroll-test' }).content
const makeComponent = new Function('vue', compiled.replace(/^import (.*) from 'vue'\s*$/m, 'const $1 = vue').replace('export default', 'return'))
const renderer = vue.createRenderer({ createElement: () => ({}), createText: () => ({}), createComment: () => ({}),
  insert() {}, remove() {}, setText() {}, setElementText() {}, patchProp() {}, parentNode: () => null, nextSibling: () => null })

function reader(sectionCount, options = {}) {
  const rendered = [], targeted = [], pageChanges = [], focused = [], positions = []
  const document = { activeElement: null, getSelection: () => null, removeEventListener() {} }
  const component = makeComponent(vue)
  component.render = () => null
  const key = vue.shallowRef(options.contentKey ?? 'initial')
  const active = vue.ref(true)
  const initialPosition = vue.shallowRef(options.initialPosition)
  const app = renderer.createApp({ render: () => vue.h(component, {
    sectionCount, contentKey: key.value, renderSection: (index, location) => {
      rendered.push(index)
      if (location) targeted.push([index, location])
      return { html: String(index) }
    },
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
  function sectionTop(index) {
    let top = -scroller.scrollTop
    for (const row of state.rows) {
      if (row.index === index) return top
      top += rowHeight(row)
    }
    return top
  }
  const sections = () => {
    return state.rows.flatMap(row => {
      const height = rowHeight(row)
      if (row.index == null) return []
      const node = { nodeType: 1, dataset: { mdScrollSection: String(row.index) }, closest() { return this },
        getBoundingClientRect: () => ({ top: sectionTop(row.index), bottom: sectionTop(row.index) + height, height }),
        contains: target => target.sectionIndex === row.index,
        querySelector: selector => selector === '[data-md-body]' ? { sectionIndex: row.index,
          querySelectorAll: selector => node.querySelectorAll(selector) } : null,
        querySelectorAll: selector => {
          const button = (dataset, offset, id) => ({
            id, dataset, sectionIndex: row.index,
            getBoundingClientRect: () => ({ top: sectionTop(row.index) + offset() }),
            focus: () => { document.activeElement = node; focused.push(row.index) },
            setAttribute() {}, removeAttribute() {},
          })
          if (selector === 'p' || selector === 'h1,h2,h3,h4,h5,h6')
            return (options.outlines || []).filter(item => item.sectionIndex === row.index && !!item.id === (selector !== 'p'))
              .map(item => ({ ...button({}, item.offset, item.id), textContent: item.text }))
          if (selector === 'button[data-review-block]' || selector === 'button[data-code-source-block]') {
            const field = selector.includes('review-block') ? 'reviewBlock' : 'codeSourceBlock'
            return (options.buttons || []).filter(item => item.sectionIndex === row.index && field in item.dataset)
              .map(item => button(item.dataset, item.offset))
          }
          if (selector === '[data-md-range-block]') return (options.ranges || []).filter(item => item.sectionIndex === row.index)
            .map(item => ({ dataset: item.dataset, nextElementSibling: button({}, item.offset) }))
          if (options.ordinaryMarkdown) return []
          return Array.from({ length: 8 }, (_, i) => {
            const page = row.index * 8 + i + 1
            return button({ sourcePage: String(page), sourceRevision: key.value?.sourceSha256 },
              () => i * sectionHeight(row.index) / 8, `source-page-${page}`)
          })
        } }
      return [node]
    })
  }
  state.root = vue.markRaw(scroller)
  state.track = vue.markRaw({ querySelectorAll: sections, contains: node => sections().some(item => item.dataset.mdScrollSection === node.dataset.mdScrollSection),
    querySelector: selector => sections().find(item => selector.includes(`"${item.dataset.mdScrollSection}"`)),
    getBoundingClientRect: () => ({ top: -scroller.scrollTop }) })
  return { state, rendered, targeted, pageChanges, focused, positions, document, scroller, sections, key, active, initialPosition,
    jump: exposed.jumpToSection, review: exposed.jumpToReviewBlock, search: exposed.jumpToSearchMatch, outline: exposed.jumpToOutlineEntry,
    capture: exposed.captureReadingPosition, close: () => app.unmount() }
}

test('an outline jump keeps keyboard focus and follows the selected heading after images above it load', async () => {
  let y = 447
  const h = reader(54, { rememberPosition: true, outlines: [
    { sectionIndex: 39, id: '示例-1', offset: () => 33 },
    { sectionIndex: 40, id: '示例', offset: () => 55 },
    { sectionIndex: 40, id: '示例-1', offset: () => y },
  ] })
  try {
    const button = {}
    h.document.activeElement = button
    const [, entry] = buildMarkdownOutline({ markdown: '# 示例\n\n## **示例**' })
    assert.equal(await h.outline({ ...entry, section: 40, page: 323 }), 'heading')
    assert.equal(h.scroller.scrollTop, 40 * 1200 + y)
    assert.equal(h.document.activeElement, button)
    assert.equal(h.capture().sectionIndex, 40)
    assert.ok(h.rendered.every(index => index === 0 || index >= 39 && index <= 41))
    y += 267
    await h.state.updateViewport()
    assert.equal(h.scroller.scrollTop, 40 * 1200 + y)
    h.state.releaseRestore()
    y += 30
    await h.state.updateViewport()
    assert.equal(h.scroller.scrollTop, 40 * 1200 + y - 30)
  } finally { h.close() }
})

test('a plain numbered heading jumps to its paragraph even when repeated in one document', async () => {
  const h = reader(1, { ordinaryMarkdown: true, outlines: [
    { sectionIndex: 0, text: '第一章 开始', offset: () => 32 },
    { sectionIndex: 0, text: '合成正文。', offset: () => 146 },
    { sectionIndex: 0, text: '第一章 开始', offset: () => 454 },
    { sectionIndex: 0, text: '<!-- 合成注释 -->', offset: () => 494 },
    { sectionIndex: 0, text: '第二章 实验', offset: () => 536 },
  ] })
  try {
    const [, entry, afterComment] = buildMarkdownOutline({
      markdown: '第一章 开始\n\n合成正文。\n\n第一章 **开始**\n\n<!-- 合成注释 -->\n\n第二章 实验',
    })
    assert.equal(await h.outline(entry), 'heading')
    assert.equal(h.scroller.scrollTop, 454)
    assert.equal(await h.outline(afterComment), 'heading')
    assert.equal(h.scroller.scrollTop, 536)
    assert.equal(await h.outline({ section: 0, page: 1 }), false)
  } finally { h.close() }
})

test('a PDF bookmark without a Markdown title selects only its verified source page inside the requested section', async () => {
  const h = reader(54, { rememberPosition: true })
  try {
    assert.equal(await h.outline({ section: 40, page: 324 }), 'page')
    assert.equal(h.scroller.scrollTop, 40 * 1200 + 450)
    assert.deepEqual(h.capture(), { sectionIndex: 40, anchorId: 'source-page-324', offset: 0 })
    assert.deepEqual(h.focused, [])
    assert.equal(await h.outline({ section: 40, page: 329 }), false)
    assert.equal(await h.outline({ section: 54, page: 433 }), false)
    const pending = h.outline({ section: 41, page: 329 })
    h.key.value = 'new-version'
    assert.equal(await pending, false)
  } finally { h.close() }
})

test('a far full-text match mounts only its window and scrolls to the range without taking keyboard focus', async () => {
  const h = reader(54, { ordinaryMarkdown: true, rememberPosition: true })
  try {
    const field = {}
    h.document.activeElement = field
    assert.equal(await h.search(51, body => ({
      startContainer: body,
      getBoundingClientRect: () => ({ top: 51 * 1200 + 300 - h.scroller.scrollTop }),
    })), 'search')
    assert.equal(h.scroller.scrollTop, 51 * 1200 + 300)
    assert.equal(h.document.activeElement, field)
    assert.equal(h.capture().sectionIndex, 51)
    assert.ok(h.rendered.every(index => index === 0 || index >= 50 && index <= 52))
  } finally { h.close() }
})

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

test('a cold bookmark survives image reflow in the preceding section until the reader scrolls', async () => {
  let precedingHeight = 35006
  const saved = { sectionIndex: 7, anchorId: 'source-page-57', offset: 180 }
  const h = reader(18, { rememberPosition: true, initialPosition: saved,
    sectionHeight: index => index === 6 ? precedingHeight : 9000 })
  const anchorOffset = () => {
    const section = h.sections().find(node => node.dataset.mdScrollSection === '7')
    return -section.querySelectorAll('button[data-source-page]')[0].getBoundingClientRect().top
  }
  try {
    await h.state.updateViewport()
    assert.equal(anchorOffset(), 180)
    const initialTop = h.scroller.scrollTop
    // Six lazy images in the previous section settle after the first paint.
    precedingHeight += 1218
    assert.equal(anchorOffset(), -1038)
    assert.deepEqual(h.capture(), saved) // pagehide can arrive before ResizeObserver runs
    await h.state.updateViewport()
    assert.equal(anchorOffset(), 180)
    assert.equal(h.scroller.scrollTop, initialTop + 1218)
    assert.deepEqual(h.positions, [saved])
    h.state.releaseRestore()
    h.scroller.scrollTop += 90
    await h.state.updateViewport()
    assert.equal(anchorOffset(), 270)
    assert.deepEqual(h.capture(), { ...saved, offset: 270 })
  } finally { h.close() }
})

const reviewLocation = { sourceRevision: 'a'.repeat(64), artifactRevision: 'b'.repeat(64), page: 321, blockId: 'figure-"b"-scan' }
const reviewArtifact = { sourceSha256: reviewLocation.sourceRevision, artifactRevision: reviewLocation.artifactRevision,
  pages: [{ page: 321, blocks: [{ id: reviewLocation.blockId, type: 'para' }] }] }
const reviewButton = { reviewBlock: reviewLocation.blockId, reviewPage: '321', sourceRevision: reviewLocation.sourceRevision }

test('a far exact review location overrides the old bookmark and follows its figure when images above it load', async () => {
  let figureOffset = 421
  const saved = { sectionIndex: 7, anchorId: 'source-page-57', offset: 35 }
  const h = reader(54, { contentKey: reviewArtifact, rememberPosition: true, initialPosition: saved, buttons: [
    { sectionIndex: 40, dataset: { ...reviewButton, reviewPage: '320' }, offset: () => 25 },
    { sectionIndex: 40, dataset: { ...reviewButton, sourceRevision: 'c'.repeat(64) }, offset: () => 55 },
    { sectionIndex: 40, dataset: reviewButton, offset: () => figureOffset },
  ] })
  try {
    const restoring = h.state.updateViewport()
    assert.equal(await h.review(40, reviewLocation), 'block')
    await restoring
    assert.equal(h.scroller.scrollTop, 40 * 1200 + 421)
    assert.deepEqual(h.focused, [40])
    assert.ok(h.rendered.every(index => index >= 6 && index <= 8 || index >= 39 && index <= 41))
    figureOffset += 330
    await h.state.updateViewport()
    assert.equal(h.scroller.scrollTop, 40 * 1200 + 751)
    assert.deepEqual(h.capture(), { sectionIndex: 40, anchorId: 'source-page-326', offset: 1 })
    h.state.releaseRestore()
    figureOffset += 60
    await h.state.updateViewport()
    assert.equal(h.scroller.scrollTop, 40 * 1200 + 751)
  } finally { h.close() }
})

test('an ambiguous or missing block falls back only to its own unique source page in the selected version', async () => {
  const buttons = [310, 670].map(y => ({ sectionIndex: 40, dataset: reviewButton, offset: () => y }))
  const h = reader(54, { contentKey: reviewArtifact, buttons })
  try {
    assert.equal(await h.review(40, { ...reviewLocation, artifactRevision: 'x' }), false)
    assert.equal(await h.review(40, { ...reviewLocation, sourceRevision: 'y' }), false)
    assert.ok(h.rendered.every(index => index === 0))
    assert.equal(await h.review(40, reviewLocation), 'page')
    assert.equal(h.scroller.scrollTop, 40 * 1200)
    assert.equal(await h.review(41, reviewLocation), false)
    const pending = h.review(40, reviewLocation)
    h.key.value = { ...reviewArtifact, artifactRevision: 'c'.repeat(64) }
    assert.equal(await pending, false)
    await vue.nextTick()
    assert.deepEqual(h.focused, [40])
  } finally { h.close() }
})

test('a code continuation uses the exact linked source part even when its merged fence is in a different section', async () => {
  const source = { ...reviewArtifact, pages: [{ page: 321, blocks: [{ id: reviewLocation.blockId, type: 'code' }] }] }
  const dataset = { codeSourceBlock: reviewLocation.blockId, codeSourcePage: '321', sourceRevision: reviewLocation.sourceRevision }
  const h = reader(54, { contentKey: source, buttons: [{ sectionIndex: 39, dataset, offset: () => 430 }] })
  try {
    assert.equal(await h.review(39, reviewLocation), 'block')
    assert.equal(h.scroller.scrollTop, 39 * 1200 + 430)
  } finally { h.close() }
})

test('whole-document Markdown uses the visible element after its verified range marker without a review button', async () => {
  const location = { ...reviewLocation, page: 1 }
  const artifact = { ...reviewArtifact, pages: [{ page: 1, blocks: [{ id: location.blockId, type: 'formula' }] }] }
  const dataset = { mdRangeBlock: location.blockId, mdRangePage: '1', sourceRevision: location.sourceRevision }
  const h = reader(1, { contentKey: artifact, ranges: [{ sectionIndex: 0, dataset, offset: () => 426 }] })
  try {
    assert.equal(await h.review(0, location), 'block')
    assert.equal(h.scroller.scrollTop, 426)
    assert.deepEqual(h.targeted, [[0, location]])
    assert.deepEqual(h.focused, [0])
  } finally { h.close() }
})
