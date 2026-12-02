<script setup>
import { computed, ref, watch } from 'vue'
import { normalizeSourceLocation, sourceRegionStyle } from '../utils/sourceLocation.js'
import { adjustCropRectangle, drawCropRectangle, pointOnCropPage } from './sourceCropGeometry.js'

const props = defineProps({ selection: { type: Object, required: true } })
const emit = defineEmits(['crop-change'])
const layer = ref(null)
const location = computed(() => normalizeSourceLocation(props.selection))
const boxStyle = computed(() => sourceRegionStyle(location.value))
const handles = {
  nw: '左上角', n: '上边', ne: '右上角', e: '右边',
  se: '右下角', s: '下边', sw: '左下角', w: '左边',
}
const arrows = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1] }

let gesture = null

function pointerPoint(event) {
  const bounds = layer.value?.getBoundingClientRect()
  const { width, height } = location.value || {}
  if (!bounds?.width || !bounds.height || !width || !height) return null
  return pointOnCropPage(event.clientX, event.clientY, bounds, width, height)
}

function currentRect() {
  if (!boxStyle.value) return null
  const { rect, width, height } = location.value
  return [rect[0], rect[1], Math.min(rect[2], width), Math.min(rect[3], height)]
}

function start(event, handle) {
  if (gesture || props.selection.disabled || !event.isPrimary || event.button !== 0) return
  const point = pointerPoint(event)
  const rect = currentRect()
  if (!point || (handle !== 'draw' && !rect)) return
  event.preventDefault()
  if (handle !== 'draw') event.currentTarget.focus({ preventScroll: true })
  layer.value.setPointerCapture(event.pointerId)
  gesture = { id: event.pointerId, handle, point, rect }
}

function update(event) {
  if (event.pointerId !== gesture?.id || props.selection.disabled) return
  const point = pointerPoint(event)
  if (!point) return
  const { handle, rect, point: startPoint } = gesture
  const { width, height } = location.value
  const next = handle === 'draw' ? drawCropRectangle(startPoint, point)
    : adjustCropRectangle(rect, handle, point[0] - startPoint[0], point[1] - startPoint[1], width, height)
  if (next && !next.every((value, index) => value === location.value.rect?.[index])) emit('crop-change', next)
}

function finish(event) {
  update(event)
  if (event.pointerId === gesture?.id) clearGesture()
}

function clearGesture() {
  if (!gesture) return
  const { id } = gesture
  gesture = null
  if (layer.value?.hasPointerCapture(id)) layer.value.releasePointerCapture(id)
}

function adjustWithKeyboard(event, handle) {
  const direction = arrows[event.key]
  const rect = currentRect()
  if (!direction || !rect || props.selection.disabled) return
  event.preventDefault()
  event.stopPropagation()
  const step = event.shiftKey ? 8 : 1
  const { width, height } = location.value
  emit('crop-change', adjustCropRectangle(rect, handle, direction[0] * step, direction[1] * step, width, height))
}

function startWithKeyboard(event) {
  if (event.detail || boxStyle.value || props.selection.disabled) return
  const { width, height } = location.value
  emit('crop-change', [width * .25, height * .4, width * .75, height * .6])
}

watch([
  () => location.value?.page,
  () => location.value?.width,
  () => location.value?.height,
  () => location.value?.blockId,
  () => location.value?.sourceRevision,
  () => props.selection.disabled,
], clearGesture)
</script>

<template>
  <div
    v-if="location?.width && location?.height"
    ref="layer" class="source-crop-layer" role="group" aria-label="原文裁图选区"
    @pointermove="update" @pointerup="finish" @pointercancel="clearGesture" @lostpointercapture="clearGesture"
  >
    <button
      type="button" class="source-crop-surface" aria-label="在当前页框选裁图区域"
      :tabindex="boxStyle ? -1 : 0" :disabled="selection.disabled"
      @pointerdown="start($event, 'draw')" @click="startWithKeyboard"
    />
    <div v-if="boxStyle" class="source-crop-box" :style="boxStyle">
      <button
        type="button" class="source-crop-move" aria-label="移动裁图选区，可使用方向键"
        :disabled="selection.disabled" @pointerdown="start($event, 'move')" @keydown="adjustWithKeyboard($event, 'move')"
      />
      <button
        v-for="(label, handle) in handles" :key="handle" type="button" class="source-crop-handle" :class="'handle-' + handle"
        :aria-label="`调整裁图选区${label}，可使用方向键`" :disabled="selection.disabled"
        @pointerdown="start($event, handle)" @keydown="adjustWithKeyboard($event, handle)"
      />
    </div>
    <div v-else class="source-crop-prompt">在原文上拖动框选公式</div>
  </div>
</template>

<style scoped>
.source-crop-layer {
  position: absolute;
  inset: 0;
  z-index: 5;
  overflow: hidden;
  touch-action: none;
  user-select: none;
}
.source-crop-surface, .source-crop-move {
  position: absolute;
  inset: 0;
  border: 0;
  padding: 0;
  background: transparent;
}
.source-crop-surface { cursor: crosshair; }
.source-crop-box {
  position: absolute;
  box-sizing: border-box;
  border: 2px solid var(--app-brand);
  outline: 1px solid white;
  box-shadow: 0 0 0 150vmax rgb(15 23 42 / 35%);
  pointer-events: none;
}
.source-crop-move { cursor: move; pointer-events: auto; }
.source-crop-handle {
  position: absolute;
  left: var(--crop-handle-x, 50%);
  top: var(--crop-handle-y, 50%);
  width: 24px;
  height: 24px;
  transform: translate(-50%, -50%);
  display: grid;
  place-items: center;
  background: transparent;
  border: 0;
  padding: 0;
  pointer-events: auto;
}
.source-crop-handle::after {
  content: '';
  width: 10px;
  height: 10px;
  border-radius: 2px;
  background: var(--app-brand);
  border: 2px solid white;
  box-shadow: 0 0 0 1px var(--app-brand-deep);
}
.source-crop-layer button:focus-visible {
  outline: 2px solid white;
  outline-offset: -2px;
  box-shadow: inset 0 0 0 4px var(--app-brand-deep);
}
.source-crop-layer button:disabled { cursor: wait; }
.handle-nw { --crop-handle-x: 0%; --crop-handle-y: 0%; cursor: nwse-resize; }
.handle-n { --crop-handle-y: 0%; cursor: ns-resize; }
.handle-ne { --crop-handle-x: 100%; --crop-handle-y: 0%; cursor: nesw-resize; }
.handle-e { --crop-handle-x: 100%; cursor: ew-resize; }
.handle-se { --crop-handle-x: 100%; --crop-handle-y: 100%; cursor: nwse-resize; }
.handle-s { --crop-handle-y: 100%; cursor: ns-resize; }
.handle-sw { --crop-handle-x: 0%; --crop-handle-y: 100%; cursor: nesw-resize; }
.handle-w { --crop-handle-x: 0%; cursor: ew-resize; }
.source-crop-prompt {
  position: absolute;
  top: 1rem;
  left: 50%;
  transform: translateX(-50%);
  max-width: calc(100% - 2rem);
  padding: .4rem .75rem;
  border: 1px solid var(--app-border);
  border-radius: .4rem;
  background: var(--app-card);
  color: var(--app-text-1);
  font-size: 13px;
  text-align: center;
  pointer-events: none;
}
</style>
