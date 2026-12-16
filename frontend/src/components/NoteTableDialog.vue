<script setup>
import { computed, ref, watch } from 'vue'
import { MAX_ROWS, MAX_COLS, MAX_CELLS, validTableSize, parseTableText } from '../utils/noteTable'

const props = defineProps({ modelValue: Boolean, initialCells: Array, pastedText: { type: String, default: '' } })
const emit = defineEmits(['update:modelValue', 'insert', 'plain'])
const mode = ref('empty')
const rows = ref(2)
const cols = ref(2)
const grid = ref(null)
const text = ref('')
const cells = computed(() => mode.value === 'data' ? (props.initialCells || parseTableText(text.value, true)) : null)
const height = computed(() => mode.value === 'data' ? cells.value?.length : rows.value)
const width = computed(() => mode.value === 'data' ? cells.value?.[0]?.length : cols.value)
const valid = computed(() => validTableSize(height.value, width.value))
const gridCols = 8
const gridRows = 6
watch(() => props.modelValue, visible => {
  if (!visible) return
  rows.value = cols.value = 2
  text.value = ''
  mode.value = props.initialCells ? 'data' : 'empty'
}, { immediate: true })
function gridKey(event) {
  const move = { ArrowLeft: [0, -1], ArrowRight: [0, 1], ArrowUp: [-1, 0], ArrowDown: [1, 0] }[event.key]
  if (!move) return
  event.preventDefault()
  rows.value = Math.max(1, Math.min(gridRows, (rows.value || 1) + move[0]))
  cols.value = Math.max(1, Math.min(gridCols, (cols.value || 1) + move[1]))
  grid.value?.querySelectorAll('button')[(rows.value - 1) * gridCols + cols.value - 1]?.focus()
}
function select(r, c) { rows.value = r; cols.value = c }
function close() { emit('update:modelValue', false) }
function insert() {
  if (!props.modelValue || !valid.value) return
  emit('insert', { rows: height.value, cols: width.value, ...(cells.value ? { cells: cells.value } : {}) })
  close()
}
function plain() {
  emit('plain', props.pastedText)
  close()
}
</script>

<template>
  <el-dialog modal-class="note-insert-overlay" :model-value="modelValue" :title="initialCells ? '粘贴表格数据' : '插入表格'" class="note-table-dialog"
             width="min(442px, 94vw)" align-center append-to-body destroy-on-close :close-on-click-modal="false"
             @update:model-value="close">
    <div class="table-body">
      <div class="table-controls">
        <el-radio-group v-if="!initialCells" v-model="mode" size="small" aria-label="插入方式">
          <el-radio-button value="empty">空表格</el-radio-button>
          <el-radio-button value="data">粘贴数据</el-radio-button>
        </el-radio-group>
        <strong v-if="height && width" aria-live="polite">{{ height }} 行 × {{ width }} 列</strong>
      </div>
      <template v-if="mode === 'empty'">
        <div ref="grid" class="table-grid" role="group" aria-label="用方向键选择表格尺寸，回车插入" @keydown="gridKey">
          <template v-for="r in gridRows" :key="r">
            <button v-for="c in gridCols" :key="c" type="button" :aria-label="r + ' 行 ' + c + ' 列'"
                    :class="{ selected: r <= rows && c <= cols }"
                    :tabindex="r === Math.min(rows || 1, gridRows) && c === Math.min(cols || 1, gridCols) ? 0 : -1"
                    @pointerenter="select(r, c)" @click="select(r, c); insert()" />
          </template>
        </div>
        <div class="sizes">
          <label>行数<el-input-number v-model="rows" :min="1" :max="MAX_ROWS" step-strictly size="small" aria-label="行数" /></label>
          <label>列数<el-input-number v-model="cols" :min="1" :max="MAX_COLS" step-strictly size="small" aria-label="列数" /></label>
        </div>
        <p v-if="!valid" role="alert" class="error">请填写有效尺寸，单元格总数不能超过 {{ MAX_CELLS }}。</p>
      </template>
      <template v-else>
        <el-input v-if="!initialCells" v-model="text" type="textarea" :rows="4" aria-label="表格数据"
                  placeholder="粘贴两行以上数据，可用制表符或英文逗号分列。" />
        <div v-if="valid" class="table-sample">
          <table aria-label="表格预览">
            <tbody>
              <tr v-for="(line, index) in cells.slice(0, 6)" :key="index">
                <component :is="index ? 'td' : 'th'" v-for="(cell, n) in line" :key="n" :title="cell">{{ cell }}</component>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else-if="text" class="error" role="alert">请检查每行列数是否相同。最多 {{ MAX_ROWS }} 行、{{ MAX_COLS }} 列，共 {{ MAX_CELLS }} 个单元格。</p>
      </template>
      <p>{{ height > 6 && mode === 'data' ? '仅预览前 6 行，插入时保留全部数据。' : '' }}第一行作为表头，计入总行数。</p>
    </div>
    <template #footer>
      <div class="actions">
        <el-button v-if="initialCells" link @click="plain">粘贴纯文本</el-button>
        <el-button @click="close">取消</el-button>
        <el-button type="primary" :disabled="!valid" @click="insert">{{ mode === 'data' ? '转为表格' : '插入表格' }}</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.table-body { max-height: 63vh; overflow-y: auto; }
.table-controls, .sizes, .actions { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; }
.table-controls { margin-bottom: 12px; }
.table-controls strong { font-size: 14px; color: var(--app-brand-deep); }
.table-grid { display: grid; grid-template-columns: repeat(8, 1fr); gap: 4px; background: var(--app-bg); border-radius: 8px; padding: 12px; margin-bottom: 16px; }
.table-grid button { min-width: 0; height: 26px; background: var(--app-card); border: 1px solid var(--app-border); border-radius: 4px; cursor: pointer; }
.table-grid button.selected { border-color: var(--app-brand); background: var(--app-brand-soft); }
.table-grid button:focus-visible { outline: 2px solid var(--app-brand-deep); outline-offset: 1px; }
.sizes label { display: flex; align-items: center; justify-content: space-between; gap: 6px; min-width: 115px; flex: 1; font-size: 13px; color: var(--app-text-2); }
.sizes :deep(.el-input-number) { flex: 1; width: 80px; }
.table-body p { font-size: 12px; line-height: 1.6; margin: 12px 0 0; color: var(--app-text-2); }
.table-body .error { color: var(--el-color-danger); }
.table-sample { overflow: auto; margin-top: 10px; max-height: 210px; }
.table-sample table { border-collapse: collapse; min-width: 100%; font-size: 13px; }
.table-sample th, .table-sample td { padding: 7px 9px; border: 1px solid var(--app-border); text-align: start; max-width: 180px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.table-sample th { background: var(--app-bg); }
.actions { justify-content: flex-end; }
.actions :deep(.el-button) { margin: 0; }
.actions :deep(.el-button.is-link) { margin-right: auto; }
</style>
