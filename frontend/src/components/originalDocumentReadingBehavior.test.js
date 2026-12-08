import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { compileScript, parse } from '@vue/compiler-sfc'
import domino from '@mixmark-io/domino'
import * as vue from 'vue'
import * as preview from '../utils/originalPreviewHtml.js'

const source = readFileSync(new URL('./OriginalDocumentView.vue', import.meta.url), 'utf8')
const compiled = compileScript(parse(source).descriptor, { id: 'original-document' }).content
const imports = /^import\s+([\s\S]*?)\s+from\s+['"]([^'"]+)['"]\s*;?\r?$/gm
const factory = new Function('modules', compiled
  .replace(imports, (_, names, from) => `const ${names.trim().replace(/\bas\b/g, ':')} = modules[${JSON.stringify(from)}]`)
  .replace('export default', 'return'))
globalThis.document = domino.createWindow().document
globalThis.window = new EventTarget()
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} }
const renderer = vue.createRenderer({
  createElement: () => ({}), createText: () => ({}), createComment: () => ({}), insert() {}, remove() {},
  setText() {}, setElementText() {}, patchProp() {}, parentNode: () => null, nextSibling: () => null,
})
async function flush() { await Promise.resolve(); await vue.nextTick(); await Promise.resolve(); await vue.nextTick() }
function chapter(page, outline = false) {
  return { format: 'epub', page, title: `合成书节 ${page}`, html: `<div id="epub-chapter-${page}">正文 ${page}</div>`,
    chapters: outline ? [1, 2, 3, 4, 5].map(n => ({ page: n, title: `标题 ${n}`, anchor: `epub-chapter-${n}` })) : [] }
}
function reader({ saved = null, props = {}, illustrations = [] } = {}) {
  const calls = [], writes = []
  const component = factory({ vue, '@element-plus/icons-vue': {}, '../utils/originalPreviewHtml': preview,
    '../utils/originalReadingProgress': { readOriginalPosition: () => saved, saveOriginalPosition: (id, position) => writes.push([id, position]) },
    '../api': { fileApi: { originalPreview: (id, options) => new Promise((resolve, reject) => calls.push({ id, ...options, resolve, reject })) } },
  })
  component.render = () => null
  const inputs = vue.reactive({ fileId: 31, filename: '合成书.epub', active: true, ...props })
  const app = renderer.createApp({ setup: () => () => vue.h(component, inputs) })
  app.mount({})
  const state = app._instance.subTree.component.setupState
  const scroll = vue.markRaw({ clientHeight: 200, scrollHeight: 1100, scrollTop: 0, getBoundingClientRect: () => ({ top: 0 }) })
  const target = page => ({ dataset: { readerChapter: String(page) }, id: `original-epub-chapter-${page}`,
    contains: node => illustrations.includes(node),
    querySelector: selector => illustrations.find(node => node.page === page && 'img#original-epub-image-' + node.id === selector) || null,
    querySelectorAll: () => illustrations.filter(node => node.page === page),
    getBoundingClientRect: () => ({ top: 10 + state.loadedChapters.findIndex(ch => ch.page === page) * 1000 - scroll.scrollTop }) })
  state.scrollRoot = scroll
  for (const node of illustrations) {
    node.getBoundingClientRect = () => ({ top: 10 + node.offset - scroll.scrollTop })
    node.getAttribute = name => name === 'src' ? '/api/files/31/original-preview/image/' + node.token : null
    node.classList = { add: () => node.marked = true, remove: () => node.marked = false }
  }
  state.article = vue.markRaw({ querySelector: () => null, contains: () => true, querySelectorAll: selector =>
    selector === '[data-reader-chapter]' ? state.loadedChapters.map(ch => target(ch.page)) : [] })
  return { app, state, scroll, inputs, calls, writes }
}

test('EPUB restores a chapter in a single request, appends only on reading input, and retains the scroll bookmark while hidden', async () => {
  const h = reader({ saved: { page: 2, offset: 160 } })
  try {
    assert.deepEqual(h.calls.map(call => [call.chapter, call.outline]), [[2, true]])
    h.calls[0].resolve(chapter(2, true))
    await flush()
    assert.equal(h.scroll.scrollTop, 160)
    assert.equal(h.state.visibleChapters.length, 5)
    assert.equal(h.calls.length, 1)
    h.scroll.scrollTop = 880
    h.state.onReadingInput(1)
    assert.deepEqual(h.calls.slice(1).map(call => [call.chapter, call.outline]), [[3, false]])
    h.calls[1].resolve(chapter(3))
    await flush()
    assert.deepEqual(h.state.loadedChapters.map(ch => ch.page), [2, 3])
    assert.equal(h.calls.length, 2)
    h.scroll.scrollHeight = 2100
    h.scroll.scrollTop = 1240
    h.state.onChapterScroll()
    h.inputs.active = false
    await flush()
    assert.deepEqual(h.writes.at(-1), [31, { page: 3, offset: 240 }])
    h.scroll.scrollTop = 0
    h.app.unmount()
    assert.deepEqual(h.writes.at(-1), [31, { page: 3, offset: 240 }])
  } finally { if (h.app._instance) h.app.unmount() }
})

test('EPUB review selects the second occurrence and retains the old bookmark as preceding images grow', async () => {
  const images = [{ page: 3, id: 'p3-b2', token: 'eA', offset: 20 }, { page: 3, id: 'p3-b9', token: 'eA', offset: 420 }]
  const h = reader({ saved: { page: 1, offset: 17 }, props: { sourceLocation: { page: 3, blockId: 'p3-b9-local-scan', epubImageRef: 'epub:eA' } }, illustrations: images })
  try {
    assert.equal(h.calls[0].imageAnchors, true)
    h.calls[0].resolve(chapter(3,true))
    await flush()
    assert.equal(h.scroll.scrollTop, 420)
    assert.equal(images[1].marked, true)
    assert.equal(images[0].marked, undefined)
    images[1].offset = 580
    h.state.positionReader()
    assert.equal(h.scroll.scrollTop, 580)
    h.state.onChapterScroll()
    h.inputs.active = false
    await flush()
    assert.equal(h.writes.length, 0)
    h.inputs.active = true
    await flush()
    h.state.onReadingInput(1)
    h.scroll.scrollTop = 610
    h.state.onChapterScroll()
    h.app.unmount()
    assert.deepEqual(h.writes.at(-1), [31, {page: 3, offset: 610}])
  } finally { if (h.app._instance) h.app.unmount() }
})

test('reviewing a resident chapter adds anchors once and rejects a mismatched or ambiguous source', async () => {
  const images = [{ page: 1, id: 'p1-b5', token: 'eA', offset: 150 }, { page: 1, id: 'p1-b8', token: 'eA', offset: 500 }]
  const h = reader({ illustrations: images })
  try {
    h.calls[0].resolve(chapter(1,true))
    await flush()
    h.inputs.sourceLocation = { page: 1, blockId: 'p1-b8-local-scan' }
    await flush()
    assert.equal(h.calls[1].imageAnchors, true)
    h.calls[1].resolve(chapter(1))
    await flush()
    assert.equal(h.scroll.scrollTop, 500)
    h.inputs.sourceLocation = { page: 1, blockId: 'p1-b5-local-scan' }
    await flush()
    assert.equal(h.scroll.scrollTop, 150)
    assert.equal(h.calls.length, 2)
    h.inputs.sourceLocation = { page: 1, blockId: 'p1-b99-local-scan', epubImageRef: 'epub:eA' }
    await flush()
    assert.equal(h.scroll.scrollTop, 0)
    assert.match(h.state.imageLocationMessage, /未找到/)
    assert.equal(images.some(node => node.marked), false)
  } finally { h.app.unmount() }
})

test('a review request in Word scrolls to the verified paragraph without overwriting the reading bookmark', async () => {
  const h = reader({ saved:{page:1,offset:120}, props:{ filename:'合成.docx', sourceLocation:{page:2, reviewSource:true, reviewText:'唯一段落'} } })
  try {
    const paper=document.createElement('article')
    paper.innerHTML='<p>前文</p><p>唯一<strong>段落</strong></p>'
    const target=paper.lastChild
    target.getBoundingClientRect=()=>({ top:370-h.scroll.scrollTop })
    h.state.article=vue.markRaw(paper)
    h.calls[0].resolve({format:'word',html:paper.innerHTML})
    await flush()
    assert.equal(target.classList.contains('original-review-text'),true)
    assert.equal(h.scroll.scrollTop,360)
    assert.equal(h.writes.length,0)
    h.inputs.sourceLocation={page:2,reviewSource:true,reviewText:''}
    await flush()
    assert.match(h.state.imageLocationMessage,/缺少可核实/)
    assert.equal(target.classList.contains('original-review-text'),false)
    h.app.unmount()
    assert.equal(h.writes.length,0)
  } finally { if (h.app._instance) h.app.unmount() }
})

test('a source jump during the first request opens the new destination; prepending preserves the reading edge', async () => {
  const h = reader()
  try {
    h.inputs.sourceLocation = { page: 4 }
    await flush()
    h.calls[0].resolve(chapter(1, true))
    await flush()
    assert.deepEqual(h.calls.map(call => call.chapter), [1, 4])
    h.calls[1].resolve(chapter(4))
    await flush()
    assert.equal(h.state.activeChapter, 4)
    h.state.onReadingInput(-1)
    assert.equal(h.calls[2].chapter, 3)
    h.calls[2].resolve(chapter(3))
    await flush()
    assert.deepEqual(h.state.loadedChapters.map(ch => ch.page), [3, 4])
    assert.equal(h.scroll.scrollTop, 1000)
    h.state.selectChapter(3)
    assert.equal(h.calls.length, 3)
    assert.equal(h.scroll.scrollTop, 0)
    window.dispatchEvent(new Event('pagehide'))
    assert.deepEqual(h.writes.at(-1), [31, { page: 3, offset: 0 }])
  } finally { h.app.unmount() }
})

test('source locations override bookmarks; internal link jumps cancel old requests and failed chapters can be retried', async () => {
  const h = reader({ saved: { page: 1, offset: 280 }, props: { sourceLocation: { page: 3 } } })
  try {
    assert.equal(h.calls[0].chapter, 3)
    h.calls[0].resolve(chapter(3, true))
    await flush()
    h.state.selectChapter(5)
    let prevented = false
    h.state.onDocumentClick({ preventDefault() { prevented = true }, target: { closest: () => ({ getAttribute: () => '#original-epub-chapter-1' }) } })
    assert.ok(prevented)
    assert.ok(h.calls[1].signal.aborted)
    assert.equal(h.calls[2].chapter, 1)
    h.calls[1].resolve(chapter(5))
    h.calls[2].reject(new Error('临时失败'))
    await flush()
    assert.deepEqual(h.state.loadedChapters.map(ch => ch.page), [3])
    assert.equal(h.state.chapterFailure.page, 1)
    h.state.loadChapter(h.state.chapterFailure.page, h.state.chapterFailure.action)
    h.calls[3].resolve(chapter(1))
    await flush()
    assert.deepEqual(h.state.loadedChapters.map(ch => ch.page), [1])
    assert.equal(h.state.chapterFailure, null)
    h.state.selectChapter(5)
    h.app.unmount()
    assert.ok(h.calls[4].signal.aborted)
  } finally { if (h.app._instance) h.app.unmount() }
})

test('an invalid saved EPUB chapter falls back to the actual first chapter; Word restores and saves vertical scroll', async () => {
  const h = reader({ saved: { page: 30, offset: 180 } })
  try {
    h.calls[0].resolve(chapter(1, true))
    await flush()
    assert.equal(h.calls.length, 1)
    assert.equal(h.state.activeChapter, 1)
    assert.equal(h.scroll.scrollTop, 0)
  } finally { h.app.unmount() }
  const word = reader({ saved: { page: 1, offset: 180 }, props: { filename: '合成文档.docx' } })
  try {
    assert.equal(word.calls[0].chapter, undefined)
    word.calls[0].resolve({ format: 'word', html: '<p>合成正文</p>' })
    await flush()
    assert.equal(word.scroll.scrollTop, 180)
    word.scroll.scrollTop = 380
    word.app.unmount()
    assert.deepEqual(word.writes.at(-1), [31, { page: 1, offset: 380 }])
  } finally { if (word.app._instance) word.app.unmount() }
})
