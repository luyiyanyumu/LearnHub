<script setup>
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowDown, Close, Document, FolderOpened, Notebook, Plus, Reading } from '@element-plus/icons-vue'

const props = defineProps({
  tabs: { type: Array, default: () => [] },
  activeKey: { type: String, default: '' },
  closingKey: { type: String, default: '' },
  listPath: { type: String, default: '' },
  topNavigation: Boolean,
})
const emit = defineEmits(['select', 'close', 'new', 'list', 'files'])
const tabButtons = new Map()
const tabStrip = ref(null)
let sizeObserver

function setButton(key, element) {
  if (element) tabButtons.set(key, element)
  else tabButtons.delete(key)
}

async function revealActiveTab(key) {
  await nextTick()
  if (!key || props.activeKey !== key) return
  const button = tabButtons.get(key)
  const tab = button?.parentElement || button
  tab?.scrollIntoView?.({ block: 'nearest', inline: 'nearest' })
}

watch([() => props.activeKey, () => props.tabs.find(tab => tab.key === props.activeKey)?.title],
  ([key]) => revealActiveTab(key), { flush: 'post', immediate: true })
onMounted(() => {
  if (typeof ResizeObserver === 'undefined') return
  sizeObserver = new ResizeObserver(() => revealActiveTab(props.activeKey))
  sizeObserver.observe(tabStrip.value)
})
onBeforeUnmount(() => sizeObserver?.disconnect())

function selectTab(key) {
  const alreadyActive = props.activeKey === key
  emit('select', key)
  // A changed key is revealed by the watcher, including external navigation.
  if (alreadyActive) return revealActiveTab(key)
}

function navigateTab(event, index) {
  const length = props.tabs.length
  if (!length || !['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return
  event.preventDefault()
  const next = event.key === 'Home' ? 0 : event.key === 'End' ? length - 1 : (index + (event.key === 'ArrowRight' ? 1 : -1) + length) % length
  const key = props.tabs[next].key
  selectTab(key)
  tabButtons.get(key)?.focus()
}

watch(() => props.tabs.map(tab => tab.key), (keys, previous) => {
  const focused = tabStrip.value?.ownerDocument?.activeElement
  if (!focused || !tabStrip.value.contains(focused)) return
  const removed = previous.find(key => !keys.includes(key) && tabButtons.get(key)?.parentElement?.contains(focused))
  if (!removed) return
  nextTick(() => {
    const next = tabButtons.get(props.activeKey) || tabButtons.get(keys[Math.min(previous.indexOf(removed), keys.length - 1)])
    const list = tabStrip.value?.parentElement.querySelector('.list-action.active, .console-nav [aria-current="page"]')
    const target = next || list
    target?.focus()
  })
}, { flush: 'pre' })
</script>

<template>
  <div class="note-tabs-bar" :class="{ 'top-navigation': topNavigation }" role="navigation" aria-label="笔记与资料">
    <slot />
    <button v-if="!topNavigation" class="tabs-action list-action" :class="{ active: listPath === '/notes' }" :aria-current="listPath === '/notes' ? 'page' : undefined" type="button" title="笔记列表" aria-label="返回笔记列表" @click="emit('list')">
      <Notebook class="tabs-icon" aria-hidden="true" />
      <span>笔记</span>
    </button>
    <button v-if="!topNavigation" class="tabs-action list-action files-action" :class="{ active: listPath === '/files' && !activeKey }" :aria-current="listPath === '/files' && !activeKey ? 'page' : undefined" type="button" title="资料库" aria-label="返回资料库" @click="emit('files')">
      <FolderOpened class="tabs-icon" aria-hidden="true" />
      <span>资料库</span>
    </button>
    <div ref="tabStrip" class="note-tabs-strip" role="tablist" aria-label="打开的笔记与资料">
      <div v-for="(tab, index) in tabs" :key="tab.key" class="note-tab" :class="{ active: activeKey === tab.key }">
        <button
          :ref="element => setButton(tab.key, element)"
          class="note-tab-select"
          type="button"
          role="tab"
          :id="`note-tab-${encodeURIComponent(tab.key)}`"
          :aria-controls="`note-panel-${encodeURIComponent(tab.key)}`"
          :aria-selected="activeKey === tab.key"
          :tabindex="activeKey === tab.key || (!activeKey && index === 0) ? 0 : -1"
          :title="`${tab.title || '未命名笔记'}${tab.dirty ? ' · 未保存' : ''}`"
          @click="selectTab(tab.key)"
          @keydown="navigateTab($event, index)"
        >
          <Reading v-if="tab.kind === 'file'" class="tab-document" aria-hidden="true" />
          <Document v-else class="tab-document" aria-hidden="true" />
          <span v-if="tab.dirty" class="tab-dirty" aria-label="未保存"></span>
          <span class="tab-title">{{ tab.title || '未命名笔记' }}</span>
        </button>
        <button class="tab-close" type="button" :disabled="closingKey === tab.key" :aria-label="`关闭 ${tab.title || '未命名笔记'}`" :title="closingKey === tab.key ? '正在关闭' : '关闭标签'" @click="emit('close', tab.key)">
          <Close class="close-icon" aria-hidden="true" />
        </button>
      </div>
    </div>
    <el-dropdown v-if="tabs.length > 1" trigger="click" placement="bottom-end" max-height="60dvh" @command="selectTab">
      <button type="button" class="tabs-action switch-action" aria-label="切换已打开的标签" title="切换已打开的标签">
        <ArrowDown class="tabs-icon" aria-hidden="true" />
      </button>
      <template #dropdown>
        <el-dropdown-menu>
          <el-dropdown-item v-for="tab in tabs" :key="tab.key" :command="tab.key" :icon="tab.kind === 'file' ? Reading : Document">
            <span class="tab-option" :class="{ current: activeKey === tab.key }" :title="tab.title" :aria-current="activeKey === tab.key ? 'page' : undefined">{{ tab.title || '未命名笔记' }}{{ tab.dirty ? ' · 未保存' : '' }}</span>
          </el-dropdown-item>
        </el-dropdown-menu>
      </template>
    </el-dropdown>
    <div class="workspace-quick-actions">
      <button class="tabs-action new-action" type="button" title="打开新笔记" aria-label="打开新笔记" @click="emit('new')">
        <Plus class="tabs-icon" aria-hidden="true" />
        <span>新建笔记</span>
      </button>
      <slot name="actions" />
    </div>
  </div>
</template>

<style scoped>
.workspace-quick-actions { display: contents; }
.note-tabs-bar {
  display: flex;
  align-items: center;
  height: 56px;
  flex: 0 0 56px;
  min-width: 0;
  padding: 0 20px;
  gap: 12px;
  background: var(--app-side);
  border-bottom: 1px solid var(--app-border);
}
.note-tabs-strip {
  display: flex;
  align-items: center;
  flex: 1;
  min-width: 0;
  height: 100%;
  gap: 6px;
  overflow-x: auto;
  scrollbar-width: thin;
}
.note-tab {
  display: flex;
  align-items: center;
  position: relative;
  flex: 0 0 auto;
  min-width: 120px;
  max-width: 240px;
  height: 36px;
  padding: 0 5px 0 8px;
  border: 1px solid transparent;
  border-radius: var(--radius);
  color: var(--app-text-2);
  transition: color var(--dur-fast) ease, background-color var(--dur-fast) ease, border-color var(--dur-fast) ease;
}
.note-tab:hover { background: var(--app-bg); }
.note-tab.active {
  color: var(--app-brand-deep);
  background: var(--app-brand-soft);
  border-color: color-mix(in srgb, var(--app-brand) 14%, transparent);
}
.note-tab.active .tab-title { font-weight: 600; }
.note-tab-select {
  display: flex;
  align-items: center;
  gap: 7px;
  flex: 1;
  min-width: 0;
  height: 100%;
  padding: 0 4px;
  text-align: left;
  font-size: 13px;
}
.tab-title {
  display: block;
  max-width: 175px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.tab-document { flex: 0 0 16px; width: 16px; height: 16px; }
.tab-dirty { flex: 0 0 6px; width: 6px; height: 6px; background: var(--el-color-warning); border-radius: 50%; }
.tabs-action, .note-tab-select, .tab-close { color: inherit; font-family: inherit; border: 0; background: transparent; cursor: pointer; }
.note-tabs-bar button:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -2px; border-radius: var(--radius); }
.tabs-action {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  flex: 0 0 auto;
  height: 32px;
  padding: 0 8px;
  border-radius: var(--radius);
  color: var(--app-text-2);
  font-size: 13px;
  transition: color var(--dur-fast) ease, background-color var(--dur-fast) ease;
}
.list-action { position: relative; }
.files-action { margin-left: -8px; margin-right: 6px; }
.list-action.active { color: var(--app-brand-deep); background: var(--app-brand-soft); font-weight: 600; }
.files-action:has(+ :where(.note-tabs-strip:not(:empty)))::after { content: ''; position: absolute; right: -9px; width: 1px; height: 18px; background: var(--app-border); }
.tabs-action:hover { color: var(--app-brand-deep); background: var(--app-brand-soft); }
.tabs-icon { width: 17px; height: 17px; }
.new-action { border: 1px solid var(--app-border); padding: 0 10px; }
.switch-action { width: 32px; }
.tab-option { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: min(320px, 68vw); }
.tab-option.current { color: var(--app-brand-deep); font-weight: 650; }
.tab-close {
  display: flex;
  align-items: center;
  justify-content: center;
  flex: 0 0 22px;
  width: 22px;
  height: 22px;
  opacity: .6;
  padding: 0;
  border-radius: var(--radius-sm);
}
.close-icon { width: 12px; height: 12px; }
.tab-close:hover { opacity: 1; background: color-mix(in srgb, var(--app-text-2) 10%, transparent); }
.tab-close:disabled { cursor: wait; opacity: .3; }
@media (min-width: 681px) {
  html[data-skin="classic"] .note-tabs-bar { height: 52px; flex-basis: 52px; padding: 0 16px; }
  html[data-skin="classic"] .note-tab { height: 34px; }
  html[data-skin="classic"] .note-tab.active {
    background: color-mix(in srgb, var(--app-brand-soft) 65%, var(--app-card));
    border-color: color-mix(in srgb, var(--app-brand) 18%, transparent);
  }
  html[data-skin="classic"] .note-tab-select, html[data-skin="classic"] .tabs-action { font-size: 12px; }
  html[data-skin="classic"] .new-action { width: 32px; border: 0; padding: 0; }
  html[data-skin="classic"] .new-action span { display: none; }
}
.note-tabs-bar.top-navigation {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  grid-template-rows: 64px;
  flex-basis: auto;
  height: auto;
  padding: 0 clamp(18px, 2.25vw, 36px);
  row-gap: 0;
  reading-flow: grid-rows;
}
.top-navigation .workspace-quick-actions {
  grid-area: 1 / 2;
  display: flex;
  align-items: center;
  gap: 8px;
}
.top-navigation .new-action {
  background: var(--app-brand);
  color: var(--app-card);
  border: 0;
  height: 34px;
  padding: 0 14px;
  font-weight: 600;
}
.top-navigation .new-action:hover { background: var(--app-brand-deep); }
.top-navigation .new-action:focus-visible { outline-offset: 2px; }
.top-navigation .note-tabs-strip {
  grid-area: 2 / 1 / auto / -1;
  height: 46px;
  border-top: 1px solid var(--app-border-weak);
}
.top-navigation .note-tabs-strip:empty { display: none; }
.top-navigation .note-tabs-strip:has(+ .el-dropdown) { margin-right: 44px; }
.top-navigation > :deep(.el-dropdown) { grid-area: 2 / 2; justify-self: end; }
.top-navigation .note-tab { height: 32px; }
@media (max-width: 960px) {
  .new-action { width: 32px; padding: 0; }
  .new-action span { display: none; }
}
@media (max-width: 680px) {
  .note-tabs-bar { height: 48px; flex-basis: 48px; padding: 0 6px; gap: 3px; }
  .list-action { margin: 0 2px 0 0; padding: 0 7px; }
  .list-action::after { right: -2px; }
  .list-action span { display: none; }
  .note-tab { min-width: min(112px, 100%); max-width: min(185px, 100%); }
  .tab-title { max-width: 120px; }
}
@media (max-width: 360px) {
  .note-tabs-bar { gap: 2px; padding-inline: 4px; }
  .tabs-action { width: 28px; padding: 0; }
  .note-tab { gap: 0; padding: 0 2px; }
  .note-tab-select { gap: 4px; }
}
</style>
