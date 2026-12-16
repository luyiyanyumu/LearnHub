<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Check, ChevronDown, ChevronLeft, ChevronRight, LockKeyhole } from '@lucide/vue'
import ColorPicker from './ColorPicker.vue'
import { BG_COLORS, FONT_SIZES, TEXT_COLORS, parseColor, rgbToHex } from '../utils/richFormat'
import { choices, disabledTool, toolbarLayout, tools as editorTools } from '../utils/noteToolbar'
import { selectionTools } from '../utils/noteSelection.js'

const props = defineProps({
  state: { type: Object, required: true },
  painter: { type: String, default: '' },
  active: Boolean,
  floating: Object,
  colors: Object,
})
const emit = defineEmits(['command', 'restore'])
const bar = ref(null)
const width = ref(1000)
const tools = props.floating ? selectionTools : editorTools
const layout = computed(() => props.floating || toolbarLayout(width.value))
const menu = ref('')
const parent = ref('')
const popup = ref(null)
const anchor = ref(null)
const customSize = ref('')
const focusHint = ref(null)
const last = props.colors?.last || reactive({ color: '#f5222d', bg: '#fff3a3' })
const recent = props.colors?.recent || reactive({ color: [], bg: [] })
const palette = key => key === 'color' || key === 'bg'
const dropdown = key => !!choices[key] || ['size', 'insert', 'more', 'ai'].includes(key) || (!!props.floating && palette(key))
const hasText = key => ['codeBlock', 'formula', 'table'].includes(key) || (key === 'insert' && !layout.value.compact)
function disabled(key) {
  if (key === 'more' || key === 'insert' || (key === 'painter' && props.painter)) return false
  if (props.floating && key === 'formula' && disabledTool(props.state, 'codeBlock')) return true
  return disabledTool(props.state, key)
}
const currentSize = computed(() => props.state.size || ({ h1: 26, h2: 21, h3: 18, h4: 16, mixed: 'mixed' }[props.state.para] || 15))
const keys = computed(() => choices[menu.value] || layout.value[menu.value] || [])
const menuWidth = computed(() => palette(menu.value) ? 266 : menu.value === 'size' ? 210 : 186)
const paraLabel = computed(() => {
  const para = props.state.para
  if (para === 'mixed') return '混合'
  return /^h[1-6]$/.test(para) ? '标题 ' + para[1] : tools[para]?.label || '正文'
})
function title(key) {
  if (key === 'table') return '快速插入 2 × 2 表格'
  if (key === 'link' && props.state.link === true) return '编辑链接 (Ctrl+K)'
  if (key === 'para') return '段落样式 · ' + paraLabel.value
  if (key === 'painter') return props.painter ? '退出格式刷 (Esc)' : '格式刷 · 单击刷一次，双击连续刷'
  const tool = tools[key]
  return tool.label + (tool.shortcut ? ' (' + tool.shortcut + ')' : '')
}
function icon(key) {
  const value = props.state[key]
  return (key === 'align' || key === 'list') && choices[key].includes(value) ? tools[value].icon : tools[key].icon
}
function pressed(key) {
  if (key === 'painter') return !!props.painter
  const value = props.state[key]
  if (value === 'mixed') return 'mixed'
  if (key === 'todo') return props.state.list === 'todo'
  if (palette(key)) return !!value
  return typeof value === 'boolean' ? value : undefined
}
function showHint(event) {
  const target = event.target
  if (!target.matches('button:focus-visible') || !target.title || menu.value) return
  const rect = target.getBoundingClientRect()
  const center = Math.max(110, Math.min(rect.left + rect.width / 2, window.innerWidth - 110))
  focusHint.value = { text: target.title, left: center + 'px', top: rect.bottom + 8 + 'px' }
}
function pointerOnBar(event) {
  focusHint.value = null
  // Keep a text selection in the editor. If keyboard navigation left the
  // focus ring on a different button, move it to the actual pointer target.
  if (bar.value.contains(document.activeElement)) {
    event.target.closest('button:enabled')?.focus({ preventScroll: true })
  }
}
function close(focus = false) {
  const previous = anchor.value
  menu.value = parent.value = ''
  anchor.value = null
  if (focus && previous?.isConnected) previous.focus({ preventScroll: true })
}
async function run(key, value) {
  if (disabled(key === 'tableSize' ? 'table' : key)) return
  // Element Plus restores focus to the trigger as the popover unmounts.
  // Let that finish before the editor restores its selection and takes focus.
  const fromMenu = !!menu.value
  close()
  if (fromMenu) await nextTick()
  if (props.active) emit('command', key, value)
}
function pick(color) {
  const key = menu.value
  if (!palette(key)) return
  if (color) {
    const c = parseColor(color)
    if (!c) return
    color = rgbToHex(c.r, c.g, c.b)
    last[key] = color
    recent[key] = [color, ...recent[key].filter(v => v !== color)].slice(0, 6)
  }
  run(key, color)
}
function setSize() {
  const size = Number(customSize.value)
  if (Number.isInteger(size) && size >= 8 && size <= 96) run('size', size)
}
const enabledButtons = el => Array.from(el?.querySelectorAll('button:not(:disabled)') || [])
function focus() {
  const buttons = enabledButtons(bar.value)
  const selected = buttons.find(b => b.getAttribute('aria-pressed') === 'true') || buttons[0]
  selected?.focus()
}
defineExpose({ focus, close, menu })
function open(key, event, nested = false) {
  focusHint.value = null
  if (!nested && anchor.value === event.currentTarget && menu.value) return close(true)
  if (nested) parent.value = menu.value
  else {
    parent.value = ''
    anchor.value = event.currentTarget
  }
  customSize.value = ''
  menu.value = key
  if (!event.detail) nextTick(focusMenu)
}
function focusMenu() {
  const buttons = enabledButtons(popup.value)
  const selected = buttons.find(b => b.getAttribute('aria-checked') === 'true') || buttons[0]
  selected?.focus()
}
function back() {
  if (!parent.value) return close(true)
  const key = menu.value
  menu.value = parent.value
  parent.value = ''
  nextTick(() => popup.value?.querySelector('[data-tool="' + key + '"]')?.focus())
}
function choose(key, event) {
  if (choices[menu.value]) return menu.value === 'align' ? run('align', key) : run(key)
  if (dropdown(key) || palette(key)) return open(key, event, true)
  run(key, key === 'painter' ? event.detail : undefined)
}
function onKey(event) {
  const key = event.key
  const inside = popup.value?.contains(event.target)
  if (key === 'Escape') {
    event.preventDefault()
    event.stopPropagation()
    if (menu.value) back()
    else emit('restore')
    return
  }
  if (event.target.closest('input, [role="slider"]')) return
  const btn = event.target.closest('button')
  if (!btn) return
  if (inside && key === 'ArrowLeft') { event.preventDefault(); return back() }
  if ((!inside && ['ArrowDown', 'ArrowUp'].includes(key)) || (inside && key === 'ArrowRight')) {
    if (btn.hasAttribute('aria-haspopup')) {
      event.preventDefault()
      if (menu.value && btn === anchor.value) return focusMenu()
      btn.click()
    }
    return
  }
  const arrows = inside ? ['ArrowUp', 'ArrowDown'] : ['ArrowLeft', 'ArrowRight']
  if (![...arrows, 'Home', 'End'].includes(key)) return
  event.preventDefault()
  if (!inside) close()
  const buttons = enabledButtons(inside ? popup.value : bar.value)
  const index = buttons.indexOf(btn)
  const offset = key === arrows[0] ? -1 : 1
  buttons[key === 'Home' ? 0 : key === 'End' ? buttons.length - 1 : (index + offset + buttons.length) % buttons.length]?.focus()
}
function outside(event) {
  if (!menu.value || popup.value?.contains(event.target) || anchor.value?.contains(event.target)) return
  close()
}
function escape(event) {
  if (props.active && menu.value && event.key === 'Escape') {
    event.preventDefault()
    event.stopPropagation()
    back()
  }
}
let observer
onMounted(() => {
  if (!props.floating) {
    observer = new ResizeObserver(() => { if (bar.value?.clientWidth) width.value = bar.value.clientWidth })
    observer.observe(bar.value)
  }
  document.addEventListener('pointerdown', outside, true)
  document.addEventListener('focusin', outside, true)
  document.addEventListener('keydown', escape, true)
})
watch([width, () => props.active], () => {
  focusHint.value = null
  close()
})
onBeforeUnmount(() => {
  observer?.disconnect()
  document.removeEventListener('pointerdown', outside, true)
  document.removeEventListener('focusin', outside, true)
  document.removeEventListener('keydown', escape, true)
})
</script>

<template>
  <div ref="bar" class="ed-tools" :class="{ 'note-selection-tools': floating }" role="toolbar"
       :aria-label="floating ? '选文工具' : '笔记编辑工具'" :aria-keyshortcuts="floating ? 'Alt+Shift+F10' : 'Alt+F10'"
       @keydown="onKey" @focusin="showHint" @focusout="focusHint = null" @pointerdown="pointerOnBar"
       :style="{ '--divider': layout.divider + 'px' }">
    <div v-for="group in layout.row" :key="group[0]" class="tb-group">
      <div v-for="key in group" :key="key" class="tb-item" :style="{ width: layout.units[key] + 'px' }"
           :class="{ split: !floating && palette(key), expanded: (parent || menu) === key }">
        <button type="button" :data-tool="key" :title="title(key)" :aria-label="title(key)"
                :aria-pressed="pressed(key)" :disabled="disabled(key)"
                :aria-haspopup="key === 'size' || (floating && palette(key)) ? 'dialog' : dropdown(key) ? 'menu' : undefined"
                :aria-expanded="dropdown(key) ? (parent || menu) === key : undefined"
                @mousedown.prevent
                @click="dropdown(key) ? open(key, $event) : run(key, palette(key) ? last[key] : key === 'painter' ? $event.detail : undefined)">
          <template v-if="key === 'para'">{{ paraLabel }}</template>
          <template v-else-if="key === 'size'">{{ currentSize === 'mixed' ? '混合' : currentSize }}</template>
          <template v-else>
            <component :is="icon(key)" :size="17" :stroke-width="1.85" aria-hidden="true" />
            <span v-if="key === 'ai'">AI</span>
            <span v-else-if="hasText(key)">{{ tools[key].label }}</span>
          </template>
          <ChevronDown v-if="dropdown(key) && !palette(key) && key !== 'more' && (key !== 'insert' || !layout.compact)" :size="13" aria-hidden="true" />
          <i v-if="palette(key)" class="swatch" :style="{ background: floating && parseColor(state[key]) ? state[key] : last[key] }" />
          <LockKeyhole v-if="key === 'painter' && painter === 'locked'" class="tb-lock" :size="11" />
        </button>
        <button v-if="!floating && palette(key)" type="button" :data-tool="key + '-menu'" class="tb-arrow"
                :title="'选择' + tools[key].label" :aria-label="'选择' + tools[key].label" :disabled="disabled(key)"
                aria-haspopup="dialog" :aria-expanded="menu === key" @mousedown.prevent @click="open(key, $event)">
          <ChevronDown :size="13" aria-hidden="true" />
        </button>
        <button v-if="key === 'table'" type="button" data-tool="table-menu" class="tb-arrow"
                title="选择表格尺寸或粘贴数据" aria-label="选择表格尺寸或粘贴数据" :disabled="disabled('table')"
                aria-haspopup="dialog" @mousedown.prevent @click="run('tableSize')">
          <ChevronDown :size="13" aria-hidden="true" />
        </button>
      </div>
    </div>
  </div>
  <span v-if="focusHint && !menu && active" aria-hidden="true" class="tb-hint"
        :style="{ left: focusHint.left, top: focusHint.top }">{{ focusHint.text }}</span>

  <el-popover v-if="menu" :visible="true" :virtual-ref="anchor" virtual-triggering :width="menuWidth"
              :show-arrow="false" :offset="floating?.offset || 7" :placement="floating?.placement || 'bottom-start'"
              :popper-class="floating ? 'note-tools-popover note-selection-popover' : 'note-tools-popover'"
              :popper-style="{ padding: '5px', borderRadius: '10px', maxWidth: 'calc(100vw - 16px)' }">
    <div ref="popup" :role="palette(menu) || menu === 'size' ? 'dialog' : 'menu'"
         :aria-label="title(menu)" class="tb-menu" @keydown="onKey"
         :style="floating?.maxHeight ? { maxHeight: Math.min(420, floating.maxHeight) + 'px' } : undefined">
      <button v-if="parent" type="button" class="tb-option back" @mousedown.prevent @click="back">
        <ChevronLeft :size="16" />{{ tools[parent].label }}
      </button>
      <template v-if="palette(menu)">
        <ColorPicker :key="menu" :initial="parseColor(state[menu]) ? state[menu] : last[menu]"
                     :current="state[menu] || ''" :recent="recent[menu]"
                     :palette="menu === 'color' ? TEXT_COLORS : BG_COLORS"
                     :title="tools[menu].label" @pick="pick" />
        <button type="button" class="tb-option reset" @mousedown.prevent @click="pick(null)">
          {{ menu === 'color' ? '默认文字色' : '取消高亮' }}<Check v-if="!state[menu]" :size="15" />
        </button>
      </template>
      <template v-else-if="menu === 'size'">
        <button type="button" class="tb-option" @mousedown.prevent @click="run('size', null)">
          跟随正文 <Check v-if="!state.size" :size="15" />
        </button>
        <div class="tb-sizes">
          <button v-for="n in FONT_SIZES" :key="n" type="button" :aria-pressed="state.size === n"
                  @mousedown.prevent @click="run('size', n)">{{ n }}</button>
        </div>
        <form class="tb-custom" @submit.prevent="setSize">
          <el-input v-model="customSize" size="small" aria-label="自定义字号" placeholder="8–96 px" />
          <el-button size="small" native-type="submit" :disabled="!Number.isInteger(+customSize) || +customSize < 8 || +customSize > 96">应用</el-button>
        </form>
      </template>
      <template v-else>
        <template v-for="key in keys" :key="key">
          <div v-if="menu === 'ai' && ['translate', 'quickRef', 'codeBlock'].includes(key)" role="separator" class="tb-divider" />
          <button :data-tool="key" type="button" class="tb-option"
                  :role="choices[menu] || pressed(key) !== undefined ? 'menuitemcheckbox' : 'menuitem'"
                  :aria-checked="choices[menu] ? state[menu] === key : pressed(key)"
                  :aria-haspopup="!choices[menu] && (dropdown(key) || palette(key)) ? 'true' : undefined"
                  :disabled="disabled(key)" @mousedown.prevent @click="choose(key, $event)">
            <component :is="tools[key].icon" :size="16" aria-hidden="true" />
            {{ key === 'para' && !choices[menu] ? '段落样式' : key === 'table' ? '表格 2 × 2' : key === 'link' && state.link === true ? '编辑链接' : tools[key].label }}
            <span class="spacer" />
            <ChevronRight v-if="!choices[menu] && (dropdown(key) || palette(key))" :size="14" />
            <Check v-else-if="choices[menu] ? state[menu] === key : pressed(key) === true" :size="15" />
            <small v-else-if="tools[key].shortcut">{{ tools[key].shortcut }}</small>
          </button>
          <button v-if="key === 'table'" type="button" class="tb-option" role="menuitem"
                  data-tool="table-menu" aria-haspopup="dialog" :disabled="disabled('table')" @mousedown.prevent @click="run('tableSize')">
            <component :is="tools.table.icon" :size="16" aria-hidden="true" />自定义表格…
          </button>
        </template>
      </template>
    </div>
  </el-popover>
</template>

<style scoped>
.ed-tools {
  display: flex;
  align-items: center;
  box-sizing: border-box;
  flex: 0 0 auto;
  width: 100%;
  min-width: 0;
  padding: 8px;
  margin-bottom: 8px;
  border: 1px solid var(--app-border);
  border-radius: 10px;
  background: var(--app-card);
  color: var(--app-text-1);
}
.note-selection-tools {
  margin: 0;
  padding: 4px;
  border-radius: 11px;
  box-shadow: 0 4px 18px rgb(0 0 0 / 11%), 0 1px 3px rgb(0 0 0 / 6%);
}
.note-selection-tools .tb-item button { font-size: 13px; gap: 3px; }
.note-selection-tools [data-tool="ai"] { font-weight: 650; color: var(--app-brand-deep); background: var(--app-brand-soft); }
.note-selection-tools .tb-item [data-tool="ai"]:enabled:hover { background: color-mix(in srgb, var(--app-brand) 19%, var(--app-card)); }
.tb-divider { margin: 4px 7px; border-top: 1px solid var(--app-border-weak); }
.tb-group, .tb-item, .tb-custom { display: flex; align-items: center; }
.tb-group + .tb-group::before {
  content: '';
  width: 1px;
  height: 18px;
  margin: 0 calc((var(--divider) - 1px) / 2);
  background: var(--app-border);
}
.tb-item { box-sizing: border-box; padding: 0 1px; }
.tb-item button, .tb-option, .tb-sizes button {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  position: relative;
  font: inherit;
  font-size: 14px;
  background: transparent;
  border: none;
  border-radius: 6px;
  height: 32px;
  padding: 0;
  color: var(--app-text-1);
  gap: 5px;
  white-space: nowrap;
  cursor: pointer;
}
.tb-item button { flex: 1 1 auto; }
.tb-item button:disabled, .tb-option:disabled { opacity: .38; cursor: not-allowed; }
.tb-item button:enabled:hover, .tb-sizes button:hover {
  background: var(--app-bg);
}
.tb-item.expanded { border-radius: 6px; }
.tb-item.expanded, .tb-item.expanded button, .tb-option:enabled:hover,
.ed-tools button[aria-pressed=true], .tb-option[aria-checked=true], .tb-sizes button[aria-pressed=true] {
  color: var(--app-brand-deep);
  background: var(--app-brand-soft);
}
.ed-tools button:focus-visible, .tb-menu button:focus-visible {
  outline: 2px solid var(--app-brand);
  outline-offset: -2px;
}
.tb-item button[aria-pressed=mixed]::after, .tb-option[aria-checked=mixed]::after {
  content: '';
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--app-brand-deep);
  position: absolute;
  right: 3px;
  top: 4px;
}
.tb-item.split button:first-child { padding-bottom: 4px; }
.tb-item .tb-arrow { flex: 0 0 17px; }
.swatch {
  position: absolute;
  bottom: 3px;
  width: 18px;
  height: 3px;
  box-shadow: 0 0 0 1px var(--app-border);
  border-radius: 2px;
}
.tb-lock { position: absolute; right: 0; bottom: 0; }
.tb-hint {
  position: fixed;
  z-index: 1200;
  transform: translateX(-50%);
  max-width: min(202px, 90vw);
  padding: 5px 9px;
  border-radius: 6px;
  font-size: 12px;
  color: var(--app-card);
  background: var(--app-text-1);
  pointer-events: none;
}
.tb-menu { overflow-y: auto; max-height: min(420px, 64vh); overscroll-behavior: contain; }
.tb-menu .tb-option { display: flex; width: 100%; justify-content: start; padding: 0 10px; gap: 9px; }
.tb-menu .spacer { flex: 1; }
.tb-menu .back, .tb-menu small { color: var(--app-text-2); }
.tb-menu .back { margin-bottom: 4px; border-bottom: 1px solid var(--app-border); }
.tb-menu .reset { justify-content: center; }
.tb-menu .color-picker { box-sizing: border-box; padding: 7px; }
.tb-sizes { display: grid; grid-template-columns: repeat(4, 1fr); gap: 4px; padding: 5px; }
.tb-custom { padding: 5px; gap: 6px; }
@media (pointer: coarse) {
  .tb-item button, .tb-menu .tb-option { height: 38px; }
}
</style>
