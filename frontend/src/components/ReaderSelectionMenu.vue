<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ChatDotRound, CopyDocument, DocumentCopy, Reading, Search } from '@element-plus/icons-vue'
import { selectedReaderText } from '../utils/readerTranslation.js'
import { readerQuote } from '../utils/readerQuote.js'
import ReaderSpeechButton from './ReaderSpeechButton.vue'

const props = defineProps({
  sourceRoot: Object,
  filename: String,
  chapter: Boolean,
  findable: Boolean,
  locked: Boolean,
})
const emit = defineEmits(['translate', 'copy', 'find'])
const menu = ref(null)
const picked = shallowRef(null)
const position = ref(null)
const root = () => props.sourceRoot?.$el || props.sourceRoot
let timer, dragging = false
function dismiss() {
  clearTimeout(timer)
  picked.value = null
  position.value = null
}

async function capture() {
  const source = root()
  const selection = window.getSelection()
  if (!source?.getClientRects().length || !source.contains(selection?.anchorNode)
      || document.activeElement?.matches('input,textarea,[contenteditable=true]')) return dismiss()
  const text = selectedReaderText(selection, source)
  if (!text) return dismiss()
  const range = selection.getRangeAt(0)
  const box = range.getBoundingClientRect()
  if (!box.height || !box.width) return dismiss()
  const element = range.startContainer.nodeType === 1 ? range.startContainer : range.startContainer.parentElement
  const surface = element?.closest('.reader-scroll-surface')
  const snapshot = { text, quote: readerQuote(selection, text, props), surface }
  picked.value = snapshot
  await nextTick()
  if (picked.value !== snapshot || !menu.value) return
  // Use coordinates local to the reading pane. Do not cover the adjacent
  // translation panel or drift outside a narrow, split-screen reader.
  const frame = menu.value.offsetParent?.getBoundingClientRect()
  if (!frame?.height || box.bottom <= frame.top || box.top >= frame.bottom) return dismiss()
  const { offsetWidth: width, offsetHeight: height } = menu.value
  const center = (Math.max(box.left, frame.left) + Math.min(box.right, frame.right)) / 2
  const left = Math.max(4, Math.min(center - frame.left - width / 2, frame.width - width - 4))
  const bounds = surface?.getBoundingClientRect() || frame
  const minTop = Math.max(0, bounds.top - frame.top) + 4
  const maxTop = Math.min(frame.bottom, bounds.bottom) - frame.top - height - 4
  const above = box.top - frame.top - height - 8
  const below = box.bottom - frame.top + 8
  const top = above >= minTop ? above : below <= maxTop ? below : Math.max(4, Math.min(above, frame.height - height - 4))
  position.value = { left: left + 'px', top: top + 'px' }
}
function pointerDown(event) {
  if (menu.value?.contains(event.target)) return
  dismiss()
  dragging = event.button === 0 && root()?.contains(event.target)
}
function pointerUp() {
  if (!dragging) return
  dragging = false
  clearTimeout(timer)
  timer = setTimeout(capture, 0)
}
function selectionChanged() {
  // Keyboard selection and mobile selection handles may have no pointerup.
  if (dragging || menu.value?.contains(document.activeElement)) return
  const selection = window.getSelection()
  if (!selection?.rangeCount || selection.isCollapsed || !root()?.contains(selection.anchorNode)) return dismiss()
  clearTimeout(timer)
  timer = setTimeout(capture, 120)
}
function onKey(event) {
  if (!picked.value || event.isComposing) return
  const inMenu = menu.value?.contains(event.target)
  if (event.key === 'Escape') {
    event.stopPropagation()
    event.preventDefault()
    if (inMenu) (picked.value.surface || root())?.focus({ preventScroll: true })
    dismiss()
  } else if (event.key === 'Tab' && !event.shiftKey && !inMenu
      && (event.target === document.body || root()?.contains(event.target))) {
    event.preventDefault()
    menu.value?.querySelector('button')?.focus({ preventScroll: true })
  }
}

function act(action) {
  if (!picked.value) return
  const { text, quote, surface } = picked.value
  if (menu.value?.contains(document.activeElement)) surface?.focus({ preventScroll: true })
  dismiss()
  if (action === 'translate') emit('translate', text, window.getSelection())
  else if (action === 'find') emit('find', text)
  else if (action === 'ask') {
    const message = '请解释下面这段资料的含义。\n\n' + quote
    window.dispatchEvent(new CustomEvent('lh-agent-compose', { detail: { message } }))
  } else emit('copy', action === 'quote' ? quote : text)
}

watch(() => props.sourceRoot, dismiss)
onMounted(() => {
  document.addEventListener('pointerdown', pointerDown, true)
  document.addEventListener('pointerup', pointerUp, true)
  document.addEventListener('pointercancel', pointerUp, true)
  document.addEventListener('selectionchange', selectionChanged)
  document.addEventListener('keydown', onKey, true)
  document.addEventListener('scroll', dismiss, true)
  window.addEventListener('resize', dismiss)
  window.addEventListener('blur', dismiss)
})
onBeforeUnmount(() => {
  dismiss()
  document.removeEventListener('pointerdown', pointerDown, true)
  document.removeEventListener('pointerup', pointerUp, true)
  document.removeEventListener('pointercancel', pointerUp, true)
  document.removeEventListener('selectionchange', selectionChanged)
  document.removeEventListener('keydown', onKey, true)
  document.removeEventListener('scroll', dismiss, true)
  window.removeEventListener('resize', dismiss)
  window.removeEventListener('blur', dismiss)
})
</script>

<template>
  <div v-if="picked" ref="menu" role="group" aria-label="选中文字操作" data-translation-ignore
    class="reader-selection-menu" :style="position || { visibility: 'hidden' }" @mousedown.prevent>
    <button type="button" @click="act('copy')"><el-icon><CopyDocument /></el-icon>复制</button>
    <button type="button" :disabled="locked" :title="locked ? '请先解除译文锁定' : '翻译所选文字'" @click="act('translate')">
      <el-icon><Reading /></el-icon>翻译
    </button>
    <ReaderSpeechButton :text="picked.text" />
    <button v-if="findable" type="button" title="在本文中查找" @click="act('find')"><el-icon><Search /></el-icon>查找</button>
    <button type="button" title="复制带出处的 Markdown 引用" @click="act('quote')"><el-icon><DocumentCopy /></el-icon>复制引用</button>
    <button type="button" title="将选文放入智能体草稿，确认后再发送" @click="act('ask')"><el-icon><ChatDotRound /></el-icon>问智能体</button>
  </div>
</template>

<style scoped>
.reader-selection-menu {
  position: absolute; z-index: 25; display: flex; flex-wrap: wrap; padding: 4px;
  width: max-content; max-width: calc(100% - 8px); box-sizing: border-box; user-select: none;
  background: var(--app-card); border: 1px solid var(--app-border); border-radius: var(--radius);
  box-shadow: 0 4px 16px rgb(0 0 0 / 14%);
}
button {
  display: inline-flex; align-items: center; justify-content: center; gap: 5px; padding: 7px 9px;
  background: transparent; color: var(--app-text-1); font: inherit; font-size: 13px; line-height: 1.4;
  border: 0; border-radius: 5px; cursor: pointer;
}
button:disabled { color: var(--app-text-3); cursor: not-allowed; }
/* Reserve the width of “准备中” so the menu doesn't move over the selection. */
.reader-speech { min-width: calc(4em + 23px); }
button:hover:not(:disabled), button:focus-visible { color: var(--app-brand-deep); background: var(--app-brand-soft); }
button:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; }
@container selection (max-width: 500px) {
  button { flex: auto; padding: 7px 6px; font-size: 12px; }
  .reader-speech { min-width: calc(3em + 12px); }
  button :deep(.el-icon) { display: none; }
}
@container selection (max-width: 295px) {
  .reader-selection-menu { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
</style>
