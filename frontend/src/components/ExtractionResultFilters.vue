<script setup>
const props = defineProps({ modelValue: { type: Object, required: true }, disabled: Boolean, active: Boolean, invalid: Boolean })
const emit = defineEmits(['update:modelValue', 'clear'])
const kinds = { text: '文字', code: '代码', formula: '公式', table: '表格', image: '图片', other: '其他' }
function update(key, value) { emit('update:modelValue', { ...props.modelValue, [key]: value }) }
</script>

<template>
  <div class="result-filters" role="group" aria-label="识别结果筛选">
    <label class="kind"><span>结果类型</span>
      <el-select :model-value="modelValue.type" size="small" clearable placeholder="全部类型" aria-label="结果类型" :disabled="disabled"
        @update:model-value="update('type', $event || '')">
        <el-option v-for="(label, key) in kinds" :key="key" :value="key" :label="label" />
      </el-select>
    </label>
    <label class="search"><span>关键词</span>
      <el-input :model-value="modelValue.keyword" size="small" clearable placeholder="搜索识别内容" aria-label="筛选识别内容关键词"
        :disabled="disabled" @update:model-value="update('keyword', $event)" />
    </label>
    <div class="bounds" role="group" aria-label="置信度范围" title="按卡片显示的百分比，包含上下限">
      <span>置信度（%）</span>
      <div>
        <el-input-number :model-value="modelValue.minConfidence" :min="0" :max="100" :precision="0" :controls="false"
          size="small" placeholder="最低" aria-label="最低置信度百分比" :disabled="disabled || modelValue.unknownOnly"
          @update:model-value="update('minConfidence', Number.isFinite($event) ? $event : null)" />
        <span>至</span>
        <el-input-number :model-value="modelValue.maxConfidence" :min="0" :max="100" :precision="0" :controls="false"
          size="small" placeholder="最高" aria-label="最高置信度百分比" :disabled="disabled || modelValue.unknownOnly"
          @update:model-value="update('maxConfidence', Number.isFinite($event) ? $event : null)" />
      </div>
    </div>
    <el-checkbox :model-value="modelValue.unknownOnly" :disabled="disabled" @update:model-value="update('unknownOnly', $event)">仅未提供置信度</el-checkbox>
    <el-button size="small" :disabled="disabled || !active" @click="emit('clear')">清除筛选</el-button>
    <p v-if="invalid" class="range-error" role="alert">最低置信度不能高于最高置信度。</p>
  </div>
</template>

<style scoped>
.result-filters { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 8px 14px; margin: 12px 0; }
.result-filters label.kind, .result-filters label.search, .bounds { display: grid; gap: 4px; min-width: 0; color: var(--app-text-2); font-size: 12px; }
.kind { width: 106px; }
.search { flex: 1 1 140px; max-width: 22rem; }
.bounds > div { display: flex; align-items: center; gap: 5px; }
.bounds :deep(.el-input-number) { width: 63px; }
.result-filters :deep(.el-checkbox) { height: 24px; margin-right: 0; }
.range-error { flex-basis: 100%; margin: 0; color: var(--el-color-danger); font-size: 13px; }
</style>
