<script setup>
import { computed, ref } from 'vue'
import { ArrowDown, ArrowRight, ArrowLeft, ArrowUp, Bold, RotateCcw, X } from '@lucide/vue'

const props = defineProps({
  mind: Boolean, direction: String, node: Object, edge: Object,
})
const emit = defineEmits(['change', 'arrange', 'close'])
const textField = ref(null)
const shapes = [
  ['round', '圆角'], ['rect', '矩形'], ['pill', '胶囊'],
  ['ellipse', '椭圆'], ['diamond', '菱形'], ['underline', '下划线'],
]
const styles = [['curve', '曲线'], ['line', '直线'], ['elbow', '折线']]
const directions = [['LR', '向右', ArrowRight], ['TD', '向下', ArrowDown], ['RL', '向左', ArrowLeft], ['BT', '向上', ArrowUp]]
const swatches = ['#263648', '#ffffff', '#128478', '#4676dc', '#9264de', '#d9627a', '#e58437']
const paints = computed(() => props.node ? [['fill', '填充'], ['stroke', '描边'], ['color', '文字']] : [['color', '线条']])
const item = computed(() => props.node || props.edge)
const change = (key, value) => emit('change', key, value)
defineExpose({ focus() { textField.value?.focus(); textField.value?.select() } })
</script>

<template>
  <aside class="diagram-properties" aria-label="格式设置">
    <div class="prop-title"><strong>{{ node ? '节点样式' : edge ? '连线样式' : '画布布局' }}</strong>
      <button type="button" aria-label="收起格式面板" title="收起格式面板" @click="emit('close')"><X /></button>
    </div>
    <template v-if="item">
      <el-input :key="(node ? 'n' : 'e') + item.id" ref="textField" :model-value="item.text || ''"
                :aria-label="node ? '节点文字' : '连线文字'" :type="node ? 'textarea' : 'text'" :autosize="{ minRows: 2, maxRows: 5 }"
                :placeholder="node ? '输入节点文字' : '连线文字（可选）'" maxlength="2000" resize="none" @input="change('text', $event)" />
      <template v-if="node">
        <div class="type-tools">
          <el-input-number :model-value="node.fontSize || 16" :min="8" :max="96" :step="1" :precision="0"
                           aria-label="字号" @change="change('fontSize', $event || 16)" />
          <button type="button" class="bold" :aria-pressed="!!node.bold" aria-label="加粗" title="加粗" @click="change('bold', !node.bold)"><Bold /></button>
        </div>
        <div class="prop-label">形状</div>
        <div class="prop-grid">
          <button v-for="[key, label] in shapes" :key="key" type="button" :aria-pressed="(node.shape || 'rect') === key"
                  @click="change('shape', key)"><i :class="'sample ' + key" />{{ label }}</button>
        </div>
      </template>
      <template v-else>
        <div class="prop-label">线型</div>
        <div class="prop-grid">
          <button v-for="[key, label] in styles" :key="key" type="button"
                  :aria-pressed="(edge.style || (mind ? 'curve' : 'elbow')) === key" @click="change('style', key)">
            <svg viewBox="0 0 24 16" aria-hidden="true"><path :d="key === 'curve' ? 'M1 14 C14 14 10 2 23 2' : key === 'elbow' ? 'M1 14H12V2H23' : 'M1 14L23 2'" /></svg>
            {{ label }}
          </button>
        </div>
        <div class="type-tools">
          <span>粗细</span>
          <el-input-number :model-value="edge.width ?? (mind ? 3.5 : 1.75)" :step=".5" :min=".5" :max="16"
                           aria-label="线条粗细" @change="change('width', $event || 2)" />
        </div>
        <div class="type-tools">
          <el-checkbox :model-value="!!edge.dashed" @change="change('dashed', $event)">虚线</el-checkbox>
          <el-checkbox :model-value="edge.arrow ?? !mind" @change="change('arrow', $event)">箭头</el-checkbox>
        </div>
      </template>
      <div v-for="[key, label] in paints" :key="key" class="paint-row">
        <div class="prop-label">
          {{ label }}颜色
          <button type="button" :aria-label="'恢复默认' + label + '颜色'" :disabled="!item[key]" title="恢复默认" @click="change(key, undefined)"><RotateCcw /></button>
        </div>
        <div class="swatches">
          <button v-for="color in swatches" :key="color" type="button" :aria-label="label + ' ' + color"
                  :title="color" :aria-pressed="item[key]?.toLowerCase() === color" :style="{ background: color }" @click="change(key, color)" />
          <el-color-picker :model-value="item[key]" color-format="hex" :aria-label="'自定义' + label + '颜色'" size="small" @change="change(key, $event || undefined)" />
        </div>
      </div>
    </template>
    <p v-else>选择节点或连线，调整文字与样式。</p>
    <div class="direction">
      <div class="prop-label">布局方向</div>
      <div class="prop-grid">
        <button v-for="[key, label, icon] in directions" :key="key" type="button" :aria-label="label + '排列'" :title="label + '排列'"
                :aria-pressed="direction === key" @click="emit('arrange', key)"><component :is="icon" /></button>
      </div>
    </div>
  </aside>
</template>

<style scoped>
.diagram-properties { box-sizing: border-box; flex: 0 0 266px; padding: 16px 18px 22px; overflow: auto; overscroll-behavior: contain; border-left: 1px solid var(--app-border-weak); color: var(--app-text-2); background: var(--app-card); font-size: 13px; }
.prop-title, .prop-label, .swatches, .type-tools { display: flex; align-items: center; justify-content: space-between; gap: 6px; }
.prop-title { color: var(--app-text-1); margin-bottom: 14px; font-size: 15px; }
.prop-label { font-size: 13px; margin: 14px 0 8px; }
.type-tools { margin-top: 10px; }
.type-tools :deep(.el-input-number) { width: 152px; }
button { background: transparent; padding: 0; cursor: pointer; border: 0; color: inherit; border-radius: 6px; font: inherit; display: inline-grid; place-items: center; }
button svg { width: 16px; height: 16px; }
button:focus-visible { outline: 2px solid var(--app-brand); outline-offset: 2px; }
button:disabled { cursor: default; opacity: .35; }
.prop-title button, .prop-label button { width: 24px; height: 24px; }
.prop-label button svg { width: 13px; height: 13px; }
.prop-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 6px; }
.prop-grid button, .bold { border: 1px solid var(--app-border-weak); font-size: 12px; gap: 5px; padding: 7px 0; }
.bold { width: 42px; }
.prop-grid button svg { width: 24px; fill: none; stroke: currentColor; stroke-width: 1.6; }
.sample { width: 21px; height: 14px; box-sizing: border-box; border: 1.5px solid; }
.round { border-radius: 4px; }
.pill { border-radius: 12px; }
.ellipse { border-radius: 50%; }
.diamond { width: 13px; height: 13px; transform: scaleX(1.3) rotate(45deg); }
.underline { border-width: 0 0 2px; }
button:enabled:hover, button[aria-pressed=true] { color: var(--app-brand-deep); background: var(--app-brand-soft); border-color: var(--app-brand); }
.swatches button { width: 19px; height: 19px; border-radius: 50%; border: 1px solid #79849855; }
.swatches button:hover, .swatches button[aria-pressed=true] { outline: 1.5px solid var(--app-text-1); outline-offset: 2px; }
.direction { margin-top: 20px; border-top: 1px solid var(--app-border-weak); }
.direction .prop-grid { grid-template-columns: repeat(4, 1fr); }
</style>
