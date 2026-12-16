<script setup>
import { computed, ref, watch } from 'vue'
import { formulaPreview, unpackFormula } from '../utils/noteFormula'

const props = defineProps({
  modelValue: Boolean, initialText: { type: String, default: '' }, initialDisplay: Boolean, initialReplace: Boolean, editing: Boolean,
})
const emit = defineEmits(['update:modelValue', 'insert'])
const input = ref(null)
const source = ref('')
const display = ref(false)
const replace = ref(false)
const preview = computed(() => props.modelValue ? formulaPreview(source.value, display.value) : {})
const ready = computed(() => !!preview.value.html && !preview.value.error)
watch(() => props.modelValue, visible => {
  if (!visible) return
  const original = unpackFormula(props.initialText)
  source.value = original.tex
  display.value = props.editing ? props.initialDisplay : original.display
  replace.value = !!props.initialReplace && !!props.initialText
}, { immediate: true })
function close() { emit('update:modelValue', false) }
function submit() {
  if (!ready.value || !props.modelValue) return
  emit('insert', { tex: preview.value.tex, display: display.value, replaceSelection: replace.value })
  close()
}
</script>

<template>
  <el-dialog modal-class="note-insert-overlay" :model-value="modelValue" :title="editing ? '编辑公式' : '插入公式'" class="note-formula-dialog"
             width="min(580px, 94vw)" append-to-body align-center destroy-on-close :close-on-click-modal="false"
             @opened="input?.focus()" @update:model-value="close">
    <div class="formula-body">
      <div class="formula-row">
        <label>LaTeX</label>
        <el-radio-group v-if="!editing" v-model="display" size="small" aria-label="公式位置">
          <el-radio-button :value="false">行内公式</el-radio-button>
          <el-radio-button :value="true">独立公式</el-radio-button>
        </el-radio-group>
        <span v-else>{{ display ? '独立公式' : '行内公式' }}</span>
      </div>
      <el-input ref="input" v-model="source" type="textarea" aria-label="LaTeX 源码" :autosize="{ minRows: 3, maxRows: 8 }"
                placeholder="例如 \frac{a}{b}，无需输入 $ 或 $$" spellcheck="false"
                @keydown.ctrl.enter.prevent="submit" @keydown.meta.enter.prevent="submit" />
      <div class="formula-row"><label>实时预览</label></div>
      <div class="formula-preview" aria-live="polite">
        <div v-if="preview.error" class="error" role="alert">{{ preview.error }}</div>
        <div v-else-if="preview.html" v-html="preview.html" />
        <span v-else>输入公式后在这里预览</span>
      </div>
      <el-checkbox v-if="!editing && initialText" v-model="replace">将选文转为公式</el-checkbox>
      <div v-if="!editing && initialText && !replace" class="hint">保留选文，在其后插入公式。</div>
    </div>
    <template #footer>
      <el-button @click="close">取消</el-button>
      <el-button type="primary" :disabled="!ready" @click="submit">{{ editing ? '保存' : replace ? '转为公式' : '插入' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.formula-body { max-height: 62vh; overflow-y: auto; color: var(--app-text-1); }
.formula-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; margin-bottom: 9px; }
.formula-row label { font-size: 13px; font-weight: 600; }
.formula-body :deep(textarea) { font: 14px/1.65 ui-monospace, Consolas, monospace; resize: none; }
.formula-row:not(:first-child) { margin-top: 18px; }
.formula-preview { background: var(--app-bg); border: 1px solid var(--app-border); border-radius: 8px; padding: 16px; min-height: 86px; display: grid; grid-template-columns: minmax(0, 1fr); align-items: center; font-size: 17px; }
.formula-preview > div { overflow: auto; max-height: 26vh; text-align: center; }
.formula-preview :deep(.katex-display) { margin: 0; }
.formula-preview span, .hint, .formula-row span { font-size: 13px; color: var(--app-text-2); }
.formula-preview > span { text-align: center; }
.formula-preview .error { color: var(--el-color-danger); font-size: 13px; line-height: 1.7; text-align: start; overflow-wrap: anywhere; }
.formula-body :deep(.el-checkbox) { margin-top: 8px; }
</style>
