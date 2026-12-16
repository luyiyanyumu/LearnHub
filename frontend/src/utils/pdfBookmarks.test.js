import test from 'node:test'
import assert from 'node:assert/strict'
import { readPdfBookmarks, pdfHeadingTarget, pdfOutlineCache } from './pdfBookmarks.js'

test('a unique same-page heading can span multiple text runs, otherwise fall back to the page', () => {
  const spans = ['章节', '第一节', '章节', '第 二', '节', ' 实验', '步骤'].map(textContent => ({ textContent }))
  assert.equal(pdfHeadingTarget(spans, '第二节 实验步骤'), spans[3])
  assert.equal(pdfHeadingTarget(spans, '章节'), null)
  assert.equal(pdfHeadingTarget(spans, '第三节'), null)
})

test('PDF destinations resolve zero, named references and nested entries without discarding group names', async () => {
  const pdf = {
    numPages: 3,
    getOutline: async () => [
      { title: '首页', dest: [0] },
      { title: '附录', items: [{ title: '名词解释', dest: 'definitions', items: [{ title: '附表', dest: [2] }] }] },
      { title: '损坏的书签', dest: [9] },
    ],
    getDestination: async () => [{ num: 16 }],
    getPageIndex: async ref => ref.num === 16 ? 1 : -1,
  }
  assert.deepEqual((await readPdfBookmarks(pdf)).map(e => [e.title, e.page, e.level]), [
    ['首页', 1, 1], ['附录', null, 1], ['名词解释', 2, 2], ['附表', 3, 3], ['损坏的书签', null, 1],
  ])
  assert.deepEqual(await readPdfBookmarks({ ...pdf, getOutline: async () => [{ title: '丢失目标' }] }), [])
})

test('local outline cache requires matching ID, fingerprint, page count and valid destinations', () => {
  const original = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  const data = new Map()
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
    getItem: key => data.get(key), setItem: (key, value) => data.set(key, value),
  } })
  try {
    const pdf = { fingerprints: ['document', 'revision-1'], numPages: 3 }
    const entries = [{ page: 2, title: '第一章', level: 1 }]
    const cache = pdfOutlineCache(7, pdf)
    cache.write(entries)
    assert.deepEqual(pdfOutlineCache(7, pdf).read(), entries)
    assert.deepEqual(pdfOutlineCache(8, pdf).read(), [])
    assert.deepEqual(pdfOutlineCache(7, { ...pdf, numPages: 2 }).read(), [])
    assert.deepEqual(pdfOutlineCache(7, { ...pdf, fingerprints: ['document', 'revision-2'] }).read(), [])
    const [key, saved] = [...data][0]
    data.set(key, saved.replace('"page":2', '"page":4'))
    assert.deepEqual(cache.read(), [])
    data.set(key, '{bad json')
    assert.deepEqual(cache.read(), [])
  } finally {
    if (original) Object.defineProperty(globalThis, 'localStorage', original)
    else delete globalThis.localStorage
  }
})
