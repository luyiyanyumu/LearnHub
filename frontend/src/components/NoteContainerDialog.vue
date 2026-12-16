<script setup>
import { computed, ref, useId, watch } from 'vue'
import { Lightbulb, Info, CircleCheck, TriangleAlert, OctagonAlert } from '@lucide/vue'
import { calloutAttrs, calloutLabels, normalizeCalloutTitle } from '../utils/callout.js'

const props = defineProps({
  modelValue: Boolean, kind: String, hasSelection: Boolean, editing: Boolean,
  initialType: String, initialTitle: String, initialText: String,
})
const emit = defineEmits(['update:modelValue', 'insert'])
const title = ref('')
const type = ref('tip')
const input = ref(null)
const uid = useId()
const options = {
  tip: [Lightbulb, '记笔记时，试着用自己的话概括每一节。'],
  info: [Info, '本节示例使用 Python 3.12。'],
  success: [CircleCheck, '所有测试均已通过，输出与预期一致。'],
  warning: [TriangleAlert, '列表下标从 0 开始，最后一项的下标是长度减 1。'],
  danger: [OctagonAlert, '不要将密钥写入公开的代码仓库。'],
}
const details = computed(() => props.kind === 'details')
const preview = computed(() => calloutAttrs(type.value, title.value))
const previewText = computed(() => props.initialText?.trim() || options[type.value][1])
watch(() => props.modelValue, visible => {
  if (!visible) return
  title.value = props.initialTitle || ''
  type.value = Object.hasOwn(options, props.initialType) ? props.initialType : 'tip'
}, { immediate: true })
function close() { emit('update:modelValue', false) }
function insert() {
  if (!props.modelValue) return
  emit('insert', details.value
    ? { title: title.value.trim() || '点击展开' }
    : { type: type.value, title: normalizeCalloutTitle(title.value) })
  close()
}
</script>

<template>
  <el-dialog modal-class="note-insert-overlay" :model-value="modelValue"
             :title="details ? '插入折叠块' : editing ? '编辑提示块' : '插入提示块'"
             :width="details ? 'min(410px, 94vw)' : 'min(488px, 94vw)'"
             class="note-container-dialog" append-to-body align-center destroy-on-close
             @opened="input?.focus()" @update:model-value="close">
    <div v-if="details" class="details-title">
      <label :for="uid">折叠标题</label>
      <el-input :id="uid" ref="input" v-model="title" maxlength="100" clearable placeholder="点击展开" aria-label="折叠标题"
                @keydown.enter.prevent="!$event.isComposing && insert()" />
      <p class="hint">{{ hasSelection ? '将选中的内容放进块内。' : '插入后可在块内直接输入内容。' }}</p>
    </div>
    <div v-else class="callout-editor">
      <el-radio-group v-model="type" class="callout-types" aria-label="提示块类型">
        <el-radio v-for="([icon], key) in options" :key="key" :value="key" class="callout-choice" :data-tone="key">
          <component :is="icon" :size="18" aria-hidden="true" />
          {{ calloutLabels[key] }}
        </el-radio>
      </el-radio-group>
      <div class="callout-title">
        <label :for="uid">标题 <small>选填</small></label>
        <el-input :id="uid" ref="input" v-model="title" clearable :placeholder="'默认显示「' + calloutLabels[type] + '」'"
                  aria-label="提示块标题" @keydown.enter.prevent="!$event.isComposing && insert()" />
      </div>
      <div class="callout-sample">
        <div class="sample-label">{{ initialText?.trim() ? '预览' : '效果示例' }}</div>
        <div class="sample-window">
          <div v-bind="preview"><p>{{ previewText }}</p></div>
        </div>
      </div>
    </div>
    <template #footer>
      <el-button @click="close">取消</el-button>
      <el-button type="primary" @click="insert">{{ editing ? '保存' : hasSelection ? '包裹选文' : '插入' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.details-title, .callout-title { display: grid; gap: 8px; color: var(--app-text-1); }
.details-title .hint, .callout-title small { margin: 0; font-size: 12px; color: var(--app-text-2); font-weight: 400; }
.callout-title small { margin-left: 4px; }
.callout-title label { font-weight: 600; }
.callout-editor { display: grid; gap: 20px; padding: 0 4px 6px; max-height: 63vh; overflow-y: auto; }
.callout-editor > * { min-width: 0; }
.callout-types { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); border-bottom: 1px solid var(--app-border); }
.callout-types .callout-choice {
  display: flex; justify-content: center; position: relative; height: 44px; margin: 0; color: var(--app-text-2);
}
.callout-choice :deep(.el-radio__input) {
  position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%);
}
.callout-choice :deep(.el-radio__label) {
  display: flex; align-items: center; gap: 6px; padding: 0; color: inherit; font-size: 14px;
}
.callout-choice.is-checked :deep(.el-radio__label), .callout-choice:hover :deep(.el-radio__label) {
  color: var(--callout-ink); font-weight: 600;
}
.callout-choice.is-checked::after {
  content: ''; position: absolute; inset: auto 10% -1px; height: 2px; background: var(--callout-ink); border-radius: 2px;
}
.callout-choice:has(:focus-visible) { outline: 2px solid var(--callout-ink); outline-offset: -3px; border-radius: 6px; }
.sample-label { display: flex; align-items: center; gap: 12px; font-size: 12px; color: var(--app-text-2); }
.sample-label::after { content: ''; flex: 1; height: 1px; background: var(--app-border); }
.sample-window { margin-top: 12px; max-height: 24vh; min-height: 62px; overflow: auto; }
.sample-window .md-callout { font-size: 15px; color: var(--app-text-1); line-height: 1.75; margin: 0; }
.sample-window p { margin: 0; white-space: pre-wrap; }
@media (max-width: 460px) {
  .callout-editor { gap: 16px; padding-inline: 1px; }
  .callout-types .callout-choice { height: 56px; }
  .callout-choice :deep(.el-radio__label) { flex-direction: column; gap: 4px; font-size: 13px; }
}
</style>
