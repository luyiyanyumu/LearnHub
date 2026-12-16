<script setup>
import { onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import FormatBar from './FormatBar.vue'
import { selectionLayout, selectionMenu, selectionPosition } from '../utils/noteSelection.js'

const props = defineProps({
  root: { type: Object, required: true },
  state: { type: Object, required: true },
  colors: { type: Object, required: true },
})
const emit = defineEmits(['command', 'restore'])
const tools = ref(null)
const layer = ref(null)
const placed = shallowRef(null)
const owns = node => !!(layer.value?.contains(node) || node?.closest?.('.note-selection-popover'))
let dragging = false
let frame = 0
let dismissed = false
let composing = false
let observer

function hide() {
  cancelAnimationFrame(frame)
  frame = 0
  placed.value = null
}
function dismiss() {
  dismissed = true
  hide()
}
function restore() {
  emit('restore')
  dismiss()
}
function run(key, value) {
  if (!placed.value) return
  // Formatting can leave the same text selected. Keep the controls available
  // for a second mark, but close them when a command opens another surface.
  if (key === 'link' || placed.value.layout.ai.includes(key)) dismiss()
  emit('command', key, value)
}
function selectionRoot(node) {
  const el = node?.nodeType === 1 ? node : node?.parentElement
  if (!el || !props.root.contains(el) || el.closest('.code-block-cm, pre, [contenteditable="false"], .katex')) return null
  return el.closest('.pane-editor .cm-content, .pane-preview .tiptap, .pane-preview .md-editor-preview')
}
function position() {
  frame = 0
  if (dismissed || dragging || composing || props.state.unavailable || !props.state.hasSelection) return hide()
  const focus = document.activeElement
  if (owns(focus) && placed.value) return
  const sel = window.getSelection()
  if (!sel || sel.rangeCount !== 1 || sel.isCollapsed) return hide()
  const root = selectionRoot(sel.anchorNode)
  if (!root || root !== selectionRoot(sel.focusNode) || !root.isContentEditable || !root.contains(focus)) return hide()
  const range = sel.getRangeAt(0)
  if (!range.toString().trim()) return hide()
  const scroll = root.closest('.pv-scroll, .cm-scroller')
  const bounds = (scroll || props.root).getBoundingClientRect()
  const visual = window.visualViewport
  const left = visual?.offsetLeft || 0, top = visual?.offsetTop || 0
  const width = visual?.width || document.documentElement.clientWidth
  const viewport = { left, top, right: left + width, bottom: top + (visual?.height || window.innerHeight) }
  const layout = selectionLayout(width)
  const rects = range.getClientRects()
  const first = rects[0], last = rects[rects.length - 1]
  if (!first || bounds.width <= 0 || bounds.height <= 0) return hide()
  const height = layer.value?.offsetHeight || (window.matchMedia('(pointer: coarse)').matches ? 48 : 42)
  const backward = sel.focusNode === range.startContainer && sel.focusOffset === range.startOffset
  const point = selectionPosition(first, last, viewport, bounds, layout.barWidth, height, backward)
  if (!point) return hide()
  placed.value = { layout: { ...layout, ...selectionMenu(point, first, last, viewport, height) }, style: {
    left: point.left + 'px', top: point.top + 'px', width: layout.barWidth + 'px',
  } }
}
function schedule() {
  if (!dragging && !composing && !dismissed && !frame) frame = requestAnimationFrame(position)
}
function selectionChange() {
  if (owns(document.activeElement)) return
  if (window.getSelection()?.isCollapsed) { hide(); return }
  schedule()
}
function pointerDown(event) {
  if (owns(event.target)) return
  dragging = event.button === 0 && !!selectionRoot(event.target)
  dismissed = !dragging
  hide()
}
function pointerUp() {
  if (!dragging) return
  dragging = false
  schedule()
}
function onFocus(event) {
  if (owns(event.target)) return
  if (!selectionRoot(event.target)) dismiss()
  else if (!owns(event.relatedTarget)) dismissed = false
}
function onKey(event) {
  if (event.isComposing || !placed.value || event.defaultPrevented) return
  if (event.key === 'Escape' && !tools.value?.menu && !owns(event.target)) {
    dismiss()
    event.preventDefault()
    event.stopPropagation()
  } else if (event.altKey && event.shiftKey && event.key === 'F10' && props.root.contains(event.target)) {
    event.preventDefault()
    event.stopPropagation()
    tools.value?.focus()
  }
}
function onEditorKey(event) {
  if (event.key !== 'Escape' && event.key !== 'F10' && selectionRoot(event.target)) {
    dismissed = false
    schedule()
  }
}
function startComposition() { composing = true; hide() }
function endComposition() { composing = false; schedule() }
function onScroll(event) {
  if (!owns(event.target) && placed.value) schedule()
}

watch(() => props.state, schedule)
const events = [
  [document, 'selectionchange', selectionChange], [document, 'pointerdown', pointerDown],
  [document, 'pointerup', pointerUp], [document, 'pointercancel', pointerUp],
  [document, 'focusin', onFocus], [document, 'keydown', onKey], [document, 'scroll', onScroll],
  [props.root, 'keyup', onEditorKey], [props.root, 'compositionstart', startComposition],
  [props.root, 'compositionend', endComposition], [window, 'resize', schedule],
  [window.visualViewport, 'resize', schedule], [window.visualViewport, 'scroll', schedule],
]
onMounted(() => {
  for (const [target, name, listener] of events) target?.addEventListener(name, listener, true)
  observer = new ResizeObserver(schedule)
  observer.observe(props.root)
})
onBeforeUnmount(() => {
  for (const [target, name, listener] of events) target?.removeEventListener(name, listener, true)
  observer?.disconnect()
  cancelAnimationFrame(frame)
})
</script>

<template>
  <Teleport to="body">
    <div v-if="placed" ref="layer" class="note-selection-layer" :style="placed.style">
      <FormatBar ref="tools" :state="state" :colors="colors" :floating="placed.layout" active
                 @command="run" @restore="restore" />
    </div>
  </Teleport>
</template>

<style scoped>
.note-selection-layer { position: fixed; z-index: 1050; max-width: calc(100vw - 16px); }
</style>
