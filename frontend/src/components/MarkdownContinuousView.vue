<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, triggerRef, watch } from 'vue'

const props = defineProps({
  sectionCount: { type: Number, required: true },
  renderSection: { type: Function, required: true },
  contentKey: { default: null },
  active: { type: Boolean, default: true },
  candidate: { type: Boolean, default: false },
  rememberPosition: { type: Boolean, default: false },
  initialPosition: { type: Object, default: null },
})
const emit = defineEmits(['visible-section', 'reading-position'])

function restorablePosition() {
  const position = props.rememberPosition && props.initialPosition
  return position && Number.isInteger(position.sectionIndex) && position.sectionIndex >= 0
    && position.sectionIndex < props.sectionCount && Number.isFinite(position.offset) ? position : null
}

function openingWindow(position) {
  if (!position || position.sectionIndex === 0 && position.offset <= 0) return [0, props.sectionCount ? 1 : 0]
  return [Math.max(0, position.sectionIndex - 1), Math.min(props.sectionCount, position.sectionIndex + 2)]
}

const root = ref(null)
const track = ref(null)
let pendingRestore = restorablePosition()
let restoredPosition = null
let restoredScrollTop = 0
let locationTarget = null
let searchRange = null
let lastReadingPosition = null
let anchorsBySection = new WeakMap()
const [openingFirst, openingLast] = openingWindow(pendingRestore)
const first = ref(openingFirst)
const last = ref(openingLast)
const pinned = ref([])
const heights = shallowRef(new Map())
const rendered = new Map()
const reviewRendering = shallowRef(null)
let estimate = 1200
let measuredWidth = 0
let frame = null
let observer
let generation = 0
let jumping = false
let reported = -1

const offsets = computed(() => {
  // Reserve the full scrollbar range while keeping Markdown rendering local to the viewport.
  const measured = heights.value
  const values = [0]
  for (let index = 0; index < props.sectionCount; index++) values.push(values[index] + (measured.get(index) ?? estimate))
  return values
})

function sectionAt(pixel) {
  let low = 0, high = props.sectionCount - 1
  while (low < high) {
    const middle = Math.floor((low + high) / 2)
    if (offsets.value[middle + 1] <= pixel) low = middle + 1
    else high = middle
  }
  return low
}

function sectionContent(index) {
  if (reviewRendering.value?.index === index) return reviewRendering.value.content
  const value = rendered.get(index) ?? props.renderSection(index)
  rendered.delete(index)
  rendered.set(index, value)
  if (rendered.size > 12) rendered.delete(rendered.keys().next().value)
  return value
}

const rows = computed(() => {
  const indices = new Set(pinned.value)
  for (let index = first.value; index < last.value; index++) indices.add(index)
  const result = []
  let cursor = 0
  for (const index of [...indices].sort((a, b) => a - b)) {
    if (index > cursor) result.push({ key: `gap-${cursor}`, height: offsets.value[index] - offsets.value[cursor] })
    result.push({ key: index, index, content: sectionContent(index) })
    cursor = index + 1
  }
  if (cursor < props.sectionCount) result.push({ key: `gap-${cursor}`, height: offsets.value[props.sectionCount] - offsets.value[cursor] })
  return result
})

function sectionNodes() {
  return track.value?.querySelectorAll('[data-md-scroll-section]') ?? []
}

function sectionNode(index) {
  return track.value?.querySelector(`[data-md-scroll-section="${index}"]`)
}

function viewportTop(scroller) {
  return scroller.getBoundingClientRect().top + scroller.clientTop
}

function visibleSection(top, height) {
  return [...sectionNodes()].find(node => {
    const bounds = node.getBoundingClientRect()
    return bounds.bottom > top && bounds.top < top + height
  })
}

function sourcePageAnchors(section) {
  let anchors = anchorsBySection.get(section)
  if (!anchors) {
    anchors = Array.from(section.querySelectorAll('button[data-source-page]'), node => ({
      id: `source-page-${node.dataset.sourcePage}`, node,
    }))
    anchorsBySection.set(section, anchors)
  }
  return anchors
}

function readingPosition(section, top) {
  const anchors = sourcePageAnchors(section)
  let lower = 0, upper = anchors.length
  while (lower < upper) {
    const middle = Math.floor((lower + upper) / 2)
    if (anchors[middle].node.getBoundingClientRect().top <= top) lower = middle + 1
    else upper = middle
  }
  const anchor = anchors[lower - 1]
  return {
    sectionIndex: Number(section.dataset.mdScrollSection),
    anchorId: anchor?.id ?? null,
    offset: Math.round(top - (anchor?.node ?? section).getBoundingClientRect().top),
  }
}

function captureReadingPosition(contentKey = props.contentKey) {
  if (contentKey !== props.contentKey || !props.rememberPosition || pendingRestore || jumping) return null
  const scroller = root.value
  if (!props.active || !scroller?.clientHeight) return lastReadingPosition
  releaseIfScrolled(scroller)
  if (restoredPosition) return restoredPosition
  const top = viewportTop(scroller)
  const section = visibleSection(top, scroller.clientHeight)
  if (section) lastReadingPosition = readingPosition(section, top)
  return lastReadingPosition
}

function reportReadingPosition(section, top) {
  if (!props.rememberPosition || !section) return
  const position = restoredPosition || readingPosition(section, top)
  if (lastReadingPosition?.sectionIndex === position.sectionIndex
    && lastReadingPosition.anchorId === position.anchorId && lastReadingPosition.offset === position.offset) return
  lastReadingPosition = position
  emit('reading-position', position)
}

async function restoreReadingPosition(scroller) {
  const position = pendingRestore || restoredPosition
  const token = generation
  // Apply the initial measurements before scrolling so the leading spacer cannot move the bookmark.
  if (measure(scroller.clientWidth)) await nextTick()
  if (token !== generation || !props.active || position !== (pendingRestore || restoredPosition)) return false
  const section = sectionNode(position.sectionIndex)
  if (!section) return false
  const anchor = position.anchorId && sourcePageAnchors(section).find(item => item.id === position.anchorId)
  const offset = position.anchorId && !anchor ? 0 : position.offset
  if (locationTarget && !section.contains(locationTarget)) {
    locationTarget.removeAttribute('data-current-md-location')
    locationTarget = null
  }
  if (searchRange && !section.contains(searchRange.startContainer)) searchRange = null
  const destination = searchRange?.getBoundingClientRect().top ?? locationTarget?.getBoundingClientRect().top
    ?? Math.min((anchor?.node ?? section).getBoundingClientRect().top + offset, section.getBoundingClientRect().bottom - 1)
  const distance = destination - viewportTop(scroller)
  if (Math.abs(distance) > 0.5) scroller.scrollTop += distance
  restoredScrollTop = scroller.scrollTop
  restoredPosition = locationTarget || searchRange ? readingPosition(section, viewportTop(scroller)) : { sectionIndex: position.sectionIndex, anchorId: anchor?.id ?? null, offset }
  pendingRestore = null
  return true
}

// The preceding virtual section can grow as its images decode. Keep using the saved
// source anchor until the reader scrolls; an intermediate layout must never become a bookmark.
function releaseRestore() {
  searchRange = null
  pendingRestore = null
  restoredPosition = null
  locationTarget?.removeAttribute('data-current-md-location')
  locationTarget = null
}

function releaseIfScrolled(scroller) {
  if (!restoredPosition) return
  const expected = Math.min(restoredScrollTop, Math.max(0, scroller.scrollHeight - scroller.clientHeight))
  // Scrollbar drags, assistive technology, and programmatic navigation can scroll without a wheel event.
  if (Math.abs(scroller.scrollTop - expected) > 1) releaseRestore()
}

function onReadingKey(event) {
  if (['ArrowDown', 'ArrowUp', 'PageDown', 'PageUp', 'Home', 'End', ' ', 'Tab'].includes(event.key)) releaseRestore()
  if (event.target === root.value) scrollToEnd(event)
}

function sectionIndex(node) {
  const element = node?.nodeType === 1 ? node : node?.parentElement
  const section = element?.closest('[data-md-scroll-section]')
  return section && track.value?.contains(section) ? Number(section.dataset.mdScrollSection) : null
}

function selectedSections() {
  const keep = new Set()
  const focused = sectionIndex(root.value.ownerDocument.activeElement)
  if (focused != null) keep.add(focused)
  const selection = root.value.ownerDocument.getSelection?.()
  if (selection && !selection.isCollapsed) {
    const start = sectionIndex(selection.anchorNode), end = sectionIndex(selection.focusNode)
    if (start != null && end != null) {
      const lower = Math.min(start, end), upper = Math.max(start, end)
      // Never remove mounted content from an active selection. A long range need not mount unseen sections.
      for (const node of sectionNodes()) {
        const index = Number(node.dataset.mdScrollSection)
        if (index >= lower && index <= upper) keep.add(index)
      }
    }
  }
  return [...keep].sort((a, b) => a - b)
}

function measure(width) {
  const measured = heights.value
  let changed = false
  if (width !== measuredWidth) {
    changed = measured.size > 0
    measured.clear()
    measuredWidth = width
  }
  for (const node of sectionNodes()) {
    const index = Number(node.dataset.mdScrollSection)
    const height = node.getBoundingClientRect().height
    if (height <= 0 || measured.get(index) === height) continue
    if (!measured.size) estimate = Math.max(root.value.clientHeight, height)
    measured.set(index, height)
    changed = true
  }
  if (changed) triggerRef(heights)
  return changed
}

function contentTop(scroller) {
  return track.value.getBoundingClientRect().top - scroller.getBoundingClientRect().top - scroller.clientTop + scroller.scrollTop
}

function report(index) {
  if (index === reported) return
  reported = index
  emit('visible-section', index)
}

async function updateViewport() {
  frame = null
  const scroller = root.value
  if (!props.active || jumping || !scroller?.clientHeight || props.sectionCount === 0) return
  const token = generation
  releaseIfScrolled(scroller)
  if ((pendingRestore || restoredPosition) && !await restoreReadingPosition(scroller)) return
  const top = viewportTop(scroller)
  const scrollTop = scroller.scrollTop
  const reachedEnd = scrollTop > 0 && scroller.scrollHeight - scroller.clientHeight - scrollTop <= 1
  const origin = contentTop(scroller)
  const pixel = Math.max(0, scrollTop - origin)
  const anchor = visibleSection(top, scroller.clientHeight)
  const index = anchor ? Number(anchor.dataset.mdScrollSection) : sectionAt(pixel)
  const relative = anchor ? anchor.getBoundingClientRect().top - top : offsets.value[index] - pixel
  const estimatedHeight = offsets.value[index + 1] - offsets.value[index]
  const changed = measure(scroller.clientWidth)
  const bottom = offsets.value[index] - relative + scroller.clientHeight
  const from = Math.max(0, index - 1)
  const to = reachedEnd ? props.sectionCount : Math.min(props.sectionCount, Math.max(index + 2, sectionAt(bottom) + 2))
  const keep = selectedSections()
  const moves = from !== first.value || to !== last.value || keep.join(',') !== pinned.value.join(',')
  if (moves) {
    first.value = from
    last.value = to
    pinned.value = keep
  }
  report(index)
  reportReadingPosition(anchor, top)
  if (!moves && !changed) return
  await nextTick()
  if (token !== generation || !props.active || jumping) return
  schedule()
  // The next measurements restore the original anchor after the spacer changes.
  if (restoredPosition) return
  const maxScrollTop = Math.max(0, scroller.scrollHeight - scroller.clientHeight)
  if (Math.abs(scroller.scrollTop - Math.min(scrollTop, maxScrollTop)) > 1) return
  if (reachedEnd) {
    scroller.scrollTop = maxScrollTop
    return
  }
  const current = sectionNode(index)
  if (!current) return
  const bounds = current.getBoundingClientRect()
  // A far scrollbar jump starts inside a spacer. Map that location into the real section.
  const offset = !anchor && relative < 0 ? relative * bounds.height / estimatedHeight : relative
  scroller.scrollTop += bounds.top - top - offset
}

function schedule() {
  if (!props.active || frame != null || typeof requestAnimationFrame !== 'function') return
  frame = requestAnimationFrame(updateViewport)
}

function scrollToEnd(event) {
  if (event.key !== 'End' || event.shiftKey || event.altKey || props.sectionCount < 2 || !props.active) return
  // Native animated End can stop at the old estimated height after the final section mounts.
  event.preventDefault()
  const scroller = event.currentTarget
  scroller.scrollTop = scroller.scrollHeight - scroller.clientHeight
  schedule()
}

async function jumpToTarget(index, locate, location = null) {
  const scroller = root.value
  if (!scroller || !props.active || !Number.isInteger(index) || index < 0 || index >= props.sectionCount) return false
  const token = ++generation
  jumping = true
  releaseRestore()
  if (location) {
    // Only the explicitly requested section gets a verified range marker.
    reviewRendering.value = { index, content: props.renderSection(index, location) }
    anchorsBySection = new WeakMap()
  }
  first.value = Math.max(0, index - 1)
  last.value = Math.min(props.sectionCount, index + 2)
  await nextTick()
  if (token !== generation) return false
  measure(scroller.clientWidth)
  await nextTick()
  if (token !== generation) return false
  const section = sectionNode(index)
  const match = props.active && section && locate(section)
  jumping = false
  if (match) {
    const { target } = match
    scroller.scrollTop += target.getBoundingClientRect().top - viewportTop(scroller)
    if (match.range) target.setAttribute('tabindex', '-1')
    if (match.kind !== 'search' && !match.outline) target.focus({ preventScroll: true })
    if (location || match.outline) {
      locationTarget = target
      locationTarget.setAttribute('data-current-md-location', '')
    }
    if (match.kind === 'search') searchRange = target
    if (locationTarget || searchRange) {
      restoredScrollTop = scroller.scrollTop
      restoredPosition = readingPosition(section, viewportTop(scroller))
    }
    report(index)
  }
  schedule()
  return match?.kind || false
}

function searchSection(index) {
  const mounted = sectionNode(index)?.querySelector('[data-md-body]')
  if (mounted) return mounted
  // Template content is inert; indexing offscreen sections never loads their images.
  const template = root.value.ownerDocument.createElement('template')
  template.innerHTML = (rendered.get(index) ?? props.renderSection(index)).html
  return template.content
}

function jumpToSearchMatch(index, locateRange) {
  return jumpToTarget(index, section => {
    const range = locateRange(section.querySelector('[data-md-body]'))
    return range && { target: range, kind: 'search' }
  })
}

function jumpToOutlineEntry(entry) {
  return jumpToTarget(entry?.section, section => {
    // IDs repeat across virtual sections. Keep all lookups local and avoid
    // interpolating title or bookmark text into a selector.
    const body = section.querySelector('[data-md-body]')
    if (entry.anchorId) {
      const target = [...body.querySelectorAll('h1,h2,h3,h4,h5,h6')].find(node => node.id === entry.anchorId)
      if (target) return { target, kind: 'heading', outline: true }
    }
    if (Number.isInteger(entry.paragraph) && entry.title) {
      const paragraphs = body.querySelectorAll('p')
      let target = paragraphs[entry.paragraph]
      const title = entry.title.replace(/\s+/g, ' ').trim()
      const matches = node => node?.textContent?.replace(/\s+/g, ' ').trim() === title
      // The structured renderer can turn unsupported raw HTML into an extra
      // paragraph. Recover by text only if the title is unique in this section.
      if (!matches(target)) {
        const alternatives = [...paragraphs].filter(matches)
        if (alternatives.length === 1) target = alternatives[0]
      }
      if (target) return { target, kind: 'heading', outline: true }
    }
    if (!Number.isSafeInteger(entry.page) || entry.page < 1) return null
    const markers = sourcePageAnchors(section).filter(item => item.id === `source-page-${entry.page}`)
    return markers.length === 1 && { target: markers[0].node, kind: 'page', outline: true }
  })
}

function jumpToSection(index, anchorId) {
  return jumpToTarget(index, section => {
    const target = anchorId ? [...section.querySelectorAll('[id]')].find(element => element.id === anchorId) : section
    return target && { target, kind: true }
  })
}

function jumpToReviewBlock(index, location) {
  const artifact = props.contentKey
  if (!location?.sourceRevision || !location.artifactRevision || artifact?.sourceSha256 !== location.sourceRevision
    || artifact.artifactRevision !== location.artifactRevision || !Number.isSafeInteger(location.page) || location.page < 1
    || typeof location.blockId !== 'string' || !location.blockId) return Promise.resolve(false)
  const pages = artifact.pages?.filter(page => Number(page.page) === location.page) || []
  if (pages.length !== 1) return Promise.resolve(false)
  const blocks = pages[0].blocks?.filter(block => block.id === location.blockId && Number(block.page ?? location.page) === location.page) || []
  return jumpToTarget(index, section => {
    if (artifact !== props.contentKey) return null
    const sameSource = node => node.dataset.sourceRevision === location.sourceRevision
    if (blocks.length === 1) {
      const reviews = [...section.querySelectorAll('button[data-review-block]')].filter(node => sameSource(node)
        && node.dataset.reviewPage === String(location.page) && node.dataset.reviewBlock === location.blockId)
      if (reviews.length === 1) return { kind: 'block', target: reviews[0] }
      const ranges = [...section.querySelectorAll('[data-md-range-block]')].filter(node => sameSource(node)
        && node.dataset.mdRangePage === String(location.page) && node.dataset.mdRangeBlock === location.blockId)
      if (ranges.length === 1 && ranges[0].nextElementSibling)
        return { kind: 'block', target: ranges[0].nextElementSibling, range: true }
      if (!reviews.length && blocks[0].type === 'code') {
        const sources = [...section.querySelectorAll('button[data-code-source-block]')].filter(node => sameSource(node)
          && node.dataset.codeSourcePage === String(location.page) && node.dataset.codeSourceBlock === location.blockId)
        if (sources.length === 1) return { kind: 'block', target: sources[0] }
      }
    }
    const markers = sourcePageAnchors(section).filter(({ node }) => sameSource(node) && node.dataset.sourcePage === String(location.page))
    return markers.length === 1 && { kind: 'page', target: markers[0].node }
  }, location)
}

defineExpose({ captureReadingPosition, jumpToSection, jumpToReviewBlock, searchSection, jumpToSearchMatch, jumpToOutlineEntry })

watch([() => props.contentKey, () => props.sectionCount], () => {
  generation++
  jumping = false
  reported = -1
  releaseRestore()
  pendingRestore = restorablePosition()
  lastReadingPosition = null
  reviewRendering.value = null
  anchorsBySection = new WeakMap()
  const [start, end] = openingWindow(pendingRestore)
  first.value = start
  last.value = end
  pinned.value = []
  heights.value = new Map()
  rendered.clear()
  estimate = 1200
  const token = generation
  nextTick(() => {
    if (token !== generation) return
    if (root.value) root.value.scrollTop = 0
    schedule()
  })
})
watch(() => props.active, () => nextTick(schedule))

onMounted(() => {
  if (!root.value || !track.value) return
  if (typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(schedule)
    observer.observe(root.value)
    observer.observe(track.value)
  }
  root.value.ownerDocument.addEventListener('selectionchange', schedule)
  schedule()
})
onBeforeUnmount(() => {
  generation++
  if (frame != null) cancelAnimationFrame(frame)
  observer?.disconnect()
  root.value?.ownerDocument.removeEventListener('selectionchange', schedule)
})
</script>

<template>
  <div ref="root" class="markdown-continuous reader-scroll-surface" role="region" tabindex="0" @scroll.passive="schedule"
    @wheel.passive="releaseRestore" @pointerdown.capture="releaseRestore" @touchstart.passive="releaseRestore" @keydown="onReadingKey"
    @load.capture="schedule" @error.capture="schedule" @focusin="schedule" @focusout="schedule">
    <div ref="track">
      <template v-for="row in rows" :key="row.key">
        <article v-if="row.content" class="structured-markdown markdown-continuous-section" tabindex="-1"
          :data-md-scroll-section="row.index" :data-cleaning-candidate="candidate ? '' : null">
          <p v-if="row.content.errors?.length || row.content.blockedImages" class="markdown-continuous-warning" data-translation-ignore>
            部分公式或图片需核对，已保留源码和原文入口。<template v-for="error in row.content.errors" :key="error"> {{ error }}</template>
          </p>
          <div data-md-body v-html="row.content.html"></div>
        </article>
        <div v-else class="markdown-continuous-spacer" :style="{ height: `${row.height}px` }" aria-hidden="true" data-translation-ignore></div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.markdown-continuous { overflow-y: auto; overflow-anchor: none; min-height: 0; }
.markdown-continuous-section { display: flow-root; overflow-wrap: anywhere; }
.markdown-continuous-spacer { transition: none !important; }
.markdown-continuous :deep([data-current-md-location]) { outline: 2px solid var(--app-brand); outline-offset: -2px; }
.markdown-continuous-warning { color: var(--app-text-2); background: var(--app-bg); white-space: pre-wrap; }
</style>
