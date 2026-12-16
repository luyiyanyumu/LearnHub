<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { ElMessage } from 'element-plus'
import {
  MousePointer2, Hand, GitBranch, Plus, CornerDownRight, SquarePlus, MoveUpRight,
  Undo2, Redo2, Trash2, WandSparkles, PanelRight, Network, Workflow, X,
} from '@lucide/vue'
import { layoutDiagram } from '../utils/noteDiagramLayout.js'
import { parseNoteDiagram, serializeNoteDiagram } from '../utils/noteDiagramCodec.js'
import { addNode, connectNodes, removeItem } from '../utils/noteDiagramEditor.js'
import NoteDiagramCanvas from './NoteDiagramCanvas.vue'
import NoteDiagramProperties from './NoteDiagramProperties.vue'

const props = defineProps({
  model: { type: Object, required: true }, editable: Boolean, initial: Object, commit: Function,
})
const emit = defineEmits(['close'])
const visible = ref(true)
const canvas = ref(null)
const properties = ref(null)
const narrow = ref(false)
const format = ref(true)
const mode = ref(props.editable ? 'select' : 'pan')
const draft = shallowRef(props.model)
const mind = props.model.kind === 'mindmap'
const label = mind ? '思维导图' : '流程图'
const selection = shallowRef(props.initial || { type: 'node', id: draft.value.nodes[0].id })
const node = computed(() => selection.value?.type === 'node' && draft.value.nodes.find(n => n.id === selection.value.id) || undefined)
const edge = computed(() => selection.value?.type === 'edge' && draft.value.edges.find(e => e.id === selection.value.id) || undefined)
const parent = computed(() => draft.value.edges.find(e => e.to === node.value?.id)?.from)
const root = computed(() => mind && node.value?.id === draft.value.nodes[0].id)
const canDelete = computed(() => node.value ? !root.value && draft.value.nodes.length > 1 : edge.value && !mind)
const past = shallowRef([])
const future = shallowRef([])
let fixed = !sameLayout(props.model)
let lastEdit
function sameLayout(model) {
  const arranged = layoutDiagram(model, true)
  return model.nodes.every((node, i) => node.x === arranged.nodes[i].x && node.y === arranged.nodes[i].y)
}
function snapshot() { return { model: draft.value, selection: selection.value, fixed } }
function update(model, group, manual = fixed) {
  if (model === draft.value) return
  if (!group || lastEdit !== group) past.value = [...past.value.slice(-79), snapshot()]
  lastEdit = group
  fixed = manual
  future.value = []
  draft.value = model
}
function history(redo) {
  const [from, to] = redo ? [future, past] : [past, future]
  if (!from.value.length) return
  const state = from.value.at(-1)
  to.value = [...to.value, snapshot()]
  from.value = from.value.slice(0, -1)
  fixed = state.fixed
  draft.value = state.model
  selection.value = state.selection
  lastEdit = null
  mode.value = 'select'
  nextTick(() => canvas.value?.fit())
}
function change(key, value) {
  const item = node.value || edge.value
  if (!item || item[key] === value) return
  const list = node.value ? 'nodes' : 'edges'
  const model = { ...draft.value, [list]: draft.value[list].map(n => n === item ? { ...n, [key]: value } : n) }
  const reflow = !fixed && node.value && ['shape', 'text', 'fontSize', 'bold'].includes(key)
  update(reflow ? layoutDiagram(model, true) : model, key === 'text' ? item.id + '.text' : null)
}
function arrange(direction = draft.value.direction) {
  update(layoutDiagram({ ...draft.value, direction }, true), null, false)
  mode.value = 'select'
  nextTick(() => canvas.value?.fit())
}
function select(next) {
  lastEdit = null
  if (mode.value === 'connect') {
    mode.value = 'select'
    canvas.value?.focus()
    if (!next || next.type !== 'node' || !node.value) return
    if (!mind && draft.value.edges.length >= 300) return ElMessage.warning('最多支持 300 条连线')
    const a = node.value.id, b = next.id
    const model = mind ? connectNodes(draft.value, b, a) : connectNodes(draft.value, a, b)
    if (!model) return ElMessage.info(mind ? '请选择分支以外的新上级，且不能与原上级重复' : '不能连接相同节点或重复连线')
    if (mind) {
      update(layoutDiagram(model, true), null, false)
      nextTick(() => canvas.value?.fit())
    } else {
      update(model)
      selection.value = { type: 'edge', id: model.edges.at(-1).id }
    }
    return
  }
  selection.value = next
  canvas.value?.focus()
}
function move(point) {
  update({ ...draft.value, nodes: draft.value.nodes.map(n => n.id === point.id ? { ...n, ...point } : n) }, null, true)
}
function add(parentId) {
  if (mind && !parentId) return
  if (draft.value.nodes.length >= 301 || (parentId && draft.value.edges.length >= 300)) return ElMessage.warning('已达到图表大小上限')
  const model = addNode(draft.value, parentId, fixed)
  update(model)
  mode.value = 'select'
  select({ type: 'node', id: model.nodes.at(-1).id })
  nextTick(() => canvas.value?.fit())
}
function remove() {
  if (!canDelete.value) return
  const nextId = parent.value || edge.value?.from
  const model = removeItem(draft.value, selection.value)
  update(fixed ? model : layoutDiagram(model, true))
  mode.value = 'select'
  select({ type: 'node', id: nextId || model.nodes[0].id })
}
async function editText(next) {
  if (!props.editable) return
  mode.value = 'select'
  select(next)
  format.value = true
  await nextTick()
  properties.value?.focus()
}
function save() {
  if (!props.editable || !visible.value) return
  const empty = draft.value.nodes.find(n => !n.text.trim())
  if (empty) {
    editText({ type: 'node', id: empty.id })
    return ElMessage.warning('请填写节点文字')
  }
  if (past.value.length) {
    try {
      const source = serializeNoteDiagram(draft.value)
      if (!parseNoteDiagram(source)) throw Error('无法保存此格式，请检查图表内容')
      if (!props.commit(source)) throw Error('原图已变化，请重新打开图表再编辑')
    } catch (error) {
      ElMessage.error(error.message)
      return
    }
  }
  visible.value = false
}
function setMode(value) {
  mode.value = mode.value === value ? 'select' : value
  canvas.value?.focus()
}
function onKey(e) {
  if (e.isComposing || e.defaultPrevented) return
  const key = e.key.toLowerCase()
  const input = e.target.closest('textarea,input,[contenteditable=true]')
  if (e.ctrlKey || e.metaKey) {
    if (key === 's') save()
    else if (!input && ['z', 'y'].includes(key)) history(key === 'y' || e.shiftKey)
    else return
  } else if (key === 'escape') {
    if (mode.value === 'connect') setMode('select')
    else if (input || (format.value && narrow.value)) {
      if (narrow.value) format.value = false
      canvas.value?.focus()
    } else if (selection.value && props.editable) select(null)
    else if (!past.value.length) visible.value = false
  } else if (props.editable && e.target.matches('svg.diagram-paper')) {
    if (key === 'delete' || key === 'backspace') remove()
    else if (key === 'f2' && selection.value) editText(selection.value)
    else if (key === 'enter' && node.value) add(mind && parent.value ? parent.value : node.value.id)
    else if (mind && key === 'tab' && !e.shiftKey && node.value && mode.value === 'select') add(node.value.id)
    else if (key.startsWith('arrow') && node.value) {
      const step = e.shiftKey ? 10 : 1
      move({ id: node.value.id, x: node.value.x + (key === 'arrowleft' ? -step : key === 'arrowright' ? step : 0),
        y: node.value.y + (key === 'arrowup' ? -step : key === 'arrowdown' ? step : 0) })
    } else if (key === ' ') {
      select({ type: 'node', id: draft.value.nodes[0].id })
    } else return
  } else return
  e.preventDefault()
}
function opened() {
  if (props.initial) editText(props.initial)
  else canvas.value?.focus()
}
const mobile = window.matchMedia('(max-width: 820px)')
function resize() {
  narrow.value = mobile.matches
  format.value = !narrow.value
}
onMounted(() => {
  resize()
  if (props.initial) format.value = true
  mobile.addEventListener('change', resize)
})
onBeforeUnmount(() => mobile.removeEventListener('change', resize))
</script>

<template>
  <el-dialog v-model="visible" append-to-body align-center :show-close="false" :close-on-press-escape="false"
             :close-on-click-modal="false" width="min(1380px, 96vw)" class="note-diagram-dialog"
             :title="label" @opened="opened" @closed="emit('close')">
    <div class="diagram-studio" @keydown.stop="onKey">
      <div class="studio-head">
        <div class="studio-title"><component :is="mind ? Network : Workflow" :size="19" />{{ label }}</div>
        <template v-if="editable">
          <div class="studio-tools">
            <button type="button" aria-label="撤销图表操作" title="撤销 (Ctrl+Z)" :disabled="!past.length" @click="history(false)"><Undo2 /></button>
            <button type="button" aria-label="重做图表操作" title="重做 (Ctrl+Y)" :disabled="!future.length" @click="history(true)"><Redo2 /></button>
            <i />
            <button type="button" aria-label="自动排版" title="重新排列全部节点" @click="arrange()"><WandSparkles /><span>自动排版</span></button>
            <button type="button" aria-label="格式" title="显示或收起格式面板" :aria-pressed="format" @click="format = !format"><PanelRight /><span>格式</span></button>
          </div>
          <div class="studio-actions">
            <el-button @click="visible = false">取消</el-button>
            <el-button type="primary" title="保存到当前笔记 (Ctrl+S)" @click="save">保存图表</el-button>
          </div>
        </template>
        <el-button v-else class="studio-actions" text :icon="X" aria-label="关闭大图" @click="visible = false" />
      </div>
      <div class="studio-body">
        <NoteDiagramCanvas ref="canvas" :model="draft" :editable="editable" :selection="editable ? selection : null" :mode="mode"
                           @select="select" @move="move" @edit="editText">
          <div v-if="editable" class="studio-palette" role="group" aria-label="绘图工具">
            <button type="button" aria-label="选择" title="选择和移动节点" :aria-pressed="mode === 'select'" @click="setMode('select')"><MousePointer2 /></button>
            <button type="button" aria-label="平移" title="平移画布" :aria-pressed="mode === 'pan'" @click="setMode('pan')"><Hand /></button>
            <i />
            <button type="button" :aria-label="mind ? '添加子节点' : '添加下游节点'" :disabled="!node" :title="mind ? '添加子节点 (Tab)' : '添加下游节点 (Enter)'" @click="add(node.id)"><Plus /></button>
            <button v-if="mind" type="button" aria-label="添加同级节点" title="添加同级节点 (Enter)" :disabled="!parent" @click="add(parent)"><CornerDownRight /></button>
            <button v-else type="button" aria-label="添加独立节点" title="添加独立节点" @click="add()"><SquarePlus /></button>
            <button type="button" :aria-label="mind ? '移动分支' : '连接节点'" :title="mind ? '移动分支，选择新上级' : '从当前节点连接到其他节点'"
                    :aria-pressed="mode === 'connect'" :disabled="!node || root" @click="setMode('connect')"><component :is="mind ? GitBranch : MoveUpRight" /></button>
            <i />
            <button type="button" :disabled="!canDelete" aria-label="删除所选" :title="mind ? '删除所选节点，保留子节点' : '删除所选 (Delete)'" @click="remove"><Trash2 /></button>
          </div>
        </NoteDiagramCanvas>
        <NoteDiagramProperties v-if="editable && format" ref="properties" :node="node" :edge="edge" :mind="mind"
                               :direction="draft.direction" @arrange="arrange" @change="change" @close="format = false" />
      </div>
      <div class="studio-foot">
        <span role="status" v-if="mode === 'connect'">{{ mind ? '点击新上级节点，移动整个分支' : '点击目标节点完成连线' }} · Esc 取消</span>
        <span v-else-if="editable">双击改文字 · 拖动移位 · {{ mind ? 'Tab 添加子节点 · Enter 添加同级' : 'Enter 添加下游 · 选中连线可改样式' }}</span>
        <span v-else>滚轮缩放 · 拖动画布</span>
        <span>{{ draft.nodes.length }} 个节点 · {{ draft.edges.length }} 条连线</span>
      </div>
    </div>
  </el-dialog>
</template>

<style>
.el-dialog.note-diagram-dialog { --el-dialog-padding-primary: 0px; padding: 0; overflow: hidden; }
.note-diagram-dialog > .el-dialog__header { display: none; }
.note-diagram-dialog > .el-dialog__body { overflow: hidden; padding: 0; }
</style>
<style scoped>
.diagram-studio { display: flex; flex-direction: column; height: min(860px, calc(100dvh - 48px)); background: var(--app-card); color: var(--app-text-1); font: 14px/1.5 var(--font-sans, system-ui, sans-serif); }
.studio-head, .studio-title, .studio-tools, .studio-actions, .studio-palette, .studio-foot { display: flex; align-items: center; }
.studio-head { gap: 18px; padding: 12px 18px; border-bottom: 1px solid var(--app-border-weak); }
.studio-title { font-size: 16px; font-weight: 600; gap: 9px; }
.studio-title svg { color: var(--app-brand-deep); }
.studio-tools { gap: 4px; border-left: 1px solid var(--app-border); padding-left: 15px; }
.studio-actions { margin-left: auto; }
.studio-body { min-height: 0; flex: 1; display: flex; position: relative; }
.studio-foot { border-top: 1px solid var(--app-border-weak); padding: 8px 20px; justify-content: space-between; color: var(--app-text-2); font-size: 12px; }
.studio-palette { position: absolute; left: 16px; top: 50%; transform: translateY(-50%); flex-direction: column; padding: 5px; gap: 4px; border: 1px solid var(--app-border-weak); border-radius: 12px; box-shadow: 0 3px 14px #071d2610; background: var(--app-card); }
.studio-tools i, .studio-palette i { width: 1px; height: 16px; margin: 0 4px; background: var(--app-border); }
.studio-palette i { width: 22px; height: 1px; margin: 3px 0; }
.studio-tools button, .studio-palette button { border: 0; display: inline-flex; align-items: center; justify-content: center; height: 34px; min-width: 34px; gap: 6px; cursor: pointer; background: transparent; border-radius: 7px; color: var(--app-text-2); font: inherit; font-size: 13px; }
.studio-tools button:enabled:hover, .studio-palette button:enabled:hover, button[aria-pressed=true] { background: var(--app-brand-soft); color: var(--app-brand-deep); }
button:focus-visible { outline: 2px solid var(--app-brand); }
button:disabled { cursor: default; opacity: .38; }
.studio-tools svg, .studio-palette svg { width: 18px; height: 18px; }
@media(max-width: 820px) {
  .studio-head { gap: 8px; padding: 9px 10px; flex-wrap: wrap; }
  .studio-tools span, .studio-foot span + span { display: none; }
  .studio-tools { padding-left: 6px; }
  .studio-palette { left: 8px; }
  .studio-foot { padding: 6px 12px; }
  .studio-body > .diagram-properties { position: absolute; inset: 0 0 0 auto; width: min(266px, 100%); box-shadow: -4px 0 16px #071d260c; }
}
@media(max-width: 540px) {
  .studio-tools { order: 1; flex-basis: 100%; justify-content: center; padding: 0; border: none; }
  .studio-palette { top: auto; left: 50%; bottom: 8px; transform: translateX(-50%); flex-direction: row; }
  .studio-palette i { height: 16px; width: 1px; margin: 0 1px; }
}
@media(max-height: 490px) {
  .studio-palette { flex-direction: row; left: 6px; top: auto; transform: none; bottom: 4px; gap: 0; }
  .studio-palette i, .studio-foot { display: none; }
}
</style>
