<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { QuestionFilled } from '@element-plus/icons-vue'

defineProps({ candidate: Boolean, hasFormulas: Boolean, hasFormulaComparison: Boolean, hasImageReviews: Boolean, canRecognize: Boolean })

const visible = ref(false)
const allowsHover = ref(true)
let hoverQuery

function updatePointerMode() {
  allowsHover.value = hoverQuery.matches
}

function dismissOnEscape(event) {
  if (!visible.value || event.key !== 'Escape') return
  event.stopPropagation()
  visible.value = false
}

onMounted(() => {
  hoverQuery = window.matchMedia('(hover: hover)')
  updatePointerMode()
  hoverQuery.addEventListener('change', updatePointerMode)
  document.addEventListener('keydown', dismissOnEscape, true)
})

onBeforeUnmount(() => {
  hoverQuery?.removeEventListener('change', updatePointerMode)
  document.removeEventListener('keydown', dismissOnEscape, true)
})
</script>

<template>
  <el-tooltip
    v-model:visible="visible"
    :trigger="allowsHover ? ['hover', 'focus'] : 'click'"
    effect="light"
    placement="bottom-start"
    :show-after="0"
    :hide-after="150"
    :popper-style="{ width: 'min(26rem, calc(100vw - 24px))', boxSizing: 'border-box', padding: '14px 16px' }"
  >
    <button type="button" class="help-trigger" aria-label="结构化内容块核对说明">
      <el-icon aria-hidden="true"><QuestionFilled /></el-icon>
    </button>
    <template #content>
      <div class="help-content">
        <strong>结构化内容块核对说明</strong>
        <p>置信度表示识别工具对结果的把握程度。筛选栏里的批量操作覆盖所有分页，只处理匹配且可执行的条目。</p>
        <dl>
          <dt>确认无误</dt><dd>收录当前识别结果，完成这一项的核对。</dd>
          <dt>修改</dt><dd>编辑识别结果，点「保存并确认」收录修改后的内容。</dd>
        </dl>
        <section v-if="hasFormulas">
          <strong>公式核对</strong>
          <dl>
            <template v-if="hasFormulaComparison">
              <dt>沿用已发布公式</dt><dd>把已发布版本的公式写入待发布稿。</dd>
              <dt>采用当前公式</dt><dd>在待发布稿中保留本次清洗得到的对应公式。</dd>
              <dt>保留两版公式</dt><dd>把旧公式加入待发布稿，同时保留该区域已有的公式。</dd>
              <dt>排除</dt><dd>跳过这条旧公式，保留当前清洗内容。</dd>
            </template>
            <dt>调整截图</dt><dd>带「打开原文并调整截图」的条目可重新框选。保存后，预览和下次识别都会使用新范围。</dd>
            <dt>重新识别</dt><dd>选择识别方式，对照原文检查新结果，再点「确认替换」。</dd>
            <dt>改为代码</dt><dd>原文是程序代码时，可编辑为代码块并保存。</dd>
          </dl>
        </section>
        <section v-if="hasImageReviews">
          <strong>图片文字与代码</strong>
          <p>核对代码时请留意缩进、标点和字符。确认代码后，结构化 MD 会在原图旁显示可复制的代码块。</p>
          <dl>
            <dt>保留原图</dt><dd>结束本项核对，保留原图和此前已收录的文字。本次待核对的文字不会收录。</dd>
            <dt>排除识别文字</dt><dd>保留原图，从正文和检索中移除这张图的全部识别文字，包括此前已收录的部分。</dd>
            <template v-if="canRecognize">
              <dt>重新识别</dt><dd>选择识别方式处理这张插图，检查新结果后点「确认替换」。</dd>
            </template>
          </dl>
        </section>
        <p v-if="candidate">核对结果先保存到待发布稿，发布后才会更新检索内容。</p>
      </div>
    </template>
  </el-tooltip>
</template>

<style scoped>
.help-trigger { display: inline-grid; place-items: center; flex: none; width: 30px; height: 30px; padding: 0; border: 0; border-radius: 50%; background: transparent; color: var(--app-text-2); font-size: 17px; cursor: help; }
.help-trigger:hover, .help-trigger:focus-visible { background: var(--el-color-primary-light-9); color: var(--el-color-primary); }
.help-trigger:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 1px; }
.help-content { max-height: min(70dvh, 32rem); overflow-y: auto; color: var(--app-text-2); font-size: 13px; line-height: 1.6; }
.help-content strong { color: var(--app-text-1); font-size: 14px; }
.help-content p { margin: 4px 0 0; }
.help-content section { margin-top: 10px; border-top: 1px solid var(--app-border); padding-top: 8px; }
.help-content dl { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 7px 12px; margin: 10px 0; }
.help-content dt { color: var(--app-text-1); font-weight: 600; }
.help-content dd { margin: 0; }
@media (pointer: coarse) { .help-trigger { width: 44px; height: 44px; } }
</style>
