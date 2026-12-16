<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Loading, RefreshRight, VideoPause, VideoPlay } from '@element-plus/icons-vue'
import { aiApi, quickRefApi } from '../api'
import { createReaderSpeech, speechLocale } from '../utils/readerSpeech.js'
import {
  createSelectionRequest, renderSelectionAnswer, selectionLabels, selectionLanguages, selectionLimit,
} from '../utils/noteSelectionActions.js'

const props = defineProps({
  action: { type: String, required: true },
  text: { type: String, required: true },
  canReplace: { type: Boolean, default: true },
})
const emit = defineEmits(['close', 'replace'])
const state = ref({})
const language = ref('简体中文')
const output = ref('')
const title = ref('')
const preview = ref(false)
const saving = ref(false)
const playing = ref(false)
const preparing = ref(false)
const speechError = ref('')
const spoken = ref('')
const isSpeech = computed(() => props.action === 'speak')
const isTranslation = computed(() => props.action === 'translate')
const isCard = computed(() => props.action === 'quickRef')
const isExplanation = computed(() => props.action === 'explain')
const editable = computed(() => !isSpeech.value && !isCard.value && !isExplanation.value && props.canReplace)
const modelLabel = computed(() => [state.value.profile, state.value.model].filter(Boolean).join(' / '))
const ready = computed(() => !!state.value.content)
const cardReady = computed(() => title.value.trim() && title.value.length <= 200 && output.value.trim())
const outputHtml = computed(() => renderSelectionAnswer(output.value))
let disposed = false
const request = createSelectionRequest(aiApi.noteSelection, next => {
  state.value = next
  output.value = next.content || ''
  title.value = next.title || ''
  preview.value = false
})
const voice = createReaderSpeech({
  onChange(active, waiting) { playing.value = active; preparing.value = waiting },
  onError(message) { speechError.value = message },
})
function speak(part) {
  speechError.value = ''
  const stop = playing.value && spoken.value === part
  voice.stop()
  if (stop) return
  spoken.value = part
  if (part === 'source') voice.play(props.text)
  else voice.play(output.value, language.value)
}
function run() {
  voice.stop()
  speechError.value = ''
  if (isSpeech.value) speak('source')
  else request.run(props.action, props.text, language.value)
}
function begin() {
  language.value = speechLocale(props.text) === 'zh-CN' ? 'English' : '简体中文'
  run()
}
function stop() {
  request.cancel()
  voice.stop()
}
function close() {
  if (saving.value || disposed) return
  stop()
  emit('close')
}
function replace() {
  if (!editable.value || !ready.value || !output.value.trim() || disposed) return
  stop()
  emit('replace', output.value)
}
async function copy() {
  try {
    await navigator.clipboard.writeText(isCard.value ? title.value.trim() + '\n\n' + output.value : output.value)
    if (!disposed) ElMessage.success('已复制')
  } catch {
    if (!disposed) ElMessage.warning('无法访问剪贴板，请手动复制结果。')
  }
}
async function saveCard() {
  if (!isCard.value || saving.value || !cardReady.value) return
  saving.value = true
  try {
    await quickRefApi.add({ title: title.value.trim(), content: output.value, categoryId: null })
    if (!disposed) {
      ElMessage.success('已保存到速查卡')
      emit('close')
    }
  } catch {
    // The shared API interceptor reports the error. Keep the editable card open for retry.
  } finally {
    saving.value = false
  }
}
onMounted(begin)
watch([() => props.action, () => props.text], () => { stop(); state.value = {}; begin() })
onBeforeUnmount(() => { disposed = true; stop() })
</script>

<template>
  <el-dialog :model-value="true" :title="selectionLabels[action]" class="note-selection-dialog" modal-class="note-insert-overlay"
             append-to-body align-center width="min(624px, 94vw)" :close-on-click-modal="false" :show-close="!saving"
             :close-on-press-escape="!saving" @close="close">
    <div class="selection-body">
      <div class="selection-row">
        <span>{{ isSpeech ? '本地语音' : '原文' }} · {{ text.length }} 字符</span>
        <el-button v-if="isTranslation || isSpeech" size="small" :icon="playing && spoken === 'source' ? VideoPause : VideoPlay"
                   @click="speak('source')">{{ playing && spoken === 'source' ? '停止发音' : '原文发音' }}</el-button>
      </div>
      <div class="selection-source" :class="{ expanded: isSpeech }" tabindex="0">{{ text }}</div>
      <div v-if="isSpeech || playing" class="selection-status" role="status">
        {{ preparing ? '正在准备内置语音…' : playing ? '正在朗读' : '已停止朗读' }}
      </div>
      <div v-if="speechError" class="selection-error" role="alert">{{ speechError }}</div>
      <div v-if="isTranslation" class="selection-row">
        <el-select v-model="language" class="selection-language" aria-label="翻译目标语言" @change="run">
          <el-option v-for="lang in selectionLanguages" :key="lang" :value="lang" :label="lang" />
        </el-select>
        <el-button v-if="ready" size="small" :icon="playing && spoken === 'output' ? VideoPause : VideoPlay"
                   :disabled="!output.trim()" @click="speak('output')">{{ playing && spoken === 'output' ? '停止发音' : '译文发音' }}</el-button>
      </div>
      <div v-if="state.loading" role="status" class="selection-status">
        <el-icon class="is-loading"><Loading /></el-icon>
        仅将选文发送给{{ isTranslation ? '翻译' : '对话' }}模型，正在处理…
      </div>
      <div v-else-if="state.error" class="selection-error" role="alert">{{ state.error }}</div>
      <template v-else-if="ready">
        <template v-if="isCard">
          <el-input v-model="title" class="selection-card-title" maxlength="200" placeholder="速查卡标题" aria-label="速查卡标题" :disabled="saving" />
          <div class="selection-row">
            <span>速查内容</span>
            <el-radio-group v-model="preview" size="small" aria-label="速查卡显示模式">
              <el-radio-button :value="false">编辑</el-radio-button>
              <el-radio-button :value="true">预览</el-radio-button>
            </el-radio-group>
          </div>
        </template>
        <div v-else-if="!isTranslation" class="selection-row">{{ isExplanation ? '解释' : '修改建议' }}</div>
        <div v-if="isExplanation || (isCard && preview)" class="selection-output selection-markdown" tabindex="0" v-html="outputHtml" />
        <div v-else-if="isTranslation" class="selection-output selection-text" tabindex="0">{{ output }}</div>
        <el-input v-else v-model="output" class="selection-output" type="textarea" :autosize="{ minRows: 3, maxRows: 10 }"
                  :aria-label="isCard ? '速查内容' : '修改建议'" :disabled="saving" resize="none" />
        <div v-if="modelLabel" class="selection-status">{{ modelLabel }}</div>
        <div v-if="!canReplace && !isCard && !isExplanation" class="selection-status">选文包含特殊结构，可以复制结果后手动编辑。</div>
      </template>
    </div>
    <template #footer>
      <div class="selection-footer">
        <el-button v-if="state.error && text.length <= selectionLimit" :icon="RefreshRight" @click="run">重试</el-button>
        <el-button v-if="ready" :disabled="!output.trim()" @click="copy">复制</el-button>
        <el-button :disabled="saving" @click="close">{{ state.loading ? '取消' : '关闭' }}</el-button>
        <el-button v-if="ready && isCard" type="primary" :loading="saving" :disabled="!cardReady" @click="saveCard">保存速查卡</el-button>
        <el-button v-else-if="ready && editable" type="primary" :disabled="!output.trim() || output === text" @click="replace">替换选文</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.note-selection-dialog .el-dialog__title) { font-weight: 600; }
.selection-body { display: grid; grid-template-columns: minmax(0, 1fr); gap: 10px; max-height: 62vh; overflow: auto; color: var(--app-text-1); }
.selection-row, .selection-status, .selection-footer { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.selection-row { justify-content: space-between; color: var(--app-text-2); font-size: 13px; }
.selection-language { width: 138px; max-width: 100%; }
.selection-source, .selection-text, .selection-markdown {
  line-height: 1.7; max-height: 32vh; overflow: auto; overflow-wrap: anywhere; font-size: 14px;
}
.selection-source, .selection-text { white-space: pre-wrap; }
.selection-source {
  margin: 0; max-height: 14vh; border-left: 3px solid var(--app-brand); padding-left: 12px; color: var(--app-text-2);
}
.selection-source.expanded { max-height: 40vh; color: var(--app-text-1); }
.selection-status, .selection-error { color: var(--app-text-3); font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.selection-error { color: var(--el-color-danger); }
.selection-footer { justify-content: flex-end; }
.selection-footer .el-button { margin: 0; }
.selection-markdown :deep(:first-child) { margin-top: 0; }
.selection-markdown :deep(:last-child) { margin-bottom: 0; }
.selection-markdown :deep(pre) { background: var(--app-bg); border-radius: var(--radius-sm); padding: 10px; overflow: auto; }
.selection-markdown :deep(table) { border-collapse: collapse; }
.selection-markdown :deep(:is(th, td)) { border: 1px solid var(--app-border); padding: 4px 8px; }
.selection-body :focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; }
@media (max-width: 400px) {
  .selection-footer { gap: 6px; }
  .selection-footer .el-button { padding-inline: 10px; }
}
</style>
