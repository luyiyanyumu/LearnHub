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
let lastReadingPosition = null
let anchorsBySection = new WeakMap()
const [openingFirst, openingLast] = openingWindow(pendingRestore)
const first = ref(openingFirst)
const last = ref(openingLast)
const pinned = ref([])
const heights = shallowRef(new Map())
const rendered = new Map()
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
  const top = viewportTop(scroller)
  const section = visibleSection(top, scroller.clientHeight)
  if (section) lastReadingPosition = readingPosition(section, top)
  return lastReadingPosition
}

function reportReadingPosition(section, top) {
  if (!props.rememberPosition || !section) return
  const position = readingPosition(section, top)
  if (lastReadingPosition?.sectionIndex === position.sectionIndex
    && lastReadingPosition.anchorId === position.anchorId && lastReadingPosition.offset === position.offset) return
  lastReadingPosition = position
  emit('reading-position', position)
}

async function restoreReadingPosition(scroller) {
  const position = pendingRestore
  const token = generation
  // Apply the initial measurements before scrolling so the leading spacer cannot move the bookmark.
  if (measure(scroller.clientWidth)) await nextTick()
  if (token !== generation || !props.active) return false
  const section = sectionNode(position.sectionIndex)
  if (!section) return false
  const anchor = position.anchorId && sourcePageAnchors(section).find(item => item.id === position.anchorId)
  const offset = position.anchorId && !anchor ? 0 : position.offset
  const destination = Math.min((anchor?.node ?? section).getBoundingClientRect().top + offset, section.getBoundingClientRect().bottom - 1)
  pendingRestore = null
  scroller.scrollTop += destination - viewportTop(scroller)
  return true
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
  if (pendingRestore && !await restoreReadingPosition(scroller)) return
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

async function jumpToSection(index, anchorId) {
  const scroller = root.value
  if (!scroller || !props.active || !Number.isInteger(index) || index < 0 || index >= props.sectionCount) return false
  const token = ++generation
  jumping = true
  pendingRestore = null
  first.value = Math.max(0, index - 1)
  last.value = Math.min(props.sectionCount, index + 2)
  await nextTick()
  if (token !== generation) return false
  const section = sectionNode(index)
  const target = anchorId ? [...(section?.querySelectorAll('[id]') ?? [])].find(element => element.id === anchorId) : section
  jumping = false
  if (target && props.active) {
    scroller.scrollTop += target.getBoundingClientRect().top - viewportTop(scroller)
    target.focus({ preventScroll: true })
    report(index)
  }
  schedule()
  return !!target && props.active
}

defineExpose({ captureReadingPosition, jumpToSection })

watch([() => props.contentKey, () => props.sectionCount], () => {
  generation++
  jumping = false
  reported = -1
  pendingRestore = restorablePosition()
  lastReadingPosition = null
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
  <div ref="root" class="markdown-continuous" role="region" tabindex="0" @scroll.passive="schedule" @keydown.self="scrollToEnd" @focusin="schedule" @focusout="schedule">
    <div ref="track">
      <template v-for="row in rows" :key="row.key">
        <article v-if="row.content" class="structured-markdown markdown-continuous-section" tabindex="-1"
          :data-md-scroll-section="row.index" :data-cleaning-candidate="candidate ? '' : null">
          <p v-if="row.content.errors?.length || row.content.blockedImages" class="markdown-continuous-warning" data-translation-ignore>
            部分公式或图片需核对，已保留源码和原文入口。<template v-for="error in row.content.errors" :key="error"> {{ error }}</template>
          </p>
          <div v-html="row.content.html"></div>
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
.markdown-continuous-warning { color: var(--app-text-2); background: var(--app-bg); white-space: pre-wrap; }
</style>
