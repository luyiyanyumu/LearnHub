<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, useId, watch } from 'vue'
import { Expand, Fold } from '@element-plus/icons-vue'
import { fileApi } from '../api'
import { createOriginalPreviewLoader, findOriginalReviewTarget, renderOriginalPreview } from '../utils/originalPreviewHtml'
import { readOriginalPosition, saveOriginalPosition } from '../utils/originalReadingProgress'
import { generateOriginalOutline, originalOutlineTarget } from '../utils/originalOutline.js'
import { addMarkdownMatches, markdownMatchAt, markdownMatchRange, markdownSearchPattern, markdownTextRuns } from '../utils/markdownReaderSearch.js'
import { highlightReaderRange } from '../utils/readerSearchHighlight.js'

const props = defineProps({
  fileId: { type: [Number, String], required: true },
  filename: { type: String, default: '' },
  kind: { type: String, default: '' },
  sourceLocation: { type: Object, default: null },
  active: { type: Boolean, default: true },
})
const state = ref({ loading: true, error: '', html: '', format: '', warnings: [], hasContent: false })
const loadedChapters = shallowRef([])
const paged = computed(() => loadedChapters.value.length > 0)
const pendingPage = ref(null)
const chapterFailure = shallowRef(null)
const previousPage = computed(() => neighbor(loadedChapters.value[0]?.page, -1))
const nextPage = computed(() => neighbor(loadedChapters.value.at(-1)?.page, 1))
const readerRoot = ref(null)
const scrollRoot = ref(null)
const article = ref(null)
const searchReady = computed(() => props.active && !state.value.loading && !state.value.error && (!!article.value || !state.value.hasContent))
const searchEmptyMessage = computed(() => state.value.error ? '原文加载失败，请重新加载。'
  : !state.value.loading && !paged.value && !state.value.hasContent ? '原文中没有可搜索的文字' : '')
const outlineToggle = ref(null)
const chapterList = ref(null)
const activeChapter = ref(null)
const outlineId = useId()
const chapterQuery = ref('')
const compactOutline = ref(false)
const desktopOutlineOpen = ref(true)
const compactOutlineOpen = ref(false)
const hasOutline = computed(() => state.value.format === 'epub' && state.value.chapters?.length > 1)
const bookmarks = computed(() => hasOutline.value
  ? state.value.chapters.map(({ page, title }) => ({ page, title, level: 1 })) : [])
const outlineReady = computed(() => !state.value.loading && !state.value.error && !!article.value)
const outlineOpen = computed(() => compactOutline.value ? compactOutlineOpen.value : desktopOutlineOpen.value)
const visibleChapters = computed(() => {
  const chapters = state.value.chapters || []
  const query = chapterQuery.value.trim().toLocaleLowerCase()
  return query ? chapters.filter(chapter => chapter.title.toLocaleLowerCase().includes(query)) : chapters
})
let readerResizeObserver = null
let chapterTargets = []
let chapterRequest = null
let outlineController = null
let searchChapterRequest = null
const searchTexts = new Map()
let searchController = null
let searchMatches = null
let searchHighlight = null
let pinnedTarget = null
let searchVisit = 0
let pendingAction = ''
let bookmarkFile = null
let lastPosition = null
let restore = null
let requestedOpenPage = 1
let initialImageAnchors = false
let pendingBlockId = ''
let markedElement = null
const imageLocationMessage = ref('')
let bookmarkTimer = 0
let lastScrollTop = 0
let boundaryArmed = false
const loader = createOriginalPreviewLoader({
  load: (id, options) => fileApi.originalPreview(id, options),
  onState(value) {
    state.value = value
    if (value.loading) {
      chapterQuery.value = ''
      activeChapter.value = null
      loadedChapters.value = []
      if (scrollRoot.value) scrollRoot.value.scrollTop = 0
    } else if (value.page) {
      loadedChapters.value = [{ ...value, imageAnchors: initialImageAnchors }]
      // A saved chapter may no longer be present in a replacement edition.
      if (restore?.page === requestedOpenPage && requestedOpenPage !== value.page) restore = { page: value.page, offset: 0 }
    }
  },
})

function neighbor(page, direction) {
  if (!page) return null
  const chapters = state.value.chapters || []
  const index = chapters.findIndex(chapter => chapter.page === page)
  return index >= 0 ? chapters[index + direction]?.page : null
}

function flushBookmark() {
  clearTimeout(bookmarkTimer)
  if (bookmarkFile != null && lastPosition) saveOriginalPosition(bookmarkFile, lastPosition)
}

function cancelChapterRequest() {
  chapterRequest?.abort()
  chapterRequest = null
  searchChapterRequest = null
  pendingPage.value = null
  pendingAction = ''
  pendingBlockId = ''
  chapterFailure.value = null
}

function sourcePosition(location) {
  const page = Number(location?.page)
  if (!Number.isSafeInteger(page) || page < 1) return null
  const goal = { page, offset: 0 }
  const id = /^p([1-9]\d*)-b[1-9]\d*(?:-local-scan)?$/.exec(location.blockId || '')
  if (id && Number(id[1]) === page && (props.kind === 'epub' || /\.epub$/i.test(props.filename))) {
    goal.imageBlockId = id[0].replace(/-local-scan$/, '')
    goal.reviewImage = id[0].endsWith('-local-scan') || !!location.epubImageRef
    if (/^epub:[A-Za-z0-9_-]{1,4096}$/.test(location.epubImageRef || '')) goal.imageRef = location.epubImageRef
  }
  if (location.reviewSource || location.reviewText || location.wordImageRef) {
    goal.reviewSource = true
    goal.reviewText = location.reviewText
    goal.wordImageRef = location.wordImageRef
  }
  return goal
}

function markReviewTarget(target = null) {
  if (markedElement === target) return
  markedElement?.classList.remove('original-review-image', 'original-review-text')
  markedElement = target
  markedElement?.classList.add(target.localName === 'img' ? 'original-review-image' : 'original-review-text')
}

function reload() {
  outlineController?.abort()
  clearOriginalSearch()
  searchTexts.clear()
  flushBookmark()
  cancelChapterRequest()
  bookmarkFile = props.fileId
  lastPosition = null
  boundaryArmed = false
  markReviewTarget()
  imageLocationMessage.value = ''
  restore = sourcePosition(props.sourceLocation) || readOriginalPosition(props.fileId) || { page: 1, offset: 0 }
  requestedOpenPage = restore.page
  initialImageAnchors = !!restore.imageBlockId
  const epub = props.kind === 'epub' || /\.epub$/i.test(props.filename)
  return loader.open(props.fileId, epub ? { chapter: restore.page, outline: true, imageAnchors: initialImageAnchors || undefined } : {})
}

function chapterReadingTop() {
  return (scrollRoot.value?.getBoundingClientRect().top ?? 0) + 10
}

function setOutlineOpen(open) {
  if (!open) chapterQuery.value = ''
  if (compactOutline.value) {
    compactOutlineOpen.value = open
    return
  }

  // Changing the sidebar width can wrap earlier paragraphs onto different lines.
  // Keep the part of the current element at the reading edge in view.
  const root = scrollRoot.value
  const paper = article.value
  const bounds = paper?.getBoundingClientRect()
  const anchor = root?.scrollTop && bounds
    ? document.elementFromPoint(bounds.left + bounds.width / 2, chapterReadingTop())
    : null
  const anchorBounds = anchor && anchor !== paper && paper.contains(anchor) ? anchor.getBoundingClientRect() : null
  desktopOutlineOpen.value = open
  if (!anchorBounds?.height) return

  const fraction = (chapterReadingTop() - anchorBounds.top) / anchorBounds.height
  nextTick(() => {
    if (root !== scrollRoot.value || !article.value?.contains(anchor)) return
    const resized = anchor.getBoundingClientRect()
    root.scrollTop += resized.top + resized.height * fraction - chapterReadingTop()
  })
}

function closeOutlineFromKeyboard(event) {
  if (!outlineOpen.value) return
  event.preventDefault()
  event.stopPropagation()
  setOutlineOpen(false)
  outlineToggle.value?.focus({ preventScroll: true })
}

function scrollToOriginalTarget(target) {
  const root = scrollRoot.value
  if (!root || !props.active || !target) return
  root.scrollTop += target.getBoundingClientRect().top - chapterReadingTop()
}

function positionReader() {
  const root = scrollRoot.value
  // Keep the chosen search range or outline heading at the reading edge as lazy images load.
  if (pinnedTarget && props.active && root?.clientHeight && article.value?.contains(pinnedTarget.startContainer || pinnedTarget)) {
    scrollToOriginalTarget(pinnedTarget)
    capturePosition()
    lastScrollTop = root.scrollTop
    return
  }
  if (!restore || state.value.loading || state.value.error || !root?.clientHeight || !props.active) return
  if (restore.reviewSource && ['word','markdown'].includes(state.value.format)) {
    if (!article.value) {
      if (!state.value.hasContent) imageLocationMessage.value = '原文预览中没有可定位的内容。'
      return
    }
    if (!restore.located || (markedElement && !article.value.contains(markedElement))) {
      const match = findOriginalReviewTarget(article.value, restore, state.value.format)
      markReviewTarget(match.target)
      imageLocationMessage.value = match.message || ''
      restore.located = true
    }
    scrollToOriginalTarget(markedElement)
    lastScrollTop = root.scrollTop
    return
  }
  if (!article.value) return
  const chapter = chapterTargets.find(item => item.page === restore.page)
  if (paged.value && !chapter) return
  if (restore.imageBlockId && chapter) {
    if (!loadedChapters.value.find(item => item.page === restore.page)?.imageAnchors) return
    if (!restore.located || (markedElement && !chapter.target.contains(markedElement))) {
      const section = chapter.target
      const expected = restore.imageRef ? '/api/files/' + props.fileId + '/original-preview/image/' + restore.imageRef.slice(5) : null
      let image = section.querySelector('img#original-epub-image-' + restore.imageBlockId)
      if (image && expected && image.getAttribute('src') !== expected) image = null
      if (!image && expected) {
        const matches = Array.from(section.querySelectorAll('img')).filter(node => node.getAttribute('src') === expected)
        if (matches.length === 1) image = matches[0]
      }
      markReviewTarget(image)
      if (image) image.loading = 'eager'
      else if (!restore.reviewImage) {
        restore = { page: restore.page, offset: 0 }
        return positionReader()
      } else imageLocationMessage.value = '未找到对应插图，已打开所在章节。'
      restore.located = true
    }
    // Earlier lazy images can grow after this jump. Keep the selected occurrence at the reading edge
    // until the user starts reading, without recording this temporary review jump as a bookmark.
    scrollToOriginalTarget(markedElement || chapter.target)
    lastScrollTop = root.scrollTop
    activeChapter.value = chapter.page
    return
  }
  markReviewTarget()
  const top = chapter ? root.scrollTop + chapter.target.getBoundingClientRect().top - chapterReadingTop() : 0
  const desired = Math.max(0, top + restore.offset)
  root.scrollTop = desired
  lastScrollTop = root.scrollTop
  activeChapter.value = chapter?.page ?? null
  lastPosition = { page: chapter?.page || 1, offset: restore.offset }
  // Images may still be reserving their height. Retry a clipped offset on image load.
  if (Math.abs(root.scrollTop - desired) < 2 || !article.value.querySelector('img')) restore = null
}

async function loadChapter(page, action = 'jump', goal = null, signal) {
  page = Number(page)
  if (signal?.aborted || !state.value.chapters?.some(chapter => chapter.page === page)) return
  const imageBlockId = goal?.imageBlockId || ''
  if (!signal && !searchChapterRequest && pendingPage.value === page && pendingAction === action && pendingBlockId === imageBlockId) return
  if (action !== 'jump' && pendingPage.value != null) return
  if (!signal && searchChapterRequest) searchVisit++
  cancelChapterRequest()
  boundaryArmed = false
  if (action === 'jump') {
    pinnedTarget = null
    imageLocationMessage.value = ''
  }
  const resident = loadedChapters.value.find(chapter => chapter.page === page)
  if (resident && (!imageBlockId || resident.imageAnchors)) {
    restore = goal || { page, offset: 0 }
    positionReader()
    return
  }
  if (!paged.value) return
  const request = new AbortController()
  const abort = () => request.abort()
  signal?.addEventListener('abort', abort, { once: true })
  const fileId = props.fileId
  chapterRequest = request
  if (signal) searchChapterRequest = request
  pendingPage.value = page
  pendingAction = action
  pendingBlockId = imageBlockId
  try {
    const payload = await fileApi.originalPreview(fileId, { chapter: page, outline: false, imageAnchors: imageBlockId ? true : undefined, signal: request.signal })
    if (request.signal.aborted) return
    const result = renderOriginalPreview(payload, document, fileId)
    result.imageAnchors = !!imageBlockId
    if (result.page !== page) throw new Error('收到的原文章节与请求不符，请重试。')
    const first = chapterTargets[0]
    const oldTop = action === 'prepend' ? first?.target.getBoundingClientRect().top : null
    if (resident) loadedChapters.value = loadedChapters.value.map(ch => ch.page === page ? result : ch)
    else if (page === previousPage.value) loadedChapters.value = [result, ...loadedChapters.value]
    else if (page === nextPage.value) loadedChapters.value = [...loadedChapters.value, result]
    else loadedChapters.value = [result]
    if (result.title) {
      const entry = state.value.chapters.find(chapter => chapter.page === page)
      if (entry) entry.title = result.title
    }
    restore = action === 'jump' ? goal || { page, offset: 0 } : null
    await nextTick()
    if (request.signal.aborted) return
    if (action === 'prepend' && scrollRoot.value && first && props.active) {
      scrollRoot.value.scrollTop += first.target.getBoundingClientRect().top - oldTop
      lastScrollTop = scrollRoot.value.scrollTop
    }
    positionReader()
  } catch (error) {
    if (!request.signal.aborted) chapterFailure.value = { page, action, goal, message: error?.message || '无法读取本节原文。' }
  } finally {
    signal?.removeEventListener('abort', abort)
    if (chapterRequest === request) {
      chapterRequest = null
      searchChapterRequest = null
      pendingPage.value = null
      pendingAction = ''
    }
  }
}

function clearOriginalSearch() {
  searchVisit++
  searchController?.abort()
  searchController = null
  searchMatches = null
  pinnedTarget = null
  searchHighlight?.clear()
  searchHighlight = null
  if (searchChapterRequest) cancelChapterRequest()
}

function searchBody(page) {
  return page ? article.value?.querySelector(`[data-reader-chapter="${page}"] [data-original-chapter-body]`) : article.value
}

async function chapterSearchTexts(page, signal) {
  if (searchTexts.has(page)) return searchTexts.get(page)
  let body = searchBody(page)
  if (page && !body) {
    const resident = loadedChapters.value.find(chapter => chapter.page === page)
    // A document without a browsing context never starts image downloads while indexing.
    const inert = document.implementation.createHTMLDocument('')
    let html = resident?.html
    if (html == null) {
      const fileId = props.fileId
      const payload = await fileApi.originalPreview(fileId, { chapter: page, outline: false, signal })
      signal.throwIfAborted()
      const preview = renderOriginalPreview(payload, inert, fileId)
      if (preview.page !== page) throw new Error('返回的原文章节有误，请重新查找。')
      html = preview.html
    }
    const template = inert.createElement('template')
    template.innerHTML = html
    body = template.content
  }
  const texts = body ? markdownTextRuns(body).map(run => run.text) : []
  searchTexts.set(page, texts)
  return texts
}

async function searchOriginal(query, signal) {
  clearOriginalSearch()
  const term = query.trim()
  if (!term || !searchReady.value || signal?.aborted) return 0
  const controller = new AbortController()
  searchController = controller
  const abort = () => controller.abort()
  signal?.addEventListener('abort', abort, { once: true })
  try {
    const matches = { total: 0, groups: [], length: term.length }
    const pages = paged.value ? state.value.chapters.map(chapter => chapter.page) : [0]
    const pattern = markdownSearchPattern(term)
    let started = performance.now()
    for (const page of pages) {
      const texts = await chapterSearchTexts(page, controller.signal)
      controller.signal.throwIfAborted()
      addMarkdownMatches(matches, page, texts, pattern)
      if (performance.now() - started > 12) {
        await new Promise(resolve => setTimeout(resolve, 0))
        controller.signal.throwIfAborted()
        started = performance.now()
      }
    }
    searchMatches = matches
    return matches.total
  } finally {
    signal?.removeEventListener('abort', abort)
    if (searchController === controller) searchController = null
  }
}

async function showOriginalMatch(index, signal) {
  const matches = searchMatches
  const match = matches && markdownMatchAt(matches, index)
  if (!match || signal?.aborted || !searchReady.value) return
  const visit = ++searchVisit
  if (searchChapterRequest) cancelChapterRequest()
  pinnedTarget = null
  searchHighlight?.clear()
  searchHighlight = null
  if (match.section && !searchBody(match.section)) {
    await loadChapter(match.section, 'jump', null, signal)
    await nextTick()
  }
  if (visit !== searchVisit || signal?.aborted || matches !== searchMatches || !searchReady.value) return
  const body = searchBody(match.section)
  const run = body && markdownTextRuns(body)[match.group]
  const range = run && markdownMatchRange(run, match.start, matches.length)
  if (!range) throw new Error(chapterFailure.value?.message || '无法定位原文中的匹配，请重新查找。')
  restore = null
  boundaryArmed = false
  markReviewTarget()
  imageLocationMessage.value = ''
  searchHighlight = highlightReaderRange(range, scrollRoot.value)
  pinnedTarget = searchHighlight.range
  positionReader()
}

async function generateOutline({ signal, onProgress } = {}) {
  signal?.throwIfAborted()
  if (!outlineReady.value) return []
  if (hasOutline.value) return bookmarks.value
  outlineController?.abort()
  const controller = new AbortController()
  outlineController = controller
  const abort = () => controller.abort()
  signal?.addEventListener('abort', abort, { once: true })
  try {
    return await generateOriginalOutline(article.value, { signal: controller.signal, onProgress, page: state.value.page })
  } finally {
    signal?.removeEventListener('abort', abort)
    if (outlineController === controller) outlineController = null
  }
}

function jumpToOutlineEntry(entry) {
  if (!props.active || !outlineReady.value || !scrollRoot.value?.clientHeight || !entry) return false
  if (hasOutline.value) {
    if (!bookmarks.value.some(item => item.page === entry.page)) return false
    selectChapter(entry.page)
    return true
  }
  const target = originalOutlineTarget(article.value, entry)
  if (!target) return false
  onReadingInput()
  boundaryArmed = false
  pinnedTarget = target
  positionReader()
  return true
}

function selectChapter(page) {
  chapterQuery.value = ''
  imageLocationMessage.value = ''
  loadChapter(page)
  if (compactOutline.value) {
    setOutlineOpen(false)
    outlineToggle.value?.focus({ preventScroll: true })
  }
}

function loadAtBoundary(direction) {
  const root = scrollRoot.value
  if (!paged.value || !root?.clientHeight || !props.active || !boundaryArmed || pendingPage.value || chapterFailure.value) return
  if (direction > 0 && nextPage.value && root.scrollHeight - root.clientHeight - root.scrollTop < 120) {
    loadChapter(nextPage.value, 'append')
  } else if (direction < 0 && previousPage.value && root.scrollTop < 120) {
    loadChapter(previousPage.value, 'prepend')
  }
}

function onReadingInput(direction = 0) {
  searchVisit++
  if (chapterRequest && (pendingBlockId || searchChapterRequest)) cancelChapterRequest()
  pinnedTarget = null
  markReviewTarget()
  imageLocationMessage.value = ''
  restore = null
  boundaryArmed = true
  if (direction) loadAtBoundary(direction)
}

function onReadingKey(event) {
  if (event.target !== scrollRoot.value) return
  const direction = { ArrowDown: 1, PageDown: 1, End: 1, ' ': event.shiftKey ? -1 : 1, ArrowUp: -1, PageUp: -1, Home: -1 }[event.key]
  if (direction) onReadingInput(direction)
}

function capturePosition() {
  const root = scrollRoot.value
  if (!root?.clientHeight || !props.active || !article.value || state.value.loading || restore) return
  let lo = 0, hi = chapterTargets.length
  const top = chapterReadingTop()
  while (lo < hi) {
    const mid = (lo + hi) >>> 1
    if (chapterTargets[mid].target.getBoundingClientRect().top <= top + 2) lo = mid + 1
    else hi = mid
  }
  const atEnd = root.scrollTop > 0 && root.scrollTop + root.clientHeight >= root.scrollHeight - 2
  const chapter = chapterTargets[Math.max(0, lo - 1)]
  activeChapter.value = (atEnd ? chapterTargets.at(-1) : chapter)?.page ?? null
  const offset = chapter ? Math.max(0, top - chapter.target.getBoundingClientRect().top) : root.scrollTop
  lastPosition = { page: chapter?.page || 1, offset: Math.round(offset) }
}

function onChapterScroll() {
  const root = scrollRoot.value
  if (!root || !props.active) return
  capturePosition()
  const direction = root.scrollTop - lastScrollTop
  lastScrollTop = root.scrollTop
  loadAtBoundary(direction)
  clearTimeout(bookmarkTimer)
  bookmarkTimer = setTimeout(flushBookmark, 250)
}

function onDocumentClick(event) {
  const link = event.target.closest('a[href]')
  if (!link || !article.value?.contains(link)) return
  const href = link.getAttribute('href')
  if (!href?.startsWith('#')) return
  pinnedTarget = null
  if (searchChapterRequest) {
    searchVisit++
    cancelChapterRequest()
  }
  event.preventDefault()
  // Avoid document-wide ID collisions and CSS-selector injection from a document anchor.
  let id
  try { id = decodeURIComponent(href.slice(1)) } catch { return }
  const destination = paged.value && /^original-epub-chapter-(\d+)$/.exec(id)
  if (destination) { loadChapter(Number(destination[1])); return }
  const target = Array.from(article.value.querySelectorAll('[id]')).find(node => node.id === id)
  if (state.value.format === 'epub') scrollToOriginalTarget(target)
  else target?.scrollIntoView({ block: 'start', behavior: 'smooth' })
}

watch(() => props.fileId, reload, { immediate: true })
function applyPosition() {
  if (!restore || !props.active || state.value.loading) return
  if (paged.value) {
    const loaded = loadedChapters.value.find(ch => ch.page === restore.page)
    if (!loaded || (restore.imageBlockId && !loaded.imageAnchors)) {
      if (state.value.chapters?.some(item => item.page === restore.page)) {
        loadChapter(restore.page, 'jump', restore)
        return
      }
      restore = { page: loadedChapters.value[0].page, offset: 0 }
    }
  }
  positionReader()
}

watch([loadedChapters, () => state.value.chapters, article, () => state.value.loading], ([loaded, chapters, paper]) => {
  if (loaded.length) {
    chapterTargets = Array.from(paper?.querySelectorAll('[data-reader-chapter]') || [], target => ({ page: Number(target.dataset.readerChapter), target }))
  } else {
    const anchors = new Map(Array.from(chapters?.length ? paper?.querySelectorAll('[id]') || [] : [], target => [target.id, target]))
    chapterTargets = (chapters || []).filter(chapter => anchors.has(chapter.anchor))
      .map(chapter => ({ page: chapter.page, target: anchors.get(chapter.anchor) }))
  }
  applyPosition()
}, { flush: 'post' })
watch(() => props.sourceLocation, location => {
  if (!location?.page) return
  searchVisit++
  pinnedTarget = null
  if (!state.value.loading && state.value.format === 'epub' && !state.value.chapters?.some(chapter => chapter.page === Number(location.page))) return
  if (props.active) capturePosition()
  flushBookmark()
  markReviewTarget()
  imageLocationMessage.value = ''
  cancelChapterRequest()
  boundaryArmed = false
  restore = sourcePosition(location)
  applyPosition()
}, { flush: 'post' })
watch(() => props.active, active => {
  if (!active) flushBookmark()
  else applyPosition()
}, { flush: 'post' })
watch([outlineOpen, activeChapter], () => {
  const list = chapterList.value
  if (!outlineOpen.value || !list) return
  const current = list.querySelector('[aria-current="location"]')
  if (!current) return
  const viewport = list.getBoundingClientRect()
  const bounds = current.getBoundingClientRect()
  if (bounds.top < viewport.top) list.scrollTop += bounds.top - viewport.top
  else if (bounds.bottom > viewport.bottom) list.scrollTop += bounds.bottom - viewport.bottom
}, { flush: 'post' })
onMounted(() => {
  const updateOutlineLayout = () => {
    const width = readerRoot.value?.clientWidth
    if (width) compactOutline.value = width < 700
    positionReader()
  }
  updateOutlineLayout()
  readerResizeObserver = new ResizeObserver(updateOutlineLayout)
  readerResizeObserver.observe(readerRoot.value)
  if (article.value) readerResizeObserver.observe(article.value)
  window.addEventListener('pagehide', captureAndFlush)
})
watch(article, (paper, previous) => {
  if (previous) readerResizeObserver?.unobserve(previous)
  if (paper) readerResizeObserver?.observe(paper)
}, { flush: 'post' })
function captureAndFlush() {
  capturePosition()
  flushBookmark()
}
onBeforeUnmount(() => {
  captureAndFlush()
  outlineController?.abort()
  clearOriginalSearch()
  window.removeEventListener('pagehide', captureAndFlush)
  cancelChapterRequest()
  loader.dispose()
  readerResizeObserver?.disconnect()
})
defineExpose({
  reload, searchReady, searchEmptyMessage, searchOriginal, showOriginalMatch, clearOriginalSearch,
  hasOutline, bookmarks, outlineReady, generateOutline, jumpToOutlineEntry,
})
</script>

<template>
  <div ref="readerRoot" class="original-document-view" :aria-busy="state.loading"
       :class="{ 'with-outline': hasOutline, 'compact-outline': compactOutline, 'outline-open': outlineOpen }">
    <div v-if="hasOutline" class="epub-outline" data-translation-ignore @keydown.esc="closeOutlineFromKeyboard">
      <div class="epub-outline-header">
        <button ref="outlineToggle" type="button" class="reader-btn epub-outline-toggle"
                :class="{ on: outlineOpen }" :aria-expanded="outlineOpen" :aria-controls="outlineId"
                :aria-label="outlineOpen ? '收起目录' : '展开目录'" @click="setOutlineOpen(!outlineOpen)">
          <el-icon aria-hidden="true"><Fold v-if="outlineOpen" /><Expand v-else /></el-icon>
          目录
        </button>
      </div>
      <nav v-show="outlineOpen" :id="outlineId" class="epub-outline-nav" aria-label="EPUB 目录">
        <div v-if="state.chapters.length > 8" class="epub-outline-search">
          <el-input v-model="chapterQuery" size="small" placeholder="查找章节" aria-label="查找章节" clearable />
        </div>
        <ul v-if="visibleChapters.length" ref="chapterList" class="epub-outline-list">
          <li v-for="chapter in visibleChapters" :key="chapter.page">
            <button type="button" class="epub-outline-item"
                    :aria-current="activeChapter === chapter.page ? 'location' : undefined"
                    @click="selectChapter(chapter.page)">{{ chapter.title }}</button>
          </li>
        </ul>
        <p v-else class="epub-outline-empty" role="status">没有匹配的章节。</p>
      </nav>
    </div>
    <div ref="scrollRoot" class="original-document-scroll reader-scroll-surface" tabindex="0" :aria-label="filename || '文档原文'"
         @scroll.passive="onChapterScroll" @wheel.passive="onReadingInput($event.deltaY)" @touchmove.passive="onReadingInput()"
         @pointerdown="$event.target === scrollRoot && onReadingInput()" @keydown="onReadingKey" @load.capture="positionReader" @error.capture="positionReader">
      <div v-if="state.loading" class="original-state" role="status">正在打开原文…</div>
      <div v-else-if="state.error" class="original-state original-error" role="alert">
        <p>{{ state.error }}</p>
        <button type="button" class="reader-btn" @click="reload">重新加载</button>
      </div>
      <template v-else-if="paged">
        <div v-if="previousPage" class="chapter-turn" data-translation-ignore>
          <button type="button" class="reader-btn" @click="loadChapter(previousPage)">上一节</button>
        </div>
        <article ref="article" class="original-paper original-epub" :aria-label="filename || '文档原文'" @click="onDocumentClick">
          <section v-for="chapter in loadedChapters" :key="chapter.page" :data-reader-chapter="chapter.page" :aria-label="chapter.title">
            <details v-if="chapter.warnings.length" class="original-warnings" data-translation-ignore>
              <summary>阅读说明（{{ chapter.warnings.length }}）</summary>
              <p v-for="warning in chapter.warnings" :key="warning">{{ warning }}</p>
            </details>
            <div v-if="chapter.hasContent" data-original-chapter-body v-html="chapter.html" />
            <p v-else class="original-state">本节没有可显示的正文。</p>
          </section>
        </article>
        <div v-if="nextPage" class="chapter-turn" data-translation-ignore>
          <button type="button" class="reader-btn" @click="loadChapter(nextPage)">下一节</button>
        </div>
      </template>
      <template v-else>
        <div v-if="state.warnings.length" class="original-warnings" role="status">
          <p>{{ state.warnings[0] }}</p>
          <details v-if="state.warnings.length > 1">
            <summary>阅读说明（{{ state.warnings.length - 1 }}）</summary>
            <p v-for="warning in state.warnings.slice(1)" :key="warning">{{ warning }}</p>
          </details>
        </div>
        <article v-if="state.hasContent" ref="article" class="original-paper" :class="'original-' + state.format"
                 :aria-label="filename || '文档原文'" @click="onDocumentClick" v-html="state.html" />
        <div v-else class="original-state">原文件没有可显示的正文。可以下载原文件检查内容。</div>
      </template>
    </div>
    <div v-if="pendingPage || chapterFailure || imageLocationMessage" class="chapter-status" data-translation-ignore role="status">
      <template v-if="chapterFailure">
        第 {{ chapterFailure.page }} 节加载失败。{{ chapterFailure.message }}
        <button type="button" class="reader-btn" @click="loadChapter(chapterFailure.page, chapterFailure.action, chapterFailure.goal)">重试</button>
      </template>
      <template v-else-if="pendingPage">正在读取第 {{ pendingPage }} 节…</template>
      <template v-else>{{ imageLocationMessage }}</template>
    </div>
  </div>
</template>

<style scoped>
.original-document-view {
  position: relative;
  display: grid;
  grid-template: minmax(0, 1fr) / minmax(0, 1fr);
  flex: 1 1 auto;
  height: 100%;
  min-width: 0;
  min-height: 0;
  border-radius: 8px;
  background: var(--app-bg);
}
.original-document-scroll { min-width: 0; min-height: 0; overflow: auto; padding: 24px; }
.original-document-scroll:focus-visible { outline: 2px solid var(--app-brand-deep); outline-offset: -2px; }
.chapter-turn { max-width: 860px; margin: 8px auto; text-align: center; }
.chapter-status { position: absolute; inset-inline-end: 16px; inset-block-end: 12px; max-width: calc(100% - 32px); padding: 6px 10px; background: var(--app-card); color: var(--app-text-2); border: 1px solid var(--app-border); border-radius: 6px; font-size: 13px; }
.with-outline { grid-template-columns: 76px minmax(0, 1fr); }
.with-outline.outline-open { grid-template-columns: clamp(168px, 24%, 240px) minmax(0, 1fr); }
.epub-outline {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  border-inline-end: 1px solid var(--app-border-weak);
  border-start-start-radius: 8px;
  border-end-start-radius: 8px;
  background: var(--app-card);
  user-select: none;
}
.epub-outline-header { display: flex; flex: 0 0 auto; align-items: center; padding: 6px; }
.outline-open .epub-outline-header { border-block-end: 1px solid var(--app-border-weak); }
.epub-outline-toggle { display: inline-flex; align-items: center; gap: 5px; min-height: 30px; white-space: nowrap; }
.epub-outline-toggle .el-icon { font-size: 14px; }
.epub-outline-nav { display: flex; flex-direction: column; min-height: 0; }
.epub-outline-search { flex: 0 0 auto; padding: 6px 6px 0; }
.epub-outline-empty { margin: 10px 8px; color: var(--app-text-2); font-size: 13px; }
.epub-outline-list {
  display: grid;
  min-height: 0;
  gap: 2px;
  margin: 0;
  padding: 6px;
  overflow: auto;
  overscroll-behavior: contain;
  list-style: none;
}
.epub-outline-item {
  display: block;
  width: 100%;
  min-height: 36px;
  padding: 7px 8px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--app-text-2);
  font: inherit;
  font-size: 13px;
  line-height: 1.5;
  text-align: start;
  overflow-wrap: anywhere;
  cursor: pointer;
}
.epub-outline-item:hover, .epub-outline-item[aria-current="location"] { color: var(--app-brand-deep); background: var(--app-brand-soft); }
.epub-outline-item[aria-current="location"] { font-weight: 600; }
.epub-outline button:focus-visible { outline: 2px solid var(--app-brand-deep); outline-offset: -2px; }
.with-outline.compact-outline {
  --outline-bar-height: 44px;
  grid-template: var(--outline-bar-height) minmax(0, 1fr) / minmax(0, 1fr);
}
.compact-outline .epub-outline { border-inline-end: 0; border-block-end: 1px solid var(--app-border-weak); border-end-start-radius: 0; }
.compact-outline .epub-outline-header { border-block-end: 0; }
.compact-outline .epub-outline-nav {
  position: absolute;
  z-index: 2;
  inset-block-start: var(--outline-bar-height);
  inset-inline-start: 0;
  width: min(252px, 100%);
  max-height: calc(100% - var(--outline-bar-height));
  border: 1px solid var(--app-border);
  border-radius: 0 0 8px 8px;
  background: var(--app-card);
  box-shadow: var(--shadow-md);
}
.original-state { margin: 0 auto; max-width: 860px; padding: 44px 20px; text-align: center; color: var(--app-text-2); font-size: 14px; line-height: 1.8; }
.original-error { color: var(--el-color-danger); }
.original-warnings { max-width: 860px; margin: 0 auto 14px; padding: 10px 14px; border: 1px solid var(--app-border-weak); border-radius: 7px; color: var(--app-text-2); background: var(--app-card); font-size: 12px; line-height: 1.6; }
.original-warnings p { margin: 2px 0; }
.original-warnings details { margin-top: 5px; }
.original-warnings summary { width: fit-content; cursor: pointer; color: var(--app-brand-deep); }
.original-warnings details p { margin-top: 7px; }
.original-paper { max-width: 860px; margin: 0 auto; padding: 48px 56px 64px; border: 1px solid var(--app-border-weak); border-radius: 3px; box-shadow: 0 3px 16px #0000000c; background: var(--app-card); color: var(--app-text-1); font-size: 15px; line-height: 1.85; overflow-wrap: anywhere; user-select: text; }
.original-paper :deep(> :first-child) { margin-top: 0; }
.original-paper :deep(h1), .original-paper :deep(h2), .original-paper :deep(h3), .original-paper :deep(h4), .original-paper :deep(h5), .original-paper :deep(h6) { line-height: 1.4; margin: 1.5em 0 .65em; font-weight: 650; scroll-margin-top: 20px; }
.original-paper :deep(h1) { font-size: 2em; }
.original-paper :deep(h2) { font-size: 1.5em; }
.original-paper :deep(h3) { font-size: 1.25em; }
.original-paper :deep(h4) { font-size: 1.1em; }
.original-paper :deep(p) { margin: .85em 0; }
.original-paper :deep(a) { color: var(--app-brand-deep); text-decoration: underline; text-underline-offset: 3px; }
.original-paper :deep(img) { max-width: 100%; height: auto; }
.original-paper :deep(.original-review-image), .original-paper :deep(.original-review-text) { outline: 2px solid var(--app-brand); outline-offset: 3px; }
.original-paper :deep(table) { border-collapse: collapse; max-width: 100%; margin: 1.1em 0; }
.original-paper :deep(th), .original-paper :deep(td) { border: 1px solid var(--app-border); padding: 7px 12px; vertical-align: top; }
.original-paper :deep(th) { background: color-mix(in srgb, var(--app-text-1) 5%, transparent); font-weight: 600; }
.original-paper :deep(ul), .original-paper :deep(ol) { padding-left: 1.8em; }
.original-paper :deep(li) { margin: .3em 0; }
.original-paper :deep(blockquote) { margin: 1.2em 0; padding: .2em 1em; border-left: 3px solid var(--app-border); color: var(--app-text-2); background: var(--app-bg); }
.original-paper :deep(hr) { border: 0; border-top: 1px solid var(--app-border); margin: 2em 0; }
.original-paper :deep(code) { font: .88em/1.6 ui-monospace, Consolas, monospace; padding: .1em .3em; background: var(--app-bg); border-radius: 3px; }
.original-paper :deep(pre) { padding: 14px 16px; overflow-x: auto; white-space: pre; border: 1px solid var(--app-border-weak); border-radius: 7px; background: var(--app-bg); }
.original-paper :deep(pre code) { padding: 0; background: transparent; }
.original-paper :deep(.hljs-keyword), .original-paper :deep(.hljs-selector-tag) { color: #b65da3; }
.original-paper :deep(.hljs-string), .original-paper :deep(.hljs-attr) { color: var(--app-brand-deep); }
.original-paper :deep(.hljs-comment) { color: var(--app-text-3); }
.original-paper :deep(.hljs-number), .original-paper :deep(.hljs-literal) { color: #b87837; }
.original-paper :deep(.original-math-block) { display: block; text-align: center; overflow-x: auto; margin: 1em 0; }
.original-paper :deep(math) { font-size: 1.1em; }
.original-paper :deep(.original-math-error) { color: var(--el-color-warning); white-space: pre-wrap; }
.original-paper :deep(.original-image-blocked) { display: inline-block; padding: 6px 10px; border: 1px dashed var(--app-border); border-radius: 4px; color: var(--app-text-3); font-size: 12px; }
.original-paper :deep(.word-footnote), .original-paper :deep(.word-comment), .original-paper :deep(.word-endnote), .original-paper :deep(.word-notes), .original-paper :deep(.word-comments) { padding: 8px 12px; margin: 12px 0; border-left: 2px solid var(--app-border); color: var(--app-text-2); font-size: 12px; }
.original-paper :deep(.word-formula), .original-paper :deep(.word-equation) { font-family: Cambria, 'Times New Roman', serif; white-space: pre-wrap; }
.original-markdown :deep(table) { display: block; overflow-x: auto; }
:global(html.dark .original-paper [style*="color: #000000;"]), :global(html.dark .original-paper [style$="color: #000000"]), :global(html.dark .original-paper [style*="color: #000;"]), :global(html.dark .original-paper [style$="color: #000"]), :global(html.dark .original-paper [style*="color: black"]), :global(html.dark .original-paper [style*="color: rgb(0, 0, 0)"]) { color: var(--app-text-1) !important; }
@media (max-width: 800px) { .original-document-scroll { padding: 12px; } .original-paper { padding: 28px 24px 40px; } }
@media (max-width: 480px) { .original-document-scroll { padding: 6px; } .original-paper { padding: 22px 16px 32px; font-size: 14px; } }
</style>
