<script setup>
import { onBeforeUnmount, onDeactivated, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Loading } from '@element-plus/icons-vue'
import { createReaderSpeech } from '../utils/readerSpeech.js'

const props = defineProps({
  text: String,
  label: { type: String, default: '' },
  target: String,
  active: { type: Boolean, default: true },
})
const playing = ref(false)
const preparing = ref(false)
const speech = createReaderSpeech({
  onChange(value, waiting) {
    playing.value = value
    preparing.value = waiting
  },
  onError: message => ElMessage.warning(message),
})
watch([() => props.active, () => props.text, () => props.target], speech.stop)
onDeactivated(speech.stop)
onBeforeUnmount(speech.stop)
</script>

<template>
  <button type="button" class="reader-speech" :class="{ playing }"
    :disabled="!active || !text?.trim()"
    :aria-label="label ? (playing ? '停止' : '') + label + '发音' : playing ? '停止发音' : '发音'"
    :title="preparing ? '正在准备内置语音，点击停止' : playing ? '停止发音' : '朗读' + (label || '所选文字')"
    @click="playing ? speech.stop() : speech.play(text, target)">
    <el-icon v-if="preparing" class="is-loading" aria-hidden="true"><Loading /></el-icon>
    <el-icon v-else aria-hidden="true">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
        <rect v-if="playing" x="5" y="5" width="14" height="14" rx="2" fill="currentColor" stroke="none" />
        <path v-else d="M3 9h4l5-4v14l-5-4H3z M16 9a4.4 4.4 0 0 1 0 6 M19 6a8.6 8.6 0 0 1 0 12" />
      </svg>
    </el-icon>
    {{ preparing ? '准备中' : playing ? '停止' : '发音' }}
  </button>
</template>

<style scoped>
.reader-speech { display: inline-flex; align-items: center; gap: 4px; white-space: nowrap; }
.reader-speech.playing { color: var(--app-brand-deep); background: var(--app-brand-soft); }
</style>
