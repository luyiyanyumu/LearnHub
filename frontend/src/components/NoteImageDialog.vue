<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, useId, watch } from 'vue'
import { ClipboardPaste, ImagePlus, RefreshCw } from '@lucide/vue'
import { fileApi } from '../api'
import { imageAddress, imageFile, noteImageTypes, pastedImage } from '../utils/noteMedia.js'

const props = defineProps({ modelValue: Boolean, initialText: String, initialFile: Object })
const emit = defineEmits(['update:modelValue', 'insert'])
const uid = useId()
const field = ref(null)
const picker = ref(null)
const preview = ref(null)
const mode = ref('file')
const local = shallowRef(null)
const address = ref('')
const alt = ref('')
const imageUrl = ref('')
const dimensions = ref('')
const notice = ref('')
const reading = ref(false)
const uploading = ref(false)
const loading = ref(false)
const uploadFailed = ref(false)
const remote = computed(() => mode.value === 'url')
const canInsert = computed(() => !!dimensions.value && !reading.value && !uploading.value)
const submitText = computed(() => {
  if (uploading.value) return '正在上传'
  if (remote.value) return '插入图片'
  return uploadFailed.value ? '重试上传' : '上传并插入'
})
let session = 0
let imageTimer
let altEdited = false

function clearPreview() {
  clearTimeout(imageTimer)
  if (imageUrl.value.startsWith('blob:')) URL.revokeObjectURL(imageUrl.value)
  imageUrl.value = dimensions.value = notice.value = ''
  loading.value = uploadFailed.value = false
}

function load(url) {
  loading.value = true
  imageUrl.value = url
  imageTimer = setTimeout(() => {
    clearPreview()
    notice.value = '图片加载超时，请重试或更换图片。'
  }, 20000)
}
function complete(event) {
  const img = event.target
  if (img !== preview.value || !loading.value || img.getAttribute('src') !== imageUrl.value) return
  clearTimeout(imageTimer)
  if (event.type === 'error' || !img.naturalWidth) {
    clearPreview()
    notice.value = remote.value ? '无法加载图片，请检查网址或访问权限。' : '无法读取这张图片，请检查文件后重试。'
    return
  }
  loading.value = false
  dimensions.value = img.naturalWidth + ' × ' + img.naturalHeight
}

function showFile(blob) {
  if (uploading.value || !props.modelValue || !blob) return
  session++
  reading.value = false
  mode.value = 'file'
  clearPreview()
  local.value = null
  try {
    const file = imageFile(blob)
    local.value = file
    if (!altEdited) alt.value = file.name.replace(/\.[^.]*$/, '')
    load(URL.createObjectURL(file))
  } catch (error) { notice.value = error.message || '无法打开这张图片，请重新选择。' }
}
function showAddress() {
  if (loading.value || dimensions.value || !remote.value) return
  clearPreview()
  const src = imageAddress(address.value)
  if (!src) {
    notice.value = '请输入有效的 HTTP、HTTPS 图片网址或站内路径。'
    return
  }
  load(src)
}
function choose(event) {
  showFile(event.target.files?.[0])
  event.target.value = ''
}
function drop(event) {
  const file = event.dataTransfer?.files?.[0]
  if (file) showFile(file)
}
function paste(event) {
  if (!props.modelValue || uploading.value) return
  const dialog = field.value?.closest('.el-dialog')
  if (!dialog?.contains(event.target) && event.target !== document.body) return
  const blob = pastedImage(event.clipboardData)
  if (!blob) return
  event.preventDefault()
  event.stopPropagation()
  showFile(blob)
}

async function readClipboard() {
  if (uploading.value || reading.value) return
  const version = ++session
  reading.value = true
  notice.value = ''
  try {
    const items = await navigator.clipboard.read()
    if (version !== session) return
    for (const item of items) {
      const type = item.types.find(value => noteImageTypes.includes(value))
      if (type) {
        const blob = await item.getType(type)
        if (version === session) showFile(blob)
        return
      }
    }
    notice.value = '剪贴板里没有可用图片，请先复制一张图片。'
  } catch {
    if (version === session) notice.value = '浏览器无法读取剪贴板，请在此窗口内按 Ctrl+V 或 ⌘V 粘贴。'
  } finally {
    if (version === session) reading.value = false
  }
}

function stop() {
  session++
  document.removeEventListener('paste', paste, true)
  clearPreview()
  reading.value = uploading.value = false
  local.value = null
}
function close() {
  stop()
  emit('update:modelValue', false)
}
async function insert() {
  if (!props.modelValue || !canInsert.value) return
  let src = imageUrl.value
  if (!remote.value) {
    const version = ++session
    uploading.value = true
    notice.value = ''
    try {
      const result = await fileApi.upload(local.value)
      if (version !== session || !props.modelValue) return
      if (!/^[1-9]\d*$/.test(String(result?.id))) throw new Error('上传未返回图片位置，请在资料库中核对。')
      src = fileApi.rawUrl(result.id)
    } catch (error) {
      if (version === session) {
        uploadFailed.value = true
        notice.value = error?.message || '图片上传失败，请重试。'
      }
      return
    } finally {
      if (version === session) uploading.value = false
    }
  }
  emit('insert', { src, alt: alt.value.trim() })
  close()
}

watch(mode, () => {
  session++
  clearPreview()
  reading.value = false
  if (!altEdited) alt.value = ''
  if (!remote.value && local.value) showFile(local.value)
}, { flush: 'sync' })
watch(() => props.modelValue, open => {
  stop()
  if (!open) return
  const src = imageAddress(props.initialText)
  mode.value = src && !props.initialFile ? 'url' : 'file'
  address.value = src
  alt.value = ''
  altEdited = false
  if (props.initialFile) showFile(props.initialFile)
  document.addEventListener('paste', paste, true)
}, { immediate: true, flush: 'sync' })
onBeforeUnmount(stop)
</script>

<template>
  <el-dialog modal-class="note-insert-overlay" :model-value="modelValue" title="插入图片" width="500px" append-to-body destroy-on-close
             class="note-image-dialog" :close-on-click-modal="false" @close="modelValue && close()">
    <div ref="field" class="picture" @dragover.prevent @drop.prevent="drop">
      <el-radio-group v-model="mode" aria-label="图片来源" size="small" :disabled="uploading">
        <el-radio-button value="file">本地图片</el-radio-button>
        <el-radio-button value="url">图片网址</el-radio-button>
      </el-radio-group>

      <input ref="picker" type="file" hidden :accept="noteImageTypes.join(',')" @change="choose" />
      <template v-if="remote">
        <label :for="uid + '-address'">图片网址</label>
        <div class="url-row">
          <el-input :id="uid + '-address'" v-model="address" clearable placeholder="https://…"
                    @input="clearPreview" @keydown.enter.prevent="showAddress" />
          <el-button :loading="loading" :disabled="!address.trim() || !!dimensions" @click="showAddress">{{ notice ? '重试' : '预览' }}</el-button>
        </div>
        <p v-if="!imageUrl && !notice" class="hint">点击预览加载原图，确认后按网址插入。</p>
      </template>
      <button v-else-if="!imageUrl" class="drop-zone" type="button" @click="picker.click()">
        <ImagePlus :size="25" aria-hidden="true" />
        <span>选择图片或拖到这里</span>
        <small>PNG、JPG、GIF、WebP、SVG</small>
      </button>

      <div v-if="imageUrl" class="stage" :aria-busy="loading">
        <img ref="preview" :key="imageUrl" :src="imageUrl" :alt="alt" referrerpolicy="no-referrer"
             @load="complete" @error="complete" />
        <span v-if="loading" role="status">正在加载原图…</span>
        <small v-else>{{ dimensions }}</small>
      </div>
      <div v-if="!remote" class="file-row">
        <el-button link type="primary" :disabled="uploading" :loading="reading" @click="readClipboard">
          <ClipboardPaste v-if="!reading" :size="15" aria-hidden="true" />粘贴图片
        </el-button>
        <template v-if="local">
          <span class="filename" :title="local.name">{{ local.name }}</span>
          <el-button link type="primary" :disabled="uploading" @click="picker.click()">更换</el-button>
        </template>
        <small v-else>Ctrl+V / ⌘V</small>
      </div>
      <p v-if="notice" class="error" role="alert">
        {{ notice }}
        <el-button v-if="!remote && local && !imageUrl" link type="primary" @click="showFile(local)">
          <RefreshCw :size="14" aria-hidden="true" />重试
        </el-button>
      </p>

      <label :for="uid + '-alt'">替代文字</label>
      <el-input :id="uid + '-alt'" v-model="alt" :disabled="uploading" clearable placeholder="简要描述图片内容（可选）"
                @input="altEdited = true" />
      <p v-if="!remote" class="hint">{{ uploading ? '关闭后不会插入笔记，文件仍可能上传到资料库。' : '确认时上传到资料库根目录，笔记引用原图。' }}</p>
    </div>
    <template #footer>
      <el-button @click="close">取消</el-button>
      <el-button type="primary" :loading="uploading" :disabled="!canInsert" @click="insert">{{ submitText }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
:global(.note-image-dialog .el-dialog__title) { font-weight: 600; }
.picture { font-size: 13px; line-height: 1.55; color: var(--app-text-2); }
.picture > label { display: block; margin: 14px 0 6px; }
.url-row, .file-row { display: flex; align-items: center; gap: 8px; }
.url-row :deep(.el-input) { min-width: 0; }
.file-row { margin-top: 8px; flex-wrap: wrap; }
.file-row :deep(.el-button > span), .error :deep(.el-button > span) { gap: 5px; }
.file-row small, .filename { color: var(--app-text-3); font-size: 12px; }
.filename { flex: 1; min-width: 40px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.hint, .error { margin: 7px 0 0; font-size: 12px; overflow-wrap: anywhere; }
.error { color: var(--el-color-danger); }
.drop-zone, .stage {
  width: 100%; position: relative; display: grid; place-items: center;
  border: 1px solid var(--app-border); margin-top: 14px; border-radius: var(--radius-sm);
  background: var(--app-bg); overflow: hidden;
}
.drop-zone {
  gap: 7px; padding: 24px 6px; border-style: dashed; font: inherit;
  color: var(--app-brand-deep); cursor: pointer;
}
.drop-zone:is(:hover, :focus-visible) { background: var(--app-brand-soft); border-color: var(--app-brand); }
.drop-zone:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; }
.drop-zone span { font-size: 14px; font-weight: 600; }
.drop-zone small { color: var(--app-text-2); font-size: 12px; }
.stage { min-height: 122px; }
.stage img { display: block; max-width: 100%; max-height: min(32vh, 250px); object-fit: contain; }
.stage span { position: absolute; }
.stage small {
  position: absolute; right: 6px; bottom: 6px; padding: 2px 7px;
  background: var(--app-card); border-radius: 5px; border: 1px solid var(--app-border);
}
</style>
