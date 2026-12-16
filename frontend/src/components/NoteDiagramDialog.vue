<script setup>
import { computed, onBeforeUnmount, ref, useId, watch } from 'vue'
import { isDark, skin } from '../composables/useTheme'
import { DEFAULT_FLOWCHART_SOURCE } from '../utils/flowchart.js'
import { diagramSelection } from '../utils/noteMedia.js'
import {
  createMermaidPreviewState, mermaidFrameDocument, readMermaidTheme,
} from '../utils/mermaidPreview.js'

const props = defineProps({ modelValue: Boolean, initialText: String })
const emit = defineEmits(['update:modelValue', 'insert'])
const uid = useId()
const mode = ref('selection')
const draft = ref('')
const template = computed(() => mode.value === 'template')
const source = computed(() => template.value ? DEFAULT_FLOWCHART_SOURCE : draft.value)
const preview = ref({})
const frame = computed(() => preview.value.svg
  ? mermaidFrameDocument(preview.value.svg, { ...readMermaidTheme(isDark.value), fit: true })
  : '')
const renderer = createMermaidPreviewState({ onState: state => { preview.value = state } })
let timer

function clear() {
  clearTimeout(timer)
  renderer.invalidate()
}
function refresh() {
  clear()
  if (!props.modelValue || !source.value.trim()) return
  preview.value = { loading: true }
  timer = setTimeout(() => {
    renderer.update(source.value, readMermaidTheme(isDark.value))
  }, 250)
}
function close() {
  clear()
  emit('update:modelValue', false)
}
function insert() {
  if (!props.modelValue || !frame.value) return
  emit('insert', template.value ? undefined : { source: source.value, replaceSelection: true })
  close()
}

watch(() => props.modelValue, open => {
  if (!open) return clear()
  draft.value = diagramSelection(props.initialText)
  mode.value = 'selection'
  refresh()
}, { immediate: true, flush: 'sync' })
// Invalidate the result immediately, even before a debounced render starts.
watch([source, isDark, skin], refresh, { flush: 'sync' })
onBeforeUnmount(() => {
  clearTimeout(timer)
  renderer.dispose()
})
</script>

<template>
  <el-dialog modal-class="note-insert-overlay" :model-value="modelValue" title="插入流程图" class="note-diagram-dialog" width="620px"
             append-to-body destroy-on-close :close-on-click-modal="false" @close="modelValue && close()">
    <div class="diagram-form">
      <el-radio-group v-model="mode" size="small" aria-label="流程图插入方式">
        <el-radio-button value="selection">转换选文</el-radio-button>
        <el-radio-button value="template">插入模板</el-radio-button>
      </el-radio-group>
      <p class="hint">{{ template ? '保留选中文字，在后面插入可编辑的流程图模板。' : '确认后用可编辑的流程图替换选中文字。' }}</p>
      <template v-if="!template">
        <label :for="uid + '-source'">Mermaid 源码</label>
        <el-input :id="uid + '-source'" v-model="draft" type="textarea" :spellcheck="false"
                  :autosize="{ minRows: 3, maxRows: 8 }" resize="vertical" placeholder="输入 Mermaid 源码" />
      </template>
      <div class="preview-label">预览</div>
      <div class="diagram-stage" :aria-busy="!!preview.loading">
        <iframe v-if="frame" sandbox="" referrerpolicy="no-referrer" :srcdoc="frame" title="Mermaid 流程图预览" tabindex="-1" />
        <div v-else-if="preview.error" role="alert" class="error">
          <p>{{ preview.error }}</p>
          <el-button size="small" @click="refresh">重新预览</el-button>
        </div>
        <span v-else role="status">{{ preview.loading ? '正在绘制…' : '输入源码后会在这里显示流程图' }}</span>
      </div>
    </div>
    <template #footer>
      <el-button @click="close">取消</el-button>
      <el-button type="primary" :disabled="!frame" @click="insert">{{ template ? '插入模板' : '转为流程图' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.note-diagram-dialog .el-dialog__title) { font-weight: 600; }
.diagram-form { font-size: 13px; line-height: 1.55; color: var(--app-text-2); }
.hint { margin: 8px 0 0; }
.diagram-form > label, .preview-label { display: block; margin: 14px 0 6px; }
.diagram-form :deep(textarea) {
  font: 13px/1.6 ui-monospace, Consolas, monospace; padding: 8px 12px; tab-size: 2;
}
.diagram-stage {
  border: 1px solid var(--app-border); border-radius: var(--radius-sm);
  min-height: clamp(136px, 26vh, 250px); overflow: hidden;
  display: grid; place-items: center; color: var(--app-text-2);
}
.diagram-stage iframe { width: 100%; height: clamp(136px, 26vh, 250px); display: block; border: 0; }
.error { width: 100%; min-width: 0; padding: 12px; }
.error p {
  max-height: 18vh; overflow-y: auto; margin: 0 0 10px; white-space: pre-wrap;
  overflow-wrap: anywhere; color: var(--el-color-danger);
}
</style>
