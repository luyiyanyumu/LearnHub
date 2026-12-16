import test from 'node:test'
import assert from 'node:assert/strict'
import { computed, effectScope, nextTick, ref, shallowRef } from 'vue'
import { readerMarkdownSections } from './readerMarkdownSections.js'
import { useReaderOutline } from './useReaderOutline.js'

function sample(title = '') {
  const pages = Array.from({ length: 12 }, (_, index) => ({ page: index + 1, coordinateUnit: 'pt', blocks: [] }))
  const markdown = pages.map(({ page }) => `<a id="source-page-${page}"></a>\n\n###### 印刷页码 ${page + 3} · 原件第 ${page} 页\n\n`
    + (title && page === 10 ? '## ' + title : '课堂练习。')).join('\n\n')
  return { format: 'markdown', markdown, pages, sourceSha256: 'a'.repeat(64) }
}
function harness(t, { tab = 'doc', markdown = null, ...options } = {}) {
  const scope = effectScope()
  t.after(() => scope.stop())
  const state = {
    file: ref({ id: 1 }), kind: ref('pdf'), tab: ref(tab), loading: ref(false),
    pdf: ref({ outlineReady: true, bookmarks: [], generatedOutline: [], totalPages: 12, async generateOutline() { return [] } }),
    original: shallowRef(null), markdown: shallowRef(markdown),
    ...options,
  }
  state.sections = computed(() => readerMarkdownSections(state.markdown.value, true))
  const toc = scope.run(() => useReaderOutline(state))
  return { state, toc }
}

test('a PDF with no text uses the saved MD without confusing printed and physical page numbers', async t => {
  let reads = 0
  const { state, toc } = harness(t, {
    loadMarkdown: async () => { reads++; return state.markdown.value = sample('第一章') },
  })
  toc.toggle()
  await nextTick()
  await nextTick()
  assert.equal(reads, 1)
  assert.equal(toc.current.id, 'markdown')
  assert.equal(toc.current.entries[0].page, 10)
  state.tab.value = 'text'
  await nextTick()
  assert.equal(toc.current.entries[0].section, 1)
  assert.equal(toc.current.entries[0].anchorId, '第一章')
  state.markdown.value = sample('发布版标题')
  await nextTick()
  assert.deepEqual(toc.current.entries.map(e => e.title), ['发布版标题'])
  state.tab.value = 'doc'
  assert.equal(toc.current.entries[0].title, '发布版标题')
})

test('direct MD access can import PDF destinations only for matching physical pages', async t => {
  let reads = 0
  const { state, toc } = harness(t, {
    tab: 'text', markdown: sample(), pdf: shallowRef(null),
    readPdf: async () => {
      reads++
      return { bookmarks: [{ title: '实验', page: 9, level: 1 }, { title: '扩展', page: 13, level: 1 }] }
    },
  })
  toc.toggle()
  await nextTick()
  assert.equal(reads, 0)
  assert.equal(toc.canReadPdf, true)
  await toc.generate(true)
  assert.deepEqual(toc.current.entries, [{ title: '实验', page: 9, level: 1, section: 1 }])
  state.markdown.value = { ...sample(), sourceSha256: '' }
  await nextTick()
  assert.equal(toc.current, undefined)
  assert.equal(toc.canReadPdf, false)
})

test('native bookmarks stay available across regeneration, cancellation, tab change and file replacement', async t => {
  const { toc, state } = harness(t)
  const pdf = state.pdf.value
  pdf.bookmarks = [{ page: 2, title: '书签', level: 1 }]
  let complete, signal
  pdf.generateOutline = options => {
    signal = options.signal
    options.onProgress(2, 12)
    return new Promise(resolve => { complete = resolve })
  }
  toc.toggle()
  assert.equal(toc.current.id, 'native')
  assert.equal(signal, undefined)
  const old = toc.generate()
  assert.equal(toc.progress.done, 2)
  toc.cancel()
  assert.equal(signal.aborted, true)
  complete([])
  await old
  assert.equal(toc.current.id, 'native')
  const stale = toc.generate()
  state.tab.value = 'text'
  assert.equal(signal.aborted, true)
  state.file.value = { id: 2 }
  state.pdf.value = null
  complete([{ page: 4, title: '过期章节', level: 1 }])
  await stale
  assert.equal(toc.visible, false)
  assert.equal(toc.progress, null)
  assert.equal(toc.current, undefined)
})

test('a multi-chapter EPUB keeps one native sidebar, and MD can use its chapter links', async t => {
  const artifact = sample()
  artifact.markdown = artifact.markdown.replace(/印刷页码 \d+ · 原件第 (\d+) 页/g, '原文第 $1 节')
  artifact.pages.forEach(p => { p.coordinateUnit = 'chapter' })
  const { state, toc } = harness(t, {
    markdown: artifact, kind: ref('epub'),
    original: ref({ outlineReady: true, hasOutline: true, bookmarks: [{ page: 11, title: '章节', level: 1 }] }),
  })
  assert.equal(toc.available, false)
  state.tab.value = 'text'
  toc.toggle()
  await nextTick()
  assert.equal(toc.visible, true)
  assert.equal(toc.current.entries[0].section, 1)
})
