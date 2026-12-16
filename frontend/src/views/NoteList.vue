<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowDown, Download, Folder, FolderOpened, MoreFilled, Notebook, Plus } from '@element-plus/icons-vue'
import { categoryApi, tagApi, noteApi, folderApi, saveBlob } from '../api'
import FolderExplorerToolbar from '../components/FolderExplorerToolbar.vue'
import FolderMoveDialog from '../components/FolderMoveDialog.vue'
import StateView from '../components/StateView.vue'
import { folderScopeParams, folderPath } from '../utils/folders'
import { folderExplorerRows, isExplorerFolder, folderExplorerScope, folderExplorerQuery } from '../utils/folderExplorer'
import { newNoteDraftQuery } from '../composables/useNoteTabs.js'
import { stripLeadingDocTitle } from '../utils/mdTitle'
import {
  IMPORT_ACCEPT,
  IMPORT_MAX_BYTES,
  isHtmlFile,
  isMarkdownFile,
  readNoteFile,
  titleFromFileName,
} from '../utils/importNote'

const router = useRouter()
const route = useRoute()
const loading = ref(false)
/** 主数据加载失败原因。失败必须与「空数据」分开表达：只留一条 toast 的话滑走就没痕迹了 */
const loadError = ref('')
const exporting = ref(false)
const importing = ref(false)
/** 隐藏的文件选择框：点「导入」按钮时程序化触发 */
const importInput = ref(null)
const list = ref([])
const total = ref(0)
const query = ref({ page: 1, size: 10, categoryId: undefined, tagId: undefined, kw: '' })
const categories = ref([])
const tags = ref([])
const folders = ref([])
const foldersLoading = ref(false)
const selectedFolder = ref(folderExplorerScope(route.query))
const selectedIds = ref([])
const noteTable = ref(null)
const expandedEntry = ref(null)
const explorerToolbar = ref(null)
const moveVisible = ref(false)
const moveIds = ref([])
const folderTitle = computed(() => selectedFolder.value === null ? '全部笔记'
  : selectedFolder.value === 0 ? '笔记根目录' : folderPath(folders.value, selectedFolder.value))
const explorerRows = computed(() => folderExplorerRows(folders.value, list.value, {
  scope: selectedFolder.value, keyword: query.value.kw, kind: 'note',
}))
const visibleFolderCount = computed(() => explorerRows.value.filter(isExplorerFolder).length)
let loadSeq = 0
let foldersSeq = 0

async function loadFolders() {
  const seq = ++foldersSeq
  foldersLoading.value = true
  try {
    const data = await folderApi.list('note')
    if (seq !== foldersSeq) return
    folders.value = data || []
    if (selectedFolder.value > 0 && !folders.value.some(f => f.id === selectedFolder.value)) {
      selectFolder(0)
    }
  } finally {
    if (seq === foldersSeq) foldersLoading.value = false
  }
}

function selectFolder(value) {
  if (value === selectedFolder.value) return
  clearDirectorySelection()
  selectedFolder.value = value
  router.replace({ path: route.path, query: folderExplorerQuery(route.query, value), hash: route.hash })
  search()
}

function clearDirectorySelection() {
  expandedEntry.value = null
  noteTable.value?.clearSelection()
  selectedIds.value = []
  moveVisible.value = false
  moveIds.value = []
}

async function foldersChanged() {
  await loadFolders()
  await load()
}

function openMove(row) {
  if (loading.value || isExplorerFolder(row)) return
  moveIds.value = row ? [row.id] : [...selectedIds.value]
  if (moveIds.value.length) moveVisible.value = true
}

async function onMoved() {
  noteTable.value?.clearSelection()
  query.value.page = 1
  await Promise.all([loadFolders(), load()])
}

function noteRoute(path) {
  return { path, query: selectedFolder.value === null ? {} : { folderId: String(selectedFolder.value) } }
}

watch(() => folderExplorerScope(route.query), scope => {
  if (scope === selectedFolder.value) return
  clearDirectorySelection()
  selectedFolder.value = scope
  search()
})

function onSelectionChange(rows) {
  selectedIds.value = rows.filter(row => !isExplorerFolder(row)).map(row => row.id)
}

function openRow(row) {
  if (isExplorerFolder(row)) selectFolder(row.id)
  else router.push(noteRoute(`/notes/${row.id}`))
}

function onRowDoubleClick(row, _column, event) {
  if (event?.target?.closest?.('button, a, input, [role="button"], .el-checkbox, .el-dropdown')) return
  openRow(row)
}

function folderSummary(row) {
  return [row.childrenCount ? `${row.childrenCount} 个子文件夹` : '', `${row.itemCount || 0} 篇笔记`].filter(Boolean).join(' · ')
}

function manageFolder(action, row) {
  explorerToolbar.value?.manageFolder(action, row)
}

function onNoteCommand(action, row) {
  if (action === 'move') openMove(row)
  else if (action === 'delete') return onDelete(row)
  else if (action === 'md' || action === 'html') return exportNote(row, action)
}

async function loadCategories() {
  categories.value = flatten(await categoryApi.tree())
}
function flatten(nodes, depth = 0, out = []) {
  for (const n of nodes || []) {
    out.push({ ...n, depth })
    if (n.children?.length) flatten(n.children, depth + 1, out)
  }
  return out
}

async function loadTags() {
  tags.value = await tagApi.list()
}

async function load() {
  const seq = ++loadSeq
  loading.value = true
  loadError.value = ''
  noteTable.value?.clearSelection()
  selectedIds.value = []
  try {
    const params = { ...query.value, ...folderScopeParams(selectedFolder.value) }
    if (!params.categoryId) delete params.categoryId
    if (!params.tagId) delete params.tagId
    if (!params.kw) delete params.kw
    const data = await noteApi.page(params)
    if (seq !== loadSeq) return
    noteTable.value?.clearSelection()
    selectedIds.value = []
    list.value = data.list
    total.value = data.total
    loadError.value = ''
  } catch (e) {
    // 主数据请求失败：留下可重试的持久状态。
    // 此前只有拦截器的一条 toast，失败后表格退化成「这里还没有内容…」，
    // 等于把故障说成了「没有数据」，用户会以为笔记丢了。
    // 与 load() 同一套序号判断，避免慢响应覆盖新一次加载的结果。
    if (seq !== loadSeq) return
    loadError.value = e?.message || '请求失败'
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function search() {
  query.value.page = 1
  load()
}

function resetFilter() {
  query.value = { page: 1, size: 10, categoryId: undefined, tagId: undefined, kw: '' }
  load()
}

async function onDelete(row) {
  if (!row || isExplorerFolder(row)) return
  await ElMessageBox.confirm(`确定删除笔记「${row.title}」吗？`, '提示', { type: 'warning' })
  await noteApi.remove(row.id)
  ElMessage.success('已删除')
  if (list.value.length === 1 && query.value.page > 1) query.value.page--
  await Promise.all([load(), loadFolders()])
}

function openNew() {
  const target = noteRoute('/notes/new')
  router.push({ ...target, query: newNoteDraftQuery(target.query) })
}

/** 点「导入」= 打开隐藏的文件选择框（accept 在模板上，与导入工具同一份常量） */
function pickImport() {
  importInput.value?.click()
}

/** 导出笔记：md 或自包含 html（html 渲染器懒加载，不拖首屏） */
async function exportNote(row, fmt = 'md') {
  if (!row || isExplorerFolder(row)) return
  exporting.value = true
  try {
    const n = await noteApi.detail(row.id)
    const safe = n.title.replace(/[\\/:*?"<>|]/g, '_')
    // 标题只出现一次：正文首行若还是同一个 `# 标题`（历史笔记），先剥掉再拼
    const body = stripLeadingDocTitle(n.content, n.title)
    if (fmt === 'html') {
      const { renderNoteHtml } = await import('../utils/mdToHtml')
      const meta = `${[n.categoryName, ...(n.tags || []).map((t) => `#${t.name}`)].filter(Boolean).join(' · ') || '未分类'}　·　更新于 ${time(n.updatedAt)}`
      const html = await renderNoteHtml({ title: n.title, content: body, meta })
      const blob = new Blob([html], { type: 'text/html;charset=utf-8' })
      saveBlob(blob, `${safe}.html`)
      ElMessage.success('已导出为 HTML 网页文件')
    } else {
      const content = `# ${n.title}\n\n${body}\n`
      const blob = new Blob([content], { type: 'text/markdown;charset=utf-8' })
      saveBlob(blob, `${safe}.md`)
      ElMessage.success('已导出为 Markdown 文件')
    }
  } catch (e) {
    /* 拦截器已提示 */
  } finally {
    exporting.value = false
  }
}

/**
 * 导入 Markdown / HTML 文件成新笔记。
 *
 * 规则与"导出"对称：文件首行的 `# 标题` 提升为笔记标题（导出写的就是 `# 标题\n\n正文`），
 * HTML 则取文档里的 h1（其次 <title>）当标题、正文由 Turndown 转回 Markdown。
 * 解析细节在 `utils/importNote.js`（那边是纯函数，有单测）。
 *
 * 多选时逐个导入并汇总结果：**一个失败不影响其余**——批量导 20 个文件时，
 * 因为其中一个坏了就整批中止，是最让人恼火的行为。导入到当前筛选的分类下（若选了分类）。
 */
async function onImportChosen(e) {
  const files = Array.from(e.target?.files || [])
  // 同一个文件连选两次也要能再次触发 change
  if (e.target) e.target.value = ''
  if (!files.length) return
  importing.value = true
  const importFolderId = selectedFolder.value > 0 ? selectedFolder.value : null
  const importCategoryId = query.value.categoryId || null
  const ok = []
  const bad = []
  try {
    for (const f of files) {
      try {
        if (f.size > IMPORT_MAX_BYTES) throw new Error(`文件超过 ${Math.round(IMPORT_MAX_BYTES / 1024 / 1024)}MB`)
        if (!isMarkdownFile(f.name) && !isHtmlFile(f.name)) throw new Error('只支持 .md / .markdown / .txt / .html / .htm')
        const { title, content } = await readNoteFile(f)
        if (!content.trim()) throw new Error('文件里没有可导入的正文')
        const created = await noteApi.add({
          title: title || titleFromFileName(f.name),
          content,
          categoryId: importCategoryId,
          folderId: importFolderId,
          tagIds: [],
        })
        ok.push(created?.title || title)
      } catch (err) {
        bad.push(`${f.name}：${err?.message || '导入失败'}`)
      }
    }
  } finally {
    importing.value = false
  }
  await Promise.all([load(), loadFolders()])
  if (ok.length) ElMessage.success(`已导入 ${ok.length} 篇：${ok.join('、')}`)
  for (const msg of bad) ElMessage.error(msg)
}

function time(v) {
  return (v || '').replace('T', ' ').slice(0, 16)
}

onMounted(async () => {
  window.addEventListener('lh-meta-changed', reloadMeta)
  await Promise.all([loadCategories(), loadTags(), loadFolders()])
  load()
})

onBeforeUnmount(() => {
  loadSeq++
  foldersSeq++
  window.removeEventListener('lh-meta-changed', reloadMeta)
})

/** 设置里改了分类/标签后刷新筛选下拉（不影响当前列表） */
async function reloadMeta() {
  await Promise.all([loadCategories(), loadTags()])
}
</script>

<template>
  <div class="page notes-page">
    <header class="head notes-heading">
      <div>
        <h2 class="page-h2">笔记</h2>
        <p class="head-sub" role="status" :aria-busy="loading || foldersLoading">
          <template v-if="loadError">笔记数量暂不可用</template>
          <template v-else>
            <template v-if="selectedFolder !== null">{{ visibleFolderCount }} 个文件夹 · </template>{{ total }} 篇笔记
          </template>
        </p>
      </div>
      <div class="notes-heading-actions">
        <el-button :icon="Download" :loading="importing" title="导入 Markdown、纯文本或 HTML 文件" @click="pickImport">导入</el-button>
        <el-button type="primary" :icon="Plus" @click="openNew">新建笔记</el-button>
      </div>
      <input ref="importInput" type="file" multiple hidden :accept="IMPORT_ACCEPT" @change="onImportChosen" />
    </header>

    <el-card class="note-workspace note-content" shadow="never" v-loading="loading || exporting || importing">
      <FolderExplorerToolbar
        ref="explorerToolbar"
        v-model:keyword="query.kw"
        kind="note"
        :folders="folders"
        :model-value="selectedFolder"
        :loading="foldersLoading"
        :filtered="!!(query.categoryId || query.tagId)"
        @update:model-value="selectFolder"
        @changed="foldersChanged"
        @search="search"
        @reset="resetFilter"
      >
        <template #filters>
          <el-select v-model="query.categoryId" placeholder="全部分类" aria-label="按分类筛选" clearable @change="search">
            <el-option v-for="c in categories" :key="c.id" :label="'　'.repeat(c.depth) + c.name" :value="c.id" />
          </el-select>
          <el-select v-model="query.tagId" placeholder="全部标签" aria-label="按标签筛选" clearable @change="search">
            <el-option v-for="t in tags" :key="t.id" :label="t.name" :value="t.id" />
          </el-select>
        </template>
        <template v-if="selectedIds.length" #selection>
          <span role="status">已选 {{ selectedIds.length }} 篇</span>
          <el-button :icon="FolderOpened" @click="openMove()">移动到</el-button>
          <el-button text @click="noteTable?.clearSelection()">取消选择</el-button>
        </template>
      </FolderExplorerToolbar>
      <StateView
        v-if="loadError && !loading"
        state="error"
        size="inline"
        title="笔记列表加载失败"
        :detail="loadError"
        action-label="重试"
        @action="load"
      />
      <el-table
        ref="noteTable"
        :data="explorerRows"
        row-key="__explorerKey"
        class="note-table explorer-table"
        :aria-label="folderTitle"
        :scrollbar-tabindex="0"
        scrollbar-always-on
        :row-class-name="({ row }) => isExplorerFolder(row) ? 'explorer-folder-row' : ''"
        @selection-change="onSelectionChange"
        @row-dblclick="onRowDoubleClick"
      >
        <el-table-column type="selection" width="44" :selectable="row => !isExplorerFolder(row)" />
        <el-table-column label="名称" class-name="entry-cell" min-width="248">
          <template #default="{ row }">
            <div class="note-entry">
              <el-icon v-if="isExplorerFolder(row)" class="entry-icon folder-entry-icon" aria-hidden="true"><Folder /></el-icon>
              <el-icon v-else class="entry-icon document-entry-icon" aria-hidden="true"><Notebook /></el-icon>
              <div class="entry-label">
                <button type="button" class="title-link" :title="isExplorerFolder(row) ? `打开文件夹 ${row.name}` : row.title"
                  @click.stop="openRow(row)">{{ isExplorerFolder(row) ? row.name : row.title || '无标题笔记' }}</button>
                <div v-if="isExplorerFolder(row)" class="summary">{{ folderSummary(row) }}</div>
                <div v-else-if="row.summary" class="summary" :title="row.summary">{{ row.summary }}</div>
                <div v-else class="summary compact-only">{{ row.categoryName || '未分类' }}<template v-if="row.updatedAt"> · {{ time(row.updatedAt).slice(0, 10) }}</template></div>
              </div>
              <el-button text class="compact-toggle" :icon="ArrowDown"
                :aria-label="`${row.name || row.title || '无标题笔记'} 的详情和操作`" :aria-expanded="expandedEntry === row.__explorerKey"
                @click.stop="expandedEntry = expandedEntry === row.__explorerKey ? null : row.__explorerKey" />
            </div>
          </template>
        </el-table-column>
        <el-table-column v-if="selectedFolder === null" label="文件夹" class-name="detail-cell folder-cell" min-width="145" show-overflow-tooltip>
          <template #default="{ row }">{{ folderPath(folders, row.folderId ?? 0) }}</template>
        </el-table-column>
        <el-table-column label="分类" class-name="detail-cell category-cell" width="110">
          <template #default="{ row }">
            <span v-if="isExplorerFolder(row)" class="empty-meta">文件夹</span>
            <span v-else-if="row.categoryName" class="note-category" :title="row.categoryName">{{ row.categoryName }}</span>
            <span v-else class="empty-meta">未分类</span>
          </template>
        </el-table-column>
        <el-table-column label="标签" class-name="detail-cell tags-cell" width="168">
          <template #default="{ row }">
            <template v-if="!isExplorerFolder(row)">
              <div v-if="row.tags?.length" class="note-tags" :title="row.tags.map(tag => tag.name).join('、')">
                <el-tag v-for="t in row.tags.slice(0, 2)" :key="t.id" size="small" class="tag-item" :disable-transitions="true">{{ t.name }}</el-tag>
                <span v-if="row.tags.length > 2" class="extra-tags" :aria-label="`另有 ${row.tags.length - 2} 个标签`">+{{ row.tags.length - 2 }}</span>
              </div>
              <span v-if="!row.tags?.length" class="empty-meta" aria-label="无标签">—</span>
            </template>
          </template>
        </el-table-column>
        <el-table-column label="更新时间" class-name="detail-cell time-cell" width="160">
          <template #default="{ row }"><span class="updated-time">{{ time(row.updatedAt) || '—' }}</span></template>
        </el-table-column>
        <el-table-column label="操作" class-name="detail-cell actions-cell" width="116" fixed="right" align="center">
          <template #default="{ row }">
            <div class="row-actions">
              <el-button link type="primary" @click.stop="openRow(row)">{{ isExplorerFolder(row) ? '打开' : '编辑' }}</el-button>
              <el-dropdown trigger="click" @command="action => isExplorerFolder(row) ? manageFolder(action, row) : onNoteCommand(action, row)">
                <el-button text class="row-more" :icon="MoreFilled"
                  :aria-label="isExplorerFolder(row) ? `${row.name} 的文件夹操作` : `${row.title} 的笔记操作`" @click.stop />
                <template #dropdown>
                  <el-dropdown-menu>
                    <template v-if="isExplorerFolder(row)">
                      <el-dropdown-item command="create">新建子文件夹</el-dropdown-item>
                      <el-dropdown-item command="rename">重命名</el-dropdown-item>
                      <el-dropdown-item command="delete" :disabled="!!row.childrenCount" divided class="delete-menu-item">
                        {{ row.childrenCount ? '含子文件夹，暂不可删除' : '删除文件夹' }}
                      </el-dropdown-item>
                    </template>
                    <template v-else>
                      <el-dropdown-item command="move">移动到文件夹…</el-dropdown-item>
                      <el-dropdown-item command="md" divided>导出 Markdown (.md)</el-dropdown-item>
                      <el-dropdown-item command="html">导出网页 HTML (.html)</el-dropdown-item>
                      <el-dropdown-item command="delete" divided class="delete-menu-item">删除笔记</el-dropdown-item>
                    </template>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </template>
        </el-table-column>
        <template #empty>
          <!-- 失败时不给空态文案：这块区域交给上面的 StateView 解释，避免把故障说成「没有内容」 -->
          <el-empty v-if="!loadError" :description="query.kw || query.categoryId || query.tagId ? '没有匹配的内容，试试调整筛选条件' : '这里还没有内容，可以新建文件夹、笔记或导入已有笔记'" :image-size="80" />
        </template>
      </el-table>
      <footer v-if="explorerRows.length || total > query.size" class="notes-footer">
        <span>双击行，或聚焦名称后按 <kbd>Enter</kbd> 打开</span>
        <el-pagination
          v-if="total > query.size"
          v-model:current-page="query.page"
          :page-size="query.size"
          :total="total"
          :pager-count="5"
          layout="total, prev, pager, next"
          @current-change="load"
        />
      </footer>
    </el-card>
    <FolderMoveDialog v-model="moveVisible" kind="note" :folders="folders" :ids="moveIds" label="笔记" @moved="onMoved" />
  </div>
</template>

<style scoped>
.notes-page { padding-bottom: 96px; }
.notes-heading .head-sub { font-variant-numeric: tabular-nums; }
.notes-heading-actions { display: flex; align-items: center; gap: var(--space-sm); }
.notes-heading-actions .el-button + .el-button { margin-left: 0; }
.note-workspace { min-width: 0; container: note-collection / inline-size; }
.note-workspace :deep(.el-card__body) { padding: 0; }
.note-table :deep(.el-table__body tr) { height: 66px; }
.note-table :deep(.el-table__body td) { padding: 10px 0; }
.note-table :deep(.el-table__body tr:focus-within > td),
.note-table :deep(.el-table__body tr:has(.el-checkbox.is-checked) > td) { background-color: var(--el-table-row-hover-bg-color); }
.note-table :deep(.explorer-folder-row .el-checkbox) { visibility: hidden; }
.note-table :deep(.el-scrollbar__wrap:focus-visible) { outline-offset: -2px; }
.note-entry { display: flex; align-items: center; gap: 12px; min-width: 0; }
.entry-icon.el-icon {
  flex: 0 0 36px;
  width: 36px;
  height: 36px;
  border-radius: var(--radius);
  font-size: 19px;
  background: color-mix(in srgb, currentColor 10%, var(--app-card));
}
.folder-entry-icon { color: color-mix(in srgb, var(--el-color-warning) 80%, var(--app-text-1)); }
.document-entry-icon { color: var(--app-brand-deep); }
.entry-label { flex: 1; min-width: 0; line-height: 1.5; }
.title-link, .summary, .note-category, .note-tags .tag-item :deep(.el-tag__content) {
  display: block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.title-link {
  min-height: 24px;
  text-align: left;
  padding: 0;
  border: 0;
  background: transparent;
  font: inherit;
  color: var(--app-text-1);
  font-weight: 550;
  cursor: pointer;
}
.title-link:hover { color: var(--app-brand-deep); }
.title-link:focus-visible { outline: 2px solid var(--app-brand); outline-offset: 1px; border-radius: 3px; }
.summary, .empty-meta, .extra-tags { font-size: var(--font-caption); color: var(--app-text-3); }
.note-category { color: var(--app-text-2); font-size: 13px; }
.updated-time { font-size: var(--font-caption); color: var(--app-text-2); font-variant-numeric: tabular-nums; }
.note-tags { display: flex; align-items: center; gap: 4px; min-width: 0; }
.note-tags .tag-item {
  min-width: 0;
  max-width: 100%;
  height: 22px;
  padding-inline: 7px;
  border: 0;
  background: var(--app-brand-soft);
  color: var(--app-brand-deep);
}
.extra-tags { flex: 0 0 auto; font-variant-numeric: tabular-nums; }
.row-actions { display: flex; align-items: center; justify-content: center; gap: 8px; }
.row-actions .is-link { min-height: var(--control-h-inline); font-size: 13px; }
.row-actions .row-more { width: 32px; height: 32px; padding: 0; font-size: 16px; color: var(--app-text-2); }
.row-more:hover, .row-more:focus-visible { color: var(--app-brand-deep); background: var(--app-brand-soft); }
.delete-menu-item:not(.is-disabled) { color: var(--el-color-danger); }
.notes-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  padding: 14px 20px;
  font-size: var(--font-caption);
  color: var(--app-text-3);
}
.notes-footer kbd { font: inherit; padding: 1px 5px; border: 1px solid var(--app-border); border-radius: 4px; background: var(--app-bg); }
.notes-footer .el-pagination { min-width: 0; max-width: 100%; overflow-x: auto; margin-left: auto; }

@media (max-width: 540px) {
  .notes-heading-actions { width: 100%; }
  .notes-heading-actions .el-button { flex: 1; }
}
@container note-collection (max-width: 760px) {
  .notes-footer { padding: 12px; }
  .notes-footer > span { display: none; }
  .notes-footer:not(:has(.el-pagination)) { display: none; }
  .notes-footer .el-pagination { --el-pagination-button-width: 28px; --el-pagination-item-gap: 0; margin-inline: auto; }
  .notes-footer :deep(.el-pagination__total) { display: none; }
}
</style>
<style scoped src="./explorerCompact.css"></style>
