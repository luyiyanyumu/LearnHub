<script setup>
import { computed, nextTick, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import * as pdfjsLib from 'pdfjs-dist'
// 官方 viewer 样式：文字层（textLayer）的定位与命中规则都在里面 ——
// 手写那几条能让 span 位置算对，但鼠标点不到它（实测 elementFromPoint 落在容器上、拖拽选区为空）。
import 'pdfjs-dist/web/pdf_viewer.css'
import { openReaderPdf } from '../utils/readerPdf.js'
import { ElMessage } from 'element-plus'
import { fileApi } from '../api'
import ReaderTranslation from './ReaderTranslation.vue'
import SourceCropSelection from './SourceCropSelection.vue'
import { resolveCropPageSelection } from './sourceCropGeometry.js'
import { sourceRegionStyle } from '../utils/sourceLocation.js'
import { addMarkdownMatches, markdownMatchAt, markdownMatchRange, markdownSearchPattern } from '../utils/markdownReaderSearch.js'
import { pdfPageSearchText, pdfTextLayerOffset } from '../utils/pdfReaderSearch.js'
import { pdfSelectionPages } from '../utils/pdfSelection.js'
import { generatePdfOutline } from '../utils/pdfOutline.js'
import { pdfHeadingTarget, pdfOutlineCache, readPdfBookmarks } from '../utils/pdfBookmarks.js'
import { highlightReaderRange } from '../utils/readerSearchHighlight.js'

/**
 * 自研 PDF 阅读器（不用浏览器内置查看器）。
 *
 * <h3>四件事</h3>
 * <ol>
 *   <li><b>文字层</b>：canvas 之上叠一层透明文字（pdf.js TextLayer）→ 页面里的文字可以**选中**，
 *       选中后可复制、翻译、查找或引用。</li>
 *   <li><b>目录</b>：读论文的 `getOutline()`，侧栏跳转（上百页没有目录没法读）。</li>
 *   <li><b>记住位置</b>：页码/缩放/模式存到资料上，下次打开接着读。</li>
 *   <li><b>三种模式</b>：单页 / 双页 / 连续滚动。连续模式下按视口懒渲染，翻到哪画到哪。</li>
 * </ol>
 *
 * <h3>踩过的坑（都写在这里，免得再犯）</h3>
 * <ul>
 *   <li>canvas 必须按 devicePixelRatio 放大再 transform，否则高分屏糊；</li>
 *   <li>渲染是异步的，连翻要 cancel 上一张，否则两张叠画；</li>
 *   <li>文字层容器要设 `--scale-factor`，pdf.js 用它定位每个 span（设错就选不中）；</li>
 *   <li>连续模式一次渲染所有页会卡死（19 页的论文已经明显）→ IntersectionObserver 懒渲染。</li>
 * </ul>
 */
const props = defineProps({
  fileId: { type: [Number, String], required: true },
  filename: String,
  active: { type: Boolean, default: true },
  src: { type: String, required: true },
  /** 上次的阅读位置（来自资料详情），打开时恢复 */
  initial: { type: Object, default: () => ({}) },
  translationCaps: { type: Object, default: () => ({}) },
  sourceLocation: { type: Object, default: null },
  cropSelection: { type: Object, default: null },
})
const emit = defineEmits(['crop-change', 'reading-state', 'find'])

const wrap = ref(null)
const loading = ref(true)
const error = ref('')
const totalPages = ref(0)
const pageNo = ref(1)
const scale = ref(1)
const fitWidth = ref(true)
const mode = ref('single')          // single | double | continuous
const bookmarks = shallowRef([])
const generatedOutline = shallowRef([])
const rendering = ref(false)
/** 连续模式的页容器：key = 页码，value = { canvas, textLayer } 的 ref 集合 */
const pages = ref([])               // [{ n, canvas, text }] —— 连续模式用
const textSpans = ref(0)
const continuousPageSize = ref(null)
const continuousAvailableWidth = ref(0)

const translationReader = ref(null)

// Keep the browser selection intact for copying and the action menu. Only
// replace its paint when a selection actually maps to rendered PDF text.
const liveSelection = shallowRef(null)
const translatedSelection = shallowRef(null)
const selectionPages = computed(() => liveSelection.value ?? translatedSelection.value)
const pdfMarker = {
  mode: 'page',
  get size() { return translatedSelection.value?.size ?? 0 },
  set(selection, root) { translatedSelection.value = pdfSelectionPages(root, selection) },
  clear() { translatedSelection.value = null },
}
watch(pages, () => {
  liveSelection.value = null
  pdfMarker.clear()
})
watch([wrap, () => props.active], ([root, active], _, onCleanup) => {
  if (!root || !active) return
  const owner = root.ownerDocument
  let frame
  function refresh() {
    frame = null
    liveSelection.value = pdfSelectionPages(root, owner.getSelection())
  }
  function changed() {
    if (frame == null) frame = requestAnimationFrame(refresh)
  }
  owner.addEventListener('selectionchange', changed)
  changed()
  onCleanup(() => {
    owner.removeEventListener('selectionchange', changed)
    if (frame != null) cancelAnimationFrame(frame)
    liveSelection.value = null
  })
})

let doc = null
let renderTask = null
let resizeObserver = null
let resizeTimer = null
let observedWidth = 0
let io = null
let saveTimer = null
let closed = false
let pendingJump = null
let pendingLocate = null
const searchReady = computed(() => !loading.value && !error.value && totalPages.value > 0)
const searchEmptyMessage = ref('')
const searchPages = new Map()
const pageRenders = new WeakMap()
let searchGeneration = 0, searchResults = null, selectedMatch = null, paintedMatch = null

const displayScale = computed(() => scale.value)
const pageLabel = computed(() => `${pageNo.value} / ${totalPages.value || '–'}`)
const continuousPlaceholder = computed(() => {
  if (!continuousPageSize.value) return undefined
  const { width, height } = continuousPageSize.value
  const ratio = fitWidth.value ? Math.max(0.2, continuousAvailableWidth.value / width) : scale.value
  return {
    '--pdf-placeholder-width': `${Math.floor(width * ratio)}px`,
    '--pdf-placeholder-height': `${Math.floor(height * ratio)}px`,
  }
})
const regionStyle = computed(() => sourceRegionStyle(props.sourceLocation))
const cropPage = computed(() => Number(props.cropSelection?.page))
const cropPageDimensions = reactive(new Map())
const activeCropSelection = computed(() => resolveCropPageSelection(props.cropSelection, cropPageDimensions.get(cropPage.value)))

// ------------------------------------------------------------------
// 打开与索引
// ------------------------------------------------------------------

async function open() {
  clearOriginalSearch()
  searchPages.clear()
  loading.value = true
  error.value = ''
  bookmarks.value = []
  generatedOutline.value = []
  pages.value = []
  continuousPageSize.value = null
  cropPageDimensions.clear()
  try {
    doc = await openReaderPdf(props.src).promise
    totalPages.value = doc.numPages
    // 恢复上次位置（页码越界就落回第 1 页）
    const initPage = Number(pendingJump ?? props.initial?.readPage ?? 1)
    pendingJump = null
    const initScale = Number(props.initial?.readScale || 0)
    const initMode = props.initial?.readMode
    pageNo.value = Math.min(Math.max(1, initPage), totalPages.value || 1)
    if (initScale > 0.2 && initScale < 5) {
      scale.value = initScale
      fitWidth.value = false
    }
    if (['single', 'double', 'continuous'].includes(initMode)) {
      mode.value = initMode
    }
    bookmarks.value = await readPdfBookmarks(doc)
    generatedOutline.value = pdfOutlineCache(props.fileId, doc).read()
    await nextTick()
    await render()
    observeResize()
  } catch (e) {
    error.value = 'PDF 加载失败：' + (e?.message || e)
  } finally {
    loading.value = false
    if (pendingJump !== null && doc && !error.value) {
      const requestedPage = pendingJump
      pendingJump = null
      jump(requestedPage)
    }
  }
}

async function generateOutline(options) {
  const pdf = doc
  const entries = await generatePdfOutline(pdf, options)
  if (entries.length && !options?.signal?.aborted && pdf === doc && !closed) {
    generatedOutline.value = entries
    pdfOutlineCache(props.fileId, pdf).write(entries)
  }
  return entries
}

// ------------------------------------------------------------------
// 渲染
// ------------------------------------------------------------------

/** 当前应显示的页码列表（双页模式是连续两页） */
function visiblePages() {
  if (mode.value === 'double') {
    const first = pageNo.value % 2 === 0 ? pageNo.value - 1 : pageNo.value
    const list = [first, first + 1].filter((n) => n >= 1 && n <= totalPages.value)
    return list.length ? list : [pageNo.value]
  }
  return [pageNo.value]
}

async function render() {
  if (!doc) return
  scheduleSave()
  if (mode.value === 'continuous') {
    await buildContinuous()
  } else {
    await buildFixed()
  }
}

/** 单页/双页：渲染到同一块画布区域（每页一个 canvas + 文字层） */
async function buildFixed() {
  const host = wrap.value
  if (!host) return
  const numbers = visiblePages()
  // 固定模式：容器里重建（页数少，重建成本可忽略）
  pages.value = numbers.map((n) => ({ n, canvas: null, text: null, spans: 0, holder: null }))
  await nextTick()
  for (const n of numbers) {
    if (mode.value === 'continuous' || !visiblePages().includes(n)) return
    await renderOne(n, host.querySelector(`.pdf-page-box[data-page="${n}"]`), true)
  }
}

/** 连续模式：先占位，再按视口懒渲染 */
async function buildContinuous() {
  const host = wrap.value
  if (!host) return
  const currentDocument = doc
  if (!continuousPageSize.value) {
    const firstPage = await currentDocument.getPage(1)
    if (currentDocument !== doc || mode.value !== 'continuous' || host !== wrap.value) return
    const { width, height } = firstPage.getViewport({ scale: 1 })
    continuousPageSize.value = { width, height }
  }
  const { paddingLeft, paddingRight } = getComputedStyle(host)
  continuousAvailableWidth.value = host.clientWidth - parseFloat(paddingLeft) - parseFloat(paddingRight)
  pages.value = Array.from({ length: totalPages.value }, (_, i) => ({
    n: i + 1, canvas: null, text: null, spans: 0, holder: null,
  }))
  await nextTick()
  const boxes = host.querySelectorAll('.pdf-page-box')
  if (io) io.disconnect()
  io = new IntersectionObserver((entries) => {
    for (const en of entries) {
      if (en.isIntersecting) {
        const n = Number(en.target.dataset.page)
        renderOne(n, en.target, false)
      }
    }
  }, { root: host, rootMargin: '300px 0px' })
  boxes.forEach((b) => io.observe(b))
  // 先把当前页滚进来
  const cur = host.querySelector(`.pdf-page-box[data-page="${pageNo.value}"]`)
  if (cur) {
    cur.scrollIntoView({ block: 'start' })
    if (Number(pendingLocate?.page) === pageNo.value || selectedMatch?.scroll && selectedMatch.page === pageNo.value) {
      await renderOne(pageNo.value, cur, false)
      if (selectedMatch?.scroll) paintOriginalMatch(cur)
    }
  }
}

/**
 * 渲染一页：canvas + 文字层。
 * @param fixed true = 固定模式（单页/双页），false = 连续模式里的懒渲染
 */
function renderOne(n, holder, fixed) {
  if (!holder) return
  if (holder.dataset.done === '1') return revealSourceLocation(n, holder)
  if (pageRenders.has(holder)) return pageRenders.get(holder)
  const pending = drawPage(n, holder, fixed).finally(() => pageRenders.delete(holder))
  pageRenders.set(holder, pending)
  return pending
}

async function drawPage(n, holder, fixed) {
  holder.dataset.done = 'rendering'
  try {
    const currentDocument = doc
    const page = await currentDocument.getPage(n)
    if (closed || currentDocument !== doc || !holder.isConnected) return
    let s = scale.value
    if (fitWidth.value && wrap.value) {
      const base = page.getViewport({ scale: 1 })
      const avail = fixed ? wrap.value.clientWidth - 24 : continuousAvailableWidth.value
      s = Math.max(0.2, avail / (base.width * (mode.value === 'double' ? 2 : 1)))
      scale.value = s
    }
    const viewport = page.getViewport({ scale: s })
    const dpr = window.devicePixelRatio || 1
    const canvas = holder.querySelector('canvas')
    canvas.width = Math.floor(viewport.width * dpr)
    canvas.height = Math.floor(viewport.height * dpr)
    canvas.style.width = Math.floor(viewport.width) + 'px'
    canvas.style.height = Math.floor(viewport.height) + 'px'
    const ctx = canvas.getContext('2d')
    ctx.clearRect(0, 0, canvas.width, canvas.height)
    if (fixed && renderTask) {
      try { renderTask.cancel() } catch (e) { /* 已结束 */ }
    }
    const task = page.render({
      canvasContext: ctx,
      viewport,
      transform: dpr === 1 ? null : [dpr, 0, 0, dpr, 0, 0],
    })
    if (fixed) renderTask = task
    await task.promise
    const row = pages.value.find((p) => p.n === n)
    if (doc === currentDocument && holder.isConnected) {
      // PDF box coordinates use the top left of the displayed, already-rotated page.
      const physicalScale = viewport.scale * (viewport.userUnit || 1)
      cropPageDimensions.set(n, { width: viewport.width / physicalScale, height: viewport.height / physicalScale })
    }
    // 文字层：透明文字叠在 canvas 上，页面里的文本才能被选中
    const textHost = holder.querySelector('.pdf-textlayer')
    if (textHost) {
      textHost.innerHTML = ''
      // pdf.js 用 --scale-factor 定位每个 span，必须设（设错就完全选不中）
      textHost.style.setProperty('--scale-factor', String(viewport.scale))
      // Custom page containers do not inherit the official .pdfViewer .page
      // variables. Set total scale too, so selectable glyphs match the canvas.
      holder.style.setProperty('--scale-factor', String(viewport.scale))
      holder.style.setProperty('--total-scale-factor', String(viewport.scale * (viewport.userUnit || 1)))
      textHost.style.width = Math.floor(viewport.width) + 'px'
      textHost.style.height = Math.floor(viewport.height) + 'px'
      // PDF.js measures generic fonts on a canvas using the PDF's language.
      // Keep the DOM spans in the same locale, particularly for Latin identifiers
      // inside Chinese text, or the fallback fonts can have different advances.
      const textContentSource = await page.getTextContent()
      textContentSource.lang ||= textHost.ownerDocument.documentElement.lang
      textHost.lang = textContentSource.lang
      const layer = new pdfjsLib.TextLayer({
        textContentSource,
        container: textHost,
        viewport,
      })
      await layer.render()
      const spans = textHost.querySelectorAll('span').length
      if (row) row.spans = spans
      textSpans.value += spans
    }
    holder.dataset.done = '1'
    await revealSourceLocation(n, holder)
    if (selectedMatch?.page === n) paintOriginalMatch(holder)
  } catch (e) {
    holder.dataset.done = '0'
    if (!/cancel/i.test(String(e?.name || e?.message))) {
      error.value = '渲染第 ' + n + ' 页失败：' + (e?.message || e)
    }
  }
}

function clearOriginalSearch() {
  searchGeneration++
  selectedMatch = null
  searchResults = null
  searchEmptyMessage.value = ''
  paintedMatch?.clear()
  paintedMatch = null
}

async function searchOriginal(query, signal) {
  clearOriginalSearch()
  const term = query.trim()
  if (!term || !searchReady.value) return 0
  const version = searchGeneration
  const source = doc
  const current = () => !closed && !signal?.aborted && searchGeneration === version && doc === source
  const result = { groups: [], total: 0, length: term.length }
  const pattern = markdownSearchPattern(term)
  let hasText = false
  let lastYield = performance.now()
  for (let page = 1; page <= source.numPages; page++) {
    if (!current()) return 0
    let index = searchPages.get(page)
    if (!index) {
      const pdfPage = await source.getPage(page)
      if (!current()) return 0
      const content = await pdfPage.getTextContent()
      if (!current()) return 0
      index = pdfPageSearchText(content.items)
      searchPages.set(page, index)
    }
    hasText ||= !!index.text.trim()
    addMarkdownMatches(result, page, [index.text], pattern)
    if (performance.now() - lastYield > 20) {
      await new Promise(resolve => setTimeout(resolve, 0))
      if (!current()) return 0
      lastYield = performance.now()
    }
  }
  searchResults = result
  if (!hasText) searchEmptyMessage.value = '这份 PDF 没有可搜索的文字层'
  return result.total
}

function paintOriginalMatch(holder) {
  const match = selectedMatch
  if (!match || match.signal?.aborted || !holder.isConnected || holder.dataset.page !== String(match.page)) return
  paintedMatch?.clear()
  paintedMatch = null
  const textLayer = holder.querySelector('.pdf-textlayer')
  const nodes = [...textLayer.querySelectorAll('span[role="presentation"]')].map(span => span.firstChild).filter(node => node?.nodeType === 3)
  const range = markdownMatchRange({ nodes }, match.start, match.length)
  if (!range) return
  paintedMatch = highlightReaderRange(range, wrap.value)
  if (match.scroll) {
    const scroll = wrap.value, box = scroll.getBoundingClientRect(), rect = paintedMatch.range.getBoundingClientRect()
    scroll.scrollTop += rect.top - box.top - (scroll.clientHeight - rect.height) / 2
    if (rect.left < box.left || rect.right > box.right) scroll.scrollLeft += rect.left - box.left - 12
    match.scroll = false
  }
}

async function showOriginalMatch(index, signal) {
  const hit = searchResults && markdownMatchAt(searchResults, index)
  if (!hit || signal?.aborted) return
  paintedMatch?.clear()
  paintedMatch = null
  const page = hit.section
  const spaces = searchPages.get(page).spaces
  const start = pdfTextLayerOffset(spaces, hit.start)
  const end = pdfTextLayerOffset(spaces, hit.start + searchResults.length)
  const match = { page, start, length: end - start, signal, scroll: true }
  selectedMatch = match
  const boxForPage = () => wrap.value?.querySelector(`.pdf-page-box[data-page="${page}"]`)
  pageNo.value = page
  scheduleSave()
  let holder = boxForPage()
  if (!holder) await render()
  else if (holder) await renderOne(page, holder, mode.value !== 'continuous')
  if (selectedMatch !== match || signal?.aborted || !match.scroll) return
  holder = boxForPage()
  if (holder?.dataset.done === '1') paintOriginalMatch(holder)
  if (match.scroll) {
    selectedMatch = null
    throw new Error('无法定位该处 PDF 文字，请重试。')
  }
}

async function revealSourceLocation(n, holder) {
  const location = pendingLocate
  if (Number(location?.page) !== n) return
  await nextTick()
  const target = location.rect ? holder.querySelector('.source-crop-box, .pdf-source-highlight') || holder : holder
  if (pendingLocate !== location || !target?.getClientRects().length) return
  const heading = location.outlineTitle && pdfHeadingTarget(
    holder.querySelectorAll('.pdf-textlayer span[role="presentation"]'), location.outlineTitle)
  if (heading) {
    const scroll = wrap.value, box = scroll.getBoundingClientRect(), rect = heading.getBoundingClientRect()
    scroll.scrollTop += rect.top - box.top - 24
    if (rect.left < box.left || rect.right > box.right) scroll.scrollLeft += rect.left - box.left - 12
  } else target.scrollIntoView({ block: location.rect ? 'center' : 'start', inline: 'nearest' })
  pendingLocate = null
}

function jumpToOutlineEntry(entry) {
  if (!searchReady.value || !entry.page || entry.page > totalPages.value) return false
  pendingLocate = { page: entry.page, outlineTitle: entry.title }
  jump(entry.page)
  return true
}

function go(delta) {
  const step = mode.value === 'double' ? 2 : 1
  const next = Math.min(Math.max(1, pageNo.value + delta * step), totalPages.value || 1)
  if (next === pageNo.value) return false
  pageNo.value = next
  render()
  return true
}

function jump(p) {
  const n = Number(p)
  if (!Number.isFinite(n)) return
  if (loading.value) {
    pendingJump = n
    return
  }
  pageNo.value = Math.min(Math.max(1, Math.round(n)), totalPages.value || 1)
  render()
}

function zoom(delta) {
  fitWidth.value = false
  scale.value = Math.min(4, Math.max(0.25, +(scale.value + delta).toFixed(2)))
  rerenderAll()
}

function setFitWidth() {
  fitWidth.value = true
  rerenderAll()
}

function setMode(m) {
  retainVisibleSearchMatch()
  mode.value = m
  pages.value = []
  nextTick(() => render())
}

/** 缩放/适宽变化后要重画：固定模式整块重建，连续模式清掉已渲染标记让懒渲染重来 */
async function rerenderAll() {
  const host = wrap.value
  if (!host) return
  retainVisibleSearchMatch()
  host.querySelectorAll('.pdf-page-box').forEach((box) => {
    box.dataset.done = '0'
    if (mode.value === 'continuous') {
      const canvas = box.querySelector('.pdf-canvas')
      canvas?.style.removeProperty('width')
      canvas?.style.removeProperty('height')
    }
  })
  if (mode.value === 'continuous') {
    pages.value.forEach((p) => { p.spans = 0 })
    textSpans.value = 0
    nextTick(() => buildContinuous())
  } else {
    await buildFixed()
  }
  scheduleSave()
}

function retainVisibleSearchMatch() {
  if (!selectedMatch || !paintedMatch?.range.startContainer.isConnected || !wrap.value) return
  const box = wrap.value.getBoundingClientRect(), hit = paintedMatch.range.getBoundingClientRect()
  if (hit.height > 0 && hit.bottom > box.top && hit.top < box.bottom && hit.right > box.left && hit.left < box.right) {
    selectedMatch.scroll = true
    pageNo.value = selectedMatch.page
  }
}

function observeResize() {
  if (!wrap.value || resizeObserver) return
  observedWidth = wrap.value.clientWidth
  resizeObserver = new ResizeObserver(() => {
    const width = wrap.value?.clientWidth || 0
    if (!width || Math.abs(width - observedWidth) < 1) return
    observedWidth = width
    if (resizeTimer) clearTimeout(resizeTimer)
    if (fitWidth.value) resizeTimer = setTimeout(() => rerenderAll(), 100)
  })
  resizeObserver.observe(wrap.value)
}

// ------------------------------------------------------------------
// 选中翻译
// ------------------------------------------------------------------

async function translateFullPage() {
  const holder = wrap.value?.querySelector(`.pdf-page-box[data-page="${pageNo.value}"]`)
  const text = (holder?.querySelector('.pdf-textlayer')?.innerText || '').replace(/\s+\n/g, '\n').trim()
  if (!text) {
    ElMessage.warning('本页没有可提取的文字（可能是扫描件）')
    return
  }
  await translationReader.value?.translateText(text)
}

// ------------------------------------------------------------------
// 阅读位置（防抖保存）
// ------------------------------------------------------------------

function scheduleSave() {
  if (closed) return
  clearTimeout(saveTimer)
  const position = { page: pageNo.value, scale: Number(scale.value.toFixed(2)), mode: mode.value }
  emit('reading-state', props.fileId, position)
  saveTimer = setTimeout(flushReadingState, 1200)
}

function flushReadingState() {
  if (saveTimer === null) return
  clearTimeout(saveTimer)
  saveTimer = null
  fileApi.saveReading(props.fileId, {
    page: pageNo.value, scale: Number(scale.value.toFixed(2)), mode: mode.value,
  }).catch(() => { /* 保存失败不打扰阅读 */ })
}

/** 连续模式下滚动会改变"当前页"：用视口中心最近的页更新页码（页码也用于保存位置） */
function onScroll() {
  if (mode.value !== 'continuous' || !wrap.value?.clientHeight) return
  const boxes = wrap.value.querySelectorAll('.pdf-page-box')
  const mid = wrap.value.scrollTop + wrap.value.clientHeight / 3
  let cur = pageNo.value
  boxes.forEach((b) => {
    if (b.offsetTop <= mid) cur = Number(b.dataset.page)
  })
  if (cur !== pageNo.value) {
    pageNo.value = cur
    scheduleSave()
  }
}

const pageKeys = new Map([['PageDown', 1], ['ArrowRight', 1], ['PageUp', -1], ['ArrowLeft', -1]])
function onKey(event) {
  const delta = pageKeys.get(event.key)
  if (!delta || event.defaultPrevented || event.shiftKey || event.ctrlKey || event.metaKey || event.altKey) return
  if (event.target.isContentEditable || event.target.closest('input, textarea, select, button')) return
  if (go(delta)) event.preventDefault()
}

watch(() => props.src, open)
watch(() => props.sourceLocation, location => {
  pendingLocate = location?.page ? location : null
  if (location?.page) jump(location.page)
}, { immediate: true, flush: 'post' })
watch(cropPage, page => {
  if (!(page > 0)) return
  pendingLocate = props.cropSelection
  if (page !== Number(props.sourceLocation?.page)) return jump(page)
  const holder = wrap.value?.querySelector(`.pdf-page-box[data-page="${page}"]`)
  if (holder?.dataset.done === '1') revealSourceLocation(page, holder)
}, { immediate: true, flush: 'post' })
defineExpose({ jump, focusSource: () => wrap.value?.focus({ preventScroll: true }), searchReady, searchEmptyMessage,
  bookmarks, generatedOutline, generateOutline, jumpToOutlineEntry, outlineReady: searchReady, pageNo, totalPages,
  searchOriginal, showOriginalMatch, clearOriginalSearch })
onBeforeUnmount(() => {
  closed = true
  clearOriginalSearch()
  searchPages.clear()
  if (renderTask) { try { renderTask.cancel() } catch (e) { /* ignore */ } }
  if (resizeObserver) resizeObserver.disconnect()
  if (resizeTimer) clearTimeout(resizeTimer)
  if (io) io.disconnect()
  flushReadingState()
  if (doc) { try { doc.destroy() } catch (e) { /* ignore */ } }
  window.removeEventListener('pagehide', flushReadingState)
})

open()
window.addEventListener('pagehide', flushReadingState)
</script>

<template>
  <div class="pdfreader">
    <!-- 控件样式走全局 .reader-btn / .reader-toolbar：与「抽取正文」那一行共用同一套观感 -->
    <div class="reader-toolbar pdf-toolbar">
      <button type="button" class="reader-btn pdf-step" aria-label="上一页" :disabled="pageNo <= 1" @click="go(-1)">‹</button>
      <span class="pdf-page">
        <input :value="pageNo" class="pdf-input" inputmode="numeric" aria-label="PDF 页码" @change="(e) => jump(e.target.value)" />
        {{ pageLabel.replace(String(pageNo), '').trim() }}
      </span>
      <button type="button" class="reader-btn pdf-step" aria-label="下一页" :disabled="pageNo >= totalPages" @click="go(1)">›</button>
      <span class="reader-sep" />
      <button type="button" class="reader-btn pdf-step" aria-label="缩小" @click="zoom(-0.15)">−</button>
      <span class="pdf-zoom">{{ Math.round(scale * 100) }}%</span>
      <button type="button" class="reader-btn pdf-step" aria-label="放大" @click="zoom(0.15)">＋</button>
      <button type="button" class="reader-btn" :class="{ on: fitWidth }" :aria-pressed="fitWidth" @click="setFitWidth">适宽</button>
      <span class="reader-sep" />
      <button type="button" class="reader-btn" :class="{ on: mode === 'single' }" :aria-pressed="mode === 'single'" @click="setMode('single')">单页</button>
      <button type="button" class="reader-btn" :class="{ on: mode === 'double' }" :aria-pressed="mode === 'double'" @click="setMode('double')">双页</button>
      <button type="button" class="reader-btn" :class="{ on: mode === 'continuous' }" :aria-pressed="mode === 'continuous'" @click="setMode('continuous')">连续</button>
      <span class="reader-spacer" />
      <button type="button" class="reader-btn" @click="translateFullPage">翻译本页</button>
      <span class="reader-hint">选中文字查看操作 · PageUp/Down 翻页</span>
    </div>

    <ReaderTranslation ref="translationReader" :file-id="fileId" :filename="filename" :source-root="wrap" :active="active"
      :selection-marker="pdfMarker" :capabilities="translationCaps" :findable="searchReady" @find="emit('find', $event)">
    <div class="pdf-main">
      <div ref="wrap" class="pdf-canvas-wrap reader-scroll-surface" tabindex="0" role="region" aria-label="PDF 原文页面" @scroll="onScroll" @keydown="onKey">
        <div v-if="loading" class="pdf-state">正在解析 PDF…</div>
        <div v-else-if="error" class="pdf-state pdf-error">{{ error }}</div>
        <div class="pdf-pages" :class="'mode-' + mode" :style="mode === 'continuous' ? continuousPlaceholder : undefined">
          <div
            v-for="p in pages"
            :key="p.n"
            class="pdf-page-box"
            :data-page="p.n"
            :data-done="0"
          >
            <canvas class="pdf-canvas"></canvas>
            <div v-if="selectionPages?.has(p.n)" class="pdf-selection" :class="{ live: liveSelection }" aria-hidden="true">
              <i v-for="(line, index) in selectionPages.get(p.n)" :key="index"
                :style="{ left: line.left + 'px', top: line.top + 'px', width: line.width + 'px', height: line.height + 'px' }" />
            </div>
            <!-- 透明文字层：让页面里的文字可选中（pdf.js 的 textLayer 样式在全局 CSS 里） -->
            <div class="pdf-textlayer textLayer"></div>
            <SourceCropSelection
              v-if="cropPage === p.n && activeCropSelection"
              :selection="activeCropSelection" @crop-change="emit('crop-change', $event)"
            />
            <div v-else-if="regionStyle && Number(sourceLocation?.page) === p.n" class="pdf-source-highlight" :style="regionStyle" role="img" aria-label="原文定位区域"></div>
            <span class="pdf-page-no">
              {{ p.n }} / {{ totalPages }}
              <template v-if="p.spans"> · {{ p.spans }} 段文字</template>
            </span>
          </div>
        </div>
        <div v-if="rendering" class="pdf-rendering">渲染中…</div>
      </div>
    </div>
    </ReaderTranslation>
  </div>
</template>

<style scoped>
.pdfreader {
  display: flex;
  flex-direction: column;
  gap: 8px;
  height: 100%;
  min-height: 0;
}
.pdf-toolbar {
  flex: 0 0 auto;
  flex-wrap: wrap;
  max-height: min(120px, 28dvh);
  overflow: auto;
  gap: 4px;
  font-variant-numeric: tabular-nums;
}
.pdf-step { min-width: 30px; height: 30px; padding: 0; font-size: 18px; line-height: 1; }
@media (max-width: 1220px) {
  .pdf-toolbar .reader-hint { display: none; }
}
@media (max-width: 680px) {
  .pdf-toolbar { gap: 2px; padding: 4px; }
  .pdf-toolbar .reader-sep { display: none; }
  .pdf-toolbar .reader-btn { padding-inline: 6px; }
}
.pdf-page {
  color: var(--app-text-2);
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.pdf-input {
  width: 44px;
  text-align: center;
  border: 1px solid var(--app-border);
  border-radius: 6px;
  background: var(--app-bg);
  color: var(--app-text-1);
  padding: 2px 4px;
  font-size: 12.5px;
}
.pdf-zoom {
  min-width: 42px;
  text-align: center;
  color: var(--app-text-2);
}
.pdf-hint {
  font-size: 11.5px;
  color: var(--app-text-3);
}
/* 主体：目录 + 画布 */
.pdf-main {
  flex: 1 1 auto;
  min-height: 0;
  display: flex;
  gap: 8px;
}
/* 画布区 */
.pdf-canvas-wrap {
  flex: 1 1 auto;
  min-width: 0;
  min-height: 0;
  overflow: auto;
  background: color-mix(in srgb, var(--app-text-2) 14%, var(--app-bg));
  border-radius: 8px;
  padding: 12px;
  position: relative;
}
.pdf-pages {
  display: flex;
  width: max-content;
  min-width: 100%;
  gap: 12px;
  justify-content: center;
  align-items: flex-start;
}
.pdf-pages.mode-continuous {
  flex-direction: column;
  align-items: center;
}
.pdf-page-box {
  position: relative;
  isolation: isolate;
  background: #fff;
  box-shadow: 0 1px 3px rgb(19 40 42 / 13%), 0 5px 16px rgb(19 40 42 / 9%);
  flex-shrink: 0;
}
.pdf-selection {
  position: absolute;
  inset: 0;
  z-index: 2;
  overflow: hidden;
  pointer-events: none;
  user-select: none;
  mix-blend-mode: multiply;
}
.pdf-selection i {
  position: absolute;
  background: var(--pdf-selection);
  border-radius: 3px;
  /* Leave a hairline between close-set lines, even when the selection wraps. */
  transform: scaleY(.93);
}
.pdf-source-highlight {
  position: absolute;
  z-index: 4;
  box-sizing: border-box;
  border: 2px solid #0d9488;
  background: rgb(20 184 166 / 20%);
  box-shadow: 0 0 0 2px rgb(255 255 255 / 70%);
  pointer-events: none;
}
.pdf-canvas {
  display: block;
  position: relative;
  z-index: 1;
  pointer-events: none;  /* 命中测试交给上层文字层：canvas 不拦鼠标 */
}
.mode-continuous .pdf-canvas {
  width: var(--pdf-placeholder-width);
  height: var(--pdf-placeholder-height);
}
.mode-continuous .pdf-page-box:not([data-done='1']) .pdf-textlayer {
  visibility: hidden;
}
.pdf-page-no {
  position: absolute;
  left: 6px;
  bottom: 6px;
  font-size: 11px;
  color: #6b7280;
  background: rgba(255, 255, 255, 0.85);
  padding: 1px 6px;
  border-radius: 5px;
}
.pdf-state {
  color: #f3f4f6;
  font-size: 13px;
  padding: 24px;
}
.pdf-error {
  color: #fecaca;
}
.pdf-rendering {
  position: absolute;
  right: 20px;
  bottom: 20px;
  font-size: 11.5px;
  color: #f3f4f6;
  background: rgba(0, 0, 0, 0.4);
  padding: 2px 8px;
  border-radius: 6px;
}
@media (max-width: 600px) {
  .pdf-main { min-width: 0; gap: 4px; }
  .pdf-canvas-wrap { min-width: 0; padding: 6px; }
}
</style>
