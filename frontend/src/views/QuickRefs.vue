<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Clock, FullScreen, MoreFilled, Plus, Search } from '@element-plus/icons-vue'
import { useRoute } from 'vue-router'
// 正文渲染不再走 md-editor（老版预览），改用笔记页那套块编辑器（tiptap）的只读模式：
// 代码块、提示块、折叠块、表格、任务列表…与笔记里看到的是同一套渲染与同一套样式。
import BlockPreview from '../components/BlockPreview.vue'
import StateView from '../components/StateView.vue'
import { categoryApi, quickRefApi } from '../api'
import { fixHtmlQuotes } from '../utils/htmlQuotes'
import { createSourceRouteReader } from '../utils/sourceRouteReader'

const loading = ref(false)
/** 主数据加载失败原因。失败必须与「还没有速查卡」分开表达，别把故障说成没有数据 */
const loadError = ref('')
const route = useRoute()
const list = ref([])
const categories = ref([])
const query = ref({ categoryId: undefined, kw: '' })
/** 空态要区分「库为空」和「筛选后没有」：两者的下一步动作不一样 */
const hasFilter = computed(() => Boolean(query.value.categoryId || query.value.kw))

const dialogVisible = ref(false)
const saving = ref(false)
const editingId = ref(null)
const form = reactive({ title: '', content: '', categoryId: undefined })

// ---------- 放大预览 ----------
/**
 * 卡片里的正文只够"扫一眼"：列宽 280px，内容按需裁切（不嵌滚动条）。
 * 想看全就点卡片放大 —— 用一个宽对话框按笔记页的舒适排版展示全文。
 */
const viewVisible = ref(false)
const viewRow = ref(null)

function openView(row) {
  readRoute.cancel()
  viewRow.value = row
  viewVisible.value = true
}

/**
 * 点卡片放大。
 * 但要是用户正在卡片里**选字**（速查卡常被用来选中复制命令），就别弹窗打断他。
 */
function onCardClick(row, ev) {
  // 代码块（复制 / 折叠 / 选中命令）是它自己的交互区，点它别顺带放大大图
  if (ev?.target?.closest?.('.code-block-cm')) return
  const sel = window.getSelection?.()?.toString()
  if (sel && sel.trim()) return
  openView(row)
}

function editFromView() {
  const row = viewRow.value
  viewVisible.value = false
  if (row) openEdit(row)
}

async function copyContent() {
  const text = viewRow.value?.content || ''
  if (!text.trim()) {
    ElMessage.warning('内容为空')
    return
  }
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('已复制内容')
  } catch (e) {
    ElMessage.error('复制失败，请手动选择文本')
  }
}

function fmtTime(t) {
  return (t || '').replace('T', ' ').slice(0, 16)
}

// ---------- 卡片内容溢出标记 ----------
/** 卡片正文是裁切的（不嵌滚动条），所以溢出时补一层渐隐，提示"下面还有、可点开放大" */
const gridRef = ref(null)
const clipped = ref({})

async function measureClipped() {
  await nextTick()
  const map = {}
  for (const el of gridRef.value?.querySelectorAll('.ref-body') || []) {
    map[el.dataset.rid] = el.scrollHeight - el.clientHeight > 6
  }
  clipped.value = map
}

async function loadCats() {
  // 分类只服务于筛选下拉框，是旁路请求 —— 它失败不能拖死主数据：
  // onMounted 里先 `await loadCats()` 再 `await load()`，这里一抛 load() 就永远不会执行，
  // 页面会停在空态，正好又变成「故障被显示成没有数据」。
  let tree = []
  try {
    tree = await categoryApi.tree()
  } catch {
    // 拦截器已提示过一次，这里静默降级：筛选下拉为空，但列表照常加载
  }
  const flat = []
  ;(function walk(nodes, depth = 0) {
    for (const n of nodes || []) {
      flat.push({ ...n, depth })
      if (n.children?.length) walk(n.children, depth + 1)
    }
  })(tree)
  categories.value = flat
}

/** 请求序号：避免慢响应的旧结果/旧错误覆盖新一次加载 */
let loadSeq = 0

async function load() {
  const seq = ++loadSeq
  loading.value = true
  loadError.value = ''
  try {
    const params = { ...query.value }
    if (!params.categoryId) delete params.categoryId
    if (!params.kw) delete params.kw
    const data = await quickRefApi.list(params)
    // 与 NoteList 同一套序号保护：慢响应的失败不能覆盖新一次加载的结果
    if (seq !== loadSeq) return
    list.value = data
    measureClipped()
  } catch (e) {
    if (seq !== loadSeq) return
    loadError.value = e?.message || '请求失败'
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function search() {
  load()
}

function resetFilter() {
  query.value = { categoryId: undefined, kw: '' }
  load()
}

function openAdd() {
  readRoute.cancel()
  editingId.value = null
  form.title = ''
  form.content = ''
  form.categoryId = undefined
  dialogVisible.value = true
}

function openEdit(row) {
  readRoute.cancel()
  editingId.value = row.id
  form.title = row.title
  form.content = row.content || ''
  form.categoryId = row.categoryId ?? undefined
  dialogVisible.value = true
}

async function save() {
  if (!form.title.trim()) {
    ElMessage.warning('标题不能为空')
    return
  }
  saving.value = true
  try {
    const payload = { title: form.title.trim(), content: form.content, categoryId: form.categoryId || null }
    if (editingId.value) {
      await quickRefApi.update(editingId.value, payload)
      ElMessage.success('已更新')
    } else {
      await quickRefApi.add(payload)
      ElMessage.success('已添加')
    }
    dialogVisible.value = false
    load()
  } finally {
    saving.value = false
  }
}

async function onDelete(row) {
  await ElMessageBox.confirm(`确定删除速查卡「${row.title}」吗？`, '提示', { type: 'warning' })
  await quickRefApi.remove(row.id)
  ElMessage.success('已删除')
  load()
}

const readRoute = createSourceRouteReader({
  load: id => quickRefApi.detail(id),
  onOpen: openView,
  onMissing: () => ElMessage.info('这条速查卡已不存在'),
  // API errors already use the request interceptor's readable notification.
})
watch(() => route.query.read, value => readRoute.open(value), { immediate: true, flush: 'sync' })

onMounted(async () => {
  window.addEventListener('lh-meta-changed', loadCats)
  window.addEventListener('resize', measureClipped)
  await loadCats()
  await load()
})

onBeforeUnmount(() => {
  readRoute.dispose()
  window.removeEventListener('lh-meta-changed', loadCats)
  window.removeEventListener('resize', measureClipped)
})
</script>

<template>
  <div class="page quickrefs-page">
    <header class="head">
      <div>
        <h2 class="page-h2">速查卡</h2>
        <p class="head-sub">随手记录常用命令、API 用法和易错点。</p>
      </div>
      <el-button type="primary" :icon="Plus" @click="openAdd">新建速查卡</el-button>
    </header>
    <div class="toolbar ref-toolbar" role="search" aria-label="查找速查卡">
      <el-input
        v-model="query.kw"
        :prefix-icon="Search"
        placeholder="搜索速查内容"
        aria-label="搜索速查内容"
        clearable
        @keyup.enter="search"
        @clear="search"
      >
        <template #append>
          <el-button @click="search">搜索</el-button>
        </template>
      </el-input>
      <el-select v-model="query.categoryId" placeholder="全部分类" aria-label="按分类筛选速查卡" clearable @change="search">
        <el-option v-for="c in categories" :key="c.id" :label="'　'.repeat(c.depth) + c.name" :value="c.id" />
      </el-select>
      <el-button v-if="hasFilter" text @click="resetFilter">重置</el-button>
      <span v-if="!loadError && !loading" class="ref-count" role="status">共 {{ list.length }} 张</span>
    </div>

    <div v-loading="loading" class="ref-results" :aria-busy="loading">
      <!-- 失败态：给原因和重试，不再和「还没有速查卡」共用一句话 -->
      <StateView
        v-if="loadError && !loading"
        state="error"
        title="速查卡加载失败"
        :detail="loadError"
        action-label="重试"
        @action="load"
      />
      <StateView
        v-else-if="!loading && !list.length"
        state="empty"
        :title="hasFilter ? '没有匹配的速查卡' : '还没有速查卡'"
        :detail="hasFilter ? '换个关键词再试，或清空筛选条件' : '速查卡用来存常用命令和配置片段，方便随时复制'"
        :action-label="hasFilter ? '重置筛选' : '新建第一张'"
        @action="hasFilter ? resetFilter() : openAdd()"
      />
      <div v-else ref="gridRef" class="ref-grid">
        <el-card
          v-for="r in list"
          :key="r.id"
          shadow="hover"
          class="ref-card"
          @click="onCardClick(r, $event)"
        >
          <div class="ref-head">
            <span class="ref-title" :title="r.title">{{ r.title }}</span>
            <!-- 卡片整体可点；这一列工具按钮要拦住冒泡，别把"删除"也变成"打开" -->
            <span class="ref-acts" @click.stop>
              <el-button text class="ref-icon" title="放大查看" :aria-label="'放大查看「' + r.title + '」'" :icon="FullScreen" @click="openView(r)" />
              <el-dropdown trigger="click">
                <el-button text class="ref-icon" :icon="MoreFilled" :aria-label="r.title + '，更多操作'" />
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item @click="openView(r)">放大查看</el-dropdown-item>
                    <el-dropdown-item @click="openEdit(r)">编辑</el-dropdown-item>
                    <el-dropdown-item divided @click="onDelete(r)">删除</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </span>
          </div>
          <div class="ref-body" :class="{ 'is-clipped': clipped[r.id] }" :data-rid="r.id">
            <BlockPreview :content="fixHtmlQuotes(r.content || '')" readonly compact />
          </div>
          <div class="ref-foot">
            <el-tag v-if="r.categoryName" size="small">{{ r.categoryName }}</el-tag>
            <time v-if="r.updatedAt" class="ref-time" :datetime="r.updatedAt"><el-icon aria-hidden="true"><Clock /></el-icon>{{ fmtTime(r.updatedAt) }}</time>
          </div>
        </el-card>
      </div>
    </div>

    <!-- 放大预览：按笔记页的排版读全文，卡片里的 280px 只是索引 -->
    <el-dialog
      v-model="viewVisible"
      :title="viewRow?.title || '速查卡'"
      width="min(880px, 92vw)"
      top="6vh"
      destroy-on-close
      append-to-body
      class="ref-view-dialog"
      @close="readRoute.cancel()"
    >
      <div class="view-meta">
        <el-tag v-if="viewRow?.categoryName" size="small" type="info">{{ viewRow.categoryName }}</el-tag>
        <span class="ref-time">{{ fmtTime(viewRow?.updatedAt) }}</span>
      </div>
      <div class="view-body" tabindex="0" role="region" aria-label="速查卡全文">
        <BlockPreview :content="fixHtmlQuotes(viewRow?.content || '*暂无内容*')" readonly />
      </div>
      <template #footer>
        <el-button @click="copyContent">复制内容</el-button>
        <el-button @click="editFromView">编辑</el-button>
        <el-button type="primary" @click="viewVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="dialogVisible"
      :title="editingId ? '编辑速查卡' : '新建速查卡'"
      width="min(640px, 92vw)"
      top="8vh"
      destroy-on-close
      append-to-body
    >
      <div class="dlg-form">
        <div class="dlg-row">
          <div>
            <label for="quickref-title">标题</label>
            <el-input id="quickref-title" v-model="form.title" placeholder="如 Docker 常用命令" maxlength="200" />
          </div>
          <div>
            <label for="quickref-category">分类（可选）</label>
            <el-select id="quickref-category" v-model="form.categoryId" placeholder="选择分类" clearable>
              <el-option v-for="c in categories" :key="c.id" :label="c.name" :value="c.id" />
            </el-select>
          </div>
        </div>
        <div>
          <label for="quickref-content">速查内容</label>
          <el-input
            id="quickref-content"
            v-model="form.content"
            type="textarea"
            :rows="6"
            placeholder="支持 Markdown 表格、代码块和列表"
          />
        </div>
        <div>
          <span class="preview-label">实时预览</span>
          <div class="dlg-preview" tabindex="0" role="region" aria-label="实时预览">
            <BlockPreview :content="fixHtmlQuotes(form.content || '*暂无内容*')" readonly compact />
          </div>
        </div>
      </div>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.ref-toolbar {
  padding: 12px var(--space-md);
  border: 1px solid var(--app-border);
  border-radius: var(--radius-lg);
  background: var(--app-card);
}
.ref-toolbar > * { max-width: 100%; }
.ref-toolbar > .el-input { flex: 0 1 var(--control-search-w); }
.ref-toolbar > .el-select { flex: 0 1 160px; }
.ref-count {
  margin-inline-start: auto;
  font-size: var(--font-code);
  font-variant-numeric: tabular-nums;
  color: var(--app-text-2);
}
.ref-results { min-height: 180px; }
.ref-results :deep(.state-view) {
  background: var(--app-card);
  border: 1px solid var(--app-border);
  border-radius: var(--radius-lg);
  padding-block: var(--space-2xl);
}

.ref-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 280px), 1fr));
  gap: var(--space-md);
}

.ref-card {
  min-width: 0;
  border-radius: var(--radius-lg);
  cursor: pointer;
}

.ref-card:hover, .ref-card:focus-within {
  border-color: color-mix(in srgb, var(--app-brand) 50%, var(--app-border));
}

.ref-icon.el-button:focus-visible {
  outline: 2px solid var(--app-brand);
  outline-offset: 1px;
}

.ref-card :deep(.el-card__body) {
  padding: 12px var(--space-md);
  height: 100%;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.ref-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.ref-title {
  font-size: 15px;
  font-weight: 650;
  color: var(--app-text-1);
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ref-acts {
  display: flex;
  align-items: center;
  gap: 2px;
  flex: none;
}

.ref-icon.el-button {
  width: var(--control-h-inline);
  height: var(--control-h-inline);
  font-size: 16px;
  padding: 0;
  color: var(--app-text-3);
}

.ref-icon:hover {
  color: var(--app-brand-deep);
  background: var(--app-brand-soft);
}

/* 卡片正文：按需裁切，**不嵌滚动条**（嵌套滚动条是"乱"的主要来源），
   溢出时底部渐隐，点卡片看全文。
   min-height 与 max-height 同为 172px：内容多的卡被截到 172，内容少的卡也撑到 172 —— 否则
   "只有两行"的卡会矮一大截，而 CSS Grid **每行高度独立**，两行之间就会参差不齐（实测现象）。
   flex:1 让正文吃掉卡片内的剩余空间，配合 grid 项默认 stretch，同一行的卡等高。 */
.ref-body {
  position: relative;
  flex: 1;
  min-height: 172px;
  max-height: 172px;
  overflow: hidden;
}

.ref-body.is-clipped::after {
  content: '';
  position: absolute;
  inset-inline: 0;
  bottom: 0;
  height: 32px;
  background: linear-gradient(to bottom, transparent, var(--app-card) 78%);
  pointer-events: none;
}

/* 正文渲染已换成笔记页那套块编辑器（BlockPreview 只读模式）：
   卡片的紧凑排版不再写在这里 —— 它是渲染器自己的一个档位（<BlockPreview compact>），
   与放大预览的 A4 排版共用同一份源码，避免"同一段正文两套迷你样式"再次各改各的。 */

.ref-foot {
  display: flex;
  margin-top: auto;
  padding-top: 10px;
  border-top: 1px solid var(--app-border-weak);
  flex-wrap: wrap;
  gap: 6px 12px;
  align-items: center;
  justify-content: space-between;
}

.ref-time {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  margin-left: auto;
  font-variant-numeric: tabular-nums;
  font-size: var(--font-caption);
  color: var(--app-text-3);
}
:is(.ref-foot, .view-meta) :deep(.el-tag) { max-width: 100%; height: auto; min-height: 24px; white-space: normal; }
:is(.ref-foot, .view-meta) :deep(.el-tag__content) { min-width: 0; overflow-wrap: anywhere; white-space: normal; }

/* ---- 放大预览 ---- */
:global(.ref-view-dialog .el-dialog__title) { overflow-wrap: anywhere; }
.view-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}

.view-body {
  max-height: 66vh;
  overflow: auto;
  padding: 4px 2px;
}

.dlg-form {
  display: flex;
  flex-direction: column;
  gap: var(--space-md);
}
.dlg-form label, .preview-label {
  display: block;
  margin-bottom: var(--space-sm);
  font-size: 13px;
  color: var(--app-text-2);
}

.dlg-row {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}
.dlg-row > div:first-child { flex: 2 1 240px; min-width: 0; }
.dlg-row > div:last-child { flex: 1 1 150px; min-width: 0; }

.dlg-preview {
  border: 1px solid var(--app-border);
  border-radius: var(--radius);
  padding: 6px 10px;
  max-height: 200px;
  overflow: auto;
  background: var(--app-bg);
}
@media (max-width: 660px) {
  .ref-toolbar { padding: 12px; }
  .ref-toolbar > .el-input { flex-basis: 100%; }
  .ref-toolbar > .el-select { flex: 1 1 112px; }
  .ref-toolbar > .el-button { padding-inline: 6px; }
  .ref-grid { gap: 12px; }
}
</style>
