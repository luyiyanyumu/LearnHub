import test from 'node:test'
import assert from 'node:assert/strict'
import { generatePdfOutline } from './pdfOutline.js'

function line(str, top, size = 10, x = 20) {
  return { str, transform: [size, 0, 0, size, x, 800 - top], width: str.length * size / 2, height: size }
}

function documentOf(...pages) {
  return {
    numPages: pages.length,
    async getPage(n) {
      return {
        getViewport: () => ({ height: 800, convertToViewportPoint: (x, y) => [x, 800 - y] }),
        getTextContent: async () => ({ items: pages[n - 1] }),
        cleanup() { assert.fail('reader owns the shared page') },
      }
    },
  }
}

test('reconstructs fragments, suppresses duplicate layers and repeated running headers', async () => {
  const pdf = documentOf([
    line('第一章 示例读本', 30),
    line('第', 100, 18), line('一章', 100, 18, 29), line('准备工作', 100, 18, 57),
    line('第一章 准备工作', 125, 18), line('1.1 环境配置', 155),
    line('这是一段说明文字，介绍示例中的准备工作。', 190), line('1', 785),
  ], [
    line('第一章 示例读本', 30), line('第二节 基本方法', 150),
    line('第二章会进一步介绍这一节的内容。', 180), line('2', 785),
  ])
  const progress = []
  assert.deepEqual(await generatePdfOutline(pdf, { onProgress: (...args) => progress.push(args) }), [
    { title: '第一章 准备工作', page: 1, level: 1 },
    { title: '1.1 环境配置', page: 1, level: 2 },
    { title: '第二节 基本方法', page: 2, level: 2 },
  ])
  assert.deepEqual(progress, [[1, 2], [2, 2]])
})

test('matches printed contents to body pages despite cover pages and spacing', async () => {
  const pdf = documentOf([], [
    line('目 录', 85), line('研究方法 …… 1', 125), line('1.1 示例 .... 3', 155),
    line('找不到的条目 9', 185),
  ], [
    line('研究 方法', 100), line('未标明标题字号的正文。', 150),
  ], [], [line('1.1 示例', 100)])
  assert.deepEqual(await generatePdfOutline(pdf), [
    { title: '研究 方法', page: 3, level: 1 },
    { title: '1.1 示例', page: 5, level: 2 },
  ])
})

test('uses body font size and English section numbering while ignoring formulas and captions', async () => {
  const pdf = documentOf([
    line('Chapter I Overview', 100, 20), line('Setup', 145, 15),
    line('Most of the text is set in the same font, with smaller or larger headings.', 190),
    line('Here is another line of ordinary text explaining this section.', 230),
    line('1.2.1 Sampling', 265, 12), line('1.2 X = Y + Z', 300, 16),
    line('Figure 1 Summary', 355, 18), line('Page 45', 780),
  ])
  assert.deepEqual(await generatePdfOutline(pdf), [
    { title: 'Chapter I Overview', page: 1, level: 1 },
    { title: 'Setup', page: 1, level: 2 },
    { title: '1.2.1 Sampling', page: 1, level: 3 },
  ])
})

test('no synthetic page entries for scans, ordinary paragraphs or page numbers', async () => {
  const pdf = documentOf([], [line('普通内容与页码', 140), line('121', 780)], [{ type: 'beginMarkedContent' }])
  assert.deepEqual(await generatePdfOutline(pdf), [])
})

test('later body text establishes a baseline for a title-only first page', async () => {
  const pdf = documentOf([
    line('初识数据结构', 240, 24),
  ], [
    line('简单图示', 100, 16), line('A + B', 200, 18),
    line('本页的普通内容可以帮助判断全书常用的正文字号。', 250),
    line('第二段内容也按照正文大小排版。', 280),
  ])
  assert.deepEqual(await generatePdfOutline(pdf), [
    { title: '初识数据结构', page: 1, level: 1 },
    { title: '简单图示', page: 2, level: 2 },
  ])
})

test('continues past unreadable pages but surfaces errors when no pages could be read', async () => {
  const broken = { async getTextContent() { throw new Error('damaged stream') } }
  const pdf = documentOf([], [line('第一章 示例', 120)])
  const getPage = pdf.getPage
  pdf.getPage = async n => n === 1 ? broken : getPage(n)
  const progress = []
  assert.deepEqual(await generatePdfOutline(pdf, { onProgress: done => progress.push(done) }), [
    { title: '第一章 示例', page: 2, level: 1 },
  ])
  assert.deepEqual(progress, [1, 2])
  pdf.getPage = async () => broken
  await assert.rejects(generatePdfOutline(pdf), /damaged stream/)
})

test('cancelled extraction never opens the next page', async () => {
  const controller = new AbortController()
  const pdf = documentOf([line('Chapter 1 Introduction', 100)], [])
  const requests = []
  const getPage = pdf.getPage
  pdf.getPage = n => { requests.push(n); return getPage(n) }
  await assert.rejects(generatePdfOutline(pdf, {
    signal: controller.signal, onProgress: () => controller.abort(),
  }), { name: 'AbortError' })
  assert.deepEqual(requests, [1])
})
