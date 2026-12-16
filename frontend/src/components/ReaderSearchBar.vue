<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ArrowDown, ArrowUp, Search } from '@element-plus/icons-vue'

const props = defineProps({
  label: { type: String, required: true },
  status: { type: String, default: '' },
  canMove: { type: Boolean, default: false },
  disabled: { type: Boolean, default: false },
})
const query = defineModel({ type: String, default: '' })
const emit = defineEmits(['move', 'first'])
const form = ref(null)
const field = ref(null)
let dialog

function onKey(event) {
  if (event.isComposing || event.keyCode === 229) return
  if (event.key === 'Enter') {
    event.preventDefault()
    if (props.canMove) emit('move', event.shiftKey ? -1 : 1)
  } else if (event.key === 'Escape') {
    event.stopPropagation()
    event.preventDefault()
    query.value = ''
  }
}
function focusField() {
  field.value?.focus()
  field.value?.select()
}
function onShortcut(event) {
  if (props.disabled || event.key.toLowerCase() !== 'f' || !(event.ctrlKey || event.metaKey) || event.altKey || event.shiftKey) return
  event.preventDefault()
  focusField()
}
async function findText(text) {
  const term = text?.trim()
  if (!term || props.disabled) return
  if (term === query.value && props.canMove) emit('first')
  else query.value = term
  await nextTick()
  focusField()
}
defineExpose({ findText })
onMounted(() => {
  dialog = form.value?.closest('.reader-dialog')
  dialog?.addEventListener('keydown', onShortcut)
})
onBeforeUnmount(() => dialog?.removeEventListener('keydown', onShortcut))
</script>

<template>
  <div ref="form" class="md-search" role="search" :aria-label="label + '搜索'" data-translation-ignore>
    <el-input ref="field" v-model="query" size="small" clearable :disabled="disabled" :prefix-icon="Search"
      placeholder="搜索全文" :aria-label="'搜索' + label" title="搜索全文（Ctrl / ⌘ + F）" @keydown="onKey" />
    <span v-if="status" class="md-search-count" role="status" aria-live="polite">{{ status }}</span>
    <el-button-group v-if="query.trim()">
      <el-button size="small" :icon="ArrowUp" :disabled="!canMove" aria-label="上一个匹配" title="上一个匹配（Shift + Enter）" @click="emit('move', -1)" />
      <el-button size="small" :icon="ArrowDown" :disabled="!canMove" aria-label="下一个匹配" title="下一个匹配（Enter）" @click="emit('move', 1)" />
    </el-button-group>
  </div>
</template>

<style scoped>
.md-search { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; max-width: 100%; min-width: 0; }
.md-search :deep(.el-input) { width: 154px; max-width: 100%; }
.md-search-count { color: var(--app-text-2); font-size: 12px; font-variant-numeric: tabular-nums; }
.md-search :deep(.el-button.is-icon) { padding-inline: 7px; }
</style>

<style>
/* Keep search distinguishable from selected text without recolouring the glyphs. */
::highlight(learnhub-original-search), ::highlight(learnhub-md-search) {
  background-color: rgb(243 174 36 / 34%);
}
.md-search-match { background-color: rgb(243 174 36 / 34%); color: inherit; }
</style>
