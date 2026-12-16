<script setup>
import { onMounted, onBeforeUnmount, ref } from 'vue'
import { isDark } from '../composables/useTheme'
import { htmlDemoDocument, previewReport } from '../utils/htmlDemo.js'

const props = defineProps({ source: { type: String, required: true } })
// Snapshot each run. Changing theme or updating unrelated note content must not restart it.
const documentSource = htmlDemoDocument(props.source, isDark.value)
const frame = ref(null)
const height = ref(360)
const error = ref('')
const navigated = ref(false)
let loaded = false

function receive(event) {
  const report = previewReport(event, frame.value?.contentWindow)
  if (report?.height) height.value = report.height
  if (report?.error) error.value = report.error
}
function onLoad() {
  if (loaded) {
    navigated.value = true
    error.value = '预览已停止，不支持在演示中跳转页面。'
  }
  loaded = true
}

onMounted(() => window.addEventListener('message', receive))
onBeforeUnmount(() => window.removeEventListener('message', receive))
</script>

<template>
  <div class="html-demo-preview" contenteditable="false" @mousedown.stop @click.stop @keydown.stop>
    <iframe v-if="!navigated" ref="frame" title="HTML 演示预览" sandbox="allow-scripts" referrerpolicy="no-referrer"
            credentialless :srcdoc="documentSource" :style="{ height: height + 'px' }" @load="onLoad" />
    <div v-if="error" class="demo-error" role="alert">{{ error }}</div>
  </div>
</template>

<style scoped>
.html-demo-preview { min-width: 0; }
.html-demo-preview iframe { display: block; width: 100%; max-height: var(--demo-max-height, 70vh); border: 0; }
.demo-error { padding: 8px 12px; color: var(--el-color-danger); font: 13px/1.5 var(--el-font-family); overflow-wrap: anywhere; }
</style>
