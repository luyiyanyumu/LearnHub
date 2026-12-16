<script setup>
import { computed, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { Hand, Minus, Plus, Scan } from '@lucide/vue'
import { diagramBounds, edgePath, nodeBox } from '../utils/noteDiagramLayout.js'
import { branchColors } from '../utils/noteDiagramEditor.js'

const props = defineProps({
  model: { type: Object, required: true },
  selection: Object,
  mode: { type: String, default: 'pan' },
  editable: Boolean,
  inline: Boolean,
})
const emit = defineEmits(['select', 'move', 'edit'])
const svg = ref(null)
const uid = useId()
const width = ref(0)
const height = ref(0)
const scale = ref(1)
const dx = ref(0)
const dy = ref(0)
const moving = ref(null)
const dragging = ref(false)
const mind = computed(() => props.model.kind === 'mindmap')
const model = computed(() => {
  const point = moving.value
  if (!point) return props.model
  return { ...props.model, nodes: props.model.nodes.map(n => n.id === point.id ? { ...n, ...point } : n) }
})
const colors = computed(() => branchColors(props.model))
const nodes = computed(() => model.value.nodes.map((node, i) => {
  const root = mind.value && !i
  const accent = colors.value.get(node.id)
  const underline = node.shape === 'underline'
  const stroke = node.stroke || (underline ? accent || 'var(--app-brand)' : root ? 'none' : accent || 'var(--app-brand)')
  const fill = node.fill || (underline ? 'transparent' : root ? 'var(--app-bg)' : 'var(--app-card)')
  // Explicit backgrounds can be much lighter/darker than the active theme.
  let color = node.color || 'var(--app-text-1)'
  if (!node.color && node.fill) {
    const [r, g, b] = node.fill.slice(1).match(/../g).map(pair => parseInt(pair, 16))
    color = r * .299 + g * .587 + b * .114 > 152 ? '#182328' : '#ffffff'
  }
  return { ...node, ...nodeBox(node), stroke, fill, color }
}))
const edges = computed(() => model.value.edges.map((edge, i) => ({
  ...edge, ...edgePath(edge, model.value),
  color: edge.color || colors.value.get(edge.to) || 'var(--app-text-2)',
  width: edge.width ?? (mind.value ? 3.5 : 1.75),
  marker: uid + '-arrow-' + i, arrow: edge.arrow ?? !mind.value,
})))
const inlineHeight = computed(() => Math.max(260, Math.min(490, diagramBounds(props.model).height + 106)))
const isSelected = (type, id) => props.selection?.type === type && props.selection.id === id
const margin = computed(() => props.editable && width.value > 560 ? 72 : 15)
const select = (type, id) => { if (props.editable) emit('select', type && { type, id }) }

function fit() {
  if (!width.value || !height.value) return
  const box = diagramBounds(props.model)
  const w = Math.max(40, width.value - margin.value - 24)
  const h = Math.max(40, height.value - (props.inline ? 66 : 100))
  scale.value = Math.max(.01, Math.min(props.inline ? 1 : 1.15, w / Math.max(box.width, 1), h / Math.max(box.height, 1)))
  dx.value = (width.value + margin.value - 15) / 2 - (box.x + box.width / 2) * scale.value
  dy.value = height.value / 2 + (props.inline ? 0 : 15) - (box.y + box.height / 2) * scale.value
}
function zoom(value, x = width.value / 2, y = height.value / 2) {
  const next = Math.min(4, Math.max(.01, value))
  dx.value = x - (x - dx.value) * next / scale.value
  dy.value = y - (y - dy.value) * next / scale.value
  scale.value = next
}
function wheel(event) {
  if (props.inline && !event.ctrlKey && !event.metaKey) return
  event.preventDefault()
  const rect = svg.value.getBoundingClientRect()
  zoom(scale.value * (event.deltaY > 0 ? .9 : 1 / .9), event.clientX - rect.left, event.clientY - rect.top)
}
let drag
function start(event, id) {
  if (!event.isPrimary || event.button !== 0 || drag) return
  if (props.inline && event.pointerType === 'touch') return
  if (props.editable) svg.value.focus({ preventScroll: true })
  if (props.mode === 'connect') {
    select(id ? 'node' : null, id)
    return
  }
  const node = props.mode === 'select' && id && props.model.nodes.find(n => n.id === id)
  if (node) select('node', id)
  drag = { node, id, pointer: event.pointerId, x: event.clientX, y: event.clientY, dx: dx.value, dy: dy.value }
  event.currentTarget.setPointerCapture(event.pointerId)
}
function move(event) {
  if (!drag || event.pointerId !== drag.pointer) return
  const x = event.clientX - drag.x, y = event.clientY - drag.y
  if (!dragging.value && Math.hypot(x, y) < 3) return
  dragging.value = true
  if (drag.node) {
    moving.value = { id: drag.id, x: Math.round(drag.node.x + x / scale.value), y: Math.round(drag.node.y + y / scale.value) }
  } else {
    dx.value = drag.dx + x
    dy.value = drag.dy + y
  }
}
function finish(event, cancelled = false) {
  if (!drag || event.pointerId !== drag.pointer) return
  if (!cancelled) {
    if (moving.value) emit('move', moving.value)
    else if (!dragging.value && !drag.id && props.mode === 'select') select(null)
  }
  drag = null
  dragging.value = false
  moving.value = null
}
function onKey(event) {
  if (event.metaKey || event.ctrlKey) return
  if (event.key === '+' || event.key === '=') zoom(scale.value * 1.2)
  else if (event.key === '-') zoom(scale.value / 1.2)
  else if (event.key === '0') fit()
  else return
  event.preventDefault()
}
let observer
onMounted(() => {
  observer = new ResizeObserver(([{ contentRect }]) => {
    if (!contentRect.width || !contentRect.height) return
    width.value = contentRect.width
    height.value = contentRect.height
    fit()
  })
  observer.observe(svg.value)
})
watch(() => props.model, () => { if (!props.editable) fit() })
onBeforeUnmount(() => observer?.disconnect())
defineExpose({ fit, focus: () => svg.value?.focus({ preventScroll: true }) })
</script>

<template>
  <div class="diagram-surface" :class="{ inline, editable }" :style="inline ? {height: inlineHeight + 'px'} : undefined"
       contenteditable="false" @mousedown.stop @click.stop>
    <svg ref="svg" class="diagram-paper" :class="['mode-' + mode, { dragging }]" width="100%" height="100%"
         tabindex="0" :role="editable ? 'group' : 'img'" :aria-label="(mind ? '思维导图' : '流程图') + '画布'"
         @pointerdown="start($event)" @pointermove="move" @pointerup="finish($event)" @pointercancel="finish($event, true)"
         @lostpointercapture="finish($event, true)" @wheel="wheel" @keydown="onKey">
      <defs>
        <template v-for="edge in edges" :key="edge.id">
          <marker v-if="edge.arrow" :id="edge.marker" markerUnits="userSpaceOnUse" markerWidth="12" markerHeight="12"
                  orient="auto" refX="10" refY="5">
            <path d="M0,0 L10,5 L0,10 L2,5 Z" :fill="edge.color" />
          </marker>
        </template>
      </defs>
      <g :transform="'translate(' + dx + ' ' + dy + ') scale(' + scale + ')'">
        <g v-for="edge in edges" :key="edge.id" class="diagram-edge" :data-edge="edge.id"
           :role="editable ? 'button' : undefined" :tabindex="editable ? 0 : undefined"
           :aria-label="editable ? '连线 ' + (edge.text || edge.from + ' 到 ' + edge.to) : undefined"
           @keydown.enter.prevent="select('edge', edge.id)" @keydown.space.prevent="select('edge', edge.id)"
           @pointerdown.stop.prevent="mode === 'select' ? select('edge', edge.id) : start($event)"
           @dblclick.stop="emit('edit', { type: 'edge', id: edge.id })">
          <path :d="edge.d" fill="none" :stroke="isSelected('edge', edge.id) ? 'var(--app-brand-soft)' : 'transparent'"
                :stroke-width="edge.width + 12" pointer-events="stroke" />
          <path :d="edge.d" :stroke="edge.color" fill="none" :stroke-width="edge.width" stroke-linecap="round"
                stroke-linejoin="round" :stroke-dasharray="edge.dashed ? '7 6' : undefined" :marker-end="edge.arrow ? 'url(#' + edge.marker + ')' : undefined" />
          <text v-if="edge.text" :x="edge.x" :y="edge.y + 5" text-anchor="middle" font-size="14" fill="var(--app-text-1)"
                stroke="var(--app-card)" stroke-width="7" paint-order="stroke">{{ edge.text }}</text>
        </g>
        <g v-for="n in nodes" :key="n.id" :data-node="n.id" class="diagram-node"
           :role="editable ? 'button' : undefined" :tabindex="editable ? 0 : undefined"
           :aria-label="editable ? '节点 ' + n.text : undefined"
           @keydown.enter.prevent="select('node', n.id)" @keydown.space.prevent="select('node', n.id)"
           :transform="'translate(' + n.x + ' ' + n.y + ')'" @pointerdown.stop.prevent="start($event, n.id)"
           @dblclick.stop="emit('edit', { type: 'node', id: n.id })">
          <rect class="node-outline" :class="{ chosen: isSelected('node', n.id) }"
                :x="-n.w/2 - 5" :y="-n.h/2 - 5" :width="n.w + 10" :height="n.h + 10" rx="8" />
          <g :fill="n.fill" :stroke="n.stroke" stroke-width="1.65">
            <ellipse v-if="n.shape === 'ellipse'" :rx="n.w/2" :ry="n.h/2" />
            <path v-else-if="n.shape === 'diamond'" :d="'M0,' + -n.h/2 + ' L' + n.w/2 + ',0 0,' + n.h/2 + ' ' + -n.w/2 + ',0 Z'" stroke-linejoin="round" />
            <template v-else-if="n.shape === 'underline'">
              <rect :x="-n.w/2" :y="-n.h/2" :width="n.w" :height="n.h" rx="4" stroke="none" />
              <line :x1="-n.w/2" :x2="n.w/2" :y1="n.h/2" :y2="n.h/2" stroke-linecap="round" stroke-width="3" />
            </template>
            <rect v-else :x="-n.w/2" :y="-n.h/2" :width="n.w" :height="n.h" :rx="n.shape === 'pill' ? n.h/2 : n.shape === 'round' ? 10 : 1" />
          </g>
          <text text-anchor="middle" :fill="n.color" :font-size="n.fontSize || 16" :font-weight="n.bold ? 700 : 400">
            <tspan v-for="(line, i) in n.lines" :key="i" x="0" :y="(i - (n.lines.length - 1)/2) * n.lineHeight + (n.fontSize || 16) * .35">{{ line }}</tspan>
          </text>
        </g>
      </g>
    </svg>
    <div class="paper-zoom" role="group" aria-label="画布缩放">
      <Hand v-if="!editable && !inline" :size="17" aria-hidden="true" />
      <button type="button" title="适应画布 (0)" aria-label="适应画布" @click="fit"><Scan /></button>
      <i />
      <button type="button" aria-label="缩小" title="缩小 (-)" :disabled="scale <= .01" @click="zoom(scale / 1.2)"><Minus /></button>
      <button type="button" class="percentage" aria-label="恢复原始大小" title="恢复原始大小" @click="zoom(1)">{{ Math.round(scale * 100) }}%</button>
      <button type="button" aria-label="放大" title="放大 (+)" :disabled="scale >= 4" @click="zoom(scale * 1.2)"><Plus /></button>
    </div>
    <slot />
  </div>
</template>

<style scoped>
.diagram-surface { position: relative; min-width: 0; min-height: 0; overflow: hidden; flex: 1; background: var(--app-card); color: var(--app-text-1); font: 14px/1.4 var(--font-sans, system-ui, sans-serif); }
.diagram-surface.editable { background-image: radial-gradient(color-mix(in srgb, var(--app-text-3) 24%, transparent) .8px, transparent 1px); background-size: 20px 20px; }
.diagram-paper { display: block; position: absolute; inset: 0; user-select: none; touch-action: none; cursor: grab; outline: none; }
.inline .diagram-paper { touch-action: pan-y; }
.diagram-paper.mode-select { cursor: default; }
.mode-select .diagram-node { cursor: move; }
.mode-select .diagram-edge { cursor: pointer; }
.mode-connect, .mode-connect .diagram-node { cursor: crosshair; }
.diagram-paper.dragging { cursor: grabbing; }
.diagram-paper text { font-family: var(--font-sans, system-ui, sans-serif); white-space: pre; }
.node-outline { fill: transparent; stroke: transparent; stroke-width: 1.4; }
.editable .diagram-node:hover .node-outline { stroke: var(--app-border); }
.editable .diagram-node .node-outline.chosen { stroke: var(--app-brand); stroke-dasharray: 5 3; }
.paper-zoom { display: flex; align-items: center; gap: 1px; position: absolute; top: 16px; right: 16px; padding: 4px; border: 1px solid var(--app-border-weak); border-radius: 10px; box-shadow: 0 3px 12px #071d2610; background: var(--app-card); color: var(--app-text-2); }
.paper-zoom > svg { margin: 0 7px; }
.paper-zoom i { height: 16px; width: 1px; background: var(--app-border); margin: 0 3px; }
.paper-zoom button { border: 0; background: transparent; cursor: pointer; display: grid; place-items: center; color: inherit; height: 30px; min-width: 30px; border-radius: 6px; padding: 0; }
.paper-zoom .percentage { min-width: 44px; font: 500 13px/1.4 system-ui; font-variant-numeric: tabular-nums; }
.paper-zoom button svg { width: 17px; height: 17px; }
.paper-zoom button:disabled { opacity: .4; cursor: default; }
.paper-zoom button:enabled:hover { background: var(--app-brand-soft); color: var(--app-brand-deep); }
.diagram-paper g[role=button]:focus-visible { outline: 2px solid var(--app-brand); outline-offset: 2px; }
.diagram-paper:focus-visible, button:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; }
.inline .paper-zoom { top: auto; bottom: 10px; right: 10px; opacity: 0; pointer-events: none; }
.inline:hover .paper-zoom, .inline:focus-within .paper-zoom { opacity: 1; pointer-events: auto; }
@media (pointer: coarse) { .inline .paper-zoom { opacity: 1; pointer-events: auto; } }
@media (max-width: 600px) { .paper-zoom { top: 8px; right: 8px; } }
</style>
