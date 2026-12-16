<script setup>
import { computed, ref, useId } from 'vue'
import { Edit, VideoPlay } from '@element-plus/icons-vue'
import HtmlDemoPreview from './HtmlDemoPreview.vue'
import { unwrapHtmlDemo } from '../utils/htmlDemo.js'

const props = defineProps({ modelValue: Boolean, initialText: { type: String, default: '' } })
const emit = defineEmits(['update:modelValue', 'insert'])
const uid = useId()
const draft = ref(unwrapHtmlDemo(props.initialText))
const source = computed(() => unwrapHtmlDemo(draft.value))
const replaceSelection = ref(false)
const running = ref(false)

function close() {
  running.value = false
  emit('update:modelValue', false)
}
function insert() {
  if (!props.modelValue || !source.value.trim()) return
  emit('insert', { source: source.value, replaceSelection: replaceSelection.value })
  close()
}
</script>

<template>
  <el-dialog modal-class="note-insert-overlay" :model-value="modelValue" title="插入 HTML 演示" class="note-html-dialog"
             width="min(760px, 94vw)" align-center append-to-body destroy-on-close :close-on-click-modal="false"
             @close="modelValue && close()">
    <div class="html-form">
      <div class="html-bar">
        <span v-if="running">交互预览</span>
        <label v-else :for="uid">HTML 源码</label>
        <el-button size="small" :icon="running ? Edit : VideoPlay" :disabled="!source.trim()" @click="running = !running">
          {{ running ? '返回源码' : '运行预览' }}
        </el-button>
      </div>
      <el-input v-show="!running" :id="uid" v-model="draft" type="textarea" aria-label="HTML 源码" :rows="12"
                :spellcheck="false" resize="none" placeholder="粘贴 HTML 片段或完整页面，可包含内嵌的 CSS、JavaScript 和 SVG。" />
      <HtmlDemoPreview v-if="running" class="html-stage" :source="source" />
      <p>阅读模式下会自动运行 HTML 演示。请只插入可信代码，预览会限制外部资源。</p>
      <el-checkbox v-if="initialText" v-model="replaceSelection">用演示替换选文</el-checkbox>
    </div>
    <template #footer>
      <el-button @click="close">取消</el-button>
      <el-button type="primary" :disabled="!source.trim()" @click="insert">{{ replaceSelection ? '替换选文' : '插入' }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.note-html-dialog .el-dialog__title) { font-weight: 600; }
.html-form { color: var(--app-text-2); font-size: 13px; line-height: 1.6; }
.html-bar { display: flex; justify-content: space-between; align-items: center; margin: 0 0 8px; color: var(--app-text-1); font-weight: 600; }
.html-form :deep(textarea) {
  font: 13px/1.65 ui-monospace, Consolas, monospace; padding: 10px 12px; tab-size: 2; max-height: 48vh;
}
.html-stage { --demo-max-height: 48vh; overflow: hidden; border: 1px solid var(--app-border); border-radius: var(--radius-sm); }
.html-form p { margin: 10px 0 0; }
.html-form .el-checkbox { margin-top: 4px; }
</style>
