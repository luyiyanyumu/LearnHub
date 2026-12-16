<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { Close, Refresh, Search } from '@element-plus/icons-vue'

const props = defineProps({
  model: { type: Object, required: true },
  jump: { type: Function, required: true },
  page: { type: Number, default: null },
  chapter: Boolean,
})
const emit = defineEmits(['close'])
const pane = ref(null)
const list = ref(null)
const query = ref('')
const picked = ref(-1)
const notice = ref('')
const entries = computed(() => props.model.current?.entries || [])
const rows = computed(() => {
  const term = query.value.trim().toLocaleLowerCase()
  return entries.value.map((item, index) => ({ item, index }))
    .filter(({ item }) => !term || item.title.toLocaleLowerCase().includes(term))
})
const firstLevel = computed(() => entries.value.reduce((level, item) => Math.min(level, item.level), 6))
const active = computed(() => {
  const selected = entries.value[picked.value]
  if (selected && (!props.page || !selected.page || selected.page === props.page)) return picked.value
  if (!props.page) return -1
  let best = -1
  for (const [i, entry] of entries.value.entries()) {
    if (entry.page && entry.page <= props.page && entry.page > (entries.value[best]?.page || 0)) best = i
  }
  return best
})
const disabled = item => !item.page && props.model.current?.id === 'native'
let navigation = 0

watch(entries, () => {
  navigation++
  query.value = notice.value = ''
  picked.value = -1
})
watch([active, entries], async () => {
  await nextTick()
  const root = list.value
  const target = root?.querySelector('[aria-current]')
  if (!target || query.value || root.contains(document.activeElement)) return
  const top = target.offsetTop
  if (top < root.scrollTop || top + target.offsetHeight > root.scrollTop + root.clientHeight)
    root.scrollTop = top - root.clientHeight / 3
}, { immediate: true })

async function navigate({ item, index }) {
  if (disabled(item)) return
  const token = ++navigation
  notice.value = ''
  let result
  try { result = await props.jump(item) } catch { result = false }
  if (token !== navigation || !pane.value) return
  if (!result) {
    notice.value = '未能定位到该章节，请重新生成目录。'
    return
  }
  picked.value = index
  if (getComputedStyle(pane.value).position === 'absolute') emit('close')
}
function firstMatch(event) {
  if (event.isComposing) return
  const match = rows.value.find(row => !disabled(row.item))
  if (match) void navigate(match)
}
function onEscape(event) {
  if (event.isComposing) return
  if (query.value) query.value = ''
  else emit('close')
}
defineExpose({ focus: () => pane.value?.focus({ preventScroll: true }) })
</script>

<template>
  <aside ref="pane" class="reader-outline" aria-label="阅读目录" tabindex="-1" @keydown.esc.stop.prevent="onEscape">
    <div class="outline-head">
      <strong>目录</strong>
      <span v-if="entries.length" class="outline-count">{{ entries.length }}</span>
      <span class="reader-spacer" />
      <el-button v-if="model.progress" size="small" text @click="model.cancel()">取消</el-button>
      <el-button v-else size="small" text :icon="model.generated ? Refresh : undefined"
        @click="notice = ''; model.generate()">{{ model.generated ? '重新生成' : '生成目录' }}</el-button>
      <el-button size="small" text circle :icon="Close" aria-label="收起目录" title="收起目录" @click="emit('close')" />
    </div>
    <div v-if="model.sources.length > 1" class="outline-sources" role="group" aria-label="目录来源">
      <button v-for="s in model.sources" :key="s.id" type="button" class="reader-btn"
        :class="{ on: model.current.id === s.id }" :aria-pressed="model.current.id === s.id"
        @click="model.select(s.id)">{{ s.label }}</button>
    </div>
    <div v-if="model.progress" class="outline-note" role="status">
      正在生成目录<template v-if="model.progress.total"> · {{ model.progress.done }} / {{ model.progress.total }}</template>…
      <el-progress v-if="model.progress.total" :percentage="Math.round(100 * model.progress.done / model.progress.total)"
        :stroke-width="4" :show-text="false" />
    </div>
    <p v-else-if="notice || model.message || model.emptyMessage" class="outline-note" role="status">{{ notice || model.message || model.emptyMessage }}</p>
    <el-button v-if="model.canReadPdf && !model.progress" size="small" plain type="primary"
      @click="model.generate(true)">从 PDF 生成目录</el-button>
    <el-input v-if="entries.length" v-model="query" size="small" clearable :prefix-icon="Search"
      aria-label="搜索目录" placeholder="搜索目录" @keydown.enter.prevent="firstMatch" />
    <p v-if="entries.length && !rows.length" class="outline-note" role="status">没有匹配的标题</p>
    <nav v-if="rows.length" ref="list" class="outline-list reader-scroll-surface" aria-label="章节跳转">
      <button v-for="row in rows" :key="row.index" type="button" class="outline-entry"
        :disabled="disabled(row.item)" :title="row.item.title" :aria-current="row.index === active ? 'location' : undefined"
        :style="{ paddingInlineStart: (8 + Math.min(5, row.item.level - firstLevel) * 13) + 'px' }"
        @click="navigate(row)">
        <span :class="{ 'outline-main': row.item.level === firstLevel }">{{ row.item.title }}</span>
        <span v-if="row.item.page" class="outline-page" :aria-label="'第 ' + row.item.page + (chapter ? ' 节' : ' 页')">{{ row.item.page }}</span>
      </button>
    </nav>
  </aside>
</template>

<style scoped>
.reader-outline {
  display: flex; flex-direction: column; gap: 9px; flex: 0 0 clamp(228px, 22%, 316px);
  min-height: 0; min-width: 0; box-sizing: border-box; padding: 10px; overflow: auto;
  background: var(--app-card); color: var(--app-text-1); border: 1px solid var(--app-border);
  border-radius: var(--radius); font-size: 13px;
}
.outline-head, .outline-sources { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; }
.outline-head strong { padding-inline-start: 4px; font-size: 14px; }
.outline-head .el-button { margin: 0; padding-inline: 6px; }
.outline-sources .reader-btn { font-size: 12px; padding: 3px 6px; }
.outline-note { margin: 0; padding: 2px 4px; font-size: 12.5px; line-height: 1.65; color: var(--app-text-2); }
.outline-note .el-progress { margin-top: 6px; }
.outline-count, .outline-page { flex: none; font-variant-numeric: tabular-nums; font-size: 12px; color: var(--app-text-2); }
.outline-list { position: relative; min-height: 52px; overflow: auto; overscroll-behavior: contain; }
.outline-entry {
  display: flex; align-items: baseline; justify-content: space-between; gap: 10px; width: 100%;
  padding: 7px 8px; background: transparent; border: 0; border-radius: 6px; color: var(--app-text-2);
  text-align: start; font: inherit; line-height: 1.55; cursor: pointer; overflow-wrap: anywhere;
}
.outline-main { font-weight: 600; color: var(--app-text-1); }
.outline-entry:disabled { cursor: default; }
.outline-entry:hover:not(:disabled) { background: var(--app-bg); }
.outline-entry[aria-current] { background: var(--app-brand-soft); box-shadow: inset 3px 0 var(--app-brand); }
.outline-entry[aria-current] span { color: var(--app-brand-deep); }
.reader-outline:focus-visible, button:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; }
@container reader (max-width: 920px) {
  .reader-outline { position: absolute; inset: 0 auto 0 0; z-index: 10; width: min(310px, 100%); box-shadow: 4px 0 18px rgb(0 0 0 / 14%); }
}
</style>
