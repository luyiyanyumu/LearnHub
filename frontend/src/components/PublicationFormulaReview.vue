<script setup>
import { computed, ref, watch } from 'vue'
import ExtractionBlockReview from './ExtractionBlockReview.vue'
import { renderExtractedMath } from '../utils/extractedMath.js'

const props = defineProps({
  formula: { type: Object, required: true },
  formulaCropUrl: { type: String, default: '' },
  manualCropRevision: { type: String, default: '' },
  loadFormulaCrop: { type: Function, default: null },
  evidenceKey: { type: String, default: '' },
  reviewKey: { type: String, default: '' },
  canOpenSource: { type: Boolean, default: true },
  canAdjustCrop: Boolean,
  canOpenMarkdown: Boolean,
  disabled: Boolean,
  saving: Boolean,
  error: { type: String, default: '' },
  previewDraft: { type: Function, default: null },
  recognizeFormula: { type: Function, default: null },
  recognitionMethods: { type: Array, default: () => [] },
  recognitionMethodsLoading: Boolean,
})
const emit = defineEmits(['open-source', 'open-markdown', 'formula-crop-verified', 'choose-published', 'choose-candidate', 'choose-content', 'keep-both', 'exclude', 'confirm-recognition', 'confirm-code'])

const block = computed(() => ({ type: 'formula', page: props.formula.page, latex: props.formula.latex }))
const published = computed(() => renderExtractedMath(props.formula.latex))
const coveringContent = computed(() => props.formula.coveringContent)
const candidateLatex = computed(() => props.formula.candidateResolutionLatex || props.formula.candidateLatex || '')
const candidate = computed(() => candidateLatex.value ? renderExtractedMath(candidateLatex.value) : null)
const recognitionKey = computed(() => !coveringContent.value && props.recognizeFormula && props.formulaCropUrl ? props.reviewKey : '')
const submittedChoice = ref('')
watch(() => props.saving, saving => { if (!saving) submittedChoice.value = '' })

function choose(choice) {
  submittedChoice.value = choice
  emit(choice)
}
</script>

<template>
  <ExtractionBlockReview
    :block="block"
    :formula-crop-url="formulaCropUrl"
    :load-formula-crop="loadFormulaCrop"
    :manual-crop-revision="manualCropRevision"
    :evidence-key="evidenceKey"
    :can-open-source="canOpenSource"
    :can-adjust-crop="canAdjustCrop"
    :can-open-markdown="canOpenMarkdown"
    :disabled="disabled"
    :busy="saving"
    :error="error"
    :preview-draft="previewDraft"
    :recognize-block="recognizeFormula"
    :recognition-key="recognitionKey"
    :recognition-methods="recognitionMethods"
    :recognition-methods-loading="recognitionMethodsLoading"
    :allow-code-correction="!coveringContent && !!recognizeFormula"
    formula-content-only
    @open-source="$emit('open-source')"
    @open-markdown="$emit('open-markdown')"
    @formula-crop-verified="$emit('formula-crop-verified')"
    @confirm="$emit('confirm-recognition', $event)"
    @confirm-code="$emit('confirm-code', $event)"
  >
    <template #results>
      <div class="publication-formula-options">
        <section class="publication-formula-option">
          <h6>已发布公式</h6>
          <div v-if="published.ok" class="publication-formula-math" v-html="published.html"></div>
          <pre v-else class="publication-formula-math">{{ formula.latex }}</pre>
        </section>
        <section v-if="coveringContent" class="publication-formula-option">
          <h6>当前清洗代码</h6>
          <pre class="publication-formula-code" tabindex="0" aria-label="当前清洗代码"><code>{{ coveringContent.text }}</code></pre>
          <p v-if="coveringContent.count > 1">{{ coveringContent.count }} 条旧公式标记对应同一段代码，可一次确认。</p>
          <p v-else>当前代码已包含这段公式。</p>
        </section>
        <section v-else-if="formula.candidateLiteralText" class="publication-formula-option">
          <h6>当前清洗文本</h6>
          <pre class="publication-formula-code" tabindex="0" aria-label="当前清洗文本">{{ formula.candidateLiteralText }}</pre>
        </section>
        <section v-else class="publication-formula-option">
          <h6>当前清洗公式</h6>
          <div v-if="candidate?.ok" class="publication-formula-math" v-html="candidate.html"></div>
          <pre v-else-if="candidate" class="publication-formula-math">{{ candidateLatex }}</pre>
          <p v-else-if="formula.overlappingFormulaCount">该区域有 {{ formula.overlappingFormulaCount }} 条公式，暂无法一一对应。</p>
          <p v-else>未找到对应公式。</p>
          <p v-if="formula.candidateResolutionLatex && candidate?.ok">预览已补回原编号。</p>
        </section>
      </div>
      <p v-if="formula.reason && !coveringContent" class="publication-formula-reason">{{ formula.reason }}</p>
    </template>
    <template #actions="{ canCompare, disabled: actionDisabled }">
      <el-button v-if="coveringContent" size="small" type="primary" plain
        :disabled="actionDisabled || !canCompare || !coveringContent.text"
        :loading="saving && submittedChoice === 'choose-content'" @click="choose('choose-content')">确认保留当前内容</el-button>
      <template v-else>
        <el-button v-if="formula.canUsePublished" size="small" type="primary" plain
          :disabled="actionDisabled || !published.ok"
          :loading="saving && submittedChoice === 'choose-published'" @click="choose('choose-published')">{{ formula.candidateLiteralText ? '恢复为公式' : '沿用已发布公式' }}</el-button>
        <el-button v-if="formula.canUseCandidate" size="small" type="primary" plain
          :disabled="actionDisabled || !candidate?.ok"
          :loading="saving && submittedChoice === 'choose-candidate'" @click="choose('choose-candidate')">采用当前公式</el-button>
        <el-button v-if="formula.canRetainAlongside" size="small"
          :disabled="actionDisabled || !canCompare || !published.ok"
          :loading="saving && submittedChoice === 'keep-both'" @click="choose('keep-both')">保留两版公式</el-button>
      </template>
      <el-button v-if="formula.canExclude" size="small" text
        :disabled="actionDisabled"
        :loading="saving && submittedChoice === 'exclude'" @click="choose('exclude')">排除</el-button>
    </template>
  </ExtractionBlockReview>
</template>

<style scoped>
.publication-formula-options {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 240px), 1fr));
  gap: 8px;
}
.publication-formula-option {
  min-width: 0;
  padding: 8px 10px;
  border-radius: var(--radius);
  background: var(--app-bg);
}
.publication-formula-option h6 {
  margin: 0 0 4px;
  color: var(--app-text-1);
  font-size: var(--font-caption, 12px);
  line-height: 1.6;
}
.publication-formula-option p, .publication-formula-reason {
  margin: 6px 0 0;
  color: var(--app-text-2);
  font-size: var(--font-caption, 12px);
  line-height: 1.6;
}
.publication-formula-math, .publication-formula-code {
  max-height: 248px;
  overflow: auto;
  margin: 0;
  padding-block: 6px;
}
.publication-formula-code {
  color: var(--app-text-1);
  font-size: var(--font-caption, 12px);
  line-height: 1.6;
  white-space: pre;
}
</style>
