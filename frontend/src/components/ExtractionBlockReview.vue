<script setup>
import { computed, nextTick, ref, shallowRef, useId, watch } from 'vue'
import { MAX_EXTRACTED_LATEX_CHARS, renderExtractedMath } from '../utils/extractedMath.js'
import { renderExtractedMarkdown } from '../utils/extractedMarkdown.js'
import { TERMINAL_CODE_LANGUAGES, detectTerminalCodeLanguage, terminalCodeLanguage } from '../utils/terminalCodeLanguages.js'

const props = defineProps({
  block: { type: Object, required: true },
  originalUrls: { type: Array, default: () => [] },
  formulaCropUrl: { type: String, default: '' },
  loadFormulaCrop: { type: Function, default: null },
  cloudFormulaTarget: { type: String, default: '' },
  cloudReviewDisabled: Boolean,
  evidenceKey: { type: String, default: '' },
  manualCropRevision: { type: String, default: '' },
  sourceLabel: { type: String, default: '原文裁图' },
  canOpenSource: { type: Boolean, default: true },
  canAdjustCrop: Boolean,
  canOpenMarkdown: Boolean,
  keepOriginal: Boolean,
  insertImageUrl: { type: String, default: '' },
  busy: Boolean,
  disabled: Boolean,
  readonly: Boolean,
  lockedMessage: { type: String, default: '请继续清洗这一页，补齐原文后再核对。' },
  error: { type: String, default: '' },
  batchCandidate: { type: Object, default: null },
  batchError: { type: String, default: '' },
  previewDraft: { type: Function, default: null },
  recognizeBlock: { type: Function, default: null },
  recognitionKey: { type: String, default: '' },
  recognitionMethods: { type: Array, default: () => [] },
  recognitionMethodsLoading: Boolean,
  formulaContentOnly: Boolean,
  allowCodeCorrection: Boolean,
})
const emit = defineEmits(['open-source', 'open-markdown', 'confirm', 'confirm-code', 'exclude', 'keep-original', 'insert-image', 'cloud-review', 'formula-crop-verified'])

const MAX_REVIEW_CONTENT_CHARS = 32000
const TYPE_LABELS = { text: '正文', code: '代码', formula: '公式', table: '表格' }
const EDITOR_LABELS = { formula: '修正后的 LaTeX', table: '修正后的 Markdown 表格', markdown: '修正后的 Markdown', code: '修正后的代码' }
const SOURCE_FENCE = /^(`{3,}|~{3,})([\w+-]*)[^\r\n]*\r?\n([\s\S]*?)\r?\n\1[^\S\r\n]*$/
const LANGUAGE = /^[A-Za-z\d_+-]{0,32}$/
const CODE_LANGUAGE_OPTIONS = [...TERMINAL_CODE_LANGUAGES, { value: 'plaintext', label: '纯文本' }]

function suggestCodeLanguages(query, respond) {
  const search = query.trim().toLowerCase()
  const language = terminalCodeLanguage(search)
  respond(CODE_LANGUAGE_OPTIONS.filter(option => option.value.includes(search) || option.label.includes(search) || option.value === language))
}

const HEADING_DIVIDER = /^:?-+:?$/

const inputId = useId()
const previewHeadingId = useId()
const languageHintId = useId()
const methodId = useId()
const cloudHelpId = useId()
const editButton = ref(null)
const editor = ref(null)
const recognitionButton = ref(null)
const batchCandidateButton = ref(null)
const methodSelect = ref(null)
const imageErrors = ref([])
const loadedUrl = ref('')
const loadedEvidenceKey = ref('')
const openedSource = ref(false)
const formulaCropFrame = ref(null)
const formulaCropVisible = ref(false)
const formulaCrop = ref(null)
const editing = ref(false)
const draftType = ref('text')
const draftText = ref('')
const draftLanguage = ref('')
const draftPreview = shallowRef(null)
const editedCandidate = ref(null)
const submittedAction = ref('')
const recognitionOpen = ref(false)
const recognitionMethod = ref('')
const recognizing = ref(false)
const recognitionError = ref('')
const recognitionDraft = ref(false)
const batchDraft = ref(null)
let recognitionSeq = 0

const availableUrls = computed(() => [...new Set(props.originalUrls.filter(url => typeof url === 'string' && url))])
const refreshedEvidenceUrl = computed(() => {
  if (!loadedUrl.value || !props.evidenceKey || loadedEvidenceKey.value !== props.evidenceKey) return ''
  const source = evidenceUrlIdentity(loadedUrl.value)
  return availableUrls.value.find(url => evidenceUrlIdentity(url) === source) || ''
})
const fallbackUrl = computed(() => refreshedEvidenceUrl.value
  ? loadedUrl.value
  : availableUrls.value.find(url => !imageErrors.value.includes(url)) || '')
const hasFormulaCrop = computed(() => !!props.formulaCropUrl && !!props.loadFormulaCrop)
const originalUrl = computed(() => hasFormulaCrop.value
  ? formulaCrop.value?.url || (formulaCrop.value?.failed ? fallbackUrl.value : '')
  : fallbackUrl.value)
const originalHref = computed(() => formulaCrop.value?.url || refreshedEvidenceUrl.value || originalUrl.value)
const effectiveSourceLabel = computed(() => formulaCrop.value?.url ? '原文裁图' : props.sourceLabel)
const sourcePageLabel = computed(() => `第 ${props.block.page} ${props.block.coordinateUnit === 'chapter' ? '节' : '页'}`)
const originalLoaded = computed(() => Boolean(originalUrl.value) && loadedUrl.value === originalUrl.value)
const formulaCropReady = computed(() => formulaCrop.value?.status === 'complete' && originalLoaded.value)
const canCompare = computed(() => (hasFormulaCrop.value ? formulaCropReady.value : originalLoaded.value) || openedSource.value)
const controlsDisabled = computed(() => props.busy || props.disabled || recognizing.value)
const mayInsertImage = computed(() => {
  if (!props.insertImageUrl || !originalLoaded.value || controlsDisabled.value || props.readonly || editing.value || recognitionOpen.value) return false
  if (hasFormulaCrop.value) {
    const revision = formulaCrop.value?.revision
    return formulaCropReady.value && props.insertImageUrl === props.formulaCropUrl
      && typeof revision === 'string' && /^[a-f0-9]{64}$/i.test(revision)
  }
  return evidenceUrlIdentity(originalHref.value) === evidenceUrlIdentity(props.insertImageUrl)
})
const typeOptions = computed(() => {
  if (props.formulaContentOnly) return {
    formula: '公式', markdown: '正文与公式', ...(props.allowCodeCorrection ? { code: TYPE_LABELS.code } : {}),
  }
  if (props.block.localImageScanReview) return props.block.type === 'code' ? { code: '图片内代码' } : { text: '图片内文字' }
  if (['figure', 'image'].includes(props.block.type)) return { text: '正文' }
  return props.block.type === 'formula' ? { ...TYPE_LABELS, markdown: '正文与公式' } : TYPE_LABELS
})
const manualCodeCorrection = computed(() => props.allowCodeCorrection && editing.value && !recognitionDraft.value)
const recognitionSupported = computed(() => !!props.recognizeBlock && !!props.recognitionKey)
const selectedRecognitionMethod = computed(() => props.recognitionMethods.find(option => option.value === recognitionMethod.value && option.available))
const formulaRecognitionHint = computed(() => recognitionMethod.value === 'vision' && props.block.type === 'formula' && !props.block.localImageScanReview
  ? '仅对复杂公式额外核对，将原文裁图、LaTeX 和渲染图发给同一模型。有差异时最多重试 2 次，可能增加费用。修正结果由你确认。'
  : '')
const cloudFormulaReviewHint = computed(() =>
  `将这条公式的原文裁图和现有 LaTeX 发给 ${props.cloudFormulaTarget}，一致时自动确认。复杂公式另附渲染图，有差异时最多重试 2 次，可能增加费用。修正结果由你确认。`)
const imageRecognitionHint = computed(() => {
  switch (recognitionMethod.value) {
    case 'ocr': return selectedRecognitionMethod.value?.localEndpoint === true
      ? '使用本地 OCR 识别这张内嵌原图。' : '将这张内嵌原图提交给已配置的文字 OCR 服务。'
    case 'deepseek_ocr': return '将这张内嵌原图提交给所选 OCR 服务。'
    case 'vision': return '将这张内嵌原图发送给已配置的多模态模型。'
    default: return '选择一种方式重新识别这张内嵌原图。'
  }
})
const mayRecognize = computed(() => recognitionSupported.value && recognitionOpen.value && !editing.value
  && !controlsDisabled.value && !props.readonly && !!selectedRecognitionMethod.value && (!hasFormulaCrop.value || formulaCropReady.value))
const mayCloudReview = computed(() => !!props.cloudFormulaTarget && formulaCropReady.value && !editing.value
  && !controlsDisabled.value && !recognitionOpen.value && !props.cloudReviewDisabled && !props.readonly)

watch([formulaCropFrame, hasFormulaCrop], ([frame, available], _, onCleanup) => {
  if (!frame || !available || formulaCropVisible.value) return
  if (typeof IntersectionObserver !== 'function') {
    formulaCropVisible.value = true
    return
  }
  const observer = new IntersectionObserver(entries => {
    if (entries.some(entry => entry.isIntersecting)) {
      formulaCropVisible.value = true
      observer.disconnect()
    }
  })
  observer.observe(frame)
  onCleanup(() => observer.disconnect())
}, { flush: 'post' })

watch([formulaCropVisible, () => props.formulaCropUrl, () => props.evidenceKey], async ([visible, url], _, onCleanup) => {
  formulaCrop.value = null
  if (!visible || !url || !hasFormulaCrop.value) return
  const request = new AbortController()
  let imageUrl = ''
  onCleanup(() => {
    request.abort()
    if (imageUrl) URL.revokeObjectURL(imageUrl)
  })
  try {
    const { blob, status, revision } = await props.loadFormulaCrop(url, request.signal)
    if (request.signal.aborted) return
    imageUrl = URL.createObjectURL(blob)
    formulaCrop.value = { url: imageUrl, status, revision }
  } catch {
    if (!request.signal.aborted) formulaCrop.value = { failed: true }
  }
})

watch(() => availableUrls.value.join('\n'), () => { imageErrors.value = [] })
watch(() => props.evidenceKey, () => {
  loadedUrl.value = ''
  openedSource.value = false
})
watch(() => props.busy, busy => { if (!busy) submittedAction.value = '' })
watch(() => props.recognitionKey, () => {
  ++recognitionSeq
  recognizing.value = false
  recognitionOpen.value = false
  recognitionMethod.value = ''
  recognitionError.value = ''
  if (recognitionDraft.value && !batchDraft.value) {
    recognitionDraft.value = false
    editing.value = false
  }
}, { flush: 'sync' })

watch(() => props.manualCropRevision, () => {
  if (recognitionDraft.value) {
    recognitionDraft.value = false
    batchDraft.value = null
    editing.value = false
  }
})

function evidenceUrlIdentity(value) {
  const url = new URL(value, 'http://learnhub.local')
  url.searchParams.delete('artifactRevision')
  return url.href
}

function onImageResult(event) {
  const url = event.currentTarget.getAttribute('src')
  if (url !== originalUrl.value) return
  if (event.type === 'load') {
    loadedUrl.value = url
    loadedEvidenceKey.value = props.evidenceKey
    if (formulaCrop.value?.url === url && formulaCrop.value.status === 'complete') emit('formula-crop-verified')
  } else {
    if (loadedUrl.value === url) loadedUrl.value = ''
    if (formulaCrop.value?.url === url) formulaCrop.value = { failed: true }
    else imageErrors.value = [...imageErrors.value, url]
  }
}

function openSource() {
  openedSource.value = true
  emit('open-source')
}

function openCropFromPreview(event) {
  if (!props.canAdjustCrop || !props.canOpenSource) return
  event.preventDefault()
  openSource()
}

function cloudReview() {
  if (mayCloudReview.value) emit('cloud-review')
}

const candidateType = computed(() => {
  if (props.block.localImageScanReview) return props.block.type === 'code' ? 'code' : 'text'
  if (props.block.latexStatus === 'needs_review') return 'formula'
  return props.block.type === 'codeblock' ? 'code' : Object.hasOwn(TYPE_LABELS, props.block.type) ? props.block.type : 'text'
})
const resultTypeLabel = computed(() => {
  const type = editing.value ? draftType.value : candidateType.value
  if (!editing.value && type === 'text' && props.block.type === 'markdown') return '格式化文字'
  if (type === 'text') return '文字'
  if (type === 'markdown') return '正文与公式'
  return TYPE_LABELS[type]
})
const candidateText = computed(() => {
  const block = props.block
  if (candidateType.value === 'formula') return block.latex || ''
  if (candidateType.value === 'table') return block.markdown || block.cleanText || block.rawText || ''
  if (candidateType.value === 'code') return sourceFence.value?.[3] ?? (block.cleanText || block.rawText || block.text || block.markdown || '')
  return block.presentation?.questionText || block.cleanText || block.rawText || block.text || ''
})
const sourceFence = computed(() => (props.block.markdown || '').trim().match(SOURCE_FENCE))
const candidateMath = computed(() => !editing.value && candidateType.value === 'formula'
  ? renderExtractedMath(candidateText.value) : null)
const candidateHtml = computed(() => {
  if (!editing.value && ['table', 'markdown'].includes(props.block.type)) {
    const source = props.block.markdown || candidateText.value
    if (source.trim()) return renderExtractedMarkdown(source).html
  }
  return ''
})
const hasCandidate = computed(() => Boolean(candidateText.value.trim() || candidateHtml.value))
const draftLimit = computed(() => draftType.value === 'formula' ? MAX_EXTRACTED_LATEX_CHARS : MAX_REVIEW_CONTENT_CHARS)
const detectedDraftLanguage = computed(() => editing.value && draftType.value === 'code' && !draftLanguage.value
  ? detectTerminalCodeLanguage(draftText.value) : '')
const detectedLanguageLabel = computed(() => TERMINAL_CODE_LANGUAGES.find(option => option.value === detectedDraftLanguage.value)?.label)
const effectiveDraftLanguage = computed(() => draftType.value === 'code' ? draftLanguage.value || detectedDraftLanguage.value : '')
const draftMath = computed(() => editing.value && draftType.value === 'formula' && draftText.value.trim()
  ? renderExtractedMath(draftText.value) : null)

function tableSourceIsEditable(value) {
  const lines = value.trim().split(/\r?\n/)
  return lines.length >= 2 && lines[0].includes('|')
    && lines[1].trim().replace(/^\||\|$/g, '').split('|').every(cell => HEADING_DIVIDER.test(cell.trim()))
}

const draftError = computed(() => {
  if (editedCandidate.value && (editedCandidate.value.type !== candidateType.value || editedCandidate.value.text !== candidateText.value))
    return '识别结果已更新，请取消修改后重新核对。'
  if (batchDraft.value && !sameBatchCandidate(batchDraft.value, props.batchCandidate))
    return '请等待批量识别结果更新，或重新打开新结果。'
  if (!draftText.value.trim()) return ''
  if (draftText.value.length > draftLimit.value) return '修正内容过长，请缩短后再保存。'
  if (draftType.value === 'formula' && !draftMath.value?.ok) return draftMath.value?.error || '请输入有效的 LaTeX。'
  if (draftType.value === 'code' && !LANGUAGE.test(draftLanguage.value)) return '语言标记可用字母、数字、下划线、加号和连字符。'
  if (draftType.value === 'table' && !tableSourceIsEditable(draftText.value)) return '请填写 Markdown 表格的表头、分隔行和数据行。'
  return ''
})

const draftPreviewInput = computed(() => {
  if (!editing.value || !props.previewDraft || !draftText.value.trim() || draftError.value) return null
  return {
    blockType: props.block.type,
    blockLevel: props.block.level ?? 0,
    inlineFormula: props.block.presentation?.placement === 'inline',
    contentType: draftType.value,
    content: draftType.value === 'formula' ? draftMath.value.latex : draftText.value,
    ...(effectiveDraftLanguage.value ? { language: effectiveDraftLanguage.value } : {}),
  }
})

watch(draftPreviewInput, (input, _, onCleanup) => {
  draftPreview.value = input ? { pending: true } : null
  if (!input) return
  const request = new AbortController()
  const timer = setTimeout(async () => {
    try {
      const result = await props.previewDraft(input, request.signal)
      if (!request.signal.aborted) draftPreview.value = { ...renderExtractedMarkdown(result.markdown), input }
    } catch (failure) {
      if (!request.signal.aborted) draftPreview.value = { error: failure?.message || '暂时无法显示预览。' }
    }
  }, 180)
  onCleanup(() => {
    clearTimeout(timer)
    request.abort()
  })
})

const validatedPreviewReady = computed(() => !!draftPreview.value?.html && !draftPreview.value.errors.length
  && draftPreview.value.input === draftPreviewInput.value)
const mayConfirm = computed(() => canCompare.value && !controlsDisabled.value && !props.readonly && (editing.value
  ? Boolean(draftText.value.trim()) && !draftError.value
    && (!(draftType.value === 'markdown' || props.formulaContentOnly && props.previewDraft) || validatedPreviewReady.value)
  : hasCandidate.value && (!candidateMath.value || candidateMath.value.ok)))

async function openEditor(type, content, language = '', fromRecognition = false, fromBatch = null) {
  editedCandidate.value = { type: candidateType.value, text: candidateText.value }
  draftType.value = type
  draftText.value = content
  draftLanguage.value = language
  recognitionOpen.value = false
  recognitionDraft.value = fromRecognition
  batchDraft.value = fromBatch
  editing.value = true
  await nextTick()
  editor.value?.focus()
}

async function beginEdit() {
  if (props.allowCodeCorrection) return openEditor('code', '')
  const type = candidateType.value
  const content = type === 'table' && !tableSourceIsEditable(candidateText.value) ? '' : candidateText.value
  await openEditor(type, content, sourceFence.value?.[2] || '')
}

async function cancelEdit() {
  const returnButton = batchDraft.value ? batchCandidateButton : recognitionDraft.value ? recognitionButton : editButton
  editing.value = false
  recognitionDraft.value = false
  batchDraft.value = null
  await nextTick()
  const target = returnButton.value || editButton.value
  target?.$el.focus()
}

function sameBatchCandidate(first, second) {
  return !!second && first.method === second.method && first.contentType === second.contentType && first.content === second.content
}

function hasRecognitionContent(result) {
  return typeof result?.content === 'string' && !!result.content.trim() && Object.hasOwn(typeOptions.value, result.contentType)
}

async function openRecognitionResult(result, fromBatch = false) {
  const code = result.contentType === 'code' ? result.content.trim().match(SOURCE_FENCE) : null
  const originalLanguage = props.block.localImageScanReview && result.contentType === 'code' ? sourceFence.value?.[2] : ''
  await openEditor(result.contentType, code?.[3] ?? result.content, code?.[2] || result.language || originalLanguage, true, fromBatch ? result : null)
}

async function openBatchCandidate() {
  if (editing.value || controlsDisabled.value || props.readonly || !hasRecognitionContent(props.batchCandidate)) return
  await openRecognitionResult(props.batchCandidate, true)
}

async function openRecognition() {
  if (!recognitionSupported.value || controlsDisabled.value || props.readonly) return
  recognitionOpen.value = true
  recognitionError.value = ''
  await nextTick()
  methodSelect.value?.focus?.()
}

async function cancelRecognition() {
  if (recognizing.value) return
  recognitionOpen.value = false
  recognitionError.value = ''
  await nextTick()
  recognitionButton.value?.$el.focus()
}

async function startRecognition() {
  if (!mayRecognize.value) return
  const seq = ++recognitionSeq
  const method = recognitionMethod.value
  recognizing.value = true
  recognitionError.value = ''
  try {
    const result = await props.recognizeBlock(method)
    if (seq !== recognitionSeq || !result) return
    if (!hasRecognitionContent(result) || result.method !== method) {
      if (props.block.localImageScanReview)
        throw new Error(`这次未得到可替换的图片${candidateType.value === 'code' ? '代码' : '文字'}，可更换识别方式或对照原图修改。`)
      throw new Error(props.formulaContentOnly && !props.allowCodeCorrection
        ? '没有识别到可核对的公式。请尝试其他识别方式，或打开原文核对。' : '这次识别没有返回可核对的内容。')
    }
    recognizing.value = false
    await openRecognitionResult(result)
  } catch (failure) {
    if (seq === recognitionSeq) recognitionError.value = failure?.message || '重新识别失败，请重试。'
  } finally {
    if (seq === recognitionSeq) recognizing.value = false
  }
}

function confirm() {
  if (!mayConfirm.value) return
  submittedAction.value = 'confirm'
  if (!editing.value) emit('confirm', props.block.localImageScanReview ? { contentType: candidateType.value } : {})
  else emit(manualCodeCorrection.value ? 'confirm-code' : 'confirm', {
    content: draftType.value === 'formula' ? draftMath.value.latex : draftText.value,
    contentType: draftType.value,
    ...(effectiveDraftLanguage.value ? { language: effectiveDraftLanguage.value } : {}),
  })
}

function exclude() {
  if (controlsDisabled.value || props.readonly) return
  submittedAction.value = 'exclude'
  emit('exclude')
}

function keep() {
  if (controlsDisabled.value || props.readonly || !props.keepOriginal || !originalLoaded.value) return
  submittedAction.value = 'keep-original'
  emit('keep-original')
}

function insertImage() {
  if (!mayInsertImage.value) return
  submittedAction.value = 'insert-image'
  emit('insert-image', hasFormulaCrop.value ? { cropRevision: formulaCrop.value.revision } : {})
}
</script>

<template>
  <div class="review-comparison" :aria-busy="busy">
    <div ref="formulaCropFrame" class="review-column">
      <h5>{{ effectiveSourceLabel }} <span>{{ sourcePageLabel }}</span></h5>
      <a
        v-if="originalUrl"
        :key="originalUrl"
        :href="originalHref"
        class="review-original"
        :target="canAdjustCrop && canOpenSource ? undefined : '_blank'"
        rel="noopener noreferrer"
        :aria-label="canAdjustCrop && canOpenSource ? `打开${sourcePageLabel}原文并调整截图` : `在新标签中打开${sourcePageLabel}${effectiveSourceLabel}`"
        @click.exact="openCropFromPreview"
      >
        <img
          :src="originalUrl"
          :alt="`${sourcePageLabel}${effectiveSourceLabel}`"
          loading="lazy"
          decoding="async"
          @load="onImageResult"
          @error="onImageResult"
        />
      </a>
      <p v-if="formulaCrop?.status === 'possible-clipping'" class="review-hint review-crop-warning" role="status">
        {{ canAdjustCrop && canOpenSource ? '裁图可能不全，可打开原文重新框选。' : '裁图可能不全，请打开原文核对。' }}
      </p>
      <p v-else-if="formulaCrop && formulaCrop.status !== 'complete'" class="review-hint review-crop-warning" role="status">
        {{ canAdjustCrop && canOpenSource ? '当前截图范围不可用，可在原文页上重新框选。' : '无法核验裁图范围，请打开原文核对。' }}
      </p>
      <p v-else-if="originalUrl && !originalLoaded || hasFormulaCrop && !formulaCrop" class="review-hint">正在加载原文…</p>
      <p v-else-if="!originalUrl && block.localImageScanReview" class="review-hint">内嵌原图未能加载。<template v-if="canOpenSource">可打开原文对照。</template></p>
      <p v-else-if="!originalUrl" class="review-hint">
        {{ canOpenSource ? '当前区域无法生成图片，可打开原文对照。' : '当前区域暂无可用的原文图片。' }}
      </p>
      <div v-if="canOpenSource || canOpenMarkdown" class="review-actions">
        <el-button v-if="canOpenSource" size="small" plain @click="openSource">{{ canAdjustCrop ? '打开原文并调整截图' : '打开原文' }}</el-button>
        <el-button v-if="canOpenMarkdown" size="small" plain @click="emit('open-markdown')">打开结构化 MD</el-button>
      </div>
    </div>

    <div class="review-column">
      <h5>{{ editing ? (recognitionDraft ? '待替换结果' : '修改后类型') : '识别结果' }}
        <el-tag v-if="editing || (hasCandidate && !$slots.results)" size="small" effect="plain">{{ resultTypeLabel }}</el-tag>
      </h5>
      <template v-if="editing">
        <p v-if="recognitionDraft" class="review-hint" role="status">已生成新的识别结果，请对照原文后确认替换。</p>
        <div class="review-editor-options">
          <label v-if="!manualCodeCorrection && Object.keys(typeOptions).length > 1">
            <span>内容类型</span>
            <el-select v-model="draftType" size="small" :disabled="controlsDisabled" aria-label="选择修正后的内容类型">
              <el-option v-for="(label, value) in typeOptions" :key="value" :label="label" :value="value" />
            </el-select>
          </label>
          <label v-if="draftType === 'code'">
            <span>编程语言</span>
            <el-autocomplete v-model="draftLanguage" :fetch-suggestions="suggestCodeLanguages" size="small"
              maxlength="32" placeholder="留空自动识别" :disabled="controlsDisabled" aria-label="编程语言"
              :aria-describedby="detectedLanguageLabel ? languageHintId : undefined">
              <template #default="{ item }">{{ item.label }}</template>
            </el-autocomplete>
          </label>
        </div>
        <p v-if="detectedLanguageLabel" :id="languageHintId" class="review-hint" role="status">
          自动识别为 {{ detectedLanguageLabel }}
        </p>
        <label :for="inputId" class="review-editor-label">
          {{ EDITOR_LABELS[draftType] || '修正后的内容' }}
        </label>
        <el-input
          :id="inputId"
          ref="editor"
          v-model="draftText"
          type="textarea"
          :autosize="{ minRows: 3, maxRows: 8 }"
          :maxlength="draftLimit"
          :disabled="controlsDisabled"
          spellcheck="false"
        />
        <section v-if="draftPreview" class="review-preview" :aria-labelledby="previewHeadingId" :aria-busy="!!draftPreview.pending">
          <h6 :id="previewHeadingId">渲染预览</h6>
          <p v-if="draftPreview.pending" class="review-hint">正在更新预览…</p>
          <p v-else-if="draftPreview.error" class="review-error" role="status">{{ draftPreview.error }}</p>
          <template v-else>
            <div class="review-candidate review-preview-content" tabindex="0" v-html="draftPreview.html"></div>
            <p v-for="message in draftPreview.errors" :key="message" class="review-error" role="status">{{ message }}</p>
          </template>
        </section>
        <section v-else-if="formulaContentOnly && !previewDraft && draftMath?.ok" class="review-preview" :aria-labelledby="previewHeadingId">
          <h6 :id="previewHeadingId">渲染预览</h6>
          <div class="review-candidate review-preview-content" tabindex="0" v-html="draftMath.html"></div>
        </section>
        <p v-if="draftError" class="review-error" role="status">{{ draftError }}</p>
        <p v-else-if="draftType === 'table' && !draftText" class="review-hint">用竖线分隔各列，第二行填写分隔线。</p>
      </template>
      <template v-else>
        <slot name="results">
          <div v-if="candidateMath?.ok" class="review-candidate" aria-label="识别公式预览" v-html="candidateMath.html"></div>
          <pre v-else-if="hasCandidate && ['code', 'formula'].includes(candidateType)" class="review-code"><code>{{ candidateText }}</code></pre>
          <div v-else-if="candidateHtml" class="review-candidate" v-html="candidateHtml"></div>
          <p v-else-if="hasCandidate" class="review-text">{{ candidateText }}</p>
          <p v-else class="review-hint">没有可确认的识别内容。</p>
          <p v-if="hasCandidate && candidateMath && !candidateMath.ok" class="review-hint">{{ candidateMath.error }}</p>
        </slot>
      </template>

      <p v-if="error" class="review-error" role="alert">{{ error }}</p>
      <p v-if="batchError && !editing" class="review-hint">{{ batchError }}</p>
      <p v-if="readonly" class="review-hint">{{ lockedMessage }}</p>
      <template v-else>
        <p v-if="!$slots.actions && !canCompare && !originalUrl && canOpenSource" class="review-hint">打开原文对照后即可确认。</p>
        <div class="review-actions">
          <slot v-if="!editing && $slots.actions" name="actions" :can-compare="canCompare" :disabled="controlsDisabled || recognitionOpen" />
          <template v-else>
            <el-button
              v-if="keepOriginal && !editing && !hasCandidate"
              size="small"
              type="primary"
              :disabled="controlsDisabled || !originalLoaded"
              :loading="busy && submittedAction === 'keep-original'"
              @click="keep"
            >保留原图</el-button>
            <el-button
              v-else
              size="small"
              type="primary"
              :disabled="!mayConfirm"
              :loading="busy && submittedAction === 'confirm'"
              @click="confirm"
            >{{ recognitionDraft ? '确认替换' : editing ? '保存并确认' : '确认无误' }}</el-button>
            <el-button v-if="editing" size="small" :disabled="controlsDisabled" @click="cancelEdit">{{ recognitionDraft ? '取消' : '取消修改' }}</el-button>
            <el-button v-else-if="!allowCodeCorrection" ref="editButton" size="small" :disabled="controlsDisabled" @click="beginEdit">修改</el-button>
            <el-button
              v-if="!editing && hasRecognitionContent(batchCandidate)"
              ref="batchCandidateButton"
              size="small"
              plain
              type="primary"
              :disabled="controlsDisabled"
              @click="openBatchCandidate"
            >查看新结果</el-button>
            <el-button
              v-if="keepOriginal && !editing && hasCandidate"
              size="small"
              :disabled="controlsDisabled || !originalLoaded"
              :loading="busy && submittedAction === 'keep-original'"
              @click="keep"
            >保留原图</el-button>
            <el-button
              v-if="insertImageUrl && !editing"
              size="small"
              :disabled="!mayInsertImage"
              :loading="busy && submittedAction === 'insert-image'"
              @click="insertImage"
            >按图片插入</el-button>
            <el-button
              v-if="!editing"
              size="small"
              text
              :disabled="controlsDisabled"
              :loading="busy && submittedAction === 'exclude'"
              @click="exclude"
            >{{ block.localImageScanReview ? '排除识别文字' : '排除' }}</el-button>
          </template>
          <el-button
            v-if="allowCodeCorrection && !editing"
            ref="editButton"
            size="small"
            :disabled="controlsDisabled || recognitionOpen"
            @click="beginEdit"
          >改为代码</el-button>
          <el-button
            v-if="recognitionSupported && !editing"
            ref="recognitionButton"
            size="small"
            plain
            :disabled="controlsDisabled || recognitionOpen || hasFormulaCrop && !formulaCropReady"
            :aria-expanded="recognitionOpen"
            :aria-controls="recognitionOpen ? `${methodId}-picker` : undefined"
            @click="openRecognition"
          >重新识别</el-button>
          <el-button
            v-if="cloudFormulaTarget && !editing"
            size="small"
            plain
            :disabled="!mayCloudReview"
            :aria-describedby="mayCloudReview ? cloudHelpId : undefined"
            @click="cloudReview"
          >云端核对这条</el-button>
        </div>
        <p v-if="mayCloudReview" :id="cloudHelpId" class="review-hint review-cloud-disclosure">
          {{ cloudFormulaReviewHint }}
        </p>
        <div v-if="recognitionOpen" :id="`${methodId}-picker`" class="review-recognition">
          <label :for="methodId" class="review-method-label">识别方式</label>
          <el-select
            :id="methodId"
            ref="methodSelect"
            v-model="recognitionMethod"
            size="small"
            placeholder="请选择识别方式"
            :disabled="controlsDisabled || recognitionMethodsLoading"
            aria-label="选择单块识别方式"
            @change="recognitionError = ''"
          >
            <el-option
              v-for="option in recognitionMethods"
              :key="option.value"
              :label="option.available ? option.label : `${option.label}（不可用）`"
              :value="option.value"
              :disabled="!option.available"
            />
          </el-select>
          <p v-if="recognitionMethodsLoading" class="review-hint" role="status">正在检查识别方式…</p>
          <p v-else-if="!recognitionMethods.some(option => option.available)" class="review-hint" role="status">暂无可用的识别方式，请检查 OCR 服务或模型设置。</p>
          <p v-else class="review-hint">
            <template v-if="block.localImageScanReview">{{ imageRecognitionHint }}</template>
            <template v-else-if="recognitionMethod === 'deepseek_ocr'">仅将当前内容块的原文裁图提交给云端 OCR。</template>
            <template v-else-if="allowCodeCorrection">只识别当前原文裁图，按识别到的公式或代码预览。</template>
            <template v-else-if="formulaContentOnly">只识别当前原文裁图。图中的多条公式按原图顺序预览。</template>
            <template v-else-if="recognitionMethod === 'vision' && block.type === 'formula'">只识别当前裁图，并按原图顺序预览其中的正文和公式。</template>
            <template v-else>只识别当前内容块。</template>
            {{ formulaRecognitionHint }}
          </p>
          <p v-if="recognitionError" class="review-error" role="alert">{{ recognitionError }}</p>
          <div class="review-actions">
            <el-button size="small" type="primary" :disabled="!mayRecognize" :loading="recognizing" @click="startRecognition">{{ recognizing ? '正在识别' : '开始识别' }}</el-button>
            <el-button size="small" :disabled="recognizing" @click="cancelRecognition">取消</el-button>
          </div>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.review-comparison {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
  margin-top: 12px;
}
.review-column {
  min-width: 0;
  padding: 12px;
  border: 1px solid var(--app-border);
  border-radius: var(--radius);
  background: var(--app-card);
}
.review-column h5 {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 8px;
  align-items: baseline;
  margin: 0 0 8px;
  color: var(--app-text-1);
  font-size: var(--font-caption, 12px);
  line-height: 1.6;
}
.review-column h5 span { color: var(--app-text-2); font-weight: 400; }
.review-original {
  display: inline-block;
  max-width: 100%;
  margin-bottom: 6px;
  vertical-align: top;
}
.review-original img {
  display: block;
  max-width: 100%;
  max-height: 248px;
  object-fit: contain;
  object-position: left center;
}
.review-candidate { max-height: 248px; overflow: auto; overflow-wrap: anywhere; }
.review-candidate :deep(table) { border-collapse: collapse; }
.review-candidate :deep(th), .review-candidate :deep(td) {
  border: 1px solid var(--app-border);
  padding: 4px 8px;
}
.review-candidate :deep(pre), .review-code {
  max-height: 248px;
  overflow: auto;
  padding: 8px;
  margin: 0;
  border-radius: var(--radius);
  background: var(--app-bg);
}
.review-preview {
  min-width: 0;
  margin-top: 10px;
  padding: 8px 10px;
  border: 1px solid var(--app-border);
  border-radius: var(--radius);
  background: var(--app-bg);
}
.review-preview h6 {
  margin: 0 0 4px;
  color: var(--app-text-2);
  font-size: var(--font-caption, 12px);
}
.review-preview-content { color: var(--app-text-1); font-size: 15px; line-height: 1.85; }
.review-preview-content :deep(> :first-child) { margin-top: 0; }
.review-preview-content :deep(> :last-child), .review-preview p:last-child { margin-bottom: 0; }
.review-preview-content :deep(.structured-math-block) { display: block; overflow: auto; text-align: center; }
.review-preview-content :deep(.structured-math-error) { color: var(--el-color-danger); white-space: pre-wrap; }
.review-preview-content :deep(.structured-table-scroll) { max-width: 100%; overflow: auto; }
.review-preview-content:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; }
.review-text {
  max-height: 248px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.7;
  margin: 0;
}
.review-hint, .review-error { margin: 0 0 8px; font-size: var(--font-caption, 12px); line-height: 1.6; }
.review-hint { color: var(--app-text-2); }
.review-crop-warning { color: var(--app-text-1); font-weight: 600; }
.review-cloud-disclosure { margin-top: 6px; overflow-wrap: anywhere; }
.review-error { color: var(--el-color-danger); }
.review-editor-options, .review-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.review-editor-options label { min-width: 0; flex: 1 1 126px; max-width: 210px; }
.review-editor-options :deep(.el-select) { width: 100%; }
.review-editor-options label span, .review-editor-label {
  display: block;
  margin-bottom: 4px;
  color: var(--app-text-2);
  font-size: var(--font-caption, 12px);
}
.review-editor-label, .review-actions { margin-top: 8px; }
.review-actions :deep(.el-button + .el-button) { margin-left: 0; }
.review-recognition {
  display: grid;
  justify-items: start;
  gap: 6px;
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--app-border);
}
.review-recognition :deep(.el-select) { width: min(100%, 270px); }
.review-recognition .review-actions, .review-recognition .review-hint, .review-recognition .review-error { margin: 0; }
.review-method-label { color: var(--app-text-2); font-size: var(--font-caption, 12px); }

@media (max-width: 680px) {
  .review-comparison { grid-template-columns: minmax(0, 1fr); }
  .review-original img { max-height: 210px; }
}
</style>
