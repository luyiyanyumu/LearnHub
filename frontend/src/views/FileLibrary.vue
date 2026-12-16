<script setup>
import { computed, inject, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowDown, Close, Delete, Document, Download, Expand, Fold, Folder, FolderOpened, Headset, MoreFilled, Notebook, Picture, Reading, Refresh, Upload, VideoPlay } from '@element-plus/icons-vue'
import { useRoute, useRouter } from 'vue-router'
import { categoryApi, fileApi, folderApi, saveBlob } from '../api'
import FolderExplorerToolbar from '../components/FolderExplorerToolbar.vue'
import FolderMoveDialog from '../components/FolderMoveDialog.vue'
import PdfReader from '../components/PdfReader.vue'
import SourceCropSelection from '../components/SourceCropSelection.vue'
import DocTextView from '../components/DocTextView.vue'
import MarkdownContinuousView from '../components/MarkdownContinuousView.vue'
import MarkdownReaderSearch from '../components/MarkdownReaderSearch.vue'
import OriginalReaderSearch from '../components/OriginalReaderSearch.vue'
import ReaderOutline from '../components/ReaderOutline.vue'
import { useReaderOutline } from './useReaderOutline.js'
import { readPdfIndex } from '../utils/readerPdf.js'
import ExtractionBlockReview from '../components/ExtractionBlockReview.vue'
import ImageReviewHelp from '../components/ImageReviewHelp.vue'
import ExtractionResultFilters from '../components/ExtractionResultFilters.vue'
import PublicationFormulaReview from '../components/PublicationFormulaReview.vue'
import OriginalDocumentView from '../components/OriginalDocumentView.vue'
import ReaderTranslation from '../components/ReaderTranslation.vue'
import { documentKind } from '../utils/documentKind'
import { createSourceRouteReader } from '../utils/sourceRouteReader'
import { flattenFolderOptions } from '../utils/folders'
import { folderExplorerQuery, folderExplorerRows, folderExplorerScope, isExplorerFolder } from '../utils/folderExplorer'
import { confidenceLabel, extractionBlocks, extractionReviewCount, extractionStatus, extractionQualityLabel, extractionBlockTypeLabel, extractionMediaLabel, extractionLimitHints, extractionSourceLabel, hasExtractionLimit, isManuallyReviewedFormula, isPublicationFormulaExclusion, isRecognizableEpubImageReview } from '../utils/documentExtraction.js'
import { normalizeSourceLocation, resolveSourceLocation, sourceLocationQuery, sourceLocatorFromRoute, sourceRegionStyle } from '../utils/sourceLocation.js'
import { filterExtractionResults } from '../utils/extractionResultFilter.js'
import { renderExtractedMath } from '../utils/extractedMath.js'
import { extractedBlockAssetUrl, renderExtractedMarkdown, verifiedSourcePage } from '../utils/extractedMarkdown.js'
import { createExtractionTaskMonitor, extractionPageProgress, extractionTaskFinished, extractionTaskLabel, extractionTaskPauseAction, extractionTaskPaused, extractionTasksFromRoute, pendingScanCoverage, readDismissedExtractionTasks, readExtractionTasks, rememberDismissedExtractionTask, rememberExtractionTask } from '../utils/extractionTasks.js'
import { readerMarkdownSections, readerMarkdownSlice, readerMarkdownSectionForBlock } from './readerMarkdownSections.js'
import { markdownProgressDocument, restoreMarkdownProgress, saveMarkdownProgress } from './readerMarkdownProgress.js'
import { lastReadingTab, saveReadingTab } from '../utils/originalReadingProgress.js'

const props = defineProps({
  readerSession: { type: Object, default: null },
  active: { type: Boolean, default: true },
})
const emit = defineEmits(['reader-title', 'reader-view', 'reader-position', 'close-reader'])
const workspace = inject('learnhubReaderWorkspace', null)
const loading = ref(false)
// Each open book follows only its own deep links, never the active note's URL.
const route = props.readerSession || useRoute()
const sessionError = ref(false)
const router = useRouter()
const uploading = ref(false)
const list = ref([])
/** 分页状态。列表一次只渲染一页（而不是全量）——原因见 fileApi.page 的注释。 */
const pager = ref({ page: 1, size: 20, total: 0 })
const categories = ref([])
const query = ref({ categoryId: undefined, kw: '' })
const uploadCategoryId = ref(undefined)
const uploadInput = ref(null)
const folders = ref([])
const foldersLoading = ref(false)
const selectedFolder = ref(folderExplorerScope(route.query))
const folderToolbar = ref(null)
const table = ref(null)
const expandedEntry = ref(null)
const selectedRows = ref([])
const moveVisible = ref(false)
const moveIds = ref([])
const moveLabel = ref('')
let listSeq = 0
let foldersSeq = 0
const folderPaths = computed(() => new Map(flattenFolderOptions(folders.value).map(folder => [folder.id, folder.path])))
const explorerRows = computed(() => folderExplorerRows(folders.value, list.value, {
  scope: selectedFolder.value, keyword: query.value.kw, kind: 'file',
}))
const visibleFolderCount = computed(() => explorerRows.value.filter(isExplorerFolder).length)
const fileIcons = { pdf: Document, word: Document, markdown: Notebook, image: Picture, epub: Reading, video: VideoPlay, audio: Headset }

function folderPath(id) {
  return id ? folderPaths.value.get(Number(id)) || '文件夹' : '未收纳'
}

const currentFolderTitle = computed(() => selectedFolder.value == null
  ? '全部资料'
  : selectedFolder.value === 0 ? '资料库' : folderPath(selectedFolder.value))
const hasFilter = computed(() => !!(query.value.categoryId || query.value.kw))
const emptyMessage = computed(() => hasFilter.value
  ? '没有匹配的资料，试试清除筛选条件'
  : selectedFolder.value == null ? '资料库还是空的，上传第一份资料开始收纳' : '这个文件夹还没有资料，可上传或从其他文件夹移入')

async function loadFolders() {
  const seq = ++foldersSeq
  foldersLoading.value = true
  try {
    const data = await folderApi.list('file')
    if (seq !== foldersSeq) return
    folders.value = Array.isArray(data) ? data : data?.list || []
    if (selectedFolder.value > 0 && !folders.value.some(folder => Number(folder.id) === Number(selectedFolder.value))) {
      selectedFolder.value = 0
    }
  } finally {
    if (seq === foldersSeq) foldersLoading.value = false
  }
}

async function refreshCollection() {
  await Promise.all([loadFolders(), load()])
}

function openMove(rows = selectedRows.value) {
  const files = rows.filter(row => !isExplorerFolder(row))
  if (!files.length) return
  moveIds.value = files.map(row => row.id)
  moveLabel.value = '资料'
  moveVisible.value = true
}

async function onMoved() {
  selectedRows.value = []
  table.value?.clearSelection()
  await refreshCollection()
}

watch(() => route.query, value => {
  if (props.readerSession || route.path !== '/files') return
  selectedFolder.value = folderExplorerScope(value)
})

// A reader may finish a review while the list is hidden. Preserve the list's
// folder, page and selection on ordinary switches, refreshing only after edits.
if (workspace && !props.readerSession) {
  let seen = workspace.fileListRevision.value
  watch([workspace.fileListRevision, () => route.query.read], ([revision, read]) => {
    if (read || route.path !== '/files' || seen === revision) return
    seen = revision
    load()
  })
}

watch(selectedFolder, scope => {
  if (props.readerSession || route.path !== '/files') return
  expandedEntry.value = null
  if (folderExplorerScope(route.query) !== scope) {
    router.replace({ path: route.path, query: folderExplorerQuery(route.query, scope), hash: route.hash })
  }
  pager.value.page = 1
  load()
})

function openExplorerRow(row, _column, event) {
  if (event?.target?.closest?.('button, a, input, textarea, [role="button"], .el-checkbox, .el-dropdown, .el-select')) return
  if (isExplorerFolder(row)) selectedFolder.value = Number(row.id)
  else openReader(row)
}

function onSelectionChange(rows) {
  const visible = new Set(explorerRows.value.filter(row => !isExplorerFolder(row)).map(row => row.__explorerKey))
  selectedRows.value = loading.value ? [] : rows.filter(row => !isExplorerFolder(row) && visible.has(row.__explorerKey))
}

function selectableFile(row) {
  return !isExplorerFolder(row)
}

function manageExplorerFolder(action, row) {
  if (isExplorerFolder(row)) folderToolbar.value?.manageFolder(action, row)
}

/**
 * 数字格式化统一走 Intl：手拼字符串会把 1234567 显示成 `1234567`（该是 `1,234,567`），
 * 而且不同语言环境下分隔符本来就不同。列表里的数字都参与"一眼比大小"，所以要给它们正确的格式。
 */
const NUM = new Intl.NumberFormat('zh-CN')

function fmtSize(bytes) {
  if (bytes == null) return '—'
  if (bytes < 1024) return NUM.format(bytes) + ' B'
  if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB'
  if (bytes < 1024 * 1024 * 1024) return (bytes / 1024 / 1024).toFixed(1) + ' MB'
  return (bytes / 1024 / 1024 / 1024).toFixed(2) + ' GB'
}

/**
 * 上传时间。
 *
 * <p>空值给 `—` 而不是空字符串：同一列里其他行都有时间，空字符串看起来像"漏渲染了"。
 * 这里与 `fmtSize` 的约定保持一致（原来只有 fmtSize 有兜底，time 没有）。
 */
function time(v) {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(0, 16)
}

async function loadCats() {
  categories.value = flatten(await categoryApi.tree())
}
function flatten(nodes, depth = 0, out = []) {
  for (const n of nodes || []) {
    out.push({ ...n, depth })
    if (n.children?.length) flatten(n.children, depth + 1, out)
  }
  return out
}

/**
 * 分类下拉的 label：全角空格缩进，**封顶 3 层**。
 *
 * <p>为什么封顶：分类树深度没有上限，而「分类」列只有 150px（扣 padding ≈126px）。
 * 深度 5 就是 5 个全角空格（约 70px），分类名本身只剩几十像素 —— 界面上一眼看过去全是缩进。
 * 真要表达深层级，应该靠搜索或树形选择器，而不是把缩进堆在下拉里。
 */
function catLabel(c) {
  return '　'.repeat(Math.min(c.depth || 0, 3)) + c.name
}

/**
 * break-ui：最坏数据集开关（**dev-only**）。
 *
 * 只在 URL 带 `?data=` 时才生效 —— 生产里没有这个参数，就完全不激活、连 fixture 都不会被下载
 * （fixture 是动态 import，单独成 chunk）。切换条也只在带参数时渲染，所以正式界面看不到它。
 *
 * 造它的原因：这个列表是照着"友好数据"设计出来的（文件名都不长、说明都空着、分类都选了），
 * 而真实数据里会出现 255 字的长名、不能断行的相机文件名、六个抽取状态混排、1,000 行不分页。
 */
const DEV_FIXTURES = [
  { key: 'worst', label: 'Worst case' },
  { key: 'demo', label: 'Demo data' },
  { key: 'empty', label: 'Empty' },
  { key: 'one', label: 'One' },
  { key: 'huge', label: '1,000 rows' },
]
const devData = ref(new URLSearchParams(window.location.search).get('data') || '')

async function setDevData(key) {
  devData.value = key
  await router.replace({ path: route.path, query: { ...route.query, data: key }, hash: route.hash })
  await load()
}

async function load() {
  if (props.readerSession) return workspace?.invalidateList()
  const seq = ++listSeq
  loading.value = true
  selectedRows.value = []
  table.value?.clearSelection()
  try {
    if (devData.value && devData.value !== 'demo') {
      const m = await import('../dev/worstCaseFiles')
      if (seq !== listSeq) return
      const fixture = m.pickFixture(devData.value) || []
      const all = selectedFolder.value == null ? fixture : fixture.filter(row => Number(row.folderId || 0) === selectedFolder.value)
      // 最坏数据集也走同一套分页逻辑 —— 这样 `1,000 rows` 这个状态看到的就是修复后的行为
      pager.value.total = all.length
      const start = (pager.value.page - 1) * pager.value.size
      list.value = all.slice(start, start + pager.value.size)
      return
    }
    const params = { ...query.value, page: pager.value.page, size: pager.value.size }
    if (selectedFolder.value != null) params.folderId = selectedFolder.value
    if (!params.categoryId) delete params.categoryId
    if (!params.kw) delete params.kw
    const r = await fileApi.page(params)
    if (seq !== listSeq) return
    list.value = r.list || []
    pager.value.total = r.total || 0
    // A bulk move/delete can remove several pages; clamp directly instead of requesting each empty page.
    const lastPage = Math.max(1, Math.ceil(pager.value.total / pager.value.size))
    if (pager.value.page > lastPage) {
      pager.value.page = lastPage
      if (pager.value.total > 0) await load()
    }
  } finally {
    if (seq === listSeq) loading.value = false
  }
}

function search() {
  // 换筛选条件必须回到第 1 页：停在第 3 页搜一个只有 2 条结果的关键词会看到空表
  pager.value.page = 1
  load()
}

function resetFilter() {
  query.value = { categoryId: undefined, kw: '' }
  pager.value.page = 1
  load()
}

function onPageChange(p) {
  pager.value.page = p
  load()
}

function onPageSizeChange(s) {
  pager.value.size = s
  pager.value.page = 1
  load()
}

function pickUpload() {
  uploadInput.value?.click()
}

async function onFileChosen(e) {
  const files = Array.from(e.target.files || [])
  if (!files.length) return
  // A batch keeps its original destination even when the user opens another folder mid-upload.
  const destination = selectedFolder.value
  const categoryId = uploadCategoryId.value || null
  let uploaded = 0
  uploading.value = true
  try {
    for (const f of files) {
      await fileApi.upload(f, categoryId, destination > 0 ? destination : null)
      uploaded += 1
      ElMessage.success(`已上传：${f.name}`)
    }
  } finally {
    e.target.value = ''
    uploading.value = false
    if (uploaded) {
      // Keep a newly chosen view's pagination; only the upload destination returns to page one.
      if (selectedFolder.value === destination) pager.value.page = 1
      await refreshCollection()
    }
  }
}

/**
 * 资料阅读器。
 *
 *   · **原文** —— PDF 由 pdf.js 渲染；Word / Markdown 从上传的原文件生成阅读视图；
 *     三种文档共用选区翻译，图片/音视频直接显示；
 *   · **结构化 MD** —— PDF / Word / Markdown 走 text-layout，保留段落与公式；
 *     其他格式使用检索文本兜底，抽不出时显示原因。
 */
const reader = ref(null)
const readerTab = ref('doc')
let reviewNavigation = 0
const originalOpened = ref(false)
if (props.readerSession) {
  watch([() => reader.value?.id, readerTab], ([id, tab]) => {
    if (id) emit('reader-view', tab)
  })
}
watch(readerTab, tab => {
  reviewNavigation++
  if (tab === 'doc') originalOpened.value = true
  saveReadingTab(reader.value?.id, tab)
}, { flush: 'sync' })
const MULTIMODAL_PIPELINE = 'document-ingestion-v6-vision'
const DEEPSEEK_OCR_PIPELINE = 'document-ingestion-v7-deepseek-ocr'
const pdfReader = ref(null)
const originalDocumentView = ref(null)
const originalSearch = ref(null)
const markdownSearch = ref(null)
const originalSourceRoot = ref(null)
const textSourceRoot = ref(null)
const textTranslator = ref(null)
const blockReader = ref(null)
const readerText = ref('')
const readerStatus = ref('')
const readerError = ref('')
const readerLoading = ref(false)
let readerTextRequest = null
const readerMarkdown = shallowRef(null)
const markdownLoading = ref(false)
const markdownError = ref('')
const markdownMode = ref('preview')
const markdownVersion = ref('latest')
const markdownDownloading = ref(false)
const markdownSectionPage = ref(1)
const markdownPreview = ref(null)
const markdownSourceRoot = ref(null)
const markdownPreviewOpened = ref(false)
const showMarkdownPreview = computed(() => readerTab.value === 'text' && markdownMode.value === 'preview')
const blockViewOpened = ref(false)
const publishingScan = ref(false)
const publicationError = ref('')
const publicationRecoverySource = ref(null)
const publicationRecoveryError = ref('')
const publicationRecoveryReloadRequired = ref(false)
let markdownRequest = null
let markdownController = null
let markdownLoadSeq = 0
const markdownMissing = computed(() => readerMarkdown.value && (readerMarkdown.value.status === 'not_processed' || readerMarkdown.value.format !== 'markdown'))
const markdownArtifact = computed(() => ({ ...readerMarkdown.value, fileId: reader.value?.id, pages: readerMarkdown.value?.pages || [] }))
const markdownIsCandidate = computed(() => readerMarkdown.value?.selectedVersion === 'candidate')
const markdownVersionLabel = computed(() => markdownIsCandidate.value ? '最新清洗结果 · 待审核' : '已发布检索版本')
const markdownReview = computed(() => readerMarkdown.value?.reviewSummary || {})
const retrievalReview = computed(() => readerMarkdown.value?.retrievalReview || {})
const canEditSelectedScan = computed(() => markdownIsCandidate.value
  && !markdownLoading.value && !publishingScan.value && !reviewOperation.value
  && !isReextracting(reader.value) && !isStructuring(reader.value) && !isProcessingMedia(reader.value)
  && !batchReviewBusyFor(reader.value))
const canPublishSelectedScan = computed(() => canEditSelectedScan.value && retrievalReview.value.canPublish && !publicationRecoveryReloadRequired.value)
const publicationFormulaReview = computed(() => {
  const candidate = scanCandidate.value
  if (candidate?.retrievalReview) return candidate.retrievalReview
  if (candidate && markdownIsCandidate.value && candidate.artifactRevision === readerMarkdown.value.artifactRevision)
    return retrievalReview.value
  return null
})
const unpreservedFormulas = computed(() => publicationFormulaReview.value?.unpreservedFormulas || [])
function publicationFormulaRepresentatives(formulas = []) {
  const seen = new Set()
  return formulas.filter(formula => {
    const groupKey = formula.coveringContent?.groupKey
    if (!groupKey) return true
    const key = `${formula.page}:${groupKey}`
    if (seen.has(key)) return false
    seen.add(key)
    return true
  })
}
const publicationFormulaItems = computed(() => publicationFormulaRepresentatives(unpreservedFormulas.value))
const linkedPublicationCandidates = computed(() => new Set(unpreservedFormulas.value
  .filter(formula => !formula.coveringContent && (formula.canUseCandidate || formula.canUsePublished) && formula.candidateBlockId)
  .map(formula => `${formula.page}:${formula.candidateBlockId}`)))
const markdownUnpreservedCount = computed(() => publicationFormulaRepresentatives(retrievalReview.value.unpreservedFormulas ?? []).length)
const canRetainPublishedFormula = computed(() => {
  const scope = publicationFormulaReview.value
  return readerTab.value === 'extraction' && viewingScanCandidate.value && !reviewBlocksDisabled.value
    && !publishingScan.value && !batchAction.value && !publicationRecoveryReloadRequired.value
    && isReviewRevision(scope?.candidateSourceRevision) && scope?.candidateArtifactRevision === reportExtraction.value?.artifactRevision
    && isReviewRevision(scope?.candidateArtifactRevision) && isReviewRevision(scope?.publishedArtifactRevision)
})
const publicationRecoveryOperation = computed(() => reviewOperation.value?.type === 'publication-formulas' ? reviewOperation.value : null)
const markdownSections = computed(() => readerMarkdownSections(markdownArtifact.value, ['pdf', 'epub'].includes(docKind.value)))
const markdownProgressIdentity = computed(() => readerMarkdown.value && !markdownMissing.value
  ? markdownProgressDocument(markdownArtifact.value) : null)
const initialMarkdownPosition = computed(() => restoreMarkdownProgress(
  markdownProgressIdentity.value, markdownArtifact.value, markdownSections.value, markdownVersion.value === 'latest',
))
let pendingMarkdownProgress = null
let markdownProgressTimer = null

function persistPendingMarkdownProgress() {
  clearTimeout(markdownProgressTimer)
  markdownProgressTimer = null
  if (!pendingMarkdownProgress) return
  saveMarkdownProgress(pendingMarkdownProgress.document, pendingMarkdownProgress.position)
  pendingMarkdownProgress = null
}

const markdownSourcePage = ref(null)
watch(readerMarkdown, () => { markdownSourcePage.value = null })
function trackMarkdownReadingPosition(position) {
  markdownSourcePage.value = Number(position?.anchorId?.match(/^source-page-(\d+)$/)?.[1]) || null
  const document = markdownProgressIdentity.value
  if (!showMarkdownPreview.value || !document) return
  pendingMarkdownProgress = { document, position }
  clearTimeout(markdownProgressTimer)
  markdownProgressTimer = setTimeout(persistPendingMarkdownProgress, 300)
}

function flushMarkdownReadingProgress() {
  const document = markdownProgressIdentity.value
  const position = document && markdownPreview.value?.captureReadingPosition?.(markdownArtifact.value)
  if (position) pendingMarkdownProgress = { document, position }
  const progress = pendingMarkdownProgress
  persistPendingMarkdownProgress()
  return progress
}

const currentMarkdownSection = computed(() => markdownSections.value[Math.min(markdownSectionPage.value, markdownSections.value.length) - 1])
const markdownSectionSource = computed(() => {
  const source = readerMarkdown.value?.markdown || ''
  const section = currentMarkdownSection.value
  return section ? source.slice(section.offset, section.end) : source
})
async function openMarkdownSourceSection(index) {
  markdownSectionPage.value = index + 1
  await nextTick()
  return markdownSourceRoot.value
}
function renderMarkdownSection(artifact, section, reviewLocation) {
  const view = readerMarkdownSlice(artifact, section)
  return renderExtractedMarkdown(view.markdown || '', view, undefined, { figureQuestions: true, codeContinuations: true, reviewLocation })
}
function renderReaderMarkdownSection(index, reviewLocation) {
  return renderMarkdownSection(markdownArtifact.value, markdownSections.value[index], reviewLocation)
}
function rememberVisibleMarkdownSection(index) {
  if (showMarkdownPreview.value) markdownSectionPage.value = index + 1
}
watch(showMarkdownPreview, visible => {
  if (visible) markdownPreviewOpened.value = true
  else flushMarkdownReadingProgress()
}, { flush: 'sync' })
const mediaStartingId = ref('')
const mediaStarting = computed(() => !!mediaStartingId.value)
const mediaJobs = ref({})
const mediaTaskErrors = ref({})
const mediaMonitors = new Map()
const mediaJob = computed(() => mediaJobs.value[reader.value?.id] || null)
const mediaTaskError = computed(() => mediaTaskErrors.value[reader.value?.id] || '')
const migrationStarting = ref(false)
const migrationJob = ref(null)
const migrationTaskError = ref('')
const migrationOptionsOpen = ref(false)
const migrationMethod = ref('ocr')
const migrationStartError = ref('')
const migrationTargets = shallowRef([])
const pageJobs = shallowRef({})
const pageJobStarts = ref({})
const pageJobRefreshing = ref(new Set())
const pageJobErrors = ref({})
const pageJobControls = ref({})
const pageJobMonitors = new Map()
const dismissedDocumentTasks = shallowRef(readDismissedExtractionTasks())
const libraryTitle = ref(null)
const readerTaskFocus = ref(null)
let libraryUnmounted = false
const mediaBusy = computed(() => mediaStarting.value || !!mediaJob.value && !extractionTaskFinished(mediaJob.value))
const migrationBusy = computed(() => migrationStarting.value || !!migrationJob.value && !extractionTaskFinished(migrationJob.value))
const readerPageJob = computed(() => pageJobs.value[String(reader.value?.id)] || null)
const readerPageTaskError = computed(() => pageJobErrors.value[String(reader.value?.id)] || '')
const readerPageProgress = computed(() => extractionPageProgress(readerPageJob.value))
const readerPageTaskKind = computed(() => readerPageJob.value?.kind || 'extraction')
const readerPageTaskActive = computed(() => !!readerPageJob.value && !extractionTaskFinished(readerPageJob.value))
const showReaderPageJob = computed(() => !!readerPageJob.value && !dismissedDocumentTasks.value.has(readerPageJob.value.id))
const orphanedPageJobErrors = computed(() => Object.entries(pageJobErrors.value).filter(([id]) => !pageJobs.value[id]))
const documentJobs = computed(() => [
  ...Object.values(mediaJobs.value).map(job => ({
    kind: 'media', title: job.localScan ? '图片文字与代码识别' : '公式与图片处理', job, error: mediaTaskErrors.value[job.fileId],
  })),
  { kind: 'migration', title: '批量更新', job: migrationJob.value, error: migrationTaskError.value },
  ...Object.values(pageJobs.value).map(job => ({
    kind: job.kind, title: pageJobTitle(job),
    job, progress: extractionPageProgress(job), error: pageJobErrors.value[job.fileId] || '',
  })),
].filter(({ job }) => job && !dismissedDocumentTasks.value.has(job.id)))

function dismissDocumentTask(job, event) {
  if (!job?.id || !extractionTaskFinished(job) || dismissedDocumentTasks.value.has(job.id)) return
  const button = event?.currentTarget
  const wasFocused = button && button === button.ownerDocument.activeElement
  const taskList = button?.closest('.document-tasks')
  dismissedDocumentTasks.value = new Set([...dismissedDocumentTasks.value, job.id])
  rememberDismissedExtractionTask(job.id)
  if (wasFocused) nextTick(() => {
    const target = (taskList?.isConnected && taskList.querySelector('.document-task-dismiss'))
      || (taskList ? libraryTitle.value : readerTaskFocus.value)
    target?.focus({ preventScroll: true })
  })
}
const readerExtraction = shallowRef(null)
const scanResetError = ref('')
const scanResetRevision = computed(() => readerExtraction.value?.resetRevision || '')
const canResetScan = computed(() => {
  const id = reader.value?.id, pageJob = readerPageJob.value
  return !!id && !!scanResetRevision.value && readerTab.value === 'extraction'
    && !extractionLoading.value && !publishingScan.value && !reviewOperation.value && !batchReviewBusyFor(reader.value)
    && !pageJobStarts.value[id] && !pageJobControls.value[id] && !pageJobRefreshing.value.has(String(id))
    && (!pageJob || extractionTaskFinished(pageJob) || extractionTaskPaused(pageJob)) && !isProcessingMedia(reader.value)
})
const extractionReportMode = ref('published')
let extractionViewInitialized = false
const reportSnapshot = shallowRef(null)
const scanCandidate = computed(() => readerExtraction.value?.pendingUpgrade ? readerExtraction.value.scanCandidate : null)
const candidateReviewCount = computed(() => extractionReviewCount(scanCandidate.value, (block, page) =>
  !linkedPublicationCandidates.value.has(`${page}:${block.id}`)) + publicationFormulaItems.value.length)
const scanAwaitingFirstPublication = computed(() =>
  cleaningMethodForPipeline(scanCandidate.value?.pipelineVersion) !== 'ocr' && readerExtraction.value?.status === 'not_processed')
const reportExtraction = computed(() => reportSnapshot.value || (extractionReportMode.value === 'candidate' && scanCandidate.value ? scanCandidate.value : readerExtraction.value))
const viewingScanCandidate = computed(() => reportSnapshot.value ? reportSnapshot.value.selectedVersion === 'candidate' : reportExtraction.value === scanCandidate.value && !!scanCandidate.value)
const candidatePreviewOpen = ref(false)
const candidatePreview = ref(null)
const candidateMarkdownArtifact = computed(() => ({
  ...reportExtraction.value,
  fileId: reader.value?.id, sourceSha256: reportExtraction.value?.sourceSha256,
  assets: reportExtraction.value?.assets || [], pages: reportExtraction.value?.pages || [], renderScope: 'scan-candidate',
}))
const candidateSections = computed(() => readerMarkdownSections(candidateMarkdownArtifact.value, ['pdf', 'epub'].includes(docKind.value)))
function renderCandidateMarkdownSection(index) {
  return renderMarkdownSection(candidateMarkdownArtifact.value, candidateSections.value[index])
}
watch(reportExtraction, () => { candidatePreviewOpen.value = false })
watch(extractionReportMode, () => { reportSnapshot.value = null; reviewFailure.value = null; blockPage.value = 1 }, { flush: 'sync' })
watch(readerExtraction, value => { if (value && !value.pendingUpgrade) extractionReportMode.value = 'published' })
const readerCoverage = computed(() => {
  const report = readerExtraction.value?.report
  const source = report ? readerExtraction.value : reader.value?.extraction
  const stored = reader.value?.extractionCoverage
  return source?.report ? {
    ...source.report,
    completedPages: source.completedPages ?? source.report.completedPages,
    limitReasons: source.limitReasons ?? source.report.limitReasons ?? stored?.limitReasons,
    canResumeCharacterLimit: source.canResumeCharacterLimit ?? source.report.canResumeCharacterLimit ?? stored?.canResumeCharacterLimit,
  } : stored
})
// A newer report is authoritative even when it no longer contains a pending scan.
const readerPendingScan = computed(() => pendingScanCoverage(readerExtraction.value ?? reader.value))
const readerActionCoverage = computed(() => readerPendingScan.value || readerCoverage.value)
const readerCleaningBaseline = computed(() => extractionMethod(readerExtraction.value ?? reader.value))
const readerCanContinue = computed(() => canContinueExtraction(reader.value, readerActionCoverage.value, readerCleaningBaseline.value))
const readerBodyLimited = computed(() => extractionBodyLimited(reader.value, readerActionCoverage.value))
const cleaningMethodOverride = ref(null)
const readerCleaningMethod = computed({
  get: () => {
    const activeMethod = readerPageTaskKind.value === 'structure' ? 'ocr' : readerPageJob.value?.method
    if (readerPageTaskActive.value && ['ocr', 'vision', 'deepseek_ocr'].includes(activeMethod)) return activeMethod
    return cleaningMethodOverride.value ?? (readerPendingScan.value || readerCanContinue.value ? readerCleaningBaseline.value : 'ocr')
  },
  set: method => { cleaningMethodOverride.value = method },
})
const readerCleaningCanResume = computed(() => readerCanContinue.value && readerCleaningMethod.value === readerCleaningBaseline.value)
const readerCleaningAction = computed(() => {
  if (cleanEpubImages.value) return epubMediaAction.value
  const method = readerCleaningMethod.value
  const task = method === 'deepseek_ocr' ? '云端 OCR' : method === 'vision' ? '多模态清洗' : '清洗'
  if (readerCleaningCanResume.value) return `继续${task}`
  if (readerPendingScan.value || readerExtraction.value && readerExtraction.value.status !== 'not_processed') return `重新${task}`
  return `开始${task}`
})
const readerPendingScanProgress = computed(() => extractionPageProgress({
  status: 'partial', pendingUpgrade: !!readerPendingScan.value,
  scanProgress: readerExtraction.value?.scanProgress ?? reader.value?.scanProgress,
}))
const reportCoverage = computed(() => reportSnapshot.value?.report ? { ...reportSnapshot.value.report,
  completedPages: reportSnapshot.value.completedPages ?? reportSnapshot.value.report.completedPages,
  limitReasons: reportSnapshot.value.limitReasons ?? reportSnapshot.value.report.limitReasons,
  canResumeCharacterLimit: reportSnapshot.value.canResumeCharacterLimit ?? reportSnapshot.value.report.canResumeCharacterLimit,
} : viewingScanCandidate.value ? readerPendingScan.value : readerCoverage.value)
const reportLimitHints = computed(() => extractionLimitHints(reportCoverage.value))
const reportNeedsAttention = computed(() => isPartialExtraction(reportCoverage.value))
const TABLE_REVIEW_NOTICE = /^第 ([1-9]\d*) 页表格结构(待核对，已保留可用文字与坐标|已对照原文修正|已对照原文核对)$/
const TABLE_REVIEW_STATES = {
  '待核对，已保留可用文字与坐标': { label: '待核对', type: 'warning', priority: 3 },
  已对照原文修正: { label: '已修正', type: 'success', priority: 2 },
  已对照原文核对: { label: '已核对', type: 'success', priority: 1 },
}
const reportDiagnostics = computed(() => {
  const source = reportExtraction.value
  const tableReviews = new Map()
  const warnings = []
  for (const warning of source?.report?.warnings || []) {
    const match = docKind.value === 'pdf' && TABLE_REVIEW_NOTICE.exec(warning)
    const page = Number(match?.[1])
    if (!match || !verifiedSourcePage(page, source)) {
      warnings.push(warning)
      continue
    }
    const state = TABLE_REVIEW_STATES[match[2]]
    if ((tableReviews.get(page)?.priority ?? 0) < state.priority) tableReviews.set(page, { page, ...state })
  }
  const tablePages = [...tableReviews.values()].sort((a, b) => a.page - b.page)
  return { tablePages, pendingTablePages: tablePages.filter(item => item.type === 'warning').length, warnings }
})
const readerLimitHints = computed(() => extractionLimitHints(readerCoverage.value))
const readerExtractionGuidance = computed(() => extractionGuidance(reader.value, readerCoverage.value))
const reviewOperation = shallowRef(null)
const reviewFailure = shallowRef(null)
const reviewReloadRequired = ref(false)
const extractionPanelOpened = ref(false)
watch(readerTab, tab => { if (tab === 'extraction') extractionPanelOpened.value = true }, { flush: 'sync' })
const extractionLoading = ref(false)
const extractionError = ref('')
const extractionCaps = ref(null)
const capsLoading = ref(false)
const capsError = ref('')
const blockFilter = ref('indexed')
const emptyResultFilters = () => ({ type: '', keyword: '', minConfidence: null, maxConfidence: null, unknownOnly: false })
const resultFilters = ref(emptyResultFilters())
const hasResultFilters = computed(() => {
  const f = resultFilters.value
  return !!(f.type || f.keyword.trim() || f.unknownOnly || f.minConfidence != null || f.maxConfidence != null)
})
const invalidResultRange = computed(() => {
  const f = resultFilters.value
  return !f.unknownOnly && f.minConfidence != null && f.maxConfidence != null && f.minConfidence > f.maxConfidence
})
function clearResultFilters() { resultFilters.value = emptyResultFilters() }
const blockPage = ref(1)
const extractionBlockList = ref(null)
const readerLocation = ref(null)
const requestedLocation = ref(null)
const locationMessage = ref('')
const imageRegion = ref(null)
const imageOriginalRoot = ref(null)
const imageLoadedSource = ref('')
const imageLoadError = ref('')
const formulaCropEditor = shallowRef(null)
const activeFormulaCropSelection = computed(() => {
  const editor = formulaCropEditor.value
  return editor?.selection ? { ...editor.selection, disabled: editor.saving } : null
})
const manualCropRevisions = shallowRef(new Map())
const verifiedFormulaCrops = shallowRef(new Set())
let formulaCropRequest = null
let extractionRequest = null
let extractionLoadSeq = 0
const extractionState = computed(() => extractionStatus(reportExtraction.value))
const reportOcrLabel = computed(() => ({
  'document-ingestion-v5-scan-hq2': '高精度扫描',
  'document-ingestion-v5-scan-hq': '高精度扫描',
  'document-ingestion-v4-structure': '结构化 OCR',
}[reportExtraction.value?.pipelineVersion] || 'OCR'))
const reportCleaningMethod = computed(() => cleaningMethodForPipeline(reportExtraction.value?.pipelineVersion))
const extractionRows = computed(() => extractionBlocks(reportExtraction.value))
const reviewVersion = computed(() => viewingScanCandidate.value ? 'candidate' : 'published')
const reviewHasRevision = computed(() => isReviewRevision(reportExtraction.value?.sourceSha256)
  && isReviewRevision(reportExtraction.value?.artifactRevision))
const canOpenReviewSource = computed(() => ['pdf', 'image', 'word', 'markdown', 'epub'].includes(docKind.value))
const canOpenReviewMarkdown = computed(() => reviewHasRevision.value && reportExtraction.value?.format === 'markdown')
const reviewBlocksDisabled = computed(() => !!reviewOperation.value || extractionLoading.value || reviewReloadRequired.value
  || isStructuring(reader.value) || isReextracting(reader.value) || isProcessingMedia(reader.value) || batchReviewBusyFor(reader.value))
const indexedExtractionRows = computed(() => extractionRows.value.filter(block => !block.rejected))
const reviewExtractionRows = computed(() => extractionRows.value.filter(block => block.needsReview)
  .sort((a, b) => Number(b.latexStatus === 'needs_review') - Number(a.latexStatus === 'needs_review')))
const hasLocalImageReviews = computed(() => extractionRows.value.some(block => block.localImageScanReview || block.method === 'epub_image_ocr'))
const publicationFormulaRows = computed(() => {
  if (!viewingScanCandidate.value) return []
  const seen = new Set(), duplicates = new Set()
  for (const formula of unpreservedFormulas.value) {
    const key = `${formula.page}:${formula.blockId}`
    if (seen.has(key)) duplicates.add(key)
    seen.add(key)
  }
  return publicationFormulaItems.value.map(formula => {
    const individual = !formula.coveringContent && !duplicates.has(`${formula.page}:${formula.blockId}`)
      && hasReviewBlockIdentity({ page: formula.page, id: formula.blockId })
    return {
      key: JSON.stringify(formula.coveringContent?.groupKey
        ? ['published-formula-group', formula.page, formula.coveringContent.groupKey]
        : ['published-formula', formula.page, formula.blockId]),
      page: formula.page,
      publicationFormula: formula,
      usePublished: individual && formula.canUsePublished && renderExtractedMath(formula.latex).ok,
      useCandidate: individual && formula.canUseCandidate && renderExtractedMath(formula.candidateResolutionLatex || formula.candidateLatex).ok,
    }
  })
})
const hasReportFormulas = computed(() => publicationFormulaRows.value.length > 0 || extractionRows.value.some(block => block.type === 'formula'))
const pendingExtractionRows = computed(() => [
  ...publicationFormulaRows.value,
  ...reviewExtractionRows.value.filter(block => !viewingScanCandidate.value || !linkedPublicationCandidates.value.has(block.key)),
])
const bulkPendingKeys = computed(() => {
  const seen = new Set(), repeated = new Set()
  for (const row of extractionRows.value) {
    if (seen.has(row.key)) repeated.add(row.key)
    seen.add(row.key)
  }
  return new Set(pendingExtractionRows.value.filter(row => !row.publicationFormula && !repeated.has(row.key) && hasReviewBlockIdentity(row)).map(row => row.key))
})
const statusExtractionRows = computed(() => {
  if (blockFilter.value === 'indexed') return indexedExtractionRows.value
  if (blockFilter.value === 'rejected') return pendingExtractionRows.value
  if (publicationFormulaRows.value.length) return [
    ...publicationFormulaRows.value,
    ...extractionRows.value.filter(row => !linkedPublicationCandidates.value.has(row.key)),
  ]
  return extractionRows.value
})
const matchingExtractionRows = computed(() => filterExtractionResults(statusExtractionRows.value, resultFilters.value))
const filteredFormulaChoices = computed(() => ({
  published: matchingExtractionRows.value.filter(row => row.publicationFormula && row.usePublished),
  candidate: matchingExtractionRows.value.filter(row => row.publicationFormula && row.useCandidate),
}))
const filteredPendingRows = computed(() => matchingExtractionRows.value.filter(row => bulkPendingKeys.value.has(row.key)))
const visibleExtractionRows = computed(() => matchingExtractionRows.value.slice((blockPage.value - 1) * 20, blockPage.value * 20))
const visibleReviewEvidence = computed(() => {
  const report = reportExtraction.value, fileId = reader.value?.id, kind = docKind.value
  return new Map(visibleExtractionRows.value.filter(block => block.needsReview).map(block => {
    const sourceRevision = report?.sourceSha256
    const artifact = { fileId, sourceSha256: sourceRevision, assets: report?.assets || [] }
    const saved = extractedBlockAssetUrl(block, artifact)
    const embeddedReviewImage = kind === 'epub' && saved && hasReviewBlockIdentity(block) && isRecognizableEpubImageReview(block, report)
    const physical = kind === 'pdf' && block.coordinateUnit === 'pt' || kind === 'image' && block.coordinateUnit === 'px'
    const hasRect = physical && !!sourceRegionStyle(block)
    const picture = ['image', 'figure'].includes(block.type)
    const formula = canSelectFormulaCrop(block)
    const cropRevision = formula && manualCropRevisions.value.get(formulaCropKey(block))
    const exact = !picture && block.type !== 'formula' && hasRect && block.rect[2] <= block.width && block.rect[3] <= block.height
    const crop = fileId && block.id && (hasRect || formula) && isReviewRevision(sourceRevision)
      ? fileApi.extractionBlockImageUrl(fileId, { page: block.page, blockId: block.id, sourceRevision,
        version: reviewVersion.value, artifactRevision: report.artifactRevision, ...(exact ? { exact: true } : {}) }) : ''
    const formulaCrop = block.type === 'formula' ? crop : ''
    const insertImageUrl = picture || block.localImageScanReview ? '' : formulaCrop || (exact ? crop : '') || (!physical ? saved : '')
    const alternateRevision = reviewVersion.value === 'candidate' ? readerExtraction.value?.artifactRevision : scanCandidate.value?.artifactRevision
    const fullPage = fileId && !saved && (!crop || formula && !hasRect) && ['pdf', 'image'].includes(kind) && isReviewRevision(sourceRevision)
      ? fileApi.extractionPageImageUrl(fileId, block.page, sourceRevision) : ''
    return [block.key, {
      urls: (exact ? [crop, saved, fullPage] : [saved, formulaCrop ? '' : crop, fullPage]).filter(Boolean),
      label: block.localImageScanReview ? '内嵌原图' : fullPage ? '原文整页' : '原文裁图',
      formulaCrop,
      key: JSON.stringify([sourceRevision, reviewVersion.value, block.page, block.coordinateUnit, block.rect, block.width, block.height,
        saved, formulaCrop && alternateRevision, cropRevision]),
      cropRevision: cropRevision || '',
      keepOriginal: block.localImageScanReview ? !!saved : picture && !!(saved || crop), insertImageUrl,
      recognitionKey: embeddedReviewImage || crop && (batchRecognizableBlock(block) || formula)
        ? JSON.stringify([fileId, sourceRevision, report.artifactRevision, reviewVersion.value, block.page, block.id, embeddedReviewImage ? block.src : cropRevision]) : '',
    }]
  }))
})
watch([blockFilter, resultFilters, reportExtraction], () => { blockPage.value = 1 })
const formulaReviewCount = computed(() => reviewExtractionRows.value.filter(block => block.latexStatus === 'needs_review').length)

async function changeExtractionPage(page) {
  blockPage.value = page
  if (reviewOperation.value || readerTab.value !== 'extraction') return
  await nextTick()
  extractionBlockList.value?.firstElementChild?.scrollIntoView({ block: 'start' })
}
const activeReaderPages = computed(() => (readerTab.value === 'text' ? readerMarkdown.value?.pages : readerExtraction.value?.pages) || [])
const epubScanHelp = '使用本地 OCR 提取插图中的文字和代码，并保留原图。'
const epubPublished = computed(() => {
  const result = readerTab.value === 'text' ? readerMarkdown.value : readerExtraction.value
  return result?.format === 'markdown' && result.status !== 'not_processed'
})
const cleanEpubImages = computed(() => docKind.value === 'epub' && epubPublished.value && epubHasImages.value)
const epubScanAvailable = computed(() => !capsLoading.value && !capsError.value &&
  (extractionCaps.value?.available === true || extractionCaps.value?.structure?.available === true))
const epubScanProgress = computed(() => {
  const inMarkdown = readerTab.value === 'text'
  const saved = (inMarkdown ? readerMarkdown.value : reportExtraction.value)?.localScanProgress
  if (inMarkdown ? markdownIsCandidate.value : viewingScanCandidate.value) return saved
  const job = mediaJob.value
  const latest = job?.scanProgress?.localScanProgress ||
    job?.items?.find(item => String(item.id) === String(reader.value?.id))?.localScanProgress
  return mediaBusy.value ? latest || saved : saved || latest
})
const epubScanComplete = computed(() => {
  const p = epubScanProgress.value
  return !mediaBusy.value && p?.requested === true && Number.isSafeInteger(p.regions) && p.regions > 0
    && p.unattempted === 0 && p.failed === 0 && p.completed + p.needsReview === p.regions
})
const epubScanSummary = computed(() => {
  const p = epubScanProgress.value
  if (!p?.requested || !p.regions) return ''
  if (epubScanComplete.value) {
    const total = NUM.format(p.regions)
    return `插图识别完成 · ${total} / ${total}` + (p.needsReview ? ` · ${NUM.format(p.needsReview)} 张待核对` : '')
  }
  return [p.failed > 0 && `${NUM.format(p.failed)} 张失败`, p.unattempted > 0 && `${NUM.format(p.unattempted)} 张待识别`].filter(Boolean).join(' · ')
})
const epubMediaAction = computed(() => {
  const progress = epubScanProgress.value
  if (progress?.failed > 0 || !progress?.requested && mediaJob.value?.status === 'failed') return '重试图片识别'
  return progress?.actualAttempted > 0 && progress.unattempted > 0 ? '继续识别图片文字与代码' : '识别图片文字与代码'
})
const epubImageStatus = computed(() => {
  const progress = epubScanProgress.value
  if (!progress?.requested || !Number.isInteger(progress.regions)) return mediaJob.value?.stage || ''
  return [`已尝试 ${progress.actualAttempted} / ${progress.regions} 张`, progress.needsReview && `${progress.needsReview} 张待核对`,
    progress.failed && `${progress.failed} 张失败`, progress.unattempted && `${progress.unattempted} 张待识别`].filter(Boolean).join(' · ')
})
const epubHasImages = computed(() => activeReaderPages.value.some(page => page.blocks?.some(block =>
  ['figure', 'image'].includes(block.type) && !!block.src)))
const epubScanUnavailable = computed(() => {
  if (capsLoading.value || !extractionCaps.value && !capsError.value) return '正在检查本地图片识别服务…'
  if (!epubScanAvailable.value) return capsError.value || '本地 OCR 和高精度扫描服务当前均不可用。'
  if (!epubPublished.value) return '生成结构化 Markdown 后可识别图片。'
  if (!epubHasImages.value) return '当前清洗结果中没有可识别的内嵌图片。'
  return ''
})
const hasVisionContent = computed(() => cleaningMethodForPipeline(readerMarkdown.value?.pipelineVersion) === 'deepseek_ocr'
  || activeReaderPages.value.some(page => page.blocks?.some(block => !isManuallyReviewedFormula(block)
    && (block.quality === 'recognized' || block.latexStatus === 'recognized'))))
const imageRegionStyle = computed(() => sourceRegionStyle(readerLocation.value))
const ocrCapabilityLabel = computed(() => {
  if (capsError.value) return 'OCR 能力状态暂不可用'
  if (capsLoading.value || !extractionCaps.value) return '正在检查 OCR 能力…'
  if (!extractionCaps.value.configured) return '基础文字 OCR 未启用'
  return extractionCaps.value.available ? '基础文字 OCR 可用' : '基础文字 OCR 当前不可用'
})
const structureFormats = new Set(['pdf', 'png', 'jpg', 'jpeg', 'tif', 'tiff', 'bmp', 'gif', 'webp'])
const deepSeekOcrFormats = new Set([...structureFormats, 'jfif', 'doc', 'docx', 'ppt', 'pptx'])
const structureSupported = computed(() => supportsPagedExtraction(reader.value))
const multimodalCapability = computed(() => extractionCaps.value?.multimodal)
const multimodalAvailable = computed(() => structureSupported.value && !capsError.value && !capsLoading.value && multimodalCapability.value?.available === true)
const multimodalLabel = computed(() => [multimodalCapability.value?.profile, multimodalCapability.value?.model].filter(Boolean).join(' / '))
const deepSeekOcrSupported = computed(() => deepSeekOcrFormats.has(fileExtension(reader.value)))
const deepSeekOcrFileTooLarge = computed(() => !isPdfExtraction(reader.value) && Number(reader.value?.size) > 100 * 1024 * 1024)
const deepSeekOcrCapability = computed(() => extractionCaps.value?.deepseekOcr)
const deepSeekOcrOfficial = computed(() => !!deepSeekOcrCapability.value && deepSeekOcrCapability.value.official !== false)
const deepSeekOcrLabel = computed(() => {
  const capability = deepSeekOcrCapability.value
  if (!capability) return '云端 OCR'
  return capability.providerLabel || (deepSeekOcrOfficial.value ? extractionSourceLabel('deepseek_ocr') : '兼容 DeepSeek 协议的 OCR 服务')
})
const deepSeekOcrAvailable = computed(() => deepSeekOcrSupported.value && !deepSeekOcrFileTooLarge.value
  && !capsError.value && !capsLoading.value && deepSeekOcrCapability.value?.available === true)
const reviewRecognitionMethods = computed(() => {
  const ready = !capsError.value && !capsLoading.value
  return [
    { value: 'ocr', label: '本地 OCR', available: ready && extractionCaps.value?.available === true },
    { value: 'deepseek_ocr', label: deepSeekOcrLabel.value, available: ready && deepSeekOcrCapability.value?.available === true },
    { value: 'vision', label: '多模态大模型', available: ready && multimodalCapability.value?.available === true },
  ]
})
const imageRecognitionMethods = computed(() => {
  const localEndpoint = extractionCaps.value?.localEndpoint === true
  return reviewRecognitionMethods.value.map(option => option.value === 'ocr'
    ? { ...option, localEndpoint, label: localEndpoint ? '本地 OCR' : '文字 OCR' } : option)
})
const migrationMethods = computed(() => reviewRecognitionMethods.value.map(option =>
  option.value === 'ocr' ? { ...option, available: true } : option))
const migrationMethodAvailable = computed(() =>
  migrationMethods.value.some(option => option.value === migrationMethod.value && option.available))
const readerCleaningDisabled = computed(() => !reader.value || extractionLoading.value || !!extractionError.value
  || cleanEpubImages.value && (!!epubScanUnavailable.value || scanAwaitingFirstPublication.value || viewingScanCandidate.value)
  || !canStartExtraction(reader.value) || readerCleaningMethod.value === 'vision' && !multimodalAvailable.value
  || readerCleaningMethod.value === 'deepseek_ocr' && !deepSeekOcrAvailable.value)
const structureCapability = computed(() => extractionCaps.value?.structure)
const structureCapabilityLabel = computed(() => {
  if (capsError.value) return '状态暂不可用'
  if (!extractionCaps.value) return '正在检查…'
  if (!structureCapability.value?.configured) return '未启用'
  return structureCapability.value.available ? '可用' : '暂不可用'
})

function pageJobTitle(job) {
  if (job.kind === 'structure') return '高精度扫描'
  if (job.method === 'deepseek_ocr') return deepSeekOcrLabel.value
  return job.method === 'vision' ? '多模态清洗' : '数据清洗'
}

function cleaningSourceLabel(method, ocrLabel) {
  return method === 'deepseek_ocr' ? deepSeekOcrLabel.value : extractionSourceLabel(method, ocrLabel)
}
/**
 * 排版还原后的正文（{ pages:[{page,columns,blocks}] }）。
 *
 * 与 readerText 的关系：readerText 是**检索层那份纯文本**（PDF 两栏会逐行交错），
 * 只有排版还原不了（旧版 Word、其他格式、扫描件或解析失败）时才拿它兜底显示。
 * 懒加载：默认打开的是「原文」，切到「结构化 MD」才加载排版。
 */
const legacyReaderLayout = shallowRef(null)
const readerLayout = computed(() => {
  const artifact = readerMarkdown.value
  if (!Array.isArray(artifact?.pages)) return legacyReaderLayout.value
  return {
    status: 'ok', chars: artifact.markdown?.length || 0, pageCount: artifact.report?.totalPages || artifact.pages.length,
    pages: artifact.pages.map(page => ({ ...page, blocks: (page.blocks || [])
      .filter(block => !isPublicationFormulaExclusion(block))
      .map(block => ({ ...block, text: block.cleanText || block.rawText || '' })) })),
  }
})
const layoutLoading = ref(false)
let layoutRequest = null
let readerSeq = 0

function cancelMarkdownLoad() {
  ++markdownLoadSeq
  markdownController?.abort()
  markdownController = null
  markdownRequest = null
  markdownLoading.value = false
  markdownError.value = ''
}

async function ensureMarkdown(force = false) {
  const id = reader.value?.id
  if (!id || !force && readerMarkdown.value) return readerMarkdown.value
  if (!force && markdownLoading.value) return markdownRequest
  const seq = readerSeq
  cancelMarkdownLoad()
  const requestSeq = markdownLoadSeq
  const controller = new AbortController()
  markdownController = controller
  const version = markdownVersion.value
  const current = () => seq === readerSeq && requestSeq === markdownLoadSeq && reader.value?.id === id && markdownVersion.value === version
  markdownLoading.value = true
  markdownRequest = (async () => {
    try {
      const result = await fileApi.markdown(id, version, controller.signal)
      if (!current()) return null
      flushMarkdownReadingProgress()
      readerMarkdown.value = result
      return readerMarkdown.value
    } catch (error) {
      if (!current()) return null
      // An open reader can outlive its draft. Only unpinned reading may follow the latest version.
      if (version === 'candidate' && error?.response?.status === 409) return selectMarkdownVersion('latest')
      markdownError.value = error?.message || '结构化 Markdown 加载失败，请重试。'
      return null
    } finally {
      if (current()) {
        markdownLoading.value = false
        markdownController = null
        markdownRequest = null
      }
    }
  })()
  return markdownRequest
}

function setMarkdownVersion(version, artifact = null) {
  flushMarkdownReadingProgress()
  markdownVersion.value = version
  cancelMarkdownLoad()
  readerMarkdown.value = artifact
  markdownSectionPage.value = 1
  markdownPreviewOpened.value = showMarkdownPreview.value
  legacyReaderLayout.value = null
  blockViewOpened.value = readerTab.value === 'text' && markdownMode.value === 'blocks'
  layoutLoading.value = false
  reviewFailure.value = null
  reportSnapshot.value = null
  publicationError.value = ''
  resetPublicationRecovery()
}

async function selectMarkdownVersion(version) {
  if (!['latest', 'published', 'candidate'].includes(version)) return
  setMarkdownVersion(version)
  return blockViewOpened.value ? ensureBlockView() : ensureMarkdown(true)
}

async function openMarkdownReview(blockId = '', page = 0) {
  const artifact = readerMarkdown.value
  if (!artifact || markdownLoading.value) return
  const id = reader.value?.id, seq = readerSeq
  await ensureExtraction(true)
  if (seq !== readerSeq || reader.value?.id !== id || artifact !== readerMarkdown.value) return
  extractionViewInitialized = true
  extractionReportMode.value = artifact.selectedVersion === 'candidate' ? 'candidate' : 'published'
  reportSnapshot.value = artifact
  readerTab.value = 'extraction'
  return showExtractionReview(blockId, page)
}

async function showExtractionReview(blockId = '', page = 0) {
  const report = reportExtraction.value, seq = readerSeq
  const block = blockId && extractionRows.value.find(item => item.id === blockId && item.page === Number(page))
  const targetRow = block && linkedPublicationCandidates.value.has(block.key) && publicationFormulaRows.value.find(row => {
    const formula = row.publicationFormula
    return !formula.coveringContent && (formula.canUseCandidate || formula.canUsePublished) && formula.page === block.page && formula.candidateBlockId === block.id
  }) || block
  blockFilter.value = block && !block.needsReview ? 'all' : pendingExtractionRows.value.length ? 'rejected' : 'indexed'
  if (targetRow && !matchingExtractionRows.value.includes(targetRow)) clearResultFilters()
  if (!block && blockFilter.value !== 'rejected') return
  await nextTick()
  if (seq !== readerSeq || report !== reportExtraction.value || readerTab.value !== 'extraction') return
  const index = targetRow ? matchingExtractionRows.value.indexOf(targetRow) : -1
  blockPage.value = index < 0 ? 1 : Math.floor(index / 20) + 1
  await nextTick()
  if (seq !== readerSeq || report !== reportExtraction.value || readerTab.value !== 'extraction') return
  const list = extractionBlockList.value
  const target = list?.children[index < 0 ? 0 : index % 20]
  target?.scrollIntoView({ block: 'start' })
  target?.focus({ preventScroll: true })
}

async function publishReviewedScan() {
  const artifact = readerMarkdown.value, id = reader.value?.id, seq = readerSeq
  const review = artifact?.retrievalReview
  if (!id || !canPublishSelectedScan.value) return
  const current = () => seq === readerSeq && reader.value?.id === id && readerMarkdown.value === artifact
  try {
    const excluded = Number(review.excludedOtherCount) || 0
    await ElMessageBox.confirm(`将当前清洗结果中的合格内容发布到检索库。${excluded ? `其中 ${excluded} 处待核对内容会被排除，仍在阅读视图保留标记。` : ''}原件和历史记录继续保留。`, '审核并发布到检索库', { confirmButtonText: '确认发布', cancelButtonText: '继续核对', type: 'warning' })
  } catch { return }
  if (!current() || !canPublishSelectedScan.value) return
  publishingScan.value = true
  publicationError.value = ''
  try {
    const detail = await fileApi.publishScan(id, { sourceRevision: review.candidateSourceRevision, artifactRevision: review.candidateArtifactRevision })
    if (!current()) return
    Object.assign(reader.value, { pendingUpgrade: false, scanProgress: null, extraction: detail?.extraction, extractionCoverage: null })
    ElMessage.success('已审核发布，检索索引由后台维护更新')
    await Promise.allSettled([refreshReaderArtifacts({ afterPublication: true }), load()])
  } catch (error) {
    if (current()) publicationError.value = error?.message || '发布未完成，请刷新结果后重试。'
  } finally { publishingScan.value = false }
}

function resetPublicationRecovery() {
  publicationRecoverySource.value = null
  publicationRecoveryError.value = ''
  publicationRecoveryReloadRequired.value = false
}

async function openPublicationFormulaReview() {
  const id = reader.value?.id, seq = readerSeq
  if (!id || publishingScan.value) return
  const needsRefresh = markdownIsCandidate.value && !!readerExtraction.value
    && scanCandidate.value?.artifactRevision !== readerMarkdown.value.artifactRevision
  readerTab.value = 'extraction'
  const report = await ensureExtraction(needsRefresh)
  if (!report || seq !== readerSeq || readerTab.value !== 'extraction') return
  selectExtractionReport('candidate')
  if (viewingScanCandidate.value) await showExtractionReview()
}

async function openPublishedFormulaSource(formula) {
  if (!unpreservedFormulas.value.includes(formula)) return
  const cropBlock = publicationCropBlock(formula)
  if (cropBlock) {
    const row = publicationFormulaRows.value.find(item => item.publicationFormula === formula)
    return beginFormulaCrop(cropBlock, { source: () => readerExtraction.value, version: 'published',
      publicationReview: publicationFormulaReview.value, key: row?.key })
  }
  publicationRecoverySource.value = { page: formula.page, blockId: formula.blockId }
  if (formula.rect) await openExtractionBlock({ ...formula, id: formula.blockId }, readerExtraction.value)
  else await openOriginalPage(formula.page)
  if (readerTab.value === 'doc' && !locationMessage.value && ['pdf', 'image'].includes(docKind.value)) {
    locationMessage.value = readerExtraction.value?.artifactRevision !== publicationFormulaReview.value?.publishedArtifactRevision
      ? '已发布版本已变化。请返回清洗报告并刷新，再调整截图。'
      : '此页缺少可唯一定位的公式或页面坐标，已打开原文供核对。'
  }
}

function openPublishedFormulaMarkdown(formula) {
  if (!unpreservedFormulas.value.includes(formula)) return
  const review = publicationFormulaReview.value
  return openReviewMarkdown({ id: formula.blockId, page: formula.page }, 'published', review.publishedArtifactRevision)
}

async function returnToPublicationRecovery() {
  if (formulaCropEditor.value?.publicationReview) return cancelFormulaCrop()
  const formula = publicationRecoverySource.value, seq = readerSeq
  publicationRecoverySource.value = null
  switchReaderTab('extraction')
  const row = publicationFormulaRows.value.find(item => item.page === formula?.page && item.publicationFormula.blockId === formula?.blockId)
  await nextTick()
  if (seq !== readerSeq || readerTab.value !== 'extraction') return
  const index = matchingExtractionRows.value.indexOf(row)
  if (index < 0) return
  blockPage.value = Math.floor(index / 20) + 1
  await nextTick()
  if (seq !== readerSeq || readerTab.value !== 'extraction') return
  const target = extractionBlockList.value?.children[index % 20]
  target?.scrollIntoView({ block: 'start' })
  target?.focus({ preventScroll: true })
}

function returnToPublicationDraft() {
  markdownMode.value = 'preview'
  readerTab.value = 'text'
  if (markdownVersion.value === 'published') return selectMarkdownVersion('latest')
  return ensureMarkdown()
}

async function reloadPublicationRecovery() {
  const seq = readerSeq
  if (await reloadReviewReport() && seq === readerSeq) {
    invalidateReviewMarkdown()
    publicationRecoveryReloadRequired.value = false
    publicationRecoveryError.value = ''
  }
}

function publicationFormulaScope(review, formula) {
  return {
    sourceRevision: review.candidateSourceRevision,
    artifactRevision: review.candidateArtifactRevision,
    publishedArtifactRevision: review.publishedArtifactRevision,
    ...(formula ? { page: formula.page, blockId: formula.blockId } : {}),
  }
}

function publicationCropBlock(formula) {
  const report = readerExtraction.value, review = publicationFormulaReview.value
  if (!report || !reviewHasRevision.value || !review || report.sourceSha256 !== review.candidateSourceRevision
      || report.artifactRevision !== review.publishedArtifactRevision || !isReviewRevision(report.artifactRevision)) return null
  return formulaBlockAt(report, formula.page, formula.blockId)
}

function publicationCropKey(formula) {
  return formulaCropKey({ page: formula.page, id: formula.blockId }, 'published', readerExtraction.value)
}

function publicationEvidenceKey(formula) {
  const key = publicationCropKey(formula)
  return JSON.stringify([key, manualCropRevisions.value.get(key) || ''])
}

function publicationCanRecognize(formula) {
  return !formula.coveringContent && formula.canRecognize
}

function publicationFormulaCropUrl(formula) {
  if (!publicationCropBlock(formula)) return ''
  const scope = publicationFormulaReview.value
  return fileApi.extractionBlockImageUrl(reader.value.id, {
    page: formula.page, blockId: formula.blockId, sourceRevision: scope.candidateSourceRevision,
    version: 'published', artifactRevision: scope.publishedArtifactRevision,
  })
}

async function retainPublishedFormula(formula) {
  if (!formula || formula.coveringContent || !formula.canRetainAlongside) return
  const confirmation = {
    title: '保留两版公式', confirmButtonText: '确认保留两版',
    message: `将原文第 ${formula.page} 页的已发布公式加入清洗结果，同时保留该区域已有公式。阅读和检索时可能会看到重复公式。`,
  }
  return savePublicationFormula(formula, scope => fileApi.retainPublishedFormula(reader.value.id, {
    ...scope, keepBoth: true,
  }), () => '已保留两版公式', confirmation)
}

async function resolveFilteredFormulas(choice) {
  if (choice !== 'published' && choice !== 'candidate') return
  const rows = filteredFormulaChoices.value[choice]
  if (!rows.length || !canRetainPublishedFormula.value) return
  const published = choice === 'published'
  const label = published ? '沿用已发布公式' : '采用当前公式'
  const replacements = published ? rows.filter(row => row.publicationFormula.candidateBlockId).length : 0
  const confirmation = {
    title: `批量${label}`, confirmButtonText: published ? '确认沿用' : '确认采用',
    message: `将为当前筛选命中的 ${rows.length} 项${label}，保存到待发布稿。`
      + (replacements ? `其中 ${replacements} 项会替换当前公式或文本。` : ''),
  }
  return savePublicationFormula(null, scope => fileApi.resolvePublishedFormulas(reader.value.id, {
    ...scope, choice, blocks: rows.map(({ publicationFormula: { page, blockId } }) => ({ page, blockId })),
  }), result => `已${label} ${result.resolved} 项`, confirmation, { choice, rows })
}

async function resolvePublicationFormula(formula, choice, draft) {
  let confirmation = null
  let successMessage = '已保存公式核对结果'
  if (choice === 'exclude') {
    if (!formula.canExclude) return
    const count = formula.coveringContent?.count ?? 1
    const markers = count > 1 ? `${count} 条旧公式标记` : '这条旧公式标记'
    confirmation = {
      title: '排除旧公式标记', confirmButtonText: '确认排除',
      message: `将第 ${formula.page} 页的${markers}从待发布稿的核对清单中排除。当前清洗内容会保留。`,
    }
    successMessage = '已排除旧公式标记'
  } else if (formula.coveringContent) {
    if (choice !== 'content') return
    successMessage = '已确认保留当前内容'
  } else if (choice === 'published') {
    if (!formula.canUsePublished) return
  } else if (choice === 'candidate') {
    if (!formula.canUseCandidate) return
  } else if (choice === 'code' || choice === 'recognized') {
    const contentTypes = choice === 'code' ? ['code'] : ['formula', 'markdown', 'code']
    if (!publicationCanRecognize(formula) || !contentTypes.includes(draft?.contentType)
        || typeof draft.content !== 'string' || !draft.content.trim()) return
    if (draft.contentType === 'code') successMessage = '已将代码保存到待发布稿'
  } else return
  if (choice === 'published' && formula.candidateBlockId && !formula.canBulkRetain) {
    const replacesLiteral = !!formula.candidateLiteralText
    confirmation = {
      title: replacesLiteral ? '恢复为公式' : '用已发布公式替换当前公式', confirmButtonText: '确认替换',
      message: `用原文第 ${formula.page} 页的已发布公式替换当前清洗结果中的${replacesLiteral ? '这段文本' : '对应公式'}。`,
    }
  }
  const content = choice === 'code' || choice === 'recognized' ? {
    content: draft.content,
    contentType: draft.contentType,
    ...(draft.contentType === 'code' && draft.language ? { language: draft.language } : {}),
  } : {}
  return savePublicationFormula(formula, scope => fileApi.resolvePublishedFormula(reader.value.id, {
    ...scope, choice, ...content,
  }), () => successMessage, confirmation)
}

async function savePublicationFormula(formula, save, successMessage, confirmation, selection = null) {
  const id = reader.value?.id, seq = readerSeq, review = publicationFormulaReview.value
  if (!id || !canRetainPublishedFormula.value || formula && !unpreservedFormulas.value.includes(formula)) return
  if (confirmation) {
    try {
      await ElMessageBox.confirm(confirmation.message, confirmation.title, {
        confirmButtonText: confirmation.confirmButtonText, cancelButtonText: '返回核对', type: 'warning', appendTo: 'body',
      })
    } catch { return }
    if (seq !== readerSeq || review !== publicationFormulaReview.value || !canRetainPublishedFormula.value) return
    if (selection && selection.rows !== filteredFormulaChoices.value[selection.choice]) return
  }
  const operation = { type: 'publication-formulas', id, formula, choice: selection?.choice }
  const current = () => reviewOperation.value === operation && seq === readerSeq && reader.value?.id === id
  const rowIndex = visibleExtractionRows.value.findIndex(block => block.publicationFormula === formula)
  reviewOperation.value = operation
  publicationRecoveryError.value = ''
  try {
    const result = await save(publicationFormulaScope(review, formula))
    if (!current()) return
    invalidateReviewMarkdown()
    const refreshed = await reloadReviewReport(true)
    if (!current()) return
    if (!refreshed) {
      publicationRecoveryReloadRequired.value = true
      publicationRecoveryError.value = '已保存公式核对结果，请重新加载报告后继续。'
      return
    }
    ElMessage.success(successMessage(result))
    await nextTick()
    if (current() && readerTab.value === 'extraction') {
      const rows = extractionBlockList.value?.children
      if (rows?.length) rows[Math.min(Math.max(0, rowIndex), rows.length - 1)]?.focus({ preventScroll: true })
    }
  } catch (error) {
    if (!current()) return
    publicationRecoveryReloadRequired.value = true
    publicationRecoveryError.value = error?.message || '未能保存公式核对结果，请重新加载报告后重试。'
  } finally { if (reviewOperation.value === operation) reviewOperation.value = null }
}

async function recognizePublicationFormula(formula, method) {
  const id = reader.value?.id, seq = readerSeq, review = publicationFormulaReview.value
  if (!id || !publicationCanRecognize(formula) || !unpreservedFormulas.value.includes(formula) || !canRetainPublishedFormula.value
    || !reviewRecognitionMethods.value.some(option => option.value === method && option.available)) return null
  const operation = { type: 'publication-formulas', id, formula }
  reviewOperation.value = operation
  try {
    const result = await fileApi.recognizePublishedFormula(id, { ...publicationFormulaScope(review, formula), method })
    if (reviewOperation.value !== operation || seq !== readerSeq || review !== publicationFormulaReview.value) return null
    return result
  } finally { if (reviewOperation.value === operation) reviewOperation.value = null }
}

async function copyMarkdown() {
  if (!readerMarkdown.value?.markdown || markdownMissing.value || markdownLoading.value) return
  try { await navigator.clipboard.writeText(readerMarkdown.value.markdown); ElMessage.success('已复制保存的 Markdown') }
  catch { markdownMode.value = 'source'; ElMessage.error('复制失败，可在源码中手动选择。') }
}

async function downloadMarkdown(bundle = false) {
  if (!reader.value || !readerMarkdown.value || markdownMissing.value || markdownDownloading.value || markdownLoading.value) return
  const row = reader.value
  const artifact = readerMarkdown.value, seq = readerSeq
  markdownDownloading.value = true
  try {
    const response = await fileApi.downloadMarkdown(row.id, bundle, { version: artifact.selectedVersion || markdownVersion.value,
      sourceRevision: artifact.sourceSha256, artifactRevision: artifact.artifactRevision })
    if (seq !== readerSeq || artifact !== readerMarkdown.value) return
    const base = String(row.originName || 'document').replace(/\.[^.]+$/, '')
    saveBlob(response.data, `${base}${bundle ? '-markdown.zip' : '.md'}`)
  } finally { markdownDownloading.value = false }
}

async function refreshReaderArtifacts({ clearLocation = false, afterPublication = false } = {}) {
  const id = reader.value?.id
  if (!id) return
  const progress = flushMarkdownReadingProgress()
  if (afterPublication) {
    // Publication consumes the draft. Carry its bookmark to the published reader before reloading either view.
    markdownVersion.value = 'published'
    extractionReportMode.value = 'published'
    if (progress?.document.version === 'candidate') saveMarkdownProgress({ ...progress.document, version: 'published' }, progress.position)
  }
  ++readerSeq
  if (clearLocation) { readerLocation.value = null; requestedLocation.value = null; locationMessage.value = '' }
  cancelMarkdownLoad()
  readerExtraction.value = null
  reportSnapshot.value = null
  readerMarkdown.value = null
  markdownPreviewOpened.value = showMarkdownPreview.value
  legacyReaderLayout.value = null
  blockViewOpened.value = readerTab.value === 'text' && markdownMode.value === 'blocks'
  extractionLoading.value = false
  layoutLoading.value = false
  readerText.value = ''
  readerStatus.value = ''
  readerError.value = ''
  readerLoading.value = false
  readerTextRequest = null
  const requests = []
  if (readerTab.value === 'extraction' || requestedLocation.value) requests.push(ensureExtraction())
  if (readerTab.value === 'text') requests.push(blockViewOpened.value ? ensureBlockView() : ensureMarkdown())
  await Promise.allSettled(requests)
}

async function onFormulaPersisted(event) {
  if (String(event?.fileId) !== String(reader.value?.id)) return
  await refreshReaderArtifacts()
  await load()
}

async function resetScanResults() {
  if (!canResetScan.value) return
  const id = reader.value.id, seq = readerSeq, revision = scanResetRevision.value
  try {
    await ElMessageBox.confirm(
      `将永久删除「${reader.value.originName}」的已发布正文、待审核稿、扫描历史、核对修改、截图选区和识别缓存。知识库会移除这份资料的旧正文。${extractionTaskPaused(readerPageJob.value) ? '已暂停的扫描任务也会结束。' : ''}原文件和阅读位置保留。重置后可自行选择方式重新扫描。`,
      '重置扫描结果', { confirmButtonText: '删除扫描结果', cancelButtonText: '取消', type: 'warning',
        confirmButtonType: 'danger', closeOnClickModal: false, autofocus: false, appendTo: 'body' },
    )
  } catch { return }
  if (seq !== readerSeq || reader.value?.id !== id || readerTab.value !== 'extraction') return
  if (scanResetRevision.value !== revision || !canResetScan.value) {
    scanResetError.value = '扫描结果或任务状态已更新，请检查当前报告后再重置。'
    return
  }
  const operation = { type: 'reset-scan', id }
  const previousPageJob = pageJobs.value[id], previousMediaJob = mediaJobs.value[id]
  reviewOperation.value = operation
  scanResetError.value = ''
  try {
    await fileApi.resetScanResults(id, revision)
    if (previousPageJob && previousPageJob.id === pageJobs.value[id]?.id) {
      const finished = extractionTaskPaused(previousPageJob) ? { ...previousPageJob, status: 'cancelled' } : previousPageJob
      rememberExtractionTask(finished.kind, finished)
      dismissDocumentTask(finished)
      clearPageJob(String(id))
    }
    if (previousMediaJob && previousMediaJob.id === mediaJobs.value[id]?.id) {
      dismissDocumentTask(previousMediaJob)
      mediaMonitors.get(String(id))?.dispose()
      mediaMonitors.delete(String(id))
      delete mediaJobs.value[id]
      delete mediaTaskErrors.value[id]
    }
    ElMessage.success('扫描结果已重置，可重新选择识别方式。')
    const [detail] = await Promise.allSettled([fileApi.detail(id), load()])
    if (reader.value?.id !== id) return
    const metadata = detail.status === 'fulfilled' ? detail.value : { ...reader.value,
      extraction: null, extractionCoverage: null, scanProgress: null, pendingUpgrade: false, textStatus: '', textChars: 0, textError: '' }
    await openReader(metadata, null, readerTab.value)
  } catch (error) {
    if (seq === readerSeq && reader.value?.id === id) {
      scanResetError.value = error?.message || '未能重置扫描结果。'
      await reloadReviewReport(true)
    }
  } finally {
    if (reviewOperation.value === operation) reviewOperation.value = null
  }
}

async function loadExtractionCaps() {
  if (capsLoading.value) return
  capsLoading.value = true
  capsError.value = ''
  try { extractionCaps.value = await fileApi.extractionCaps() }
  catch (error) { capsError.value = error?.message || '无法读取识别方式，请稍后重试。' }
  finally { capsLoading.value = false }
}

async function applySourceLocation(location, extraction = readerExtraction.value) {
  requestedLocation.value = location
  const result = resolveSourceLocation(location, extraction)
  readerLocation.value = result.location
  locationMessage.value = result.message
  if (result.location?.blockId && !result.location.rect && !result.message && !locatedFormulaCrop.value) {
    const id = reader.value?.id, seq = readerSeq
    readerTab.value = 'text'
    markdownMode.value = 'blocks'
    if (markdownVersion.value !== 'published') await selectMarkdownVersion('published')
    await ensureBlockView()
    await nextTick()
    if (seq !== readerSeq || reader.value?.id !== id) return
    const current = resolveSourceLocation(requestedLocation.value, extraction)
    if (current.location?.blockId && !current.message) blockReader.value?.focusBlock?.(current.location.blockId, current.location.page)
  }
}

async function ensureExtraction(force = false, { quiet = false, reapplyLocation = true, acceptResult = () => true } = {}) {
  const id = reader.value?.id
  if (!id || !force && readerExtraction.value) return readerExtraction.value
  if (!force && extractionLoading.value) return extractionRequest
  const seq = readerSeq, requestSeq = ++extractionLoadSeq
  const current = () => seq === readerSeq && requestSeq === extractionLoadSeq && reader.value?.id === id
  extractionLoading.value = !quiet
  if (!quiet) extractionError.value = ''
  extractionRequest = (async () => {
    try {
      const result = await fileApi.extraction(id)
      if (!current() || !acceptResult()) return null
      readerExtraction.value = result
      initializeExtractionView()
      if (reapplyLocation && requestedLocation.value) await applySourceLocation(requestedLocation.value)
      return result
    } catch (error) {
      if (current() && !quiet) {
        extractionError.value = error?.message || '报告加载失败，请重试。'
        if (requestedLocation.value?.rect) locationMessage.value = '来源报告加载失败，已定位原文页且未高亮。重新加载报告后可核验区域。'
      }
      return null
    } finally { if (current()) extractionLoading.value = false }
  })()
  return extractionRequest
}

/** 有没有可用的排版还原结果（决定「结构化 MD」按文档还是按段显示） */
const layoutUsable = computed(() =>
  readerLayout.value?.status === 'ok' && (readerLayout.value.pages?.length || 0) > 0)

async function ensureLayout() {
  const id = reader.value?.id
  if (!id || readerLayout.value) return readerLayout.value
  if (layoutLoading.value) return layoutRequest
  const seq = readerSeq
  const artifact = await ensureMarkdown()
  if (seq !== readerSeq || reader.value?.id !== id || !artifact || artifact !== readerMarkdown.value) return null
  if (readerLayout.value) return readerLayout.value
  if (layoutLoading.value) return layoutRequest
  // Versioned artifacts own their layout; a missing page list must never borrow published blocks.
  if (artifact?.selectedVersion) return null
  if (!['pdf', 'word', 'markdown', 'image', 'epub'].includes(docKind.value)) {
    legacyReaderLayout.value = { status: 'text', pages: [], error: '当前页显示用于检索的抽取文字' }
    return
  }
  const requestVersion = markdownLoadSeq
  layoutLoading.value = true
  layoutRequest = (async () => {
    try {
      const layout = await fileApi.layout(id)
      if (seq === readerSeq && requestVersion === markdownLoadSeq && reader.value?.id === id) legacyReaderLayout.value = layout
    } catch (e) {
      if (seq === readerSeq && requestVersion === markdownLoadSeq && reader.value?.id === id) {
        legacyReaderLayout.value = { status: 'failed', error: e?.message || '', pages: [], chars: 0, pageCount: 0 }
      }
    } finally { if (seq === readerSeq && requestVersion === markdownLoadSeq) layoutLoading.value = false }
  })()
  return layoutRequest
}

function ensureReaderText() {
  const id = reader.value?.id, seq = readerSeq
  if (!id || readerTextRequest) return readerTextRequest
  readerLoading.value = true
  readerTextRequest = (async () => {
    try {
      const result = await fileApi.text(id)
      if (seq !== readerSeq) return
      readerText.value = result.text || ''
      readerStatus.value = result.textStatus || ''
      readerError.value = result.textError || ''
    } catch {
      if (seq === readerSeq) readerTextRequest = null
    } finally {
      if (seq === readerSeq) readerLoading.value = false
    }
  })()
  return readerTextRequest
}

async function ensureBlockView() {
  const seq = readerSeq
  if (!reader.value) return null
  blockViewOpened.value = true
  const markdown = await ensureMarkdown()
  if (seq !== readerSeq || markdown !== readerMarkdown.value) return null
  if (markdown) await ensureLayout()
  if (seq === readerSeq && markdown === readerMarkdown.value && !layoutUsable.value && !markdown?.markdown) await ensureReaderText()
  return markdown
}

watch([readerTab, markdownMode], ([tab, mode]) => {
  if (tab === 'text' && mode === 'blocks') ensureBlockView()
})

function selectExtractionReport(version) {
  if (!readerExtraction.value || (version !== 'published' && (version !== 'candidate' || !scanCandidate.value))) return
  extractionViewInitialized = true
  extractionReportMode.value = version
  reportSnapshot.value = null
  blockFilter.value = pendingExtractionRows.value.length ? 'rejected' : 'indexed'
  blockPage.value = 1
}

function initializeExtractionView() {
  if (extractionViewInitialized || readerTab.value !== 'extraction' || !readerExtraction.value) return
  selectExtractionReport(scanCandidate.value && (candidateReviewCount.value || scanAwaitingFirstPublication.value)
    ? 'candidate' : 'published')
}

function switchReaderTab(tab) {
  if (formulaCropEditor.value?.saving) return
  if (tab !== 'doc') clearFormulaCropEditor()
  readerTab.value = tab
  if (tab === 'text' && markdownMode.value !== 'blocks') ensureMarkdown()
  if (tab === 'extraction') {
    initializeExtractionView()
    ensureExtraction()
  }
}

async function openOriginalPage(page) {
  const seq = readerSeq
  requestedLocation.value = null
  readerLocation.value = { page: Number(page), rect: null }
  locationMessage.value = ''
  readerTab.value = 'doc'
  await nextTick()
  if (seq === readerSeq && readerTab.value === 'doc') pdfReader.value?.focusSource?.()
}

function reviewImageReference(block, source) {
  const suffix = '-local-scan'
  const parent = block.id?.endsWith(suffix)
    ? source?.pages?.find(item => Number(item.page) === Number(block.page))?.blocks?.find(item =>
      item.id === block.id.slice(0, -suffix.length) && item.src === block.src && ['figure', 'image'].includes(item.type))
    : block
  return parent?.presentation?.sourceRef || ''
}

async function openExtractionBlock(block, source = readerTab.value === 'text' ? markdownArtifact.value : reportExtraction.value) {
  const location = normalizeSourceLocation({ ...block, blockId: block.id, sourceRevision: source?.sourceSha256, pipelineVersion: source?.pipelineVersion })
  if (!location) return
  if (docKind.value === 'epub' && verifiedSourcePage(location.page, source)) {
    const ref = reviewImageReference(block, source)
    requestedLocation.value = null
    readerLocation.value = { page: location.page, blockId: location.blockId, sourceRevision: location.sourceRevision,
      ...(ref?.startsWith('epub:') ? { epubImageRef: ref } : {}) }
    locationMessage.value = ''
    readerTab.value = 'doc'
    return
  }
  const seq = readerSeq
  const candidate = source?.selectedVersion === 'candidate' || readerTab.value !== 'text' && viewingScanCandidate.value
  const pagedOriginal = ['pdf', 'image'].includes(docKind.value)
  if (pagedOriginal || candidate) {
    const { location: original, message } = resolveSourceLocation(location, source)
    const pageOnly = pagedOriginal && !original.rect
    const target = pageOnly ? { ...original, blockId: '' } : original
    requestedLocation.value = candidate ? null : target
    readerLocation.value = target
    locationMessage.value = message || (pageOnly && location.blockId ? '已定位原文页，此内容块缺少可用的区域坐标。' : '')
  } else await applySourceLocation(location, source)
  if (seq !== readerSeq || !pagedOriginal && !location.rect && location.blockId) return
  readerTab.value = 'doc'
  await nextTick()
  if (seq !== readerSeq || readerTab.value !== 'doc') return
  if (docKind.value === 'pdf') pdfReader.value?.focusSource?.()
  else if (docKind.value === 'image') {
    const target = imageRegion.value || imageOriginalRoot.value
    target?.scrollIntoView({ block: 'center', inline: 'nearest' })
    target?.focus({ preventScroll: true })
  }
}

async function reviewExtractionBlock(block) {
  const id = reader.value?.id, seq = readerSeq
  const version = viewingScanCandidate.value ? 'candidate' : 'published'
  readerTab.value = 'text'
  markdownMode.value = 'blocks'
  if (readerMarkdown.value?.selectedVersion !== version) await selectMarkdownVersion(version)
  await ensureBlockView()
  await nextTick()
  if (seq !== readerSeq || reader.value?.id !== id) return
  blockReader.value?.focusBlock?.(block.id, block.page)
}

function isReviewRevision(value) {
  return typeof value === 'string' && /^[a-f\d]{64}$/i.test(value)
}

function reviewLockMessage(block) {
  if (['deepseek_ocr_truncated', 'character_limit', 'ocr_required'].includes(block.quality))
    return '这一页尚未完整识别。继续清洗后即可核对。'
  if (!block.id || !reviewHasRevision.value) return '当前报告缺少核对所需的版本信息，请重新加载报告。'
  return ''
}

async function openReviewSource(block) {
  if (docKind.value === 'epub') return openExtractionBlock(block)
  if (['pdf', 'image'].includes(docKind.value)) {
    if (reviewHasRevision.value && canSelectFormulaCrop(block) && extractionRows.value.includes(block)) return beginFormulaCrop(block)
    return openExtractionBlock(block)
  }
  if (['word', 'markdown'].includes(docKind.value)) {
    const ref = reviewImageReference(block, reportExtraction.value)
    requestedLocation.value = null
    readerLocation.value = { page: block.page, blockId: block.id, reviewSource: true,
      reviewText: block.localImageScanReview || ['image', 'figure'].includes(block.type) ? '' : (block.rawText || block.cleanText || ''),
      ...(ref.startsWith('word:') ? { wordImageRef: ref } : {}) }
    locationMessage.value = ''
  }
  switchReaderTab('doc')
}

async function openReviewMarkdown(block, version = reviewVersion.value, artifactRevision = reportExtraction.value?.artifactRevision) {
  const report = reportExtraction.value
  const sourceRevision = report?.sourceSha256
  const fileId = reader.value?.id
  const page = Number(block.page)
  if (!fileId || !block.id || !Number.isSafeInteger(page) || page < 1
      || !isReviewRevision(sourceRevision) || !isReviewRevision(artifactRevision)) return
  const seq = readerSeq, request = ++reviewNavigation
  const current = () => seq === readerSeq && request === reviewNavigation && readerTab.value === 'extraction'
    && report === reportExtraction.value
  const matches = value => value?.sourceSha256 === sourceRevision && value.artifactRevision === artifactRevision
    && value.selectedVersion === version && value.format === 'markdown'
  let artifact = readerMarkdown.value
  if (!matches(artifact)) {
    try { artifact = await fileApi.markdown(fileId, version) }
    catch (error) {
      if (current()) ElMessage.error(error?.response?.status === 409 ? '清洗结果已更新，请重新加载报告后再定位。' : '结构化 MD 加载失败，请重试。')
      return
    }
  }
  if (!current()) return
  const target = matches(artifact) && artifact.pages?.find(item => Number(item.page) === page)?.blocks?.find(part => part.id === block.id)
  if (!target) {
    ElMessage.error('清洗结果已更新，请重新加载报告后再定位。')
    return
  }
  clearFormulaCropEditor()
  markdownMode.value = 'preview'
  setMarkdownVersion(version, artifact)
  locationMessage.value = ''
  readerTab.value = 'text'
  const opened = reviewNavigation
  await nextTick()
  const stillOpen = () => seq === readerSeq && opened === reviewNavigation && showMarkdownPreview.value
    && readerMarkdown.value === artifact
  if (!stillOpen()) return
  const index = readerMarkdownSectionForBlock(markdownSections.value, artifact.pages, page, target)
  const location = { page, blockId: block.id, sourceRevision, artifactRevision }
  const preview = markdownPreview.value
  let result = index >= 0 && await preview?.jumpToReviewBlock(index, location)
  if (!result && stillOpen()) {
    const ownSection = markdownSections.value.findIndex(section => section.pages.some(item => Number(item.page) === page))
    if (ownSection >= 0 && ownSection !== index) result = await preview?.jumpToReviewBlock(ownSection, location)
  }
  if (!stillOpen() || result === 'block') return
  const unit = docKind.value === 'epub' ? '节' : '页'
  locationMessage.value = result === 'page' ? `已定位到第 ${page} ${unit}。此项在预览中没有独立的段落。`
    : '这项内容在结构化 MD 预览中没有可定位的位置。'
}

function canSelectFormulaCrop(block) {
  return block.type === 'formula' && validReviewBlockId(block)
    && (docKind.value === 'pdf' && block.coordinateUnit === 'pt' || docKind.value === 'image' && block.coordinateUnit === 'px')
}

function formulaBlockAt(report, pageNumber, id) {
  if (!isReviewRevision(report?.sourceSha256) || !isReviewRevision(report?.artifactRevision)) return null
  const page = report.pages?.find(item => Number(item.page) === pageNumber)
  const matches = page?.blocks?.filter(block => block.id === id)
  if (matches?.length !== 1) return null
  const block = { ...matches[0], page: pageNumber, width: page.width, height: page.height, coordinateUnit: page.coordinateUnit }
  return canSelectFormulaCrop(block) ? block : null
}

function openMarkdownBlockSource(block) {
  const report = readerMarkdown.value
  const formula = formulaBlockAt(report, block.page, block.id)
  if (!formula) return block.type === 'formula' && !block.rect ? openOriginalPage(block.page) : openExtractionBlock(block)
  return beginFormulaCrop(formula, { source: () => readerMarkdown.value, version: report.selectedVersion || 'published' })
}

function locatedFormulaReport(location) {
  if (!location?.blockId || !isReviewRevision(location.sourceRevision)) return null
  const version = location.version || 'published'
  const report = version === 'candidate' ? scanCandidate.value : readerExtraction.value
  return [report, readerMarkdown.value?.selectedVersion === version && readerMarkdown.value].find(item =>
    item && item.sourceSha256 === location.sourceRevision && (!location.artifactRevision || item.artifactRevision === location.artifactRevision))
}

const locatedFormulaCrop = computed(() => {
  const location = readerLocation.value
  if (!location?.blockId || !['pdf', 'image'].includes(docKind.value)) return null
  return formulaBlockAt(locatedFormulaReport(location), location.page, location.blockId)
})

function reopenLocatedFormulaCrop() {
  const location = readerLocation.value, block = locatedFormulaCrop.value
  if (block) return beginFormulaCrop(block, { source: () => locatedFormulaReport(location), version: location.version || 'published' })
}

function formulaCropKey(block, version = reviewVersion.value, report = reportExtraction.value) {
  return JSON.stringify([reader.value?.id, version, report?.sourceSha256, report?.artifactRevision, block.page, block.id])
}

function recordVerifiedFormulaCrop(block) {
  if (canSelectFormulaCrop(block) && extractionRows.value.includes(block) && !batchRecognizableBlock(block)) {
    verifiedFormulaCrops.value = new Set([...verifiedFormulaCrops.value, formulaEvidenceProofKey(block)])
  }
}

function formulaEvidenceProofKey(block) {
  return JSON.stringify([formulaCropKey(block), reportExtraction.value?.artifactRevision])
}

function clearFormulaCropEditor() {
  formulaCropRequest?.abort()
  formulaCropRequest = null
  formulaCropEditor.value = null
}

function currentFormulaCropEditor(editor) {
  const report = editor.source()
  const review = editor.publicationReview
  return formulaCropEditor.value?.session === editor.session && readerSeq === editor.readerSeq
    && reader.value?.id === editor.id && readerTab.value === 'doc'
    && report?.sourceSha256 === editor.scope.sourceRevision && report.artifactRevision === editor.scope.artifactRevision
    && (!review || viewingScanCandidate.value && publicationFormulaReview.value?.candidateArtifactRevision === review.candidateArtifactRevision
      && publicationFormulaReview.value?.publishedArtifactRevision === review.publishedArtifactRevision)
}

watch([reportExtraction, reviewVersion, readerExtraction, readerMarkdown], () => {
  const editor = formulaCropEditor.value
  if (editor && !currentFormulaCropEditor(editor)) {
    clearFormulaCropEditor()
    locationMessage.value = '清洗结果已更新，请返回数据清洗后重新打开该公式。'
  }
})

async function beginFormulaCrop(block, { source = () => reportExtraction.value, version = reviewVersion.value,
  key = block.key, publicationReview = null } = {}) {
  clearFormulaCropEditor()
  publicationRecoverySource.value = null
  const report = source()
  if (!isReviewRevision(report?.sourceSha256) || !isReviewRevision(report?.artifactRevision)) return
  const editor = {
    session: {}, readerSeq, id: reader.value.id, source, publicationReview, returnTab: readerTab.value,
    key, cropKey: formulaCropKey(block, version, report),
    scope: { version, sourceRevision: report.sourceSha256, artifactRevision: report.artifactRevision, page: block.page, blockId: block.id },
    selection: null, loading: true, saving: false, error: '',
  }
  formulaCropEditor.value = editor
  const request = new AbortController()
  formulaCropRequest = request
  try {
    requestedLocation.value = null
    readerLocation.value = { ...normalizeSourceLocation({ ...block, blockId: block.id, sourceRevision: report.sourceSha256 }),
      version, artifactRevision: report.artifactRevision }
    locationMessage.value = ''
    readerTab.value = 'doc'
    await nextTick()
    if (currentFormulaCropEditor(editor)) pdfReader.value?.focusSource?.()
    if (!currentFormulaCropEditor(editor)) return
    const result = await fileApi.extractionBlockCrop(editor.id, editor.scope, request.signal)
    if (!currentFormulaCropEditor(editor)) return
    const selection = normalizeSourceLocation({ ...result, page: block.page, sourceRevision: editor.scope.sourceRevision })
    if (!selection?.width || !selection.height || result.coordinateUnit !== block.coordinateUnit) throw new Error('当前原文页无法调整裁图。')
    formulaCropEditor.value = { ...editor, loading: false, selection, originalRevision: result.cropRevision || '' }
    readerLocation.value = { ...readerLocation.value, ...selection, blockId: block.id }
  } catch (error) {
    if (currentFormulaCropEditor(editor)) formulaCropEditor.value = { ...editor, loading: false, error: error?.message || '无法读取当前裁图，请重新打开原文。' }
  } finally {
    if (formulaCropRequest === request) formulaCropRequest = null
  }
}

function changeFormulaCrop(rect) {
  const editor = formulaCropEditor.value
  if (!editor?.selection || editor.saving || !currentFormulaCropEditor(editor)) return
  const selection = normalizeSourceLocation({ ...editor.selection, rect })
  if (selection?.rect && selection.rect[2] <= selection.width && selection.rect[3] <= selection.height) {
    formulaCropEditor.value = { ...editor, selection, error: '' }
  }
}

function redrawFormulaCrop() {
  const editor = formulaCropEditor.value
  if (editor?.selection && !editor.saving && currentFormulaCropEditor(editor)) {
    formulaCropEditor.value = { ...editor, selection: { ...editor.selection, rect: null }, error: '' }
  }
}

async function finishFormulaCrop(editor) {
  clearFormulaCropEditor()
  switchReaderTab(editor.returnTab)
  await nextTick()
  if (readerSeq !== editor.readerSeq || readerTab.value !== 'extraction') return
  const index = visibleExtractionRows.value.findIndex(row => row.key === editor.key)
  const target = extractionBlockList.value?.children[index]
  target?.scrollIntoView({ block: 'nearest' })
  target?.focus({ preventScroll: true })
}

function cancelFormulaCrop() {
  const editor = formulaCropEditor.value
  if (editor && !editor.saving) return finishFormulaCrop(editor)
}

async function saveFormulaCrop() {
  const editor = formulaCropEditor.value
  if (!editor?.selection?.rect || editor.saving || !currentFormulaCropEditor(editor)) return
  formulaCropEditor.value = { ...editor, saving: true, error: '' }
  try {
    const result = await fileApi.saveExtractionBlockCrop(editor.id, { ...editor.scope, rect: editor.selection.rect, expectedCropRevision: editor.originalRevision })
    if (!currentFormulaCropEditor(editor)) return
    readerLocation.value = { ...readerLocation.value, rect: result.rect || editor.selection.rect }
    if (result.cropRevision !== editor.originalRevision) {
      manualCropRevisions.value = new Map(manualCropRevisions.value).set(editor.cropKey, result.cropRevision)
      const verified = new Set(verifiedFormulaCrops.value)
      verified.delete(JSON.stringify([editor.cropKey, editor.scope.artifactRevision]))
      verifiedFormulaCrops.value = verified
      const updated = new Map(batchResults.value)
      updated.delete(editor.key)
      batchResults.value = updated
      if (reviewFailure.value?.key === editor.key) reviewFailure.value = null
      ++batchResultRefresh.value
    }
    await finishFormulaCrop(editor)
  } catch (error) {
    if (currentFormulaCropEditor(editor)) formulaCropEditor.value = { ...editor, saving: false, error: error?.message || '无法保存裁图范围，请重试。' }
  }
}

async function reloadReviewReport(quiet = false, acceptResult = () => true) {
  const seq = readerSeq, id = reader.value?.id, version = reviewVersion.value
  const selectedPage = blockPage.value, selectedFilter = blockFilter.value
  const result = await ensureExtraction(true, { quiet, reapplyLocation: false, acceptResult })
  if (!result || seq !== readerSeq || !acceptResult()) return false
  const row = list.value.find(item => String(item.id) === String(id))
  if (row && result.status === 'ok' && result.report) {
    Object.assign(row, {
      textStatus: result.status,
      textChars: result.chars ?? row.textChars,
      textError: result.error ?? '',
      extractionCoverage: readerCoverage.value,
    })
  }
  reportSnapshot.value = null
  extractionReportMode.value = version === 'candidate' && result.scanCandidate ? 'candidate' : 'published'
  reviewReloadRequired.value = false
  reviewFailure.value = null
  await nextTick()
  if (seq === readerSeq && acceptResult() && blockFilter.value === selectedFilter) {
    blockPage.value = Math.min(selectedPage, Math.max(1, Math.ceil(matchingExtractionRows.value.length / 20)))
  }
  return true
}

function invalidateReviewMarkdown() {
  flushMarkdownReadingProgress()
  cancelMarkdownLoad()
  readerMarkdown.value = null
  legacyReaderLayout.value = null
}

function loadVisibleReviewMarkdown() {
  if (readerTab.value !== 'text') return
  if (markdownMode.value === 'blocks') ensureBlockView()
  else ensureMarkdown()
}

async function reviewExtractionItem(block, action, edit = {}) {
  const id = reader.value?.id, seq = readerSeq, source = reportExtraction.value
  if (!id || !block?.needsReview || !extractionRows.value.includes(block) || reviewBlocksDisabled.value
      || reviewLockMessage(block) || !['confirm', 'exclude', 'keep-image', 'insert-image'].includes(action)
      || action === 'insert-image' && !visibleReviewEvidence.value.get(block.key)?.insertImageUrl) return
  const operation = { key: block.key, id }
  const rowIndex = visibleExtractionRows.value.indexOf(block)
  const current = () => reviewOperation.value === operation && seq === readerSeq && reader.value?.id === id
  reviewOperation.value = operation
  reviewFailure.value = null
  try {
    await fileApi.reviewExtractionBlock(id, {
      ...edit, action, page: block.page, blockId: block.id, version: reviewVersion.value,
      sourceRevision: source.sourceSha256, artifactRevision: source.artifactRevision,
    })
    if (!current()) return
    invalidateReviewMarkdown()
    const reloaded = await reloadReviewReport(true, current)
    if (!current()) return
    if (!reloaded) {
      reviewReloadRequired.value = true
      return
    }
    loadVisibleReviewMarkdown()
    ElMessage.success({ exclude: '已排除识别结果', 'keep-image': '已保留原图', 'insert-image': '已按图片插入' }[action] || '已保存核对结果')
    await nextTick()
    if (!current() || readerTab.value !== 'extraction') return
    const rows = extractionBlockList.value?.children
    if (rows?.length) rows[Math.min(Math.max(0, rowIndex), rows.length - 1)]?.focus({ preventScroll: true })
  } catch (error) {
    if (current()) reviewFailure.value = { key: block.key, message: error?.message || '未能保存核对结果，请重试。' }
  } finally { if (reviewOperation.value === operation) reviewOperation.value = null }
}

async function recognizeExtractionItem(block, method) {
  const id = reader.value?.id, seq = readerSeq, source = reportExtraction.value, version = reviewVersion.value
  const recognitionKey = visibleReviewEvidence.value.get(block?.key)?.recognitionKey
  if (!id || !recognitionKey || !block.needsReview || !extractionRows.value.includes(block) || reviewBlocksDisabled.value
      || reviewLockMessage(block) || !reviewRecognitionMethods.value.some(option => option.value === method && option.available)) return null
  const operation = { key: block.key, id }
  reviewOperation.value = operation
  reviewFailure.value = null
  try {
    const result = await fileApi.recognizeExtractionBlock(id, {
      page: block.page, blockId: block.id, version, method,
      sourceRevision: source.sourceSha256, artifactRevision: source.artifactRevision,
    })
    if (reviewOperation.value !== operation || seq !== readerSeq || reader.value?.id !== id
        || visibleReviewEvidence.value.get(block.key)?.recognitionKey !== recognitionKey) return null
    return result
  } finally { if (reviewOperation.value === operation) reviewOperation.value = null }
}

const docKind = computed(() => documentKind(reader.value))
const outlineButton = ref(null)
const outlinePanel = ref(null)
const outline = useReaderOutline({
  file: reader, tab: readerTab, kind: docKind, pdf: pdfReader, original: originalDocumentView,
  markdown: readerMarkdown, sections: markdownSections, loading: markdownLoading, loadMarkdown: ensureMarkdown,
  readPdf: options => readPdfIndex(reader.value.id, fileApi.rawUrl(reader.value.id), options),
})

async function toggleOutline() {
  outline.toggle()
  await nextTick()
  if (outline.visible) outlinePanel.value?.focus()
  else outlineButton.value?.focus({ preventScroll: true })
}

async function jumpToOutlineEntry(item) {
  if (readerTab.value === 'text') {
    const artifact = readerMarkdown.value
    markdownMode.value = 'preview'
    await nextTick()
    if (!showMarkdownPreview.value || artifact !== readerMarkdown.value) return false
    return markdownPreview.value?.jumpToOutlineEntry(item)
  }
  const source = docKind.value === 'pdf' ? pdfReader.value : originalDocumentView.value
  return source?.jumpToOutlineEntry(item)
}

const BATCH_STATUS = {
  queued: '等待识别', running: '正在批量识别', stopping: '正在停止',
  finalizing: '正在保存一致的公式',
  completed: '识别完成', partial: '部分识别完成', failed: '识别失败', stopped: '已停止识别',
}
const CLOUD_FORMULA_REVIEW_METHOD = 'cloud_formula_review'
const CLOUD_FORMULA_REVIEW_STATUS = {
  queued: '等待云端核对', running: '正在核对公式', stopping: '正在停止',
  finalizing: '正在保存核对结果', completed: '公式核对完成',
  partial: '公式核对部分完成', failed: '公式核对失败', stopped: '已停止公式核对',
}
const BATCH_ACTIVE = new Set(['queued', 'running', 'stopping', 'finalizing'])
const batchPanelOpen = ref(false)
const batchMethod = ref('')
const batchToggle = ref(null)
const batchSelect = ref(null)
const batchProgress = ref(null)
const batchAction = shallowRef(null)
const batchActionError = ref('')
const batchLoading = ref(false)
const batchStatusError = ref('')
const batchStatusRefresh = ref(0)
const batchJob = shallowRef(null)
const batchReportRefreshing = ref(false)
const batchResults = shallowRef(new Map())
const batchResultError = ref('')
const batchResultRefresh = ref(0)
const batchScope = computed(() => {
  const id = reader.value?.id
  if (!extractionPanelOpened.value || !id || !reviewHasRevision.value || !['pdf', 'image', 'epub'].includes(docKind.value)) return null
  return { id, version: reviewVersion.value, sourceRevision: reportExtraction.value.sourceSha256 }
})
const batchScopeKey = computed(() => batchScope.value ? JSON.stringify(batchScope.value) : '')
const recognizableKeys = computed(() => {
  const epub = docKind.value === 'epub', report = reportExtraction.value
  return new Set(reviewExtractionRows.value.filter(row => bulkPendingKeys.value.has(row.key)
    && (epub ? isRecognizableEpubImageReview(row, report) : batchRecognizableBlock(row))).map(row => row.key))
})
const filteredRecognizableRows = computed(() => filteredPendingRows.value.filter(row => recognizableKeys.value.has(row.key)))
const batchEligible = computed(() => !!batchScope.value && filteredRecognizableRows.value.length > 0)
const blockReference = row => ({ page: row.page, blockId: row.id })
const hasPendingFormulaBlocks = computed(() => reviewExtractionRows.value.some(block => block.type === 'formula'))
const cloudFormulaEligibleCount = computed(() => batchScope.value ? reviewExtractionRows.value.filter(cloudFormulaReviewableBlock).length : 0)
const cloudFormulaCapability = computed(() => extractionCaps.value?.cloudFormulaReview)
const cloudFormulaTarget = computed(() => [cloudFormulaCapability.value?.profile, cloudFormulaCapability.value?.model]
  .filter(Boolean).join(' / ') || '设置中的云端多模态模型')
const cloudFormulaAvailable = computed(() => !capsError.value && !capsLoading.value && cloudFormulaCapability.value?.available === true)
const cloudFormulaReviewHelp = '一致时自动确认。复杂公式另附渲染图，有差异时最多重试 2 次，可能增加费用。修正结果由你确认。'
const automaticFormulaReviewHelp = computed(() => cloudFormulaAvailable.value
  ? `整份扫描完成后，将待核对公式的原文裁图和现有 LaTeX 发给 ${cloudFormulaTarget.value} 自动核对。${cloudFormulaReviewHelp}`
  : `配置支持图片输入的云端模型后，整份扫描完成时会将待核对公式的原文裁图和现有 LaTeX 发给该模型自动核对。${cloudFormulaReviewHelp}`)
const automaticFormulaHint = computed(() => {
  const id = reader.value?.id
  if (!id) return null
  const hint = readerPageJob.value?.formulaReview
  if (!hint?.id || !['candidate', 'published'].includes(hint.version) || !isReviewRevision(hint.sourceRevision)
      || !isReviewRevision(hint.artifactRevision)) return null
  return hint
})
const automaticFormulaScope = computed(() => {
  const hint = automaticFormulaHint.value
  return hint && { id: reader.value.id, version: hint.version, sourceRevision: hint.sourceRevision }
})
const automaticFormulaScopeKey = computed(() => automaticFormulaScope.value ? JSON.stringify(automaticFormulaScope.value) : '')
const detachedFormulaJob = shallowRef(null)
const detachedFormulaError = ref('')
const automaticFormulaInBatchScope = computed(() => !!automaticFormulaScopeKey.value && automaticFormulaScopeKey.value === batchScopeKey.value)
const automaticFormulaJob = computed(() => {
  const hint = automaticFormulaHint.value
  if (!hint) return null
  if (!automaticFormulaInBatchScope.value) return detachedFormulaJob.value
  return batchJob.value?.id === hint.id ? batchJob.value : batchLoading.value ? hint : null
})
const showAutomaticFormulaProgress = computed(() => !!automaticFormulaJob.value
  && (readerTab.value !== 'extraction' || !automaticFormulaInBatchScope.value))
const batchActive = computed(() => BATCH_ACTIVE.has(batchJob.value?.status))
const batchCanStop = computed(() => ['queued', 'running'].includes(batchJob.value?.status) && !batchAction.value)
const cloudFormulaJob = computed(() => batchJob.value?.method === CLOUD_FORMULA_REVIEW_METHOD)
const batchStatusLabel = computed(() => cloudFormulaJob.value
  ? CLOUD_FORMULA_REVIEW_STATUS[batchJob.value?.status] || '云端核对公式'
  : BATCH_STATUS[batchJob.value?.status] || '批量识别')
const batchMethods = computed(() => docKind.value === 'epub' ? imageRecognitionMethods.value : reviewRecognitionMethods.value)
const batchMethodLabel = computed(() => batchMethods.value.find(method => method.value === batchJob.value?.method)?.label)
const batchMethodAvailable = computed(() => batchMethods.value.some(method => method.value === batchMethod.value && method.available))
const batchStartAvailable = computed(() => !reviewBlocksDisabled.value && !extractionError.value
  && !publishingScan.value && !batchLoading.value && !batchStatusError.value)
const canStartBatch = computed(() => batchEligible.value && batchStartAvailable.value)
const canStartCloudFormulaReview = computed(() => cloudFormulaEligibleCount.value > 0
  && cloudFormulaAvailable.value && batchStartAvailable.value)

function validReviewBlockId(block) {
  return Number.isSafeInteger(block.page) && block.page > 0
    && typeof block.id === 'string' && !!block.id.trim() && block.id.length <= 250 && !/[\x00-\x1f\x7f-\x9f]/.test(block.id)
}

function hasReviewBlockIdentity(block) { return validReviewBlockId(block) && !reviewLockMessage(block) }

function hasReviewPageIdentity(block) {
  const unit = docKind.value === 'pdf' ? 'pt' : 'px'
  return (docKind.value === 'pdf' || docKind.value === 'image') && block.coordinateUnit === unit && hasReviewBlockIdentity(block)
}

function batchRecognizableBlock(block) {
  return hasReviewPageIdentity(block) && (block.type === 'formula' && verifiedFormulaCrops.value.has(formulaEvidenceProofKey(block))
    || !!sourceRegionStyle(block) && block.rect[0] >= 0 && block.rect[1] >= 0 && block.rect[2] <= block.width && block.rect[3] <= block.height)
}

function cloudFormulaReviewableBlock(block) {
  return block.type === 'formula' && typeof block.latex === 'string' && !!block.latex.trim() && !/[?？]/.test(block.latex)
    && batchRecognizableBlock(block)
}

function batchReviewBusyFor(row) {
  const id = String(row?.id)
  return !!row && (id === String(batchScope.value?.id) && (batchActive.value || !!batchAction.value || batchReportRefreshing.value)
    || id === String(automaticFormulaScope.value?.id) && BATCH_ACTIVE.has(automaticFormulaJob.value?.status))
}

watch([batchScopeKey, batchStatusRefresh, () => automaticFormulaInBatchScope.value ? automaticFormulaHint.value.id : null],
  ([key], previous, onCleanup) => {
  let timer
  let current = true
  onCleanup(() => { current = false; clearTimeout(timer) })
  if (key !== previous?.[0]) {
    batchJob.value = null
    batchAction.value = null
    batchPanelOpen.value = false
    batchMethod.value = ''
    batchActionError.value = ''
  }
  batchStatusError.value = ''
  batchLoading.value = !!key && !batchJob.value
  if (!key) return
  const { id, ...scope } = batchScope.value

  async function poll() {
    if (batchAction.value) return
    try {
      const job = await fileApi.blockRecognitionJob(id, scope)
      if (!current || batchAction.value) return
      batchJob.value = job
      batchStatusError.value = ''
    } catch (error) {
      if (current && !batchAction.value) batchStatusError.value = error?.message || '无法读取批量任务进度。'
    } finally {
      if (current && !batchAction.value) {
        batchLoading.value = false
        if (batchActive.value) timer = setTimeout(poll, 1600)
      }
    }
  }

  void poll()
}, { immediate: true, flush: 'sync' })

watch([() => !automaticFormulaInBatchScope.value ? automaticFormulaHint.value?.id : null, automaticFormulaScopeKey, batchStatusRefresh],
  ([jobId], previous, onCleanup) => {
    let timer, current = true
    onCleanup(() => { current = false; clearTimeout(timer) })
    detachedFormulaError.value = ''
    if (!jobId) { detachedFormulaJob.value = null; return }
    if (jobId !== previous?.[0] || automaticFormulaScopeKey.value !== previous?.[1]) {
      detachedFormulaJob.value = automaticFormulaHint.value
    }
    const { id, ...scope } = automaticFormulaScope.value
    async function poll() {
      try {
        const job = await fileApi.blockRecognitionJob(id, scope)
        if (!current) return
        detachedFormulaJob.value = job?.id === jobId ? job : null
        detachedFormulaError.value = ''
      } catch (error) {
        if (current) detachedFormulaError.value = error?.message || '无法读取自动核对进度。'
      } finally {
        if (current && BATCH_ACTIVE.has(detachedFormulaJob.value?.status)) timer = setTimeout(poll, 1600)
      }
    }
    void poll()
  }, { flush: 'sync' })

let lastAutomaticFormulaMarkdownRefresh = ''
watch([() => automaticFormulaJob.value?.id, () => automaticFormulaJob.value?.status,
  () => readerMarkdown.value?.artifactRevision], () => {
  const job = automaticFormulaJob.value
  if (!job || automaticFormulaInBatchScope.value || readerTab.value !== 'text' || BATCH_ACTIVE.has(job.status) || !job.confirmed
      || !isReviewRevision(job.resultingArtifactRevision) || job.resultingArtifactRevision === job.artifactRevision
      || readerMarkdown.value?.selectedVersion !== job.version || readerMarkdown.value?.sourceSha256 !== job.sourceRevision
      || readerMarkdown.value?.artifactRevision !== job.artifactRevision) return
  const key = JSON.stringify([readerSeq, job.id, job.resultingArtifactRevision])
  if (key === lastAutomaticFormulaMarkdownRefresh) return
  lastAutomaticFormulaMarkdownRefresh = key
  invalidateReviewMarkdown()
  loadVisibleReviewMarkdown()
})

async function openAutomaticFormulaReview() {
  const scopeKey = automaticFormulaScopeKey.value, scope = automaticFormulaScope.value
  if (!scope) return
  switchReaderTab('extraction')
  await ensureExtraction()
  if (scopeKey !== automaticFormulaScopeKey.value) return
  const artifact = scope.version === 'candidate' ? scanCandidate.value : readerExtraction.value
  if (artifact?.sourceSha256 === scope.sourceRevision && reviewVersion.value !== scope.version) selectExtractionReport(scope.version)
}

watch([batchScopeKey, () => batchJob.value?.id, () => batchJob.value?.status, () => batchJob.value?.resultingArtifactRevision],
  async ([key], _, onCleanup) => {
    const job = batchJob.value, scope = batchScope.value
    if (!scope || !job || batchActive.value || !job.confirmed
        || job.version !== scope.version || job.sourceRevision !== scope.sourceRevision
        || !isReviewRevision(job.resultingArtifactRevision) || job.resultingArtifactRevision === job.artifactRevision
        || job.artifactRevision !== reportExtraction.value?.artifactRevision) return
    let current = true
    const stillCurrent = () => current && key === batchScopeKey.value && job.id === batchJob.value?.id
    onCleanup(() => { current = false; batchReportRefreshing.value = false })
    batchReportRefreshing.value = true
    try {
      const reloaded = await reloadReviewReport(true, stillCurrent)
      if (!stillCurrent()) return
      if (!reloaded || reportExtraction.value?.artifactRevision === job.artifactRevision) reviewReloadRequired.value = true
      invalidateReviewMarkdown()
      loadVisibleReviewMarkdown()
    } finally {
      if (stillCurrent()) batchReportRefreshing.value = false
    }
  })

const batchResultQuery = computed(() => {
  const job = batchJob.value
  if (!batchScope.value || readerTab.value !== 'extraction' || !job || batchReportRefreshing.value || reviewReloadRequired.value) return null
  const { id, ...scope } = batchScope.value
  const artifactRevision = reportExtraction.value.artifactRevision
  const blocks = visibleExtractionRows.value.filter(block => recognizableKeys.value.has(block.key)).map(blockReference)
  if (!blocks.length) return null
  const identity = JSON.stringify([id, scope, artifactRevision, job.id, job.method, blocks])
  return { id, params: { ...scope, artifactRevision, blocks }, identity, progress: job.done }
})
watch([
  () => batchResultQuery.value?.identity, () => batchResultQuery.value?.progress, batchResultRefresh,
], async ([identity], previous, onCleanup) => {
  if (identity !== previous?.[0]) batchResults.value = new Map()
  batchResultError.value = ''
  if (!identity) return
  let current = true
  onCleanup(() => { current = false })
  const { id, params } = batchResultQuery.value
  try {
    const items = await fileApi.blockRecognitionResults(id, params)
    if (current) batchResults.value = new Map(items.map(item => [`${item.page}:${item.blockId}`, item]))
  } catch (error) {
    if (current) batchResultError.value = error?.message || '无法读取本页的批量处理结果。'
  }
})

async function toggleBatchOptions() {
  if (!canStartBatch.value) return
  batchPanelOpen.value = !batchPanelOpen.value
  batchActionError.value = ''
  if (batchPanelOpen.value) {
    await nextTick()
    batchSelect.value?.focus()
  }
}

async function cancelBatchOptions() {
  batchPanelOpen.value = false
  batchActionError.value = ''
  await nextTick()
  batchToggle.value?.$el.focus()
}

async function controlBatchRecognition(action, block = null) {
  const cloudReview = action === 'cloud-formula-review'
  if (cloudReview ? !canStartCloudFormulaReview.value : action === 'start'
    ? !canStartBatch.value || !batchMethodAvailable.value : action !== 'stop' || !batchCanStop.value) return
  if (block && (!cloudReview || readerTab.value !== 'extraction' || !visibleExtractionRows.value.includes(block)
      || !block.needsReview || !cloudFormulaReviewableBlock(block))) return
  const { id, ...scope } = batchScope.value
  const request = { action }
  batchAction.value = request
  batchActionError.value = ''
  try {
    const job = cloudReview ? await fileApi.startCloudFormulaReviewJob(id, {
      ...scope, artifactRevision: reportExtraction.value.artifactRevision,
      ...(block && { page: block.page, blockId: block.id }),
    })
      : action === 'start' ? await fileApi.startBlockRecognitionJob(id, {
        ...scope, artifactRevision: reportExtraction.value.artifactRevision, method: batchMethod.value,
        blocks: filteredRecognizableRows.value.map(blockReference),
      })
      : await fileApi.stopBlockRecognitionJob(id, scope)
    if (batchAction.value !== request) return
    batchJob.value = job
    if (action !== 'stop') {
      batchPanelOpen.value = false
      if (cloudReview && !block) blockFilter.value = 'rejected'
    }
    await nextTick()
    if (batchAction.value === request && readerTab.value === 'extraction') batchProgress.value?.focus({ preventScroll: true })
  } catch (error) {
    if (batchAction.value === request) batchActionError.value = error?.message
      || (cloudReview ? '无法开始云端公式核对，请重试。' : '批量任务操作失败，请重试。')
  } finally {
    if (batchAction.value === request) {
      batchAction.value = null
      ++batchStatusRefresh.value
    }
  }
}

const bulkConfirmSelection = computed(() => {
  const id = reader.value?.id, report = reportExtraction.value
  if (!id || readerTab.value !== 'extraction' || !reviewHasRevision.value || !filteredPendingRows.value.length) return null
  const body = { version: reviewVersion.value, sourceRevision: report.sourceSha256, artifactRevision: report.artifactRevision,
    blocks: filteredPendingRows.value.map(blockReference),
    ...(batchJob.value?.explicitSelection && { recognitionJobId: batchJob.value.id }) }
  return { id, body, key: JSON.stringify([id, body]) }
})
const bulkCheckError = ref('')
const bulkCheck = shallowRef(null)
const bulkCheckRefresh = ref(0)
const bulkNotice = shallowRef(null)
const bulkFailure = ref('')
const bulkCheckCache = new Map()
const bulkConfirmReady = computed(() => batchStartAvailable.value && !invalidResultRange.value
  && !!bulkConfirmSelection.value && bulkCheck.value?.key === bulkConfirmSelection.value.key && bulkCheck.value.confirmable > 0)

function skippedReasons(skipped = []) {
  const counts = new Map()
  for (const item of skipped) {
    const reason = item.reason || '需单项核对'
    counts.set(reason, (counts.get(reason) || 0) + 1)
  }
  return Array.from(counts, ([reason, count]) => ({ reason, count }))
}

function verifiedBulkPreview(key, body, result) {
  if (result.version !== body.version || result.artifactRevision !== body.artifactRevision)
    throw new Error('核对版本已变化，请刷新范围。')
  const invalid = '无法核实可确认的内容块，请刷新范围。'
  if (!Array.isArray(result.skipped) || !Number.isSafeInteger(result.confirmable) || !Number.isSafeInteger(result.recognized)
      || result.recognized < 0 || result.recognized > result.confirmable) throw new Error(invalid)
  const identity = ref => JSON.stringify([ref.page, ref.blockId])
  const skipped = new Set(result.skipped.map(identity))
  const blocks = body.blocks.filter(ref => !skipped.has(identity(ref)))
  if (blocks.length !== result.confirmable || blocks.length + skipped.size !== body.blocks.length
      || skipped.size !== result.skipped.length) throw new Error(invalid)
  return { key, blocks, confirmable: blocks.length, recognized: result.recognized, skipped: result.skipped, reasons: skippedReasons(result.skipped) }
}
watch([() => reader.value?.id, reviewVersion], () => {
  bulkNotice.value = null
  bulkFailure.value = ''
  bulkCheckCache.clear()
})
watch([() => bulkConfirmSelection.value?.key, batchStartAvailable, bulkCheckRefresh],
  ([key, available, refresh], previous, onCleanup) => {
    bulkCheck.value = null
    bulkCheckError.value = ''
    if (key !== previous?.[0]) bulkFailure.value = ''
    if (!key || !available) return
    if (bulkCheckCache.has(key) && refresh === previous?.[2]) {
      bulkCheck.value = bulkCheckCache.get(key)
      return
    }
    const { id, body } = bulkConfirmSelection.value
    const controller = new AbortController()
    const timer = setTimeout(async () => {
      try {
        const result = await fileApi.confirmExtractionBlocks(id, { ...body, dryRun: true }, controller.signal)
        if (controller.signal.aborted || key !== bulkConfirmSelection.value?.key) return
        const check = verifiedBulkPreview(key, body, result)
        if (bulkCheckCache.size >= 8) bulkCheckCache.delete(bulkCheckCache.keys().next().value)
        bulkCheckCache.set(key, check)
        bulkCheck.value = check
      } catch (failure) {
        if (!controller.signal.aborted) bulkCheckError.value = failure?.message || '无法核验批量确认范围。'
      }
    }, 220)
    onCleanup(() => { clearTimeout(timer); controller.abort() })
  }, { immediate: true })

async function refreshBulkSelection() {
  const seq = readerSeq
  bulkCheckCache.clear()
  await reloadReviewReport(true, () => seq === readerSeq)
  if (seq === readerSeq) ++bulkCheckRefresh.value
}
async function confirmFilteredResults() {
  if (!bulkConfirmReady.value) return
  const { id, body } = bulkConfirmSelection.value, seq = readerSeq
  const check = bulkCheck.value
  const operation = { type: 'bulk-confirm', id }
  const current = () => reviewOperation.value === operation && seq === readerSeq && reader.value?.id === id
  bulkNotice.value = null
  bulkFailure.value = ''
  reviewOperation.value = operation
  try {
    const result = await fileApi.confirmExtractionBlocks(id, { ...body, blocks: check.blocks })
    if (!current()) return
    const skipped = [...check.skipped, ...(result.skipped || [])]
    bulkNotice.value = { confirmed: result.confirmed, recognized: result.recognized, skipped: skipped.length, reasons: skippedReasons(skipped) }
    if (result.confirmed > 0) {
      invalidateReviewMarkdown()
      const reloaded = await reloadReviewReport(true, current)
      if (!current()) return
      if (!reloaded) reviewReloadRequired.value = true
      else loadVisibleReviewMarkdown()
    }
  } catch (failure) {
    if (current()) bulkFailure.value = failure?.message || '批量确认未完成，请刷新范围后重试。'
  } finally {
    if (current()) {
      bulkCheckCache.clear()
      ++bulkCheckRefresh.value
      reviewOperation.value = null
    }
  }
}

const imageOriginalSource = computed(() => {
  if (!reader.value) return ''
  const extraction = formulaCropEditor.value?.source() || locatedFormulaReport(readerLocation.value) || reportExtraction.value
  const validRevision = normalizeSourceLocation({ page: 1, sourceRevision: extraction?.sourceSha256 })?.sourceRevision
  if (validRevision && extraction.pages?.length) {
    const page = Number(readerLocation.value?.page) || 1
    return fileApi.extractionPageImageUrl(reader.value.id, extraction.pages.some(item => Number(item.page) === page) ? page : 1, validRevision)
  }
  return fileApi.rawUrl(reader.value.id)
})
const readerSourceHref = computed(() => !reader.value ? '' : ['pdf', 'word', 'markdown', 'image', 'epub'].includes(docKind.value)
  ? `/files?read=${encodeURIComponent(reader.value.id)}${sourceLocationQuery({ sourceLocations: [requestedLocation.value] })}`
  : fileApi.rawUrl(reader.value.id))
watch(imageOriginalSource, () => { imageLoadedSource.value = ''; imageLoadError.value = '' }, { flush: 'sync' })
async function onImageLoad(event) {
  const source = event.target.getAttribute('src')
  if (new URL(source, window.location.href).href === event.target.currentSrc) {
    imageLoadedSource.value = source
    imageLoadError.value = ''
    await nextTick()
    if (document.activeElement === imageOriginalRoot.value) imageRegion.value?.scrollIntoView({ block: 'center', inline: 'nearest' })
  }
}
const transCaps = ref({ maxChars: 4000, profile: '', model: '' })

/**
 * 把正文切成"可翻译的小段"。
 *
 * 两级策略，因为正文来源不同：
 *   ① Markdown/文本类有空行 → 直接按空行切，语义上就是自然段；
 *   ② **PDF 抽出来的正文没有空行**（PDFBox 每行一个 \n），按空行切会得到一整段几万字，
 *      超过单段上限后译按钮直接不可点（实测：8.8 万字的论文变成"1 段"，点了没反应）。
 *      这种情况按行累积到约 1500 字切一段 —— 只是**物理切分**，不是真实段落划分，
 *      但对"逐段翻译"来说够用。
 */
function splitParas(text) {
  const t = text || ''
  if (!t.trim()) return []
  const byBlank = t.split(/\n\s*\n/).map((x) => x.trim()).filter((x) => x.length > 0)
  if (byBlank.length > 1) return byBlank
  const out = []
  let buf = ''
  for (const line of t.split('\n')) {
    if (buf && (buf.length + line.length) > 1500) {
      out.push(buf.trim())
      buf = ''
    }
    buf += line + '\n'
  }
  if (buf.trim()) out.push(buf.trim())
  return out.filter((x) => x.length > 0)
}

const paragraphs = computed(() =>
  splitParas(markdownSectionSource.value || readerText.value).map((p, i) => ({ key: i, text: p })))

async function openReader(row, location = null, requestedTab = null) {
  if (isExplorerFolder(row)) return
  if (workspace && !props.readerSession) return workspace.openFile(row, requestedTab)
  if (props.readerSession) emit('reader-title', row.originName || '未命名资料')
  clearResultFilters()
  clearFormulaCropEditor()
  manualCropRevisions.value = new Map()
  verifiedFormulaCrops.value = new Set()
  flushMarkdownReadingProgress()
  readRoute.cancel()
  const seq = ++readerSeq
  readerMarkdown.value = null
  reader.value = row
  cleaningMethodOverride.value = null
  scanResetError.value = ''
  extractionReportMode.value = 'published'
  extractionViewInitialized = false
  reportSnapshot.value = null
  reviewOperation.value = null
  reviewFailure.value = null
  reviewReloadRequired.value = false
  extractionPanelOpened.value = false
  readerText.value = ''
  markdownVersion.value = location ? 'published' : 'latest'
  markdownSectionPage.value = 1
  markdownPreviewOpened.value = false
  blockViewOpened.value = false
  cancelMarkdownLoad()
  publicationError.value = ''
  resetPublicationRecovery()
  markdownMode.value = 'preview'
  readerStatus.value = row.textStatus || ''
  readerError.value = row.textError || ''
  legacyReaderLayout.value = null
  layoutLoading.value = false
  layoutRequest = null
  transCaps.value = { maxChars: 4000, profile: '', model: '' }
  readerLoading.value = false
  readerTextRequest = null
  readerExtraction.value = null
  extractionLoading.value = false
  extractionRequest = null
  extractionError.value = ''
  blockFilter.value = 'indexed'
  readerLocation.value = location ? { ...location, rect: null } : null
  requestedLocation.value = location
  locationMessage.value = ''
  const linkedMedia = extractionTasksFromRoute(route.query).media
  const openMedia = linkedMedia && String(linkedMedia.fileId) === String(row.id)
  const tab = requestedTab || (location ? 'doc' : openMedia ? 'text' : lastReadingTab(row.id))
  originalOpened.value = tab === 'doc'
  markdownPreviewOpened.value = tab === 'text'
  extractionPanelOpened.value = tab === 'extraction'
  switchReaderTab(tab)
  saveReadingTab(row.id, tab)
  loadExtractionCaps()
  if (location?.rect || location?.blockId) ensureExtraction()
  fileApi.translateCaps().then((c) => {
    if (seq === readerSeq) transCaps.value = c || {}
  }).catch(() => {})
}

function closeReader() {
  cancelMarkdownLoad()
  clearFormulaCropEditor()
  flushMarkdownReadingProgress()
  readRoute.cancel()
  ++readerSeq
  reader.value = null
  resetPublicationRecovery()
  reviewOperation.value = null
  reviewFailure.value = null
  reviewReloadRequired.value = false
  extractionPanelOpened.value = false
}

function openReaderTab(row, tab) {
  openReader(row, null, tab)
}

function rememberPdfState(id, { page, scale, mode }) {
  const position = { readPage: page, readScale: scale, readMode: mode }
  const row = list.value.find(item => item.id === id)
  if (row) Object.assign(row, position)
  if (reader.value?.id === id) {
    Object.assign(reader.value, position)
    // A refresh can outrun the PDF reader's debounced server save.
    if (props.readerSession) emit('reader-position', position)
  }
}

async function copyReaderText() {
  try {
    await navigator.clipboard.writeText(readerMarkdown.value?.markdown || readerText.value || '')
    ElMessage.success('已复制正文')
  } catch (e) {
    ElMessage.error('复制失败，请手动选择')
  }
}

const skippedTextHint = '此前因文件大小限制跳过，可从「⋯」菜单进入「数据清洗」重试。'

function skippedHint(error) {
  return error && error !== '文件超过 20MB，未抽取正文' ? error : skippedTextHint
}

/** 抽不出正文时的人话解释（不同状态的应对方式不同） */
function statusHint() {
  const s = readerStatus.value
  if (s === 'ok') return ''
  if (s === 'empty') return '未识别到文字。扫描版 PDF 和图片可在「数据清洗」选择识别方式，也可手工补充「说明」。'
  if (s === 'unsupported') return '这个格式不支持清洗。可从「原文」打开，或填写「说明」用于检索。'
  if (s === 'skipped') return skippedHint(readerError.value)
  if (s === 'failed') return '清洗失败：' + (readerError.value || '未知原因')
  if (s === 'pending') return '清洗中，稍后重新打开即可。'
  return '尚未清洗。'
}
async function onDownload(row) {
  if (isExplorerFolder(row)) return
  const resp = await fileApi.download(row.id)
  saveBlob(resp.data, row.originName)
  ElMessage.success('已开始下载')
}

async function onDelete(row) {
  if (isExplorerFolder(row)) return
  await ElMessageBox.confirm(`确定删除资料「${row.originName}」吗？删除后不可恢复。`, '提示', { type: 'warning' })
  await fileApi.remove(row.id)
  workspace?.forgetFile(row.id)
  ElMessage.success('已删除')
  await refreshCollection()
}

function coveredPages(coverage) {
  return coverage?.completedPages
}

function hasMissingExtractionPages(coverage) {
  const done = coveredPages(coverage)
  return Number.isInteger(done) && done >= 0 && Number.isInteger(coverage?.totalPages) && done < coverage.totalPages
}

function fileExtension(row) { return String(row?.ext || '').replace(/^\./, '').toLowerCase() }

function supportsPagedExtraction(row) { return structureFormats.has(fileExtension(row)) }

function isPdfExtraction(row) {
  return fileExtension(row) === 'pdf'
}

function extractionBodyLimited(row, coverage) {
  return hasExtractionLimit(coverage, 'document_capacity') && coverage.canResumeCharacterLimit !== true
    || hasExtractionLimit(coverage, 'page_pixels') && !isPdfExtraction(row) && coverage.totalPages === 1
}

function canContinueExtraction(row, coverage = pendingScanCoverage(row) || row?.extractionCoverage, method = extractionMethod(row)) {
  const supported = method === 'deepseek_ocr' ? isPdfExtraction(row) : supportsPagedExtraction(row)
  return supported && hasMissingExtractionPages(coverage) && !extractionBodyLimited(row, coverage)
}

function extractionMethod(source) {
  const version = source?.pendingUpgrade
    ? source.scanCandidate?.pipelineVersion ?? source.scanProgress?.pipelineVersion
    : source?.pipelineVersion ?? source?.extractionCoverage?.pipelineVersion
  return cleaningMethodForPipeline(version)
}

function cleaningMethodForPipeline(version) {
  if (version === MULTIMODAL_PIPELINE) return 'vision'
  if (version === DEEPSEEK_OCR_PIPELINE) return 'deepseek_ocr'
  return 'ocr'
}

function extractionActionLabel(row, coverage = pendingScanCoverage(row) || row?.extractionCoverage) {
  return canContinueExtraction(row, coverage) ? '继续清洗' : '重新清洗'
}

function isPartialExtraction(coverage) {
  return coverage?.partial === true || coverage?.truncated === true || hasMissingExtractionPages(coverage)
}

function extractionGuidance(row, coverage) {
  if (hasExtractionLimit(coverage, 'document_capacity') && coverage.canResumeCharacterLimit !== true)
    return '可按章节拆分资料后再清洗。'
  if (hasExtractionLimit(coverage, 'page_pixels') && !isPdfExtraction(row)) {
    return canContinueExtraction(row, coverage)
      ? '可继续清洗其他页，超限页可缩小或分割原图后再清洗。'
      : '可缩小或分割原图后再清洗。'
  }
  if (canContinueExtraction(row, coverage)) {
    return hasExtractionLimit(coverage, 'page_pixels')
      ? '可继续清洗，系统会按页尺寸调整渲染。'
      : '可继续清洗剩余页。'
  }
  if (hasExtractionLimit(coverage, 'media_limit')) return '可在待核对列表中查看剩余的公式与图片。'
  return ''
}

function canOpenUnpublishedCleaning(row) {
  const scan = pendingScanCoverage(row)
  return !!scan && !hasMissingExtractionPages(scan) && !isReextracting(row) && !isStructuring(row)
}

function textHint(row) {
  const progress = rowPageProgress(row)
  if (progress) return [progress.pages, progress.detail].filter(Boolean).join(' · ')
  if (row.textStatus === 'skipped') return skippedHint(row.textError)
  const coverage = row.extractionCoverage
  const scan = pendingScanCoverage(row)
  if (scan) {
    const candidate = extractionPageProgress({ status: 'partial', pendingUpgrade: true, scanProgress: row.scanProgress })
    const published = Number.isInteger(coverage?.completedPages) && coverage.totalPages > 0
      ? `原有正文可用 ${NUM.format(coverage.completedPages)} / ${NUM.format(coverage.totalPages)} 页。` : '原有可用正文仍保留。'
    const next = canContinueExtraction(row)
      ? '可继续清洗，新结果通过检查后才替换。'
      : '新清洗结果尚未发布，请在「结构化 MD」查看发布条件。'
    return [candidate.pages, published, next].filter(Boolean).join(' ')
  }
  if (row.textStatus !== 'ok' || coverage && !isPartialExtraction(coverage)) return row.textError
  const count = `已收录 ${NUM.format(row.textChars || 0)} 字。`
  const pages = hasMissingExtractionPages(coverage)
    ? `可用 ${NUM.format(coveredPages(coverage))} / ${NUM.format(coverage.totalPages)} 页。`
    : ''
  const [primary] = extractionLimitHints(coverage)
  const detail = primary ? `${primary.text}。` : coverage ? '部分内容待核对。' : '覆盖范围待核对。'
  const next = extractionGuidance(row, coverage) || '请查看清洗报告。'
  return count + pages + detail + (row.textError || '') + next
}

/** 区分清洗状态、覆盖范围和已收录字数。 */
function textLabel(row) {
  if (!row) return ''
  if (isReextracting(row) || isStructuring(row)) {
    const progress = rowPageProgress(row)
    const job = pageJobs.value[String(row.id)]
    if (extractionTaskPaused(job) || job?.status === 'pausing') return [extractionTaskLabel(job), progress?.pages].filter(Boolean).join(' · ')
    return progress?.pages || '正在清洗'
  }
  const scan = pendingScanCoverage(row)
  if (scan) return hasMissingExtractionPages(scan)
    ? `清洗待继续 ${NUM.format(scan.completedPages)}/${NUM.format(scan.totalPages)} 页`
    : '清洗未发布'
  switch (row.textStatus) {
    case 'ok': {
      const coverage = row.extractionCoverage
      if (hasMissingExtractionPages(coverage)) return `部分完成 ${NUM.format(coveredPages(coverage))}/${NUM.format(coverage.totalPages)} 页`
      if (isPartialExtraction(coverage)) return '部分完成'
      return `已收录 ${NUM.format(row.textChars || 0)} 字`
    }
    case 'empty':
      return '无文字'
    case 'unsupported':
      return '不支持'
    case 'skipped':
      return skippedHint(row.textError) === skippedTextHint ? '待清洗' : '已跳过'
    case 'failed':
      return '清洗失败'
    default:
      return '待清洗'
  }
}

function textTagType(row) {
  if (isReextracting(row) || isStructuring(row)) return 'info'
  if (pendingScanCoverage(row)) return 'warning'
  if (row.textStatus === 'ok') {
    if (isPartialExtraction(row.extractionCoverage)) return 'warning'
    return row.extractionCoverage ? 'success' : 'info'
  }
  if (row.textStatus === 'failed') return 'danger'
  if (row.textStatus === 'empty' || row.textStatus === 'unsupported' || row.textStatus === 'skipped') return 'info'
  return 'warning'
}

/** 手填说明：抽不出正文的资料（扫描件/图片/压缩包）就靠它参与检索 */
async function onEditSummary(row) {
  if (isExplorerFolder(row)) return
  const { value } = await ElMessageBox.prompt(
    '写几句说明。抽不出正文的资料（扫描版 PDF / 图片 / 压缩包）就靠它进知识库检索。',
    '资料说明',
    {
      inputValue: row.summary || '',
      inputType: 'textarea',
      inputPlaceholder: '这份资料讲了什么、要点是什么…',
      confirmButtonText: '保存',
    },
  )
  await fileApi.updateSummary(row.id, value || '')
  ElMessage.success('已保存说明')
  load()
}

/** 改文件名：只改基名（扩展名不许改 —— 抽正文按扩展名选解析器，改了会解析错） */
async function onRename(row) {
  if (isExplorerFolder(row)) return
  const ext = row.ext ? `.${row.ext}` : ''
  const base = ext && String(row.originName || '').toLowerCase().endsWith(ext.toLowerCase())
    ? row.originName.slice(0, -ext.length)
    : (row.originName || '')
  const { value } = await ElMessageBox.prompt(
    `改个名字（扩展名 ${ext || '（无）'} 不能改：抽正文是按扩展名选解析器的）。`,
    '重命名资料',
    {
      inputValue: base,
      inputPlaceholder: '新的文件名（不含扩展名）',
      confirmButtonText: '保存',
      inputValidator: (v) => (String(v || '').trim() ? true : '文件名不能为空'),
    },
  )
  const next = `${String(value).trim()}${ext}`
  if (next === row.originName) return
  await fileApi.rename(row.id, next)
  ElMessage.success(`已改名为「${next}」`)
  load()
}

function isReextracting(row) {
  if (!row || isExplorerFolder(row)) return false
  const id = String(row.id)
  const job = pageJobs.value[id]
  return pageJobStarts.value[id] === 'extraction' || job?.kind === 'extraction' && (!extractionTaskFinished(job) || pageJobRefreshing.value.has(id))
}

function isReextractingInBackground(row) {
  return isReextracting(row) && !extractionTaskPaused(pageJobs.value[String(row.id)])
}

function isStructuring(row) {
  if (!row || isExplorerFolder(row)) return false
  const id = String(row.id)
  const job = pageJobs.value[id]
  return pageJobStarts.value[id] === 'structure' || job?.kind === 'structure' && (!extractionTaskFinished(job) || pageJobRefreshing.value.has(id))
}

function isProcessingMedia(row) {
  if (!row || isExplorerFolder(row)) return false
  const id = String(row.id)
  const job = mediaJobs.value[id]
  return id === mediaStartingId.value || !!job && !extractionTaskFinished(job)
}

function rowPageProgress(row) {
  if (isReextracting(row) || isStructuring(row)) return extractionPageProgress(pageJobs.value[String(row.id)])
  return null
}

function canStartExtraction(row) {
  return !isReextracting(row) && !isStructuring(row) && !isProcessingMedia(row)
    && (!reviewOperation.value || String(reviewOperation.value.id) !== String(row?.id)) && !batchReviewBusyFor(row)
}

async function runReaderCleaning() {
  if (readerCleaningDisabled.value || readerBodyLimited.value && !cleanEpubImages.value) return
  if (cleanEpubImages.value) return processReaderMedia()
  await onReextract(reader.value, readerCleaningMethod.value)
}

async function onReextract(row, method) {
  if (!row || isExplorerFolder(row) || !canStartExtraction(row)) return
  const id = String(row.id)
  const isCurrent = String(reader.value?.id) === id
  const coverage = isCurrent ? readerActionCoverage.value : pendingScanCoverage(row) || row.extractionCoverage
  if (extractionBodyLimited(row, coverage)) return
  const previousMethod = extractionMethod(isCurrent ? readerExtraction.value ?? row : row)
  const canContinue = canContinueExtraction(row, coverage, previousMethod)
  // A cloud recognition job always requires an explicit action in the cleaning panel.
  if (!method && (previousMethod === 'deepseek_ocr' || canContinue && previousMethod === 'vision')) {
    if (isCurrent) switchReaderTab('extraction')
    else openReaderTab(row, 'extraction')
    return
  }
  const resume = canContinue && (!method || method === previousMethod)
  const options = method ? { resume, method, ...(!resume && { force: true }) } : { resume }
  pageJobStarts.value[id] = 'extraction'
  clearPageJob(id)
  try {
    const job = { resume, method, ...await fileApi.startExtraction(row.id, options), fileId: id }
    watchPageJob('extraction', job)
  } catch (error) { ElMessage.error(error?.message || '数据清洗任务未能启动，请重试。') }
  finally { delete pageJobStarts.value[id] }
}

/** 改分类：资料按分类进知识图谱，所以"归类"就是把资料接进图的那一步 */
async function onChangeCategory(row, categoryId) {
  if (isExplorerFolder(row)) return
  await fileApi.updateCategory(row.id, categoryId || null)
  ElMessage.success(categoryId ? '已归类' : '已取消分类')
  load()
}

function watchMediaJob(job) {
  const id = String(job?.fileId)
  if (libraryUnmounted || !job?.id || !/^[1-9]\d*$/.test(id)) return
  let monitor = mediaMonitors.get(id)
  if (!monitor) {
    monitor = createExtractionTaskMonitor({
      async load(jobId) {
        const result = await fileApi.mediaJob(jobId)
        if (result?.fileId != null && String(result.fileId) !== id) throw new Error('任务不属于这份资料')
        return { ...result, fileId: id }
      },
      onState(result) { mediaJobs.value[id] = result; rememberExtractionTask('media', result) },
      async onFinished(result) {
        if (result.status === 'failed') return
        try {
          if (String(reader.value?.id) === id) await refreshReaderArtifacts()
          await load()
        } catch (error) { mediaTaskErrors.value[id] = `任务已结束，结果刷新失败：${error?.message || '请重试。'}` }
      },
      onError(error) { mediaTaskErrors.value[id] = `状态查询暂停：${error?.message || '请重试。'} 后台任务仍会继续。` },
    })
    mediaMonitors.set(id, monitor)
  }
  delete mediaTaskErrors.value[id]
  return monitor.watch({ ...job, fileId: id })
}
const migrationMonitor = createExtractionTaskMonitor({
  load: id => fileApi.markdownMigration(id),
  onState(job) { migrationJob.value = job; rememberExtractionTask('migration', job) },
  async onFinished(job) {
    if (job.status === 'failed') return
    try { if (reader.value) await refreshReaderArtifacts(); await load() }
    catch (error) { migrationTaskError.value = `任务已结束，结果刷新失败：${error?.message || '请重试。'}` }
  },
  onError(error) { migrationTaskError.value = `状态查询暂停：${error?.message || '请重试。'} 后台任务仍会继续。` },
})
function clearPageJob(id) {
  pageJobMonitors.get(id)?.monitor.dispose()
  pageJobMonitors.delete(id)
  const remaining = { ...pageJobs.value }
  delete remaining[id]
  pageJobs.value = remaining
  delete pageJobErrors.value[id]
}

function watchPageJob(kind, job) {
  const id = String(job?.fileId)
  if (libraryUnmounted || !job?.id || !/^[1-9]\d*$/.test(id)) return
  let tracked = pageJobMonitors.get(id)
  if (!tracked || tracked.kind !== kind) {
    tracked?.monitor.dispose()
    const monitor = createExtractionTaskMonitor({
      async load(jobId) {
        const result = await (kind === 'structure' ? fileApi.structureJob(jobId) : fileApi.extractionJob(jobId))
        if (result?.fileId != null && String(result.fileId) !== id) throw new Error('任务不属于这份资料')
        return { ...result, fileId: id, kind }
      },
      onState(result) {
        pageJobs.value = { ...pageJobs.value, [id]: result }
        rememberExtractionTask(kind, result)
      },
      onPaused: result => refreshPageJob(result, true),
      onFinished: result => result.status !== 'failed' ? refreshPageJob(result, false) : undefined,
      onError: (error, current) => {
        pageJobErrors.value[id] = `状态查询失败：${error?.message || '请重试。'}${extractionTaskPaused(current) ? '' : ' 后台任务仍会继续。'}`
      },
    })
    tracked = { kind, monitor }
    pageJobMonitors.set(id, tracked)
  }
  return tracked.monitor.watch({ ...job, fileId: id, kind })
}

async function refreshPageJob(job, paused) {
  const id = String(job.fileId)
  if (!paused) pageJobRefreshing.value.add(id)
  try {
    await Promise.all([
      load(),
      String(reader.value?.id) === id ? refreshReaderArtifacts({ clearLocation: !paused && !job.resume }) : null,
    ])
  } catch (error) {
    const current = pageJobs.value[id]
    if (current?.id === job.id && (paused ? extractionTaskPaused(current) : extractionTaskFinished(current))) {
      pageJobErrors.value[id] = `任务已${paused ? '暂停' : '结束'}，结果刷新失败：${error?.message || '请重试。'}`
    }
  } finally {
    if (!paused) pageJobRefreshing.value.delete(id)
  }
}

function pageJobControlLabel(job) {
  const action = extractionTaskPauseAction(job)
  if (action === 'pause') return '暂停清洗'
  if (action === 'resume') return '继续清洗'
  return job?.pausable === true && job.status === 'pausing' ? '正在暂停' : ''
}

async function controlPageJob(kind, job) {
  if (kind !== 'structure' && kind !== 'extraction') return
  const id = String(job?.fileId)
  if (reviewOperation.value?.type === 'reset-scan' && String(reviewOperation.value.id) === id) return
  const current = pageJobs.value[id]
  const action = extractionTaskPauseAction(current)
  if (!action || current.id !== job.id || current.kind !== kind || pageJobControls.value[id]) return
  pageJobControls.value[id] = current.id
  delete pageJobErrors.value[id]
  pageJobMonitors.get(id)?.monitor.stop()
  try {
    const next = action === 'pause' ? await fileApi.pauseExtractionJob(current.id, kind) : await fileApi.resumeExtractionJob(current.id, kind)
    watchPageJob(kind, { ...current, ...next, fileId: id })
  } catch (error) {
    pageJobErrors.value[id] = `未能${action === 'pause' ? '暂停' : '继续'}清洗：${error?.message || '请重试。'}`
    watchPageJob(kind, current)
  } finally {
    delete pageJobControls.value[id]
  }
}

async function processReaderMedia() {
  if (scanAwaitingFirstPublication.value || readerTab.value === 'text' && markdownIsCandidate.value || readerTab.value === 'extraction' && viewingScanCandidate.value) {
    ElMessage.error('请在待核对标记中确认公式。图片处理适用于已发布的检索版本。')
    return
  }
  if (!reader.value || mediaBusy.value || isReextracting(reader.value) || isStructuring(reader.value) || batchReviewBusyFor(reader.value)) return
  const epub = docKind.value === 'epub'
  if (epub && (epubScanComplete.value || epubScanUnavailable.value)) return
  const id = reader.value.id
  mediaStartingId.value = String(id)
  delete mediaTaskErrors.value[id]
  try {
    const job = await fileApi.processMedia(id, false, epub)
    watchMediaJob({ ...job, fileId: String(id), ...(epub && { localScan: true }) })
  } catch (error) { mediaTaskErrors.value[id] = error?.message || '媒体任务未能启动，请重试。' }
  finally { mediaStartingId.value = '' }
}

function openMarkdownMigration() {
  if (migrationBusy.value || !selectedRows.value.length) return
  migrationTargets.value = selectedRows.value.map(row => ({ id: row.id, name: row.originName }))
  migrationMethod.value = 'ocr'
  migrationStartError.value = ''
  migrationOptionsOpen.value = true
  void loadExtractionCaps()
}

async function startMarkdownMigration() {
  if (!migrationOptionsOpen.value || !migrationTargets.value.length || migrationBusy.value || !migrationMethodAvailable.value) return
  migrationStarting.value = true
  migrationStartError.value = ''
  try {
    const job = await fileApi.migrateMarkdown({ method: migrationMethod.value, fileIds: migrationTargets.value.map(file => file.id) })
    migrationOptionsOpen.value = false
    migrationTaskError.value = ''
    rememberExtractionTask('migration', job)
    migrationMonitor.watch(job)
  }
  catch (error) { migrationStartError.value = error?.message || '更新任务未能启动，请重试。' }
  finally { migrationStarting.value = false }
}

async function processReaderStructure() {
  if (!reader.value || !structureSupported.value || capsError.value || !structureCapability.value?.available
      || readerBodyLimited.value || !canStartExtraction(reader.value)) return
  const id = String(reader.value.id)
  const resume = readerCanContinue.value && readerCleaningBaseline.value === 'ocr'
  pageJobStarts.value[id] = 'structure'
  clearPageJob(id)
  try {
    const job = { resume, ...await fileApi.processStructure(id, { resume }), fileId: id }
    watchPageJob('structure', job)
  } catch (error) {
    pageJobErrors.value[id] = error?.message || '扫描任务未能启动，请重试。'
  } finally { delete pageJobStarts.value[id] }
}

function resumeDocumentTask(kind, job = kind === 'media' ? mediaJob.value : readerPageJob.value) {
  if (kind === 'media' && job) watchMediaJob(job)
  if (kind === 'migration' && migrationJob.value) { migrationTaskError.value = ''; migrationMonitor.watch(migrationJob.value) }
  if ((kind === 'structure' || kind === 'extraction') && job?.kind === kind) {
    delete pageJobErrors.value[job.fileId]
    watchPageJob(kind, job)
  }
}

function sectionPageLabel(section) {
  const first = section.pages[0].page, last = section.pages.at(-1).page
  if (section.pages[0].coordinateUnit === 'chapter')
    return first === last ? `原文第 ${first} 节` : `原文第 ${first}–${last} 节`
  return first === last ? `原件第 ${first} 页` : `原件第 ${first}–${last} 页`
}

async function copyContinuedCode(button) {
  const code = button.closest('.structured-continued-code')?.querySelector('pre > code')?.textContent
  if (!code) return
  try {
    await navigator.clipboard.writeText(code)
    ElMessage.success('已复制代码')
  } catch { ElMessage.error('无法自动复制，请选中代码后复制。') }
}

function onMarkdownClick(event, reportCandidate = false) {
  const article = event.target.closest('.structured-markdown')
  const artifact = reportCandidate ? candidateMarkdownArtifact.value : markdownArtifact.value
  const reviewButton = event.target.closest('button[data-review-block]')
  if (reviewButton && article) {
    if (reviewButton.dataset.sourceRevision !== artifact.sourceSha256) return
    const { reviewBlock, reviewPage } = reviewButton.dataset
    return reportCandidate ? showExtractionReview(reviewBlock, reviewPage) : openMarkdownReview(reviewBlock, reviewPage)
  }
  const copyButton = event.target.closest('button[data-copy-continued-code]')
  if (copyButton && article) return copyContinuedCode(copyButton)
  const continuation = event.target.closest('button[data-continued-group]')
  if (continuation && article) {
    const { continuedGroup, continuedStart } = continuation.dataset
    const sections = reportCandidate ? candidateSections.value : markdownSections.value
    const index = sections.findIndex(section => section.pages.some(page => Number(page.page) === Number(continuedStart)
      && page.blocks?.some(block => block.presentation?.groupId === continuedGroup)))
    const preview = reportCandidate ? candidatePreview.value : markdownPreview.value
    if (index >= 0) return preview?.jumpToSection(index, continuedGroup)
    return
  }
  const pageButton = event.target.closest('button[data-source-page], button[data-code-source-page]')
  if (pageButton && article) {
    const page = Number(pageButton.dataset.sourcePage ?? pageButton.dataset.codeSourcePage)
    if (pageButton.dataset.sourceRevision !== artifact.sourceSha256 || !verifiedSourcePage(page, artifact)) return
    const blockId = pageButton.dataset.codeSourceBlock
    const block = blockId && artifact.pages.find(item => Number(item.page) === page)?.blocks?.find(item => item.id === blockId && item.type === 'code')
    return block && (block.rect || docKind.value === 'epub') ? openExtractionBlock({ ...block, page }, artifact) : openOriginalPage(page)
  }
  const link = event.target.closest('a[href^="#"]')
  if (!link || !article) return
  event.preventDefault()
  let id
  try { id = decodeURIComponent(link.getAttribute('href').slice(1)) } catch { return }
  const target = Array.from(article.querySelectorAll('[id]')).find(node => node.id === id)
  if (target) {
    target.scrollIntoView({ block: 'start' })
    target.focus?.({ preventScroll: true })
    return
  }
  if (!/^source-page-[1-9]\d*$/.test(id)) return
  const page = Number(id.slice('source-page-'.length))
  if (!verifiedSourcePage(page, artifact)) return
  const sections = reportCandidate ? candidateSections.value : markdownSections.value
  const next = sections.findIndex(section => section.pages.some(item => Number(item.page) === page))
  if (next >= 0) {
    const preview = reportCandidate ? candidatePreview.value : markdownPreview.value
    return preview?.jumpToSection(next, id)
  }
}

const readRoute = createSourceRouteReader({
  load: id => fileApi.detail(id),
  onOpen: (row, location) => {
    const position = !reader.value && props.readerSession?.position
    return openReader(position ? { ...row, ...position } : row, location, requestedReaderView())
  },
  onMissing: readerUnavailable,
  onError: readerUnavailable,
})

function readerUnavailable() {
  if (!props.readerSession) return
  sessionError.value = true
  emit('reader-title', '资料加载失败')
}

function requestedReaderView() {
  return ['doc', 'text', 'extraction'].includes(route.query.readerView) ? route.query.readerView : null
}

function followReaderLink() {
  if (workspace && !props.readerSession) return
  sessionError.value = false
  const location = sourceLocatorFromRoute(route.query)
  if (props.readerSession && reader.value && !location) {
    if (requestedReaderView()) switchReaderTab(requestedReaderView())
    return
  }
  return readRoute.open(route.query.read, location)
}

watch(() => [route.query.read, route.query.page, route.query.rect, route.query.sourceRevision, route.query.blockId, route.query.sourcePipeline, route.query.readerView],
  followReaderLink, { immediate: true, flush: 'sync' })

const routeTaskKeys = { media: '', migration: '' }
watch(() => [route.query.read, route.query.mediaJob, route.query.migrationJob], () => {
  const tasks = extractionTasksFromRoute(route.query)
  for (const kind of ['media', 'migration']) {
    const task = tasks[kind]
    const key = task ? `${task.id}:${task.fileId || ''}` : ''
    if (routeTaskKeys[kind] === key) continue
    const previous = routeTaskKeys[kind]
    routeTaskKeys[kind] = key
    if (kind === 'media') {
      if (previous) {
        const [jobId, fileId] = previous.split(':')
        if (mediaJobs.value[fileId]?.id === jobId) {
          mediaMonitors.get(fileId)?.dispose()
          mediaMonitors.delete(fileId)
          delete mediaJobs.value[fileId]
          delete mediaTaskErrors.value[fileId]
        }
      }
      if (task) watchMediaJob(task)
      continue
    }
    if (task) {
      migrationTaskError.value = ''
      migrationMonitor.watch(task)
    } else if (previous) {
      migrationMonitor.stop()
      migrationJob.value = null
      migrationTaskError.value = ''
    }
  }
}, { immediate: true, flush: 'sync' })

watch(() => [route.query.read, route.query.extractionJob, route.query.structureJob], () => {
  const linked = extractionTasksFromRoute(route.query)
  for (const kind of ['extraction', 'structure']) {
    const task = linked[kind]
    if (!task || pageJobStarts.value[task.fileId]) continue
    const current = pageJobs.value[task.fileId]
    if (!current || extractionTaskFinished(current) && current.id !== task.id) watchPageJob(kind, task)
  }
}, { flush: 'sync' })

async function restorePageJobs(saved, linked) {
  const pending = { ...saved }
  for (const kind of ['extraction', 'structure']) {
    const task = linked[kind]
    if (task) pending[task.fileId] = { ...task, kind }
  }
  try {
    const activeJobs = await fileApi.activeCleaningJobs()
    if (Array.isArray(activeJobs)) for (const job of activeJobs) {
      if (props.readerSession && String(job?.fileId) !== route.query.read) continue
      if (job?.kind === 'media' && job.id && mediaJobs.value[job.fileId]?.id !== job.id
          && !(linked.media && linked.media.fileId === String(job.fileId))) watchMediaJob(job)
      if (job?.id && ['extraction', 'structure'].includes(job.kind) && /^[1-9]\d*$/.test(String(job.fileId))) pending[job.fileId] = job
    }
  } catch { /* Reconcile saved task IDs individually if discovery is temporarily unavailable. */ }
  for (const job of Object.values(pending)) {
    if (props.readerSession && String(job.fileId) !== route.query.read) continue
    if (!pageJobStarts.value[job.fileId] && !pageJobs.value[job.fileId]) watchPageJob(job.kind, job)
  }
}

onMounted(async () => {
  if (!props.readerSession) window.addEventListener('lh-meta-changed', loadCats)
  window.addEventListener('pagehide', flushMarkdownReadingProgress)
  const tasks = readExtractionTasks()
  const linked = extractionTasksFromRoute(route.query)
  if (!linked.media) for (const task of Object.values(tasks.mediaByFile || {})) {
    if (!props.readerSession || String(task.fileId) === route.query.read) watchMediaJob(task)
  }
  if (!props.readerSession && tasks.migration && !linked.migration) migrationMonitor.watch(tasks.migration)
  void restorePageJobs(tasks.cleaning, linked)
  if (props.readerSession) return
  await Promise.all([loadCats(), loadFolders()])
  if (libraryUnmounted) return
  await load()
})

onBeforeUnmount(() => {
  cancelMarkdownLoad()
  libraryUnmounted = true
  clearFormulaCropEditor()
  flushMarkdownReadingProgress()
  window.removeEventListener('pagehide', flushMarkdownReadingProgress)
  readRoute.dispose()
  for (const monitor of mediaMonitors.values()) monitor.dispose()
  mediaMonitors.clear()
  migrationMonitor.dispose()
  for (const { monitor } of pageJobMonitors.values()) monitor.dispose()
  pageJobMonitors.clear()
  ++readerSeq
  ++listSeq
  ++foldersSeq
  window.removeEventListener('lh-meta-changed', loadCats)
})
</script>

<template>
  <div v-if="!readerSession" class="page file-library">
    <header class="head library-header">
      <div class="library-heading">
        <h2 ref="libraryTitle" class="page-h2" tabindex="-1">资料库</h2>
        <p class="head-sub" role="status" :aria-busy="loading || foldersLoading">
          <template v-if="selectedFolder !== null">{{ visibleFolderCount }} 个文件夹 · </template>{{ NUM.format(pager.total) }} 份资料
        </p>
      </div>
      <div class="library-header-actions">
        <el-select v-model="uploadCategoryId" class="upload-category" aria-label="上传分类" placeholder="上传分类" clearable>
          <el-option v-for="c in categories" :key="c.id" :label="catLabel(c)" :value="c.id" />
        </el-select>
        <el-button type="primary" :icon="Upload" :loading="uploading" :title="`上传到：${selectedFolder > 0 ? currentFolderTitle : '未收纳'}`" @click="pickUpload">
          上传资料
        </el-button>
        <input ref="uploadInput" type="file" multiple hidden @change="onFileChosen" />
      </div>
    </header>

    <el-dialog v-model="migrationOptionsOpen" title="批量更新" width="min(460px, calc(100vw - 24px))"
      append-to-body :close-on-click-modal="!migrationStarting" :close-on-press-escape="!migrationStarting" :show-close="!migrationStarting">
      <details class="migration-targets">
        <summary>已选 {{ migrationTargets.length }} 份资料</summary>
        <ul><li v-for="file in migrationTargets" :key="file.id">{{ file.name }}</li></ul>
      </details>
      <label class="cleaning-method-field" for="migration-recognition-method">
        <span>识别方式</span>
        <el-select id="migration-recognition-method" v-model="migrationMethod" aria-label="识别方式"
          aria-describedby="migration-recognition-help" :disabled="migrationStarting">
          <el-option v-for="option in migrationMethods" :key="option.value" :value="option.value"
            :label="!option.available && !capsLoading ? option.label + '（不可用）' : option.label" :disabled="!option.available" />
        </el-select>
      </label>
      <p id="migration-recognition-help" class="extraction-hint">
        <template v-if="migrationMethod === 'deepseek_ocr'">
          所选 PDF 和图片将发送给 {{ deepSeekOcrLabel }}。{{ deepSeekOcrOfficial ? '按成功识别页数计费。' : '费用以所选服务为准。' }}
        </template>
        <template v-else-if="migrationMethod === 'vision'">
          所选 PDF 和图片将交给资料多模态识别档案<template v-if="multimodalLabel">（{{ multimodalLabel }}）</template>。远程档案会接收原文页面图像。
        </template>
        <template v-else>使用原生文字解析，扫描内容使用已配置的本地 OCR。</template>
      </p>
      <p class="extraction-hint">任务在离开页面后继续运行。</p>
      <p v-if="capsError" class="extraction-hint" role="status">
        {{ capsError }}
        <el-button size="small" text :disabled="capsLoading || migrationStarting" @click="loadExtractionCaps">重新检查识别方式</el-button>
      </p>
      <p v-if="migrationStartError" class="task-error" role="alert">{{ migrationStartError }}</p>
      <template #footer>
        <el-button :disabled="migrationStarting" @click="migrationOptionsOpen = false">取消</el-button>
        <el-button type="primary" :loading="migrationStarting" :disabled="migrationBusy || !migrationTargets.length || !migrationMethodAvailable"
          @click="startMarkdownMigration">开始更新</el-button>
      </template>
    </el-dialog>

    <p v-if="migrationTaskError && !migrationJob" class="extraction-feedback" role="alert">{{ migrationTaskError }}</p>
    <p v-for="[id, message] in orphanedPageJobErrors" :key="id" class="extraction-feedback" role="alert">资料 {{ id }} · {{ message }}</p>
    <section v-if="documentJobs.length" class="document-tasks" aria-label="资料处理任务">
      <article v-for="task in documentJobs" :key="`${task.kind}:${task.job.id}`" class="document-task" :aria-busy="!task.progress && !extractionTaskFinished(task.job) && !extractionTaskPaused(task.job)">
        <div class="document-task-heading">
          <strong>{{ task.title }}<template v-if="task.job.fileId"> · 资料 {{ task.job.fileId }}</template></strong>
          <div class="document-task-status">
            <span role="status">{{ extractionTaskLabel(task.job) }}</span>
            <el-button v-if="task.progress && pageJobControlLabel(task.job)" size="small"
              :type="extractionTaskPaused(task.job) ? 'primary' : 'default'"
              :loading="pageJobControls[task.job.fileId] === task.job.id" :disabled="!extractionTaskPauseAction(task.job)"
              @click="controlPageJob(task.kind, task.job)">{{ pageJobControlLabel(task.job) }}</el-button>
            <el-button v-if="extractionTaskFinished(task.job)" class="document-task-dismiss" size="small" text circle
              :icon="Close" :aria-label="`关闭任务提示：${task.title}${task.job.fileId ? ` · 资料 ${task.job.fileId}` : ''}`"
              title="关闭任务提示" @click="dismissDocumentTask(task.job, $event)" />
          </div>
        </div>
        <template v-if="task.progress">
          <p v-if="task.progress.pages || task.progress.detail" role="status">{{ [task.progress.pages, task.progress.detail].filter(Boolean).join(' · ') }}</p>
          <el-progress v-if="task.progress.percentage !== null" :percentage="task.progress.percentage" :status="task.job.status === 'completed' ? 'success' : task.job.status === 'failed' ? 'exception' : task.job.status === 'partial' ? 'warning' : undefined" :aria-label="`${task.title}页数进度`" />
        </template>
        <template v-else>
          <p v-if="task.job.total > 0">已处理 {{ task.job.done ?? 0 }} / {{ task.job.total }}<template v-if="task.job.failed"> · 失败 {{ task.job.failed }}</template><template v-if="task.job.partial"> · 待核对 {{ task.job.partial }}</template></p>
          <p v-if="task.job.stage">{{ task.job.stage }}</p>
          <el-progress v-if="task.job.total > 0" :percentage="Math.min(100, Math.round((task.job.done || 0) / task.job.total * 100))" :status="task.job.status === 'completed' ? 'success' : task.job.status === 'failed' ? 'exception' : task.job.status === 'partial' ? 'warning' : undefined" />
          <p v-if="task.job.status === 'partial'" class="extraction-hint">部分资料或媒体仍待处理，请核对下方结果；已有成功结果会保留。</p>
        </template>
        <p v-if="task.job.error || task.error" class="task-error" role="alert">{{ task.error || task.job.error }}</p>
        <p v-if="task.job.index?.configured === false" class="extraction-hint">语义检索索引尚未配置。</p>
        <p v-if="task.job.index?.error || task.job.index?.message" class="extraction-hint">{{ task.job.index.error || task.job.index.message }}</p>
        <el-button v-if="task.error" size="small" @click="resumeDocumentTask(task.kind, task.job)">{{ extractionTaskFinished(task.job) ? '刷新结果' : '重新查询状态' }}</el-button>
        <details v-if="task.job.items?.some(item => item.status !== 'completed')"><summary>查看未完成项目</summary><ul><li v-for="item in task.job.items.filter(item => item.status !== 'completed').slice(0, 20)" :key="item.id">资料 {{ item.id }}：{{ extractionTaskLabel(item) }}<template v-if="item.error"> · {{ item.error }}</template></li></ul><p v-if="task.job.items.length > 20">此处最多显示 20 项。</p></details>
      </article>
    </section>

    <el-card class="library-content" shadow="never">
      <FolderExplorerToolbar
        ref="folderToolbar"
        v-model="selectedFolder"
        v-model:keyword="query.kw"
        kind="file"
        :folders="folders"
        :loading="foldersLoading"
        :filtered="!!query.categoryId"
        @changed="refreshCollection"
        @search="search"
        @reset="resetFilter"
      >
        <template #filters>
          <el-select v-model="query.categoryId" aria-label="筛选资料分类" placeholder="全部分类" clearable @change="search">
            <el-option v-for="c in categories" :key="c.id" :label="catLabel(c)" :value="c.id" />
          </el-select>
        </template>
        <template v-if="selectedRows.length" #selection>
          <span role="status">已选 {{ selectedRows.length }} 份</span>
          <el-button :icon="FolderOpened" @click="openMove()">移动到</el-button>
          <el-button :icon="Refresh" :loading="migrationStarting" :disabled="migrationBusy"
            @click="openMarkdownMigration">{{ migrationBusy ? '批量更新进行中' : '批量更新' }}</el-button>
          <el-button text @click="table?.clearSelection()">取消选择</el-button>
        </template>
      </FolderExplorerToolbar>
      <el-table
        ref="table"
        class="file-table explorer-table"
        :aria-label="currentFolderTitle"
        :scrollbar-tabindex="0"
        scrollbar-always-on
        :data="explorerRows"
        row-key="__explorerKey"
        :row-class-name="({ row }) => isExplorerFolder(row) ? 'explorer-folder-row' : ''"
        v-loading="loading"
        @selection-change="onSelectionChange"
        @row-dblclick="openExplorerRow"
      >
        <el-table-column type="selection" width="44" :selectable="selectableFile" reserve-selection />
        <el-table-column label="名称" class-name="entry-cell" min-width="248">
          <template #default="{ row }">
            <div class="file-entry">
              <el-icon v-if="isExplorerFolder(row)" class="entry-icon folder-entry-icon" aria-hidden="true"><Folder /></el-icon>
              <el-icon v-else class="entry-icon" :data-kind="documentKind(row)" aria-hidden="true">
                <component :is="fileIcons[documentKind(row)] || Document" />
              </el-icon>
              <div class="entry-label">
                <button type="button" class="entry-name" :title="isExplorerFolder(row) ? row.name : row.originName"
                  @click.stop="openExplorerRow(row)">{{ isExplorerFolder(row) ? row.name : row.originName }}</button>
                <div v-if="isExplorerFolder(row)" class="entry-detail">
                  <template v-if="row.childrenCount">{{ row.childrenCount }} 个子文件夹 · </template>{{ NUM.format(row.itemCount || 0) }} 份资料
                </div>
                <div v-else class="entry-detail">
                  <span class="file-type" :title="row.ext || '其他'">{{ fileExtension(row) || '其他' }}</span>
                  <span> · {{ fmtSize(row.size) }}</span>
                  <span class="compact-only"> · {{ textLabel(row) }}</span>
                  <span v-if="selectedFolder == null" class="folder-location" :title="folderPath(row.folderId)"> · {{ folderPath(row.folderId) }}</span>
                </div>
              </div>
              <el-button text class="compact-toggle" :icon="ArrowDown"
                :aria-label="`${row.name || row.originName} 的详情和操作`" :aria-expanded="expandedEntry === row.__explorerKey"
                @click.stop="expandedEntry = expandedEntry === row.__explorerKey ? null : row.__explorerKey" />
            </div>
          </template>
        </el-table-column>
        <el-table-column label="数据清洗" class-name="detail-cell cleaning-cell" width="196">
          <template #default="{ row }">
            <span v-if="isExplorerFolder(row)" class="empty-meta">—</span>
            <template v-else>
              <div class="extraction-row-status">
                <el-tooltip v-if="textHint(row)" :content="textHint(row)" :trigger="['hover', 'focus']" placement="top" popper-class="extraction-tooltip">
                  <el-tag tabindex="0" size="small" :type="textTagType(row)" effect="plain">{{ textLabel(row) }}</el-tag>
                </el-tooltip>
                <el-tag v-else size="small" :type="textTagType(row)" effect="plain">{{ textLabel(row) }}</el-tag>
                <el-button v-if="canOpenUnpublishedCleaning(row)" link type="primary" @click="openReaderTab(row, 'text')">查看清洗结果</el-button>
                <template v-else-if="isPartialExtraction(row.extractionCoverage)">
                  <el-button v-if="canContinueExtraction(row)" link type="primary" :disabled="!canStartExtraction(row)"
                    :title="['pdf', 'image'].includes(documentKind(row)) ? automaticFormulaReviewHelp : undefined" @click="onReextract(row)">{{ extractionActionLabel(row) }}</el-button>
                  <el-button v-else link type="primary" @click="openReaderTab(row, 'extraction')">查看清洗报告</el-button>
                </template>
              </div>
              <div v-if="row.summary" class="fsummary" :title="row.summary">{{ row.summary }}</div>
            </template>
          </template>
        </el-table-column>
        <el-table-column label="分类" class-name="detail-cell category-cell" width="132">
          <template #default="{ row }">
            <span v-if="isExplorerFolder(row)" class="empty-meta">文件夹</span>
            <el-select
              v-else
              :model-value="row.categoryId || undefined"
              :aria-label="`${row.originName}的分类`"
              placeholder="未分类"
              clearable
              size="small"
              style="width: 100%"
              @change="onChangeCategory(row, $event)"
            >
              <el-option v-for="c in categories" :key="c.id" :label="catLabel(c)" :value="c.id" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="修改 / 上传时间" class-name="detail-cell time-cell" width="156">
          <template #default="{ row }"><span class="num">{{ time(isExplorerFolder(row) ? row.updatedAt || row.createdAt : row.createdAt) }}</span></template>
        </el-table-column>
        <el-table-column label="操作" class-name="detail-cell actions-cell" width="168" fixed="right" align="center">
          <template #default="{ row }">
            <div class="row-actions">
              <el-button v-if="isExplorerFolder(row)" link type="primary" @click="openExplorerRow(row)">打开</el-button>
              <template v-else>
                <el-button link type="primary" @click="openReader(row)">阅读</el-button>
                <el-button text :icon="Download" :aria-label="`下载 ${row.originName}`" title="下载" @click="onDownload(row)" />
                <el-button text class="delete-file" :icon="Delete" :aria-label="`删除 ${row.originName}`" title="删除" @click="onDelete(row)" />
              </template>
              <el-dropdown trigger="click" :disabled="isReextracting(row)" @click.stop @dblclick.stop>
                <el-button text :icon="MoreFilled" :loading="isReextractingInBackground(row)" :disabled="isReextracting(row)"
                  :aria-busy="isReextractingInBackground(row)" :aria-label="isExplorerFolder(row) ? `${row.name} 的文件夹操作` : `${row.originName} 的资料更多操作`" />
                <template #dropdown>
                  <el-dropdown-menu>
                    <template v-if="isExplorerFolder(row)">
                      <el-dropdown-item @click="manageExplorerFolder('create', row)">新建子文件夹</el-dropdown-item>
                      <el-dropdown-item @click="manageExplorerFolder('rename', row)">重命名</el-dropdown-item>
                      <el-dropdown-item divided class="delete-menu-item" :disabled="!!row.childrenCount" @click="manageExplorerFolder('delete', row)">
                        {{ row.childrenCount ? '含子文件夹，暂不可删除' : '删除文件夹' }}
                      </el-dropdown-item>
                    </template>
                    <template v-else>
                      <el-dropdown-item @click="openMove([row])">移动到文件夹</el-dropdown-item>
                      <el-dropdown-item @click="onEditSummary(row)">说明</el-dropdown-item>
                      <el-dropdown-item @click="onRename(row)">重命名</el-dropdown-item>
                      <el-dropdown-item @click="openReaderTab(row, 'extraction')">数据清洗</el-dropdown-item>
                    </template>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty :description="emptyMessage" :image-size="80" />
        </template>
      </el-table>

      <!-- 分页：列表一次只渲染一页，而不是把上千行一次性塞进 DOM -->
      <div v-if="pager.total > pager.size" class="fpage">
        <el-pagination
          :current-page="pager.page"
          :page-size="pager.size"
          :page-sizes="[20, 50, 100]"
          :total="pager.total"
          :pager-count="5"
          layout="total, sizes, prev, pager, next, jumper"
          @current-change="onPageChange"
          @size-change="onPageSizeChange"
        />
      </div>
    </el-card>
    <FolderMoveDialog
      v-model="moveVisible"
      kind="file"
      :folders="folders"
      :ids="moveIds"
      :label="moveLabel"
      @moved="onMoved"
    />
  </div>

    <section v-if="reader" class="reader" :aria-label="reader.originName">
        <!--
          工具条：与下面的 PDF 工具条（PdfReader 的 .reader-toolbar）用**同一套控件样式**。
          之前这里是 el-radio-group + el-button，和自研的 PDF 工具条叠在一起像两个拼盘：
          高度、圆角、字号都不一样；统一之后切页签时控件位置也不跳。
        -->
        <div ref="readerTaskFocus" class="reader-toolbar reader-meta" tabindex="-1">
          <span class="reader-hint">{{ (reader.ext || '').toUpperCase() }} · {{ fmtSize(reader.size) }}</span>
          <span v-if="readerTab === 'text' && (markdownLoading || (readerMarkdown && !markdownMissing))" class="reader-hint">
            · {{ markdownLoading ? '正在加载所选版本…' : markdownVersionLabel }}
          </span>
          <span class="reader-sep" />
          <button type="button" class="reader-btn" :class="{ on: readerTab === 'doc' }" :aria-pressed="readerTab === 'doc'" @click="switchReaderTab('doc')">
            原文
          </button>
          <button type="button" class="reader-btn" :class="{ on: readerTab === 'text' }" :aria-pressed="readerTab === 'text'" @click="switchReaderTab('text')">
            结构化 MD
          </button>
          <button type="button" class="reader-btn" :class="{ on: readerTab === 'extraction' }" :aria-pressed="readerTab === 'extraction'" @click="switchReaderTab('extraction')">数据清洗</button>
          <button v-if="outline.available" ref="outlineButton" type="button" class="reader-btn outline-toggle"
            :class="{ on: outline.visible }" :aria-expanded="outline.visible"
            :aria-controls="outline.visible ? 'reader-outline-' + reader.id : undefined" @click="toggleOutline">
            <el-icon aria-hidden="true"><Fold v-if="outline.visible" /><Expand v-else /></el-icon>
            {{ outline.visible ? '收起目录' : outline.current ? '目录' : '生成目录' }}
          </button>
          <OriginalReaderSearch ref="originalSearch" v-if="readerTab === 'doc' && ['pdf', 'word', 'epub', 'markdown'].includes(docKind)"
            :key="reader.id" :reader="docKind === 'pdf' ? pdfReader : originalDocumentView" />
          <button v-if="readerTab === 'doc' && publicationRecoverySource" type="button" class="reader-btn" @click="returnToPublicationRecovery">返回公式处理</button>
          <button v-if="readerTab === 'doc' && !formulaCropEditor && locatedFormulaCrop" type="button" class="reader-btn" @click="reopenLocatedFormulaCrop">调整第 {{ locatedFormulaCrop.page }} 页公式截图</button>
          <span class="reader-spacer" />
          <button type="button" class="reader-btn" @click="onDownload(reader)">下载</button>
          <a class="reader-btn reader-link" :href="readerSourceHref" target="_blank" rel="noreferrer">新标签打开</a>
        </div>
        <p v-if="locationMessage" class="source-location-message" role="status">{{ locationMessage }}</p>
        <div v-if="docKind === 'epub' && (mediaTaskError || mediaJob && (readerTab === 'doc' || !epubScanComplete))" class="reader-extraction-task document-task" aria-label="图片识别进度">
          <div v-if="mediaJob" role="status">
            <strong>图片文字与代码识别</strong> · {{ extractionTaskLabel(mediaJob) }}
            <template v-if="epubImageStatus"> · {{ epubImageStatus }}</template>
            <template v-if="mediaJob.error || mediaJob.items?.[0]?.error"> · {{ mediaJob.error || mediaJob.items[0].error }}</template>
          </div>
          <p v-if="mediaTaskError" class="task-error" role="alert">{{ mediaTaskError }}
            <el-button v-if="mediaJob" size="small" @click="resumeDocumentTask('media')">{{ extractionTaskFinished(mediaJob) ? '刷新结果' : '重新查询状态' }}</el-button>
          </p>
        </div>
        <section v-if="readerTab === 'doc' && formulaCropEditor" class="reader-toolbar formula-crop-toolbar" aria-label="调整公式裁图">
          <div class="formula-crop-status">
            <strong>调整第 {{ formulaCropEditor.scope.page }} 页的公式裁图</strong>
            <p v-if="formulaCropEditor.error" class="task-error" role="alert">{{ formulaCropEditor.error }}</p>
            <p v-else-if="formulaCropEditor.loading" role="status">正在读取当前裁图范围…</p>
            <p v-else-if="formulaCropEditor.selection?.rect">拖动框内移动范围，拖动边角改变大小。也可聚焦裁图框或控制点，用方向键调整。</p>
            <p v-else>在原文上拖出一个框，选中整条公式和公式编号。</p>
          </div>
          <el-button size="small" :disabled="formulaCropEditor.saving" @click="cancelFormulaCrop">取消</el-button>
          <el-button v-if="formulaCropEditor.selection?.rect" size="small" :disabled="formulaCropEditor.saving" @click="redrawFormulaCrop">重新框选</el-button>
          <el-button size="small" type="primary" :loading="formulaCropEditor.saving"
            :disabled="!formulaCropEditor.selection?.rect" @click="saveFormulaCrop">使用此裁图</el-button>
        </section>
        <section v-if="showReaderPageJob" class="reader-extraction-task document-task" aria-label="数据清洗进度">
          <div class="document-task-heading">
            <strong>{{ pageJobTitle(readerPageJob) }}</strong>
            <div class="document-task-status">
              <span role="status">{{ [extractionTaskLabel(readerPageJob), readerPageProgress.pages, readerPageProgress.detail].filter(Boolean).join(' · ') }}</span>
              <el-button v-if="pageJobControlLabel(readerPageJob)" size="small"
                :type="extractionTaskPaused(readerPageJob) ? 'primary' : 'default'"
                :loading="pageJobControls[readerPageJob.fileId] === readerPageJob.id" :disabled="!extractionTaskPauseAction(readerPageJob)"
                @click="controlPageJob(readerPageTaskKind, readerPageJob)">{{ pageJobControlLabel(readerPageJob) }}</el-button>
              <el-button v-if="extractionTaskFinished(readerPageJob)" class="document-task-dismiss" size="small" text circle
                :icon="Close" aria-label="关闭数据清洗进度提示" title="关闭任务提示"
                @click="dismissDocumentTask(readerPageJob, $event)" />
            </div>
          </div>
          <el-progress v-if="readerPageProgress.percentage !== null" class="reader-extraction-progress" :percentage="readerPageProgress.percentage" :show-text="false" :status="readerPageJob.status === 'completed' ? 'success' : readerPageJob.status === 'failed' ? 'exception' : readerPageJob.status === 'partial' ? 'warning' : undefined" aria-label="数据清洗页数进度" />
          <p v-if="readerPageTaskError || readerPageJob.error" class="task-error" role="alert">{{ readerPageTaskError || readerPageJob.error }}</p>
          <el-button v-if="readerPageTaskError" size="small" @click="resumeDocumentTask(readerPageTaskKind, readerPageJob)">{{ extractionTaskFinished(readerPageJob) ? '刷新结果' : '重新查询状态' }}</el-button>
        </section>
        <section v-if="showAutomaticFormulaProgress" class="reader-extraction-task document-task" aria-label="扫描后的云端公式核对进度">
          <div class="document-task-heading">
            <strong>扫描后云端核对公式</strong>
            <div class="document-task-status">
              <span role="status">{{ CLOUD_FORMULA_REVIEW_STATUS[automaticFormulaJob.status] }} · {{ automaticFormulaJob.done + automaticFormulaJob.skipped }} / {{ automaticFormulaJob.total }} 块<template v-if="automaticFormulaJob.confirmed"> · 自动确认 {{ automaticFormulaJob.confirmed }} 块</template></span>
              <el-button size="small" @click="openAutomaticFormulaReview">查看公式核对</el-button>
            </div>
          </div>
          <p v-if="detachedFormulaError || automaticFormulaJob.error" class="task-error" role="alert">{{ detachedFormulaError || automaticFormulaJob.error }}</p>
          <el-button v-if="detachedFormulaError" size="small" @click="batchStatusRefresh++">重新查询状态</el-button>
        </section>

        <div v-show="readerTab !== 'extraction'" class="reader-panes">
        <ReaderOutline v-if="outline.visible" :id="'reader-outline-' + reader.id" ref="outlinePanel"
          :key="readerTab" :model="outline" :jump="jumpToOutlineEntry" :chapter="docKind === 'epub'"
          :page="readerTab === 'text' ? markdownSourcePage : pdfReader?.pageNo" @close="toggleOutline" />
        <!-- PDF 保留原版页面；流式文档从原文件渲染，共用右侧翻译。 -->
        <div v-if="originalOpened" v-show="readerTab === 'doc'" class="reader-body">
          <!-- 自己渲染（pdf.js 画到 canvas）：页码/缩放/翻页/适宽都由我们控制，
               不用浏览器内置查看器 —— 那个工具栏拿不到、样式进不去、一压缩就没法看 -->
          <PdfReader
            ref="pdfReader"
            v-if="docKind === 'pdf'"
            :key="reader.id"
            :file-id="reader.id"
            :src="fileApi.rawUrl(reader.id)"
            :filename="reader.originName"
            :active="active && readerTab === 'doc'"
            @find="originalSearch?.findText($event)"
            :initial="{ readPage: reader.readPage, readScale: reader.readScale, readMode: reader.readMode }"
            :translation-caps="transCaps"
            :source-location="readerLocation"
            :crop-selection="activeFormulaCropSelection"
            class="reader-frame"
            @crop-change="changeFormulaCrop"
            @reading-state="rememberPdfState"
          />
          <ReaderTranslation
            v-else-if="['word', 'markdown', 'epub'].includes(docKind)"
            :key="`${reader.id}-original`"
            :file-id="reader.id"
            :source-root="originalSourceRoot"
            :active="active && readerTab === 'doc'"
            :filename="reader.originName"
            :chapter="docKind === 'epub'"
            :findable="!!originalSearch"
            @find="originalSearch?.findText($event)"
            :max-chars="transCaps.maxChars"
            :capabilities="transCaps"
            class="reader-frame"
          >
            <div ref="originalSourceRoot" class="reader-original-source">
              <OriginalDocumentView ref="originalDocumentView" :file-id="reader.id" :kind="docKind" :filename="reader.originName" :source-location="readerLocation" :active="active && readerTab === 'doc'" />
            </div>
          </ReaderTranslation>
          <div v-else-if="docKind === 'image'" class="reader-image-scroll reader-scroll-surface" tabindex="0" role="region" aria-label="图片原文">
            <div ref="imageOriginalRoot" class="reader-image-frame" tabindex="-1" aria-label="原图页面">
              <img :src="imageOriginalSource" :alt="reader.originName" class="reader-img" @load="onImageLoad" @error="imageLoadError = '原文图像加载失败，可下载原文件查看。'; imageLoadedSource = ''" />
              <SourceCropSelection v-if="imageLoadedSource === imageOriginalSource && activeFormulaCropSelection"
                :selection="activeFormulaCropSelection" @crop-change="changeFormulaCrop" />
              <div v-else-if="imageLoadedSource === imageOriginalSource && imageRegionStyle" ref="imageRegion" class="image-source-highlight" :style="imageRegionStyle" tabindex="-1" role="img" aria-label="原图定位区域"></div>
            </div>
            <p v-if="imageLoadError" class="extraction-feedback" role="alert">{{ imageLoadError }} <el-button size="small" @click="onDownload(reader)">下载原文件</el-button></p>
          </div>
          <video v-else-if="docKind === 'video'" :src="fileApi.rawUrl(reader.id)" controls class="reader-media"></video>
          <audio v-else-if="docKind === 'audio'" :src="fileApi.rawUrl(reader.id)" controls></audio>
          <div v-else class="reader-fallback">
            <p class="hint">这种格式浏览器不能直接渲染，请用「下载」或「新标签打开」。</p>
          </div>
        </div>

        <!--
          结构化 MD：优先用后端排版还原出来的结构（标题/章节/段落/列表，按页回传），
          照原文档排版并渲染 LaTeX 公式；还原不了时退回检索层纯文本分段，
          并保留下面的逐段翻译 —— 两条路都不会让这一页空着。
        -->
        <ReaderTranslation
          v-show="readerTab === 'text'"
          ref="textTranslator"
          :key="`${reader.id}-text`"
          :file-id="reader.id"
          :source-root="textSourceRoot"
          :active="active && readerTab === 'text'"
          :filename="reader.originName"
          :chapter="docKind === 'epub'"
          :findable="!!markdownSearch"
          @find="markdownSearch?.findText($event)"
          :max-chars="transCaps.maxChars"
          :capabilities="transCaps"
          class="reader-body reader-frame structured-translation"
        >
        <div ref="textSourceRoot" v-loading="markdownLoading || markdownMode === 'blocks' && (layoutLoading || readerLoading)" class="reader-text-wrap">
          <div class="structured-md-toolbar" data-translation-ignore>
            <label class="structured-md-version"><span>阅读版本</span>
              <el-select :model-value="markdownVersion === 'candidate' ? 'latest' : markdownVersion" size="small" aria-label="结构化 MD 阅读版本" :disabled="publishingScan" @change="selectMarkdownVersion">
                <el-option label="最新清洗结果" value="latest" />
                <el-option label="已发布检索版本" value="published" />
              </el-select>
            </label>
            <el-radio-group v-model="markdownMode" size="small" aria-label="结构化 Markdown 视图">
              <el-radio-button value="preview">预览</el-radio-button>
              <el-radio-button value="source">源码</el-radio-button>
              <el-radio-button value="blocks">按块核对</el-radio-button>
            </el-radio-group>
            <MarkdownReaderSearch
              ref="markdownSearch"
              v-if="readerTab === 'text' && markdownMode !== 'blocks' && readerMarkdown?.markdown && !markdownMissing"
              :artifact="markdownArtifact" :sections="markdownSections" :mode="markdownMode" :preview="markdownPreview"
              :open-source-section="openMarkdownSourceSection"
            />
            <div class="structured-md-actions">
              <el-button size="small" :disabled="markdownLoading || !readerMarkdown?.markdown || markdownMissing" @click="copyMarkdown">复制全文 MD</el-button>
              <el-button size="small" :loading="markdownDownloading" :disabled="markdownLoading || !readerMarkdown || markdownMissing" @click="downloadMarkdown(false)">下载 MD</el-button>
              <el-button size="small" :disabled="markdownLoading || !readerMarkdown || markdownMissing || markdownDownloading" @click="downloadMarkdown(true)">下载图片包</el-button>
              <span v-if="docKind === 'epub' && epubScanComplete" class="epub-cleaning-summary" role="status">{{ epubScanSummary }}</span>
              <el-button v-else-if="docKind === 'epub' && readerMarkdown" size="small" :loading="mediaStarting" :title="markdownIsCandidate ? '请先审核并发布清洗结果。' : undefined"
                :aria-describedby="'epub-md-image-help-' + reader.id"
                :disabled="markdownIsCandidate || markdownLoading || mediaBusy || isReextracting(reader) || isStructuring(reader) || batchReviewBusyFor(reader) || !!epubScanUnavailable"
                @click="processReaderMedia">{{ epubMediaAction }}</el-button>
              <template v-if="!markdownMissing && isPartialExtraction(readerCoverage)">
                <el-button v-if="readerCanContinue" size="small" :disabled="!canStartExtraction(reader)" :title="structureSupported ? automaticFormulaReviewHelp : undefined" @click="onReextract(reader)">{{ extractionActionLabel(reader, readerActionCoverage) }}</el-button>
                <el-button v-else size="small" @click="switchReaderTab('extraction')">查看清洗报告</el-button>
              </template>
            </div>
            <p v-if="readerMarkdown && !markdownMissing" class="structured-md-hint">阅读 MD {{ readerMarkdown.markdown?.length || 0 }} 字 · 当前检索 MD {{ readerMarkdown.indexedMarkdownChars ?? readerMarkdown.indexedMarkdown?.length ?? 0 }} 字</p>
            <p v-if="docKind === 'epub' && readerMarkdown && !epubScanComplete" :id="'epub-md-image-help-' + reader.id" class="structured-md-hint">{{ epubScanUnavailable || epubScanHelp }}
              <el-button v-if="!capsLoading && !epubScanAvailable" size="small" @click="loadExtractionCaps">重新检查本地识别服务</el-button>
              <template v-if="!mediaJob && epubImageStatus"> {{ epubImageStatus }}</template>
            </p>
            <p v-if="hasVisionContent" class="structured-md-hint">含模型转写或图像描述，请对照原图核对。</p>
            <p v-if="docKind !== 'epub' && !markdownIsCandidate && extractionCaps?.vision && (!extractionCaps.vision.enabled || extractionCaps.vision.available === false)" class="structured-md-hint">{{ extractionCaps.vision.reason || '图片模型暂不可用，保留原图。' }}</p>
          </div>
          <nav v-if="readerTab === 'text' && markdownMode === 'source' && currentMarkdownSection && !markdownMissing" class="structured-md-pager" aria-label="Markdown 源码分页" data-translation-ignore>
            <span class="structured-md-hint" aria-live="polite">第 {{ markdownSectionPage }} / {{ markdownSections.length }} 段 · {{ sectionPageLabel(currentMarkdownSection) }}</span>
            <el-pagination v-model:current-page="markdownSectionPage" :page-count="markdownSections.length" :pager-count="5" layout="prev, pager, next, jumper" small />
          </nav>
          <section v-if="readerMarkdown && !markdownMissing" class="structured-md-review" aria-label="阅读与检索审核" data-translation-ignore>
            <div class="structured-md-review-heading">
              <el-tag :type="markdownIsCandidate || markdownReview.total ? 'warning' : 'success'" size="small">{{ markdownIsCandidate ? '尚未发布到检索库' : '当前检索版本' }}</el-tag>
              <span v-if="markdownReview.total">{{ markdownReview.total }} 处待核对<template v-if="markdownReview.formulaCount">，其中 {{ markdownReview.formulaCount }} 处公式</template></span>
              <span v-else-if="markdownReview.complete === false">清洗尚未完整覆盖</span>
              <span v-else-if="markdownUnpreservedCount">新版识别待核对 0 条</span>
              <span v-else>无需逐项核对</span>
              <el-button size="small" @click="openMarkdownReview()">{{ markdownReview.total ? '查看待核对内容' : '查看质量报告' }}</el-button>
            </div>
            <p v-if="markdownReview.total">点击正文里的待核对标记，可对照原文并处理该内容块。</p>
            <div v-if="retrievalReview.required" class="structured-md-publication">
              <template v-if="markdownIsCandidate">
                <el-button type="primary" size="small" :loading="publishingScan" :disabled="!canPublishSelectedScan" @click="publishReviewedScan">审核并发布到检索库</el-button>
                <el-button v-if="markdownUnpreservedCount" type="primary" size="small" plain :disabled="publishingScan" @click="openPublicationFormulaReview">处理未保留的公式（{{ markdownUnpreservedCount }}）</el-button>
                <span v-if="retrievalReview.excludedOtherCount">发布时排除 {{ retrievalReview.excludedOtherCount }} 处待核对内容，保留阅读标记。</span>
                <ul v-if="retrievalReview.blockers?.length"><li v-for="reason in retrievalReview.blockers" :key="reason">{{ reason }}</li></ul>
              </template>
              <el-button v-else size="small" @click="selectMarkdownVersion('latest')">查看待审核的清洗结果</el-button>
            </div>
            <p v-if="publicationError" class="task-error" role="alert">{{ publicationError }}</p>
          </section>
          <div v-if="markdownError" class="extraction-feedback" role="alert">{{ markdownError }} <el-button size="small" @click="ensureMarkdown(true)">重新加载 MD</el-button></div>
          <div v-else-if="markdownMissing" class="extraction-feedback">
            这份资料尚未生成结构化 Markdown。
            <el-button size="small" @click="switchReaderTab('extraction')">打开数据清洗</el-button>
          </div>
          <p v-if="docKind !== 'epub' && mediaTaskError" class="task-error" role="alert">{{ mediaTaskError }}</p>
          <p v-if="docKind !== 'epub' && mediaJob" class="structured-md-hint" role="status">媒体任务：{{ extractionTaskLabel(mediaJob) }} · {{ mediaJob.done ?? 0 }} / {{ mediaJob.total ?? 0 }}<template v-if="mediaJob.stage"> · {{ mediaJob.stage }}</template><template v-if="mediaJob.error"> · {{ mediaJob.error }}</template><el-button v-if="mediaTaskError" size="small" @click="resumeDocumentTask('media')">重新查询状态</el-button></p>
          <MarkdownContinuousView
            v-if="markdownPreviewOpened && readerMarkdown && !markdownMissing"
            v-show="showMarkdownPreview"
            ref="markdownPreview"
            class="structured-markdown structured-md-content"
            aria-label="结构化 Markdown 预览"
            :active="active && showMarkdownPreview"
            remember-position
            :initial-position="initialMarkdownPosition"
            :content-key="markdownArtifact"
            :section-count="markdownSections.length || 1"
            :render-section="renderReaderMarkdownSection"
            @click="onMarkdownClick($event)"
            @visible-section="rememberVisibleMarkdownSection"
            @reading-position="trackMarkdownReadingPosition"
          />
          <pre v-if="readerTab === 'text' && markdownMode === 'source' && readerMarkdown && !markdownMissing" :key="markdownSectionPage" ref="markdownSourceRoot" class="structured-md-source structured-md-content reader-scroll-surface" tabindex="0" aria-label="Markdown 源码">{{ markdownSectionSource }}</pre>
          <div v-if="blockViewOpened" v-show="markdownMode === 'blocks'" class="structured-block-review">
          <p v-if="!readerMarkdown?.selectedVersion && statusHint()" class="warn-line">{{ statusHint() }}</p>
          <p v-if="readerLayout && readerLayout.status === 'failed'" class="warn-line">
            排版还原失败（{{ readerLayout.error || '未知原因' }}），下面是检索层正文。
          </p>
          <p v-else-if="readerLayout && !layoutUsable && readerLayout.status !== 'ok'" class="hint">
            {{ readerLayout.error || '这份资料没有可还原的版面' }}，下面是检索层正文。
          </p>

          <DocTextView
            ref="blockReader"
            v-if="layoutUsable"
            :key="`${reader.id}:${readerMarkdown?.selectedVersion || 'published'}:${readerMarkdown?.artifactRevision || readerMarkdown?.sourceSha256 || ''}`"
            :file-id="reader.id"
            :pages="readerLayout.pages"
            :chars="readerLayout.chars"
            :page-count="readerLayout.pageCount"
            :max-chars="transCaps.maxChars"
            :artifact="markdownArtifact"
            :allow-region-recognition="docKind === 'pdf' && !markdownIsCandidate"
            external-translation
            @open-original="openOriginalPage"
            @open-region="openMarkdownBlockSource"
            @persisted="onFormulaPersisted"
            @translate="textTranslator?.translateText($event)"
          />

          <!-- 兜底：检索层那份纯文本，按段落读、逐段翻译 -->
          <template v-else>
            <div class="reader-text-head">
              <span class="hint">选中文字或点击「译」，在右侧对照阅读</span>
              <span class="spacer" />
              <el-button size="small" text :disabled="!readerMarkdown?.markdown && !readerText" @click="copyReaderText">复制正文</el-button>
            </div>
            <!-- 按段落翻译：整篇翻会撞输出上限（实测两万字就被截断），读到哪里翻到哪里更稳 -->
            <div class="reader-paras reader-scroll-surface" tabindex="0" role="region" aria-label="分段正文">
              <div v-for="p in paragraphs" :key="p.key" class="para">
                <div class="para-head">
                  <span class="para-no">¶{{ p.key + 1 }}</span>
                  <el-button
                    size="small"
                    text
                    :disabled="p.text.length > (transCaps.maxChars || 4000)"
                    @click="textTranslator?.translateText(p.text)"
                  >
                    译
                  </el-button>
                  <span v-if="p.text.length > (transCaps.maxChars || 4000)" class="hint">超单段上限，请选中更小的一段</span>
                </div>
                <p class="para-text">{{ p.text }}</p>
              </div>
              <p v-if="!paragraphs.length" class="hint">（无正文）</p>
            </div>
          </template>
          </div>
        </div>
        </ReaderTranslation>
        </div>

        <section v-if="extractionPanelOpened" v-show="readerTab === 'extraction'" class="extraction-panel reader-body reader-scroll-surface" :aria-labelledby="'document-cleaning-heading-' + reader.id" :aria-busy="extractionLoading || !!reviewOperation">
          <div class="extraction-heading">
            <div>
              <div class="extraction-title-line">
                <h3 :id="'document-cleaning-heading-' + reader.id">数据清洗</h3>
                <el-tag v-if="docKind === 'epub' && reportExtraction" size="small" :type="extractionState.type">{{ viewingScanCandidate ? '待审核 · ' : '' }}{{ extractionState.label }}</el-tag>
                <div v-if="docKind === 'epub' && (!readerBodyLimited || cleanEpubImages) && !extractionLoading" class="epub-cleaning-summary">
                  <span v-if="cleanEpubImages && epubScanSummary" role="status">{{ epubScanSummary }}</span>
                  <template v-if="!cleanEpubImages || !epubScanComplete">
                    <el-button v-if="!readerPageTaskActive" size="small" :loading="mediaBusy || isReextracting(reader)"
                      :disabled="readerCleaningDisabled" :title="cleanEpubImages ? epubScanHelp : undefined" :aria-description="cleanEpubImages ? epubScanHelp : undefined"
                      @click="runReaderCleaning">{{ mediaBusy ? '正在识别插图' : readerCleaningAction }}</el-button>
                    <template v-if="cleanEpubImages && epubScanUnavailable && !mediaBusy">
                      <span role="status">{{ epubScanUnavailable }}</span>
                      <el-button v-if="!capsLoading && !epubScanAvailable" size="small" link @click="loadExtractionCaps">重新检查本地识别服务</el-button>
                    </template>
                  </template>
                </div>
              </div>
              <p>检查识别结果，并回到原文核对。未收录的块不会参与知识检索。</p>
            </div>
            <el-button v-if="scanResetRevision" type="danger" plain size="small"
              :disabled="!canResetScan" :loading="reviewOperation?.type === 'reset-scan'" @click="resetScanResults">
              重置扫描结果
            </el-button>
          </div>
          <p v-if="scanResetError" class="task-error" role="alert">{{ scanResetError }}</p>
          <div v-if="docKind !== 'epub' && !readerBodyLimited" class="document-task cleaning-method">
            <div class="cleaning-method-actions">
              <label v-if="structureSupported || deepSeekOcrSupported" class="cleaning-method-field" :for="'document-cleaning-method-' + reader.id">
                <span>识别方式</span>
                <el-select
                  :id="'document-cleaning-method-' + reader.id"
                  v-model="readerCleaningMethod"
                  aria-label="识别方式"
                  :aria-describedby="'document-cleaning-method-help-' + reader.id"
                  :disabled="isReextracting(reader) || isStructuring(reader)"
                >
                  <el-option label="本地 OCR" value="ocr" />
                  <el-option v-if="structureSupported" label="多模态大模型" value="vision" :disabled="!multimodalAvailable" />
                  <el-option v-if="deepSeekOcrSupported" :label="deepSeekOcrLabel" value="deepseek_ocr" :disabled="!deepSeekOcrAvailable" />
                </el-select>
              </label>
              <el-button v-if="!readerPageTaskActive" type="primary" :loading="isReextracting(reader)" :disabled="readerCleaningDisabled" :aria-describedby="structureSupported ? 'document-cleaning-formula-help-' + reader.id : undefined" @click="runReaderCleaning">{{ readerCleaningAction }}</el-button>
            </div>
            <template v-if="structureSupported || deepSeekOcrSupported">
              <p :id="'document-cleaning-method-help-' + reader.id">
                <template v-if="readerCleaningMethod === 'deepseek_ocr'">
                  将{{ readerCleaningCanResume ? '尚未清洗通过的 PDF 页面' : '当前文件' }}发送给{{ deepSeekOcrLabel }}<template v-if="deepSeekOcrCapability?.profile">（{{ deepSeekOcrCapability.profile }}）</template>，使用富版面识别 <code>rich_layout_recognition</code>。{{ deepSeekOcrOfficial ? '按成功识别页数计费。' : '费用以当前服务为准。' }}
                  <template v-if="isPdfExtraction(reader)">
                    较大的 PDF 会自动分批上传，并保留原件页码。输出被截断时，系统会逐次切小对应区域，只补扫仍被截断的区域，再合并回原页。
                    已通过的内容会保留。剩余缺口会优先复用同一原件已通过的页面结果，再用「资料多模态识别」配置的档案<template v-if="multimodalAvailable && multimodalLabel">（{{ multimodalLabel }}）</template>补读。模型不可用或补读未通过时，报告会保留待核对内容。
                  </template>
                </template>
                <template v-else-if="readerCleaningMethod === 'vision'">多模态清洗会将页面图像发送给配置的模型<template v-if="multimodalLabel">（{{ multimodalLabel }}）</template>。请对照原文核对复杂版面、表格和公式。</template>
                <template v-else>本地方式使用文本解析或本地 OCR。</template>
              </p>
              <p v-if="capsLoading" role="status">正在检查识别方式…</p>
              <template v-else-if="!capsError">
                <p v-if="structureSupported && !multimodalAvailable && readerCleaningMethod !== 'deepseek_ocr'">{{ multimodalCapability?.reason || '请在「设置 → 模型 → 大语言模型」为资料多模态识别选择档案。' }}</p>
                <p v-if="deepSeekOcrSupported && deepSeekOcrFileTooLarge">云端 OCR 接收的图片、Word 和 PowerPoint 文件最大为 100 MiB。</p>
                <p v-else-if="deepSeekOcrSupported && !deepSeekOcrAvailable && readerCleaningMethod !== 'vision'">{{ deepSeekOcrCapability?.reason || '请在「设置 → 模型 → OCR 模型」配置服务并保存 API Key。' }}</p>
              </template>
              <p v-if="readerCanContinue && !readerCleaningCanResume">更换识别方式后将从首页开始，检索仍使用已发布正文。</p>
            </template>
            <p v-if="structureSupported" :id="'document-cleaning-formula-help-' + reader.id">{{ automaticFormulaReviewHelp }}</p>
          </div>
          <el-radio-group v-if="scanCandidate" :model-value="extractionReportMode" size="small" :disabled="!!reviewOperation" aria-label="选择清洗报告版本" @update:model-value="selectExtractionReport">
            <el-radio-button value="published">已发布正文</el-radio-button>
            <el-radio-button value="candidate">待审核结果</el-radio-button>
          </el-radio-group>
          <div v-if="docKind !== 'epub'" class="extraction-status-row">
            <el-tag :type="extractionState.type">{{ viewingScanCandidate ? '待审核 · ' : '' }}{{ extractionState.label }}</el-tag>
            <span v-if="reportCleaningMethod !== 'ocr'">{{ cleaningSourceLabel(reportCleaningMethod) }}</span>
            <template v-if="readerCleaningMethod === 'ocr'">
              <span>{{ ocrCapabilityLabel }}</span>
              <span v-if="extractionCaps?.engine">{{ extractionCaps.engine }}</span>
            </template>
          </div>
          <p v-if="docKind !== 'epub' && (capsError || readerCleaningMethod === 'ocr' && extractionCaps?.message)" class="extraction-hint">{{ capsError || extractionCaps.message }}</p>
          <div v-if="readerPendingScan" class="document-task" aria-label="待发布的清洗结果">
            <div class="document-task-heading"><strong>新清洗结果待审核发布</strong><span>{{ readerPendingScanProgress.pages }}</span></div>
            <p>当前检索继续使用已发布正文。<template v-if="readerCanContinue">可继续清洗剩余页。</template>完成核对后可到「结构化 MD」发布。</p>
            <el-button v-if="scanCandidate && !viewingScanCandidate" size="small" @click="selectExtractionReport('candidate')">
              查看待审核结果<template v-if="candidateReviewCount">（{{ NUM.format(candidateReviewCount) }} 处待核对）</template>
            </el-button>
            <el-button v-if="viewingScanCandidate" size="small" :disabled="!!reviewOperation" @click="returnToPublicationDraft">查看发布条件</el-button>
            <ul v-if="extractionLimitHints(readerPendingScan).length"><li v-for="limit in extractionLimitHints(readerPendingScan)" :key="limit.code">{{ limit.text }}</li></ul>
          </div>
          <p v-if="extractionCaps?.vision && docKind !== 'epub'" class="extraction-hint">公式与图片模型：{{ extractionCaps.vision.enabled ? [extractionCaps.vision.profile, extractionCaps.vision.model].filter(Boolean).join(' / ') || '已启用' : extractionCaps.vision.reason || '未配置，原图仍保留' }}</p>
          <p v-if="docKind !== 'epub' && mediaJob" class="extraction-hint" role="status">媒体任务：{{ extractionTaskLabel(mediaJob) }} · {{ mediaJob.done ?? 0 }} / {{ mediaJob.total ?? 0 }}<template v-if="mediaJob.error"> · {{ mediaJob.error }}</template></p>
          <p v-if="docKind !== 'epub' && mediaTaskError" class="task-error" role="alert">{{ mediaTaskError }} <el-button v-if="mediaJob" size="small" @click="resumeDocumentTask('media')">重新查询状态</el-button></p>
          <el-button v-if="capsError && docKind !== 'epub'" size="small" @click="loadExtractionCaps">重新检查识别方式</el-button>
          <div v-if="structureSupported && readerCleaningMethod === 'ocr' && readerCleaningBaseline === 'ocr'" class="document-task structure-task" :aria-busy="isStructuring(reader)">
            <div class="document-task-heading">
              <strong>高精度扫描</strong>
              <span>{{ structureCapabilityLabel }}</span>
            </div>
            <p v-if="structureCapability?.configured">PDF 与图片默认使用此方式，包括带文字层的 PDF。逐页识别版面、文字、表格与公式；大文件可能需要分批继续。</p>
            <p v-else>启用后，PDF 与图片默认逐页扫描。目前可采用基础文字识别。</p>
            <p>重新扫描期间保留已发布检索版本，最新结果可直接阅读。公式仍需对照原图核对，检索发布单独审核。</p>
            <p v-if="structureCapability?.message">{{ structureCapability.message }}</p>
            <div v-if="!readerBodyLimited" class="structured-md-actions">
              <el-button plain type="primary" size="small" :aria-describedby="'document-cleaning-formula-help-' + reader.id" :loading="pageJobStarts[String(reader.id)] === 'structure'" :disabled="!!capsError || !structureCapability?.available || !canStartExtraction(reader)" @click="processReaderStructure">{{ readerCanContinue ? '继续扫描' : '重新扫描' }}</el-button>
              <el-button v-if="structureCapability?.configured && !structureCapability.available && !capsError" size="small" @click="loadExtractionCaps">重新检查状态</el-button>
            </div>
            <p v-if="!readerPageJob && readerPageTaskError" class="task-error" role="alert">{{ readerPageTaskError }}</p>
          </div>
          <div v-if="extractionError" class="extraction-feedback" role="alert">
            <p>清洗报告加载失败：{{ extractionError }}</p>
            <el-button size="small" @click="reviewReloadRequired ? reloadReviewReport() : refreshReaderArtifacts()">重新加载报告</el-button>
          </div>
          <p v-else-if="extractionLoading && !readerExtraction" class="extraction-hint" role="status">正在加载清洗报告…</p>
          <template v-else-if="reportExtraction">
            <p v-if="reportExtraction.status === 'not_processed'" class="extraction-hint">这份资料尚无清洗报告。开始清洗后可在这里查看识别结果和原文位置。</p>
            <p v-else-if="reportExtraction.error" class="extraction-feedback">{{ reportExtraction.error }}</p>
            <p v-if="reportExtraction.status !== 'not_processed' && reportExtraction.format !== 'markdown'" class="extraction-hint">重新清洗可将旧版结果转换为结构化 Markdown。</p>
            <details v-if="viewingScanCandidate && reportExtraction.markdown" :open="candidatePreviewOpen" class="scan-candidate-preview" @toggle="candidatePreviewOpen = $event.currentTarget.open">
              <summary>预览待审核正文</summary>
              <template v-if="candidatePreviewOpen">
                <p class="extraction-hint">待核对标记可定位到对应内容块。</p>
                <MarkdownContinuousView
                  ref="candidatePreview"
                  class="structured-markdown structured-md-content"
                  aria-label="待审核正文"
                  :content-key="candidateMarkdownArtifact"
                  :section-count="candidateSections.length || 1"
                  :render-section="renderCandidateMarkdownSection"
                  candidate
                  @click="onMarkdownClick($event, true)"
                />
              </template>
            </details>
            <dl v-if="reportExtraction.report" class="extraction-metrics">
              <div><dt>{{ docKind === 'epub' ? '可用章节' : viewingScanCandidate ? '清洗通过页' : '可用页' }}</dt><dd>{{ coveredPages(reportCoverage) == null ? '待核对' : `${NUM.format(coveredPages(reportCoverage))} / ${NUM.format(reportCoverage.totalPages)}` }}</dd></div>
              <div v-if="reportCleaningMethod !== 'vision' && docKind !== 'epub'"><dt>OCR 页</dt><dd>{{ reportExtraction.report.ocrPages ?? 0 }}</dd></div>
              <div><dt>{{ docKind === 'epub' ? '未通过章节' : '未通过页' }}</dt><dd>{{ reportExtraction.report.rejectedPages ?? 0 }}</dd></div>
              <div v-if="docKind !== 'epub'"><dt>平均置信度</dt><dd>{{ confidenceLabel(reportExtraction.report.meanConfidence) }}</dd></div>
            </dl>
            <div v-if="reportNeedsAttention || reportDiagnostics.warnings.length" class="extraction-diagnostics" :class="{ 'extraction-warnings': reportNeedsAttention }">
              <template v-if="reportNeedsAttention">
                <strong>质量提示</strong>
                <ul v-if="reportLimitHints.length"><li v-for="limit in reportLimitHints" :key="limit.code">{{ limit.text }}</li></ul>
                <p v-if="extractionGuidance(reader, reportCoverage)">{{ extractionGuidance(reader, reportCoverage) }}<template v-if="readerCanContinue">已有可用正文和原文定位会保留。</template></p>
                <p v-else>可查看待核对内容和未通过的页面。</p>
              </template>
              <details v-if="reportDiagnostics.warnings.length" class="extraction-warning-details">
                <summary>识别明细（{{ reportDiagnostics.warnings.length }}）</summary>
                <ul><li v-for="(warning, index) in reportDiagnostics.warnings" :key="index">{{ warning }}</li></ul>
              </details>
            </div>
            <details v-if="reportDiagnostics.tablePages.length" :key="extractionReportMode" open
              class="extraction-diagnostics extraction-table-review" :class="{ 'extraction-warnings': reportDiagnostics.pendingTablePages }">
              <summary>表格核对页（{{ NUM.format(reportDiagnostics.tablePages.length) }}）</summary>
              <p>{{ reportDiagnostics.pendingTablePages }} 页待核对 · {{ reportDiagnostics.tablePages.length - reportDiagnostics.pendingTablePages }} 页已核对。此处按原文页计数。</p>
              <ul role="list">
                <li v-for="item in reportDiagnostics.tablePages" :key="item.page">
                  <span class="extraction-table-review-page"><span>第 {{ item.page }} 页</span><el-tag :type="item.type" size="small">{{ item.label }}</el-tag></span>
                  <el-button size="small" :aria-label="`打开原文第 ${item.page} 页`" @click="openOriginalPage(item.page)">打开原文</el-button>
                </li>
              </ul>
            </details>
            <div class="extraction-block-heading">
              <div class="extraction-block-title">
                <h4>结构化内容块 <span>{{ extractionRows.length }}</span></h4>
                <ImageReviewHelp v-if="readerTab === 'extraction'" :candidate="viewingScanCandidate"
                  :has-formulas="hasReportFormulas"
                  :has-formula-comparison="publicationFormulaRows.length > 0" :has-image-reviews="hasLocalImageReviews"
                  :can-recognize="docKind === 'epub' && hasLocalImageReviews" />
              </div>
              <div class="extraction-block-tools">
                <el-button
                  v-if="batchScope && docKind !== 'epub' && hasPendingFormulaBlocks"
                  type="primary"
                  size="small"
                  :loading="batchAction?.action === 'cloud-formula-review'"
                  :disabled="!canStartCloudFormulaReview"
                  :aria-describedby="'file-cloud-formula-review-hint-' + reader.id"
                  @click="controlBatchRecognition('cloud-formula-review')"
                >云端核对公式（整份报告）</el-button>
                <el-radio-group v-model="blockFilter" size="small" :disabled="!!reviewOperation" aria-label="筛选内容块">
                  <el-radio-button value="indexed">{{ viewingScanCandidate ? '候选已通过' : '已收录' }} {{ indexedExtractionRows.length }}</el-radio-button>
                  <el-radio-button value="rejected">待核对 {{ pendingExtractionRows.length }}</el-radio-button>
                  <el-radio-button value="all">全部</el-radio-button>
                </el-radio-group>
              </div>
            </div>
            <p v-if="batchScope && docKind !== 'epub' && hasPendingFormulaBlocks" :id="'file-cloud-formula-review-hint-' + reader.id" class="extraction-hint">
              <template v-if="!cloudFormulaEligibleCount">待核对公式需要有可定位的原文裁图和完整的 LaTeX。</template>
              <template v-else-if="capsLoading">正在检查云端公式核对能力…</template>
              <template v-else-if="!cloudFormulaAvailable">{{ capsError || cloudFormulaCapability?.reason || '请在设置中为资料多模态识别配置支持图片输入的云端模型。' }}</template>
              <template v-else>将当前报告中最多 {{ cloudFormulaEligibleCount }} 条待核对公式的原文裁图和现有 LaTeX 发给 {{ cloudFormulaTarget }}。{{ cloudFormulaReviewHelp }}</template>
            </p>
            <ExtractionResultFilters v-if="extractionRows.length || publicationFormulaRows.length" v-model="resultFilters"
              :active="hasResultFilters" :invalid="invalidResultRange" :disabled="!!reviewOperation || !!batchAction" @clear="clearResultFilters" />
            <div v-if="extractionRows.length || publicationFormulaRows.length" class="batch-recognition-panel" role="group" aria-label="筛选结果批量操作">
              <div class="batch-recognition-actions">
                <strong>匹配 {{ matchingExtractionRows.length }} 项</strong>
                <span>全部分页合计 · 可重新识别 {{ filteredRecognizableRows.length }} 项 · 可确认 {{ bulkConfirmSelection && !bulkCheck ? '待核验' : (bulkCheck?.confirmable || 0) + ' 项' }}</span>
                <el-button v-if="batchScope" ref="batchToggle" type="primary" size="small" plain
                  :disabled="!canStartBatch" :aria-expanded="batchPanelOpen" :aria-controls="batchPanelOpen ? 'file-batch-recognition-options-' + reader.id : undefined"
                  @click="toggleBatchOptions">批量重新识别</el-button>
                <el-button type="primary" size="small" plain :disabled="!bulkConfirmReady" :loading="reviewOperation?.type === 'bulk-confirm'"
                  @click="confirmFilteredResults">一键确认{{ bulkCheck?.confirmable ? '（' + bulkCheck.confirmable + ' 项）' : '' }}</el-button>
                <template v-if="publicationFormulaRows.length && blockFilter !== 'indexed'">
                  <el-button size="small" plain :disabled="!canRetainPublishedFormula || !filteredFormulaChoices.published.length"
                    :loading="publicationRecoveryOperation?.choice === 'published'" @click="resolveFilteredFormulas('published')">批量沿用已发布公式（{{ filteredFormulaChoices.published.length }} 项）</el-button>
                  <el-button size="small" plain :disabled="!canRetainPublishedFormula || !filteredFormulaChoices.candidate.length"
                    :loading="publicationRecoveryOperation?.choice === 'candidate'" @click="resolveFilteredFormulas('candidate')">批量采用当前公式（{{ filteredFormulaChoices.candidate.length }} 项）</el-button>
                </template>
              </div>
              <p v-if="bulkCheck?.recognized" class="extraction-hint">确认时将采纳 {{ bulkCheck.recognized }} 项新的识别结果。</p>
              <details v-if="bulkCheck?.reasons.length" class="bulk-skips">
                <summary>查看无法批量确认的原因</summary>
                <ul><li v-for="item in bulkCheck.reasons" :key="item.reason">{{ item.reason }}（{{ item.count }} 项）</li></ul>
              </details>
              <p v-if="bulkCheckError || bulkFailure" class="batch-recognition-error" role="alert">
                {{ bulkFailure || bulkCheckError }}
                <el-button text size="small" :disabled="!!reviewOperation" @click="refreshBulkSelection">刷新范围</el-button>
              </p>
              <div v-if="bulkNotice" role="status">
                已确认 {{ bulkNotice.confirmed }} 项，其中采纳新结果 {{ bulkNotice.recognized }} 项，跳过 {{ bulkNotice.skipped }} 项。
                <ul v-if="bulkNotice.reasons.length"><li v-for="item in bulkNotice.reasons" :key="item.reason">{{ item.reason }}（{{ item.count }} 项）</li></ul>
              </div>
            </div>
            <p v-if="publicationRecoveryError" class="batch-recognition-error" role="alert">
              {{ publicationRecoveryError }}
              <el-button v-if="publicationRecoveryReloadRequired" size="small" text @click="reloadPublicationRecovery">重新加载报告</el-button>
            </p>
            <div v-if="batchPanelOpen" :id="'file-batch-recognition-options-' + reader.id" class="batch-recognition-panel">
              <label :for="'file-batch-recognition-method-' + reader.id">批量识别方式</label>
              <div class="batch-recognition-actions">
                <el-select
                  :id="'file-batch-recognition-method-' + reader.id"
                  ref="batchSelect"
                  v-model="batchMethod"
                  size="small"
                  placeholder="请选择识别方式"
                  :loading="capsLoading"
                  :disabled="!!batchAction"
                >
                  <el-option v-for="method in batchMethods" :key="method.value" :value="method.value"
                    :label="method.available || capsLoading ? method.label : method.label + '（不可用）'" :disabled="!method.available" />
                </el-select>
                <el-button type="primary" size="small" :loading="batchAction?.action === 'start'"
                  :disabled="!canStartBatch || !batchMethodAvailable" @click="controlBatchRecognition('start')">开始识别 {{ filteredRecognizableRows.length }} 项</el-button>
                <el-button size="small" :disabled="!!batchAction" @click="cancelBatchOptions">取消</el-button>
              </div>
              <p class="extraction-hint">只识别当前筛选中有可用原图的待核对项，每项生成候选，确认后收录。</p>
              <p v-if="batchMethod === 'deepseek_ocr' || batchMethod === 'vision'" class="extraction-hint">
                将逐项向所选{{ batchMethod === 'vision' ? '多模态模型' : 'OCR 服务' }}发送{{ docKind === 'epub' ? '内嵌原图' : '原文裁图' }}。远程服务可能按调用计费。
                <template v-if="batchMethod === 'vision' && filteredRecognizableRows.some(row => row.type === 'formula')">仅对复杂公式额外核对，将原文裁图、LaTeX 和渲染图发给同一模型。有差异时最多重试 2 次，可能增加费用。</template>
              </p>
              <p v-else-if="batchMethod === 'ocr'" class="extraction-hint">{{ extractionCaps?.localEndpoint === true ? '将使用本地 OCR 逐项识别。' : '将图片逐项提交给已配置的文字 OCR 服务。' }}</p>
            </div>
            <section v-if="batchJob" ref="batchProgress" class="batch-recognition-panel" tabindex="-1"
              :aria-label="cloudFormulaJob ? '云端公式核对进度' : '批量识别进度'">
              <div class="batch-recognition-status">
                <strong role="status">{{ batchStatusLabel }}</strong>
                <span v-if="batchJob.id === automaticFormulaHint?.id">扫描后自动启动</span>
                <span v-if="batchMethodLabel">{{ batchMethodLabel }}</span>
                <span>已处理 {{ batchJob.done + batchJob.skipped }} / {{ batchJob.total }} 块</span>
                <span v-if="batchJob.confirmed">自动确认 {{ batchJob.confirmed }} 块</span>
                <span v-if="cloudFormulaJob && batchJob.held">待人工核对 {{ batchJob.held }} 块</span>
                <span v-if="!cloudFormulaJob">生成待核对结果 {{ batchJob.ready }} 块</span>
                <span v-if="batchJob.failed">{{ cloudFormulaJob ? '核对失败' : '识别失败' }} {{ batchJob.failed }} 块</span>
                <span v-if="batchJob.skipped">{{ cloudFormulaJob ? '未提交核对' : '已跳过' }} {{ batchJob.skipped }} 块</span>
                <el-button v-if="batchActive && batchJob.status !== 'finalizing'" size="small" :loading="batchAction?.action === 'stop'"
                  :disabled="!batchCanStop" @click="controlBatchRecognition('stop')">{{ cloudFormulaJob ? '停止公式核对' : '停止批量识别' }}</el-button>
              </div>
              <p v-if="batchJob.status === 'stopping'" class="extraction-hint" role="status">当前内容块处理结束后停止。</p>
              <p v-if="batchJob.error" class="extraction-hint" role="status">{{ batchJob.error }}</p>
            </section>
            <p v-if="batchActionError" class="extraction-hint batch-recognition-error" role="alert">{{ batchActionError }}</p>
            <p v-if="batchStatusError" class="extraction-hint batch-recognition-error" role="alert">
              {{ batchStatusError }}
              <el-button size="small" text @click="batchStatusRefresh++">重新检查进度</el-button>
            </p>
            <p v-if="batchResultError" class="extraction-hint batch-recognition-error" role="alert">
              {{ batchResultError }}
              <el-button size="small" text @click="batchResultRefresh++">重载本页结果</el-button>
            </p>
            <p v-if="pendingExtractionRows.length && blockFilter !== 'rejected'" class="extraction-hint">
              <el-button size="small" text @click="showExtractionReview()">查看待核对内容</el-button>
            </p>
            <p v-if="reviewReloadRequired" class="extraction-hint" role="status">
              核对结果已保存。重新加载报告后可继续核对。
              <el-button size="small" text @click="reloadReviewReport()">重新加载报告</el-button>
            </p>
            <ol v-if="visibleExtractionRows.length" ref="extractionBlockList" class="extraction-blocks" aria-label="清洗后的内容块">
              <li v-for="block in visibleExtractionRows" :key="`${reviewVersion}:${block.key}`" class="extraction-block" tabindex="-1">
                <template v-if="block.publicationFormula">
                  <div class="extraction-block-meta">
                    <strong>第 {{ block.page }} 页</strong>
                    <el-tag size="small" type="warning">{{ block.publicationFormula.coveringContent ? '已包含在代码中' : '未保留的公式' }}</el-tag>
                    <span>{{ block.publicationFormula.confidenceSource === 'candidate' ? '当前识别置信度' : block.publicationFormula.confidenceSource === 'published' ? '已发布置信度' : '置信度' }} {{ confidenceLabel(block.publicationFormula.confidence) }}</span>
                  </div>
                  <PublicationFormulaReview
                    :formula="block.publicationFormula"
                    :formula-crop-url="publicationFormulaCropUrl(block.publicationFormula)"
                    :load-formula-crop="fileApi.formulaCrop"
                    :preview-draft="fileApi.previewExtractionReview"
                    :evidence-key="publicationEvidenceKey(block.publicationFormula)"
                    :manual-crop-revision="manualCropRevisions.get(publicationCropKey(block.publicationFormula)) || ''"
                    :review-key="`${publicationFormulaReview.candidateArtifactRevision}:${publicationEvidenceKey(block.publicationFormula)}`"
                    :can-open-source="canOpenReviewSource"
                    :can-adjust-crop="!!publicationCropBlock(block.publicationFormula)"
                    :can-open-markdown="!!block.publicationFormula.blockId && isReviewRevision(publicationFormulaReview?.publishedArtifactRevision) && reviewHasRevision"
                    :recognize-formula="publicationCanRecognize(block.publicationFormula) ? method => recognizePublicationFormula(block.publicationFormula, method) : null"
                    :recognition-methods="reviewRecognitionMethods"
                    :recognition-methods-loading="capsLoading"
                    :saving="publicationRecoveryOperation?.formula === block.publicationFormula"
                    :disabled="!canRetainPublishedFormula"
                    @open-source="openPublishedFormulaSource(block.publicationFormula)"
                    @open-markdown="openPublishedFormulaMarkdown(block.publicationFormula)"
                    @choose-published="resolvePublicationFormula(block.publicationFormula, 'published')"
                    @choose-candidate="resolvePublicationFormula(block.publicationFormula, 'candidate')"
                    @choose-content="resolvePublicationFormula(block.publicationFormula, 'content')"
                    @keep-both="retainPublishedFormula(block.publicationFormula)"
                    @exclude="resolvePublicationFormula(block.publicationFormula, 'exclude')"
                    @confirm-code="resolvePublicationFormula(block.publicationFormula, 'code', $event)"
                    @confirm-recognition="resolvePublicationFormula(block.publicationFormula, 'recognized', $event)"
                  />
                </template>
                <template v-else>
                <div class="extraction-block-meta">
                  <strong>第 {{ block.page }} {{ docKind === 'epub' ? '节' : '页' }}</strong>
                  <span>{{ cleaningSourceLabel(block.method, reportOcrLabel) }}</span>
                  <span>{{ extractionBlockTypeLabel(block.type) }}</span>
                  <span v-if="!block.originalImageOnly && extractionMediaLabel(block)">{{ extractionMediaLabel(block) }}</span>
                  <el-tag v-if="block.originalImageOnly" size="small" type="info">原图保留</el-tag>
                  <el-tag v-else-if="block.needsReview" size="small" type="warning">待核对</el-tag>
                  <el-tag v-else-if="['review_decorative', 'review_in_original_image'].includes(block.quality)" size="small" type="info">已归入原图</el-tag>
                  <el-tag v-else-if="block.quality === 'review_scan_artifact'" size="small" type="info">已排除空白误识别</el-tag>
                  <el-tag v-else-if="block.quality === 'review_excluded'" size="small" type="info">已排除</el-tag>
                  <el-tag v-else-if="block.rejected" size="small" type="info">未收录</el-tag>
                  <el-tag v-else size="small" type="success">{{ viewingScanCandidate ? '候选已通过' : '已收录' }}</el-tag>
                  <span>置信度 {{ confidenceLabel(block.confidence) }}</span>
                </div>
                <p v-if="!block.localImageScanReview && block.rejected && !block.originalImageOnly" class="extraction-hint">{{ block.quality !== 'deepseek_ocr_truncated' && block.latexStatus === 'needs_review' ? '公式转写待核对' : extractionQualityLabel(block.quality) }}，不参与检索。</p>
                <ExtractionBlockReview
                  v-if="block.needsReview"
                  :block="block"
                  :original-urls="visibleReviewEvidence.get(block.key)?.urls"
                  :formula-crop-url="visibleReviewEvidence.get(block.key)?.formulaCrop"
                  :load-formula-crop="fileApi.formulaCrop"
                  :source-label="visibleReviewEvidence.get(block.key)?.label"
                  :evidence-key="visibleReviewEvidence.get(block.key)?.key"
                  :manual-crop-revision="visibleReviewEvidence.get(block.key)?.cropRevision"
                  :can-open-source="canOpenReviewSource"
                  :can-adjust-crop="reviewHasRevision && canSelectFormulaCrop(block)"
                  :can-open-markdown="canOpenReviewMarkdown && !!block.id"
                  :keep-original="visibleReviewEvidence.get(block.key)?.keepOriginal"
                  :insert-image-url="visibleReviewEvidence.get(block.key)?.insertImageUrl"
                  :preview-draft="fileApi.previewExtractionReview"
                  :recognize-block="visibleReviewEvidence.get(block.key)?.recognitionKey ? method => recognizeExtractionItem(block, method) : null"
                  :recognition-key="visibleReviewEvidence.get(block.key)?.recognitionKey"
                  :recognition-methods="block.localImageScanReview ? imageRecognitionMethods : reviewRecognitionMethods"
                  :recognition-methods-loading="capsLoading"
                  :cloud-formula-target="cloudFormulaAvailable && cloudFormulaReviewableBlock(block) ? cloudFormulaTarget : ''"
                  :cloud-review-disabled="!batchStartAvailable"
                  :batch-candidate="batchResults.get(block.key)?.preview"
                  :batch-error="batchResults.get(block.key)?.error"
                  :busy="reviewOperation?.key === block.key"
                  :disabled="reviewBlocksDisabled"
                  :readonly="!!reviewLockMessage(block)"
                  :locked-message="reviewLockMessage(block)"
                  :error="reviewFailure?.key === block.key ? reviewFailure.message : ''"
                  @open-source="openReviewSource(block)"
                  @open-markdown="openReviewMarkdown(block)"
                  @formula-crop-verified="recordVerifiedFormulaCrop(block)"
                  @cloud-review="controlBatchRecognition('cloud-formula-review', block)"
                  @confirm="reviewExtractionItem(block, 'confirm', $event)"
                  @exclude="reviewExtractionItem(block, 'exclude')"
                  @keep-original="reviewExtractionItem(block, 'keep-image')"
                  @insert-image="reviewExtractionItem(block, 'insert-image', $event)"
                />
                <template v-else>
                  <p v-if="block.text || !block.originalImageOnly" class="extraction-block-text">{{ block.text || '（无可展示文字）' }}</p>
                  <details v-if="block.rawText && block.cleanText && block.rawText !== block.cleanText"><summary>查看原始识别文字</summary><p class="extraction-block-text">{{ block.rawText }}</p></details>
                  <el-button v-if="['pdf', 'image', 'epub'].includes(docKind)" size="small" plain type="primary" @click="openReviewSource(block)">{{ reviewHasRevision && canSelectFormulaCrop(block) ? '打开原文并调整截图' : docKind === 'epub' ? '查看原文章节' : block.rect ? '查看原文区域' : '查看原文页' }}</el-button>
                  <el-button v-if="block.type === 'formula' && !viewingScanCandidate" size="small" @click="reviewExtractionBlock(block)">核对 / 识别公式</el-button>
                </template>
                </template>
              </li>
            </ol>
            <p v-else class="extraction-hint">{{ hasResultFilters ? '当前筛选下没有匹配的结果。' : blockFilter === 'rejected' ? '没有需要核对的内容。' : extractionRows.length ? '这个筛选下没有内容块。' : '报告中没有结构化内容块，可重新清洗后查看。' }}</p>
            <el-pagination v-if="matchingExtractionRows.length > 20" :current-page="blockPage" :page-size="20" :total="matchingExtractionRows.length" :pager-count="5" :disabled="!!reviewOperation" layout="prev, pager, next" small aria-label="内容块分页" @update:current-page="changeExtractionPage" />
          </template>
        </section>
    </section>
    <div v-else-if="readerSession" class="reader-pending" role="status">
      <template v-if="sessionError">
        无法打开资料
        <el-button @click="followReaderLink">重试</el-button>
        <el-button @click="emit('close-reader')">关闭标签</el-button>
      </template>
      <template v-else>正在打开资料…</template>
    </div>

  <!-- break-ui 数据集切换条：只在 URL 带 ?data= 时渲染，正式界面看不到它 -->
  <div v-if="devData && !readerSession" class="devdata-bar" role="group" aria-label="break-ui worst-case data">
    <span class="devdata-title">break-ui</span>
    <button
      v-for="f in DEV_FIXTURES"
      :key="f.key"
      type="button"
      class="devdata-seg"
      :class="{ on: devData === f.key }"
      @click="setDevData(f.key)"
    >{{ f.label }}</button>
  </div>
</template>

<style scoped>
/* break-ui 的切换条：刻意做成"中性 chrome"（灰轨道 + 白色滑块、系统字体），
   它不属于被测设计，所以不沿用应用的主题变量与动效。 */
.devdata-bar {
  position: fixed;
  left: 50%;
  bottom: 14px;
  transform: translateX(-50%);
  z-index: 3000;
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 3px;
  border-radius: 999px;
  background: #e8e8ea;
  box-shadow: 0 2px 10px rgb(0 0 0 / 18%);
  font-family: system-ui, -apple-system, 'Segoe UI', sans-serif;
  font-size: 12px;
}
.devdata-title {
  padding: 0 8px 0 6px;
  color: #6b6b70;
  font-size: 11px;
  letter-spacing: .02em;
}
.devdata-seg {
  padding: 5px 11px;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: #494950;
  font: inherit;
  cursor: pointer;
}
.devdata-seg.on {
  background: #fff;
  color: #18181b;
  box-shadow: 0 1px 3px rgb(0 0 0 / 14%);
}
/* Keep the final table controls scrollable above the floating agent button. */
.page.file-library { min-width: 0; padding-bottom: 96px; }
.library-heading .head-sub { font-variant-numeric: tabular-nums; }
.library-header-actions { display: flex; align-items: center; gap: var(--space-sm); }
.upload-category { width: var(--control-w); min-width: 0; }
.library-content { min-width: 0; container: file-collection / inline-size; }
.library-content :deep(.el-card__body) { padding: 0; }
.file-table :deep(.el-table__body tr) { height: 66px; }
.file-table :deep(.el-table__body td) { padding: 10px 0; }
.file-table :deep(.el-table__body tr:focus-within > td),
.file-table :deep(.el-table__body tr:has(.el-checkbox.is-checked) > td) { background-color: var(--el-table-row-hover-bg-color); }
.file-table :deep(.explorer-folder-row .el-checkbox) { visibility: hidden; }
.file-table :deep(.el-scrollbar__wrap:focus-visible) { outline-offset: -2px; }
.file-table :deep(.el-select__wrapper) { min-height: var(--control-h-inline); font-size: var(--font-caption); }
.file-table :deep(.el-select__wrapper:not(:hover, .is-focused, .is-hovering)) { background: var(--app-bg); box-shadow: none; }
.file-table :deep(.el-tag) {
  max-width: 100%;
  min-height: 24px;
  height: auto;
  padding: 2px 0;
  border: 0;
  background: transparent;
  color: var(--app-text-2);
  font-size: var(--font-caption);
  line-height: 18px;
  white-space: normal;
  overflow-wrap: anywhere;
}
.file-table :deep(.el-tag::before) {
  content: '';
  flex: 0 0 7px;
  height: 7px;
  margin-right: 7px;
  border-radius: 50%;
  background: var(--el-tag-text-color);
}
.file-entry { display: flex; align-items: center; gap: 12px; min-width: 0; }
.entry-icon.el-icon {
  flex: 0 0 36px;
  width: 36px;
  height: 36px;
  border-radius: var(--radius);
  font-size: 19px;
  color: var(--app-text-2);
  background: color-mix(in srgb, currentColor 10%, var(--app-card));
}
.entry-icon.folder-entry-icon { color: color-mix(in srgb, var(--el-color-warning) 80%, var(--app-text-1)); }
.entry-icon[data-kind="pdf"] { color: color-mix(in srgb, var(--el-color-danger) 82%, var(--app-text-1)); }
.entry-icon[data-kind="markdown"], .entry-icon[data-kind="epub"] { color: var(--app-brand-deep); }
.entry-icon[data-kind="image"], .entry-icon[data-kind="video"], .entry-icon[data-kind="audio"] { color: color-mix(in srgb, var(--el-color-success) 70%, var(--app-text-1)); }
.entry-label { min-width: 0; flex: 1; line-height: 1.5; }
/* Long filenames wrap at natural boundaries before falling back to mid-word breaks. */
.entry-name {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
  word-break: normal;
  max-width: 100%;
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
.entry-name:hover { color: var(--app-brand-deep); }
.entry-name:focus-visible { outline: 2px solid var(--app-brand); outline-offset: 1px; border-radius: 3px; }
.entry-detail, .empty-meta, .fsummary { color: var(--app-text-3); font-size: var(--font-caption); }
.entry-detail, .fsummary { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.entry-detail, .num { font-variant-numeric: tabular-nums; }
.file-type { text-transform: uppercase; }
.num { font-size: var(--font-caption); color: var(--app-text-2); white-space: nowrap; }
.fsummary { margin-top: var(--space-xs); line-height: 16px; }
.extraction-row-status { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 8px; }
.extraction-row-status :deep(.el-button) { margin: 0; min-height: 24px; padding: 0; font-size: var(--font-caption); }
.row-actions { display: flex; align-items: center; justify-content: center; gap: 2px; white-space: nowrap; }
.row-actions .is-link { min-height: var(--control-h-inline); margin-right: 6px; font-size: 13px; }
.row-actions .is-text { width: 32px; height: 32px; padding: 0; margin: 0; font-size: 16px; color: var(--app-text-2); }
.row-actions .is-text:not(.is-disabled):is(:hover, :focus-visible) { color: var(--app-brand-deep); background: var(--app-brand-soft); }
.row-actions .delete-file.is-text:is(:hover, :focus-visible) { color: var(--el-color-danger); background: var(--el-color-danger-light-9); }
.delete-menu-item:not(.is-disabled) { color: var(--el-color-danger); }
.fpage { display: flex; justify-content: safe flex-end; min-width: 0; max-width: 100%; padding: 14px 20px; overflow-x: auto; scrollbar-width: thin; }
.fpage :deep(.el-pagination) { flex: 0 0 auto; }
.spacer { flex: 1 1 auto; }
.reader { display: flex; flex-direction: column; height: 100%; min-height: 0; gap: 8px; padding: 10px 14px; box-sizing: border-box; overflow: hidden; }
.reader-pending { display: flex; justify-content: center; align-items: center; gap: 10px; height: 100%; color: var(--app-text-2); }
.reader-meta { flex: 0 0 auto; flex-wrap: wrap; max-height: min(144px, 30dvh); overflow: auto; }
.outline-toggle { display: inline-flex; align-items: center; gap: 5px; }
.reader-panes { display: flex; position: relative; container: reader / inline-size; gap: 8px; min-width: 0; min-height: 0; flex: 1; }
.reader-panes > .reader-body { flex: 1 1 0; }
.reader-body { flex: 1 1 auto; min-width: 0; min-height: 0; }
.reader-frame { width: 100%; height: 100%; min-height: 0; border: 0; border-radius: 8px; background: var(--app-bg); }
.reader-original-source { height: 100%; min-height: 0; }
.reader-image-scroll { height: 100%; overflow: auto; text-align: center; }
.reader-image-frame { position: relative; display: inline-block; max-width: 100%; vertical-align: top; }
.reader-img { display: block; max-width: 100%; height: auto; margin: 0 auto; border-radius: 8px; }
.image-source-highlight { position: absolute; box-sizing: border-box; border: 2px solid #0d9488; background: rgb(20 184 166 / 20%); box-shadow: 0 0 0 2px rgb(255 255 255 / 70%); pointer-events: none; }
.source-location-message { flex: 0 0 auto; max-height: 22dvh; overflow: auto; margin: 0; padding: 6px 10px; background: var(--app-brand-soft); color: var(--app-text-1); font-size: 12px; line-height: 1.6; overflow-wrap: anywhere; }
.formula-crop-toolbar { flex: 0 0 auto; flex-wrap: wrap; padding: 8px 12px; color: var(--app-text-1); gap: 8px; }
.formula-crop-status { flex: 1 1 210px; min-width: 0; }
.formula-crop-status p { margin: 4px 0 0; color: var(--app-text-2); font-size: 12px; line-height: 1.5; overflow-wrap: anywhere; }
.formula-crop-status .task-error { color: var(--el-color-danger); }
.extraction-panel { overflow: auto; padding: 16px; color: var(--app-text-1); background: var(--app-bg); border: 1px solid var(--app-border); border-radius: var(--radius); }
.extraction-heading, .extraction-block-heading { display: flex; align-items: flex-start; flex-wrap: wrap; gap: 12px; justify-content: space-between; }
.extraction-title-line, .epub-cleaning-summary { display: flex; flex-wrap: wrap; align-items: center; }
.extraction-title-line { gap: 6px 10px; }
.epub-cleaning-summary { min-width: 0; gap: 4px 8px; font-size: 12.5px; line-height: 1.5; font-variant-numeric: tabular-nums; color: var(--app-text-2); }
.extraction-heading h3, .extraction-block-heading h4 { margin: 0; font-size: 16px; }
.extraction-heading p, .extraction-hint { margin: 6px 0 12px; font-size: 12.5px; line-height: 1.7; color: var(--app-text-2); overflow-wrap: anywhere; }
.extraction-block-title { display: flex; align-items: center; gap: 4px; }
.extraction-status-row, .extraction-block-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; font-size: 12px; color: var(--app-text-2); }
.extraction-panel :deep(.el-tag) { color: var(--app-text-1); }
.extraction-panel :deep(.el-button--primary.is-plain) { color: var(--app-brand-deep); }
.extraction-metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(110px, 1fr)); gap: 12px; margin: 16px 0; }
.extraction-metrics div { padding: 12px; border: 1px solid var(--app-border); border-radius: var(--radius); background: var(--app-card); }
.extraction-metrics dt { color: var(--app-text-2); font-size: 12px; }
.extraction-metrics dd { margin: 4px 0 0; font-size: 20px; font-variant-numeric: tabular-nums; }
.extraction-feedback, .extraction-diagnostics { padding: 12px; margin: 12px 0; border: 1px solid var(--app-border); background: var(--app-card); color: var(--app-text-2); border-radius: var(--radius); font-size: 12.5px; line-height: 1.7; overflow-wrap: anywhere; }
.extraction-feedback, .extraction-warnings { border-color: var(--el-color-warning-light-5); background: var(--el-color-warning-light-9); color: var(--app-text-1); }
.extraction-warnings p { margin: 6px 0 0; }
.extraction-diagnostics ul { margin: 6px 0 0; padding-left: 20px; }
.extraction-warnings .extraction-warning-details { margin-top: 8px; }
.extraction-warning-details summary { cursor: pointer; width: fit-content; }
.extraction-table-review summary { cursor: pointer; width: fit-content; font-weight: 600; }
.extraction-table-review p { margin: 6px 0 0; }
.extraction-table-review ul { list-style: none; padding: 0; display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 12rem), 1fr)); gap: 6px 14px; }
.extraction-table-review li { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 4px 8px; padding: 4px 8px; border: 1px solid var(--app-border); border-radius: var(--radius); background: var(--app-card); }
.extraction-table-review-page { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 4px 6px; }
:global(.extraction-tooltip) { max-width: min(24rem, calc(100vw - 2rem)); white-space: normal; overflow-wrap: anywhere; line-height: 1.5; }
.extraction-block-heading { align-items: center; margin-top: 24px; }
.extraction-block-heading h4 { font-size: 14px; }
.extraction-block-heading h4 span { color: var(--app-text-3); font-weight: 400; }
.extraction-block-tools, .batch-recognition-actions, .batch-recognition-status { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; min-width: 0; }
.batch-recognition-panel { display: grid; gap: 8px; padding: 12px; margin-top: 12px; border: 1px solid var(--app-border); border-radius: var(--radius); background: var(--app-card); font-size: 12.5px; overflow-wrap: anywhere; }
.batch-recognition-panel .extraction-hint { margin: 0; }
.batch-recognition-actions :deep(.el-select) { width: min(270px, 100%); }
.extraction-block-tools :deep(.el-button), .batch-recognition-actions :deep(.el-button), .batch-recognition-status :deep(.el-button) { margin-left: 0; }
.batch-recognition-status span { color: var(--app-text-2); }
.batch-recognition-error { color: var(--el-color-danger); }
.extraction-block-heading :deep(.el-radio-group) { display: flex; flex-wrap: wrap; gap: 4px; }
.extraction-block-heading :deep(.el-radio-button__inner) { border: 1px solid var(--el-border-color); border-radius: 4px; box-shadow: none; }
.extraction-blocks { list-style: none; padding: 0; margin: 12px 0 0; }
.extraction-block { padding: 16px 0; border-top: 1px solid var(--app-border); }
.extraction-block-text { white-space: pre-wrap; overflow-wrap: anywhere; font-size: 14px; line-height: 1.8; margin: 10px 0; }
.extraction-block summary { cursor: pointer; color: var(--app-text-2); font-size: 12px; }
.extraction-block details { margin: 8px 0; }
.extraction-panel :is(button, summary):focus-visible { outline: 2px solid var(--app-brand); outline-offset: 3px; }
.reader-media { width: 100%; max-height: 100%; }
.reader-fallback { padding: 24px; color: var(--app-text-2); }
.reader-text-wrap { display: flex; flex-direction: column; height: 100%; min-height: 0; }
.reader-text-wrap :deep(.doc-view) { flex: 1 1 auto; height: auto; min-height: 0; }
.migration-targets { margin-bottom: var(--space-md); }
.migration-targets summary { cursor: pointer; color: var(--app-brand-deep); }
.migration-targets ul { max-height: 9rem; overflow: auto; margin: var(--space-xs) 0 0; padding-left: 18px; overflow-wrap: anywhere; }
.document-tasks { display: grid; gap: 10px; margin-bottom: 16px; min-width: 0; }
.document-task { min-width: 0; padding: 12px; border: 1px solid var(--app-border); border-radius: var(--radius); background: var(--app-card); font-size: 12px; overflow-wrap: anywhere; }
.document-task p { margin: 6px 0; }
.document-task-heading { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 8px; color: var(--app-text-1); }
.document-task-heading span { color: var(--app-brand-deep); }
.document-task-status { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; min-width: 0; }
.document-task-dismiss { width: 28px; height: 28px; margin-left: 0; }
.document-task-dismiss:focus-visible { outline: 2px solid var(--app-brand-deep); outline-offset: 2px; }
.document-task summary { cursor: pointer; color: var(--app-brand-deep); margin-top: 8px; }
.document-task ul { margin: 6px 0 0; padding-left: 18px; }
.cleaning-method { margin-bottom: var(--space-md); }
.cleaning-method-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: var(--space-sm);
}
.cleaning-method-field {
  display: grid;
  flex: 0 1 14rem;
  min-width: 0;
  gap: var(--space-xs);
  font-size: var(--font-body);
  line-height: var(--lh-body);
  color: var(--app-text-1);
}
.cleaning-method-field :deep(.el-select) { width: 100%; }
.cleaning-method p {
  margin: var(--space-sm) 0 0;
  font-size: var(--font-caption);
  line-height: var(--lh-caption);
  color: var(--app-text-2);
}
.reader-extraction-task { flex: 0 0 auto; max-height: min(140px, 25dvh); overflow: auto; padding: 8px 12px; }
.reader-extraction-progress { margin-top: 6px; }
.structure-task { margin: 12px 0; }
.scan-candidate-preview { margin-block: 12px; }
.scan-candidate-preview > summary { cursor: pointer; color: var(--app-brand-deep); }
.scan-candidate-preview > .structured-md-content { max-height: 50dvh; padding: 16px; }
.task-error { margin: 6px 10px; color: var(--el-color-danger); font-size: 12px; line-height: 1.7; overflow-wrap: anywhere; }
.structured-md-toolbar { flex: 0 0 auto; display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding: 8px; max-height: min(196px, 32dvh); overflow: auto; border: 1px solid var(--app-border); border-radius: var(--radius); background: var(--app-card); }
.structured-md-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.structured-md-actions :deep(.el-button) { margin-left: 0; }
.structured-md-toolbar :deep(.el-radio-group) { flex-wrap: wrap; }
.structured-md-version { display: flex; align-items: center; gap: 8px; min-width: 0; font-size: 12px; color: var(--app-text-2); }
.structured-md-version :deep(.el-select) { width: 170px; }
.structured-translation.collapsed .structured-md-version { max-width: calc(100% - 60px); }
.structured-translation.collapsed .structured-md-version > span { flex-shrink: 0; }
.structured-md-review { flex: 0 0 auto; margin-top: 8px; padding: 10px 12px; border: 1px solid var(--app-border); border-radius: var(--radius); background: var(--app-card); font-size: 12px; color: var(--app-text-2); max-height: min(180px, 24dvh); overflow: auto; }
.structured-md-review-heading, .structured-md-publication { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.structured-md-review-heading { color: var(--app-text-1); }
.structured-md-review p { margin: 6px 0 0; line-height: 1.7; }
.structured-md-publication { margin-top: 8px; }
.structured-md-publication ul { flex-basis: 100%; margin: 0; padding-left: 18px; line-height: 1.7; }
.structured-md-review :deep(.el-button) { margin-left: 0; white-space: normal; height: auto; min-height: 26px; line-height: 1.4; }
.structured-md-hint { flex: 0 0 auto; margin: 0; font-size: 12px; line-height: 1.7; color: var(--app-text-2); overflow-wrap: anywhere; }
.structured-md-toolbar > .structured-md-hint { flex-basis: 100%; }
.structured-md-pager { flex: 0 0 auto; display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 4px 8px; padding: 6px 8px 0; }
.structured-md-pager :deep(.el-pagination) { flex-wrap: wrap; }
.structured-md-content { flex: 1 1 auto; min-width: 0; min-height: 0; overflow: auto; margin: 8px 0 0; padding: 24px; border: 1px solid var(--app-border); border-radius: var(--radius); background: var(--app-card); color: var(--app-text-1); }
.structured-md-source { font: 12px/1.8 ui-monospace, Consolas, monospace; white-space: pre-wrap; overflow-wrap: anywhere; }
.structured-markdown { font-size: 15px; line-height: 1.85; overflow-wrap: anywhere; }
.structured-markdown :deep(img) { max-width: 100%; height: auto; }
.structured-markdown :deep(img[width]) { vertical-align: middle; }
.structured-markdown :deep(.structured-figure) {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 320px), 1fr));
  align-items: start;
  gap: var(--space-md);
  margin: var(--space-md) 0;
}
.structured-markdown :deep(.structured-figure-image) {
  min-width: 0;
  height: clamp(180px, 25vw, 280px);
  margin: 0;
  overflow: hidden;
  background: var(--app-bg);
  border: 1px solid var(--app-border);
  border-radius: var(--radius);
}
.structured-markdown :deep(.structured-figure-image img) {
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
}
.structured-markdown :deep(.structured-figure-question) {
  min-width: 0;
  font-size: var(--font-body);
  line-height: var(--lh-body);
  color: var(--app-text-1);
  overflow-wrap: anywhere;
}
.structured-markdown :deep(.structured-figure-question > :first-child) { margin-top: 0; }
.structured-markdown :deep(.structured-figure-question > :last-child) { margin-bottom: 0; }
.structured-markdown :deep(blockquote) { margin: 1em 0; padding: .2em 1em; border-left: 3px solid var(--app-border); color: var(--app-text-2); }
.structured-markdown :deep(blockquote > :first-child) { margin-top: 0; }
.structured-markdown :deep(blockquote > :last-child) { margin-bottom: 0; }
.structured-markdown :deep(.footnotes) { margin-top: 1.6em; font-size: .88em; color: var(--app-text-2); }
.structured-markdown :deep(.footnote-ref) { font-size: .75em; line-height: 0; }
.structured-markdown :deep(.footnote-backref) { white-space: nowrap; }
.structured-markdown :deep(.footnote-item:focus) { outline: 2px solid var(--app-brand); outline-offset: 3px; }
.structured-markdown :deep(.structured-page-marker) { margin: 2em 0 1em; padding-top: .8em; border-top: 1px solid var(--app-border); font-size: 12px; font-weight: 500; color: var(--app-text-2); }
.structured-markdown :deep(.structured-page-button) { border: 0; padding: 3px 0; background: transparent; color: var(--app-brand-deep); font: inherit; text-align: left; cursor: pointer; }
.structured-markdown :deep(.structured-page-button:focus-visible) { outline: 2px solid var(--app-brand); outline-offset: 3px; }
.structured-markdown :deep(.structured-code-actions) { display: flex; flex-wrap: wrap; gap: 0 var(--space-md); align-items: center; font-size: var(--font-caption); }
.structured-markdown :deep(.structured-code-actions button:last-child) { margin-inline-start: auto; }
.structured-markdown :deep(.structured-continued-code > pre) { margin-top: var(--space-xs); }
.structured-markdown :deep(a) { color: var(--app-brand-deep); text-decoration: underline; }
.structured-markdown :deep(pre) { overflow: auto; padding: 12px; background: var(--app-bg); white-space: pre; border-radius: 6px; }
.structured-markdown :deep(code) { font: 0.9em/1.7 ui-monospace, Consolas, monospace; }
.structured-markdown :deep(table) { border-collapse: collapse; max-width: 100%; }
.structured-markdown :deep(th), .structured-markdown :deep(td) { border: 1px solid var(--app-border); padding: 6px 10px; min-width: 60px; }
.structured-markdown :deep(th) { background: var(--app-bg); }
.structured-markdown :deep(.structured-table-scroll) { max-width: 100%; overflow: auto; }
.structured-markdown :deep(.structured-table-scroll:focus-visible) { outline: 2px solid var(--app-brand); outline-offset: -2px; }
.structured-markdown :deep(.structured-math-block) { display: block; max-width: 100%; overflow: auto; text-align: center; padding: 12px 0; }
.structured-markdown :deep(.structured-math-error) { color: var(--app-text-2); background: var(--app-bg); white-space: pre-wrap; }
.structured-markdown :deep(.structured-image-blocked) { color: var(--app-text-2); font-size: 12px; }
.structured-markdown :deep(.structured-review-notice) { margin: 12px 0 6px; padding: 8px 10px; border-left: 3px solid var(--el-color-warning); background: var(--el-color-warning-light-9); color: var(--app-text-1); font-size: 12px; line-height: 1.6; overflow-wrap: anywhere; }
.structured-markdown :deep(.structured-review-button) { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 4px; max-width: 100%; min-height: 28px; padding: 3px 5px; border: 1px solid var(--el-color-warning); border-radius: 4px; color: inherit; background: transparent; font: inherit; text-align: left; white-space: normal; cursor: pointer; }
.structured-markdown :deep(.structured-review-button:hover) { background: var(--el-color-warning-light-8); }
.structured-markdown :deep(.structured-review-button:focus-visible) { outline: 2px solid var(--app-brand); outline-offset: 3px; }
.structured-markdown :deep(.structured-needs-review) { border-inline-start: 2px solid var(--el-color-warning); padding-inline-start: 10px; }
@media (max-width: 480px) {
  .structured-md-version { width: 100%; }
  .structured-md-version :deep(.el-select) { flex: 1; }
  .structured-md-content { padding: 14px; }
}
.structured-block-review { flex: 1 1 auto; min-width: 0; min-height: 0; display: flex; flex-direction: column; overflow: hidden; }
.structured-translation.narrow :deep(.translation-panel) { flex-basis: min(32%, 260px); }
.structured-md-content:focus-visible { outline: 2px solid var(--app-brand); outline-offset: -3px; }
.reader-text-head { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding: 0 8px 8px; }
.reader-paras { flex: 1 1 auto; min-height: 0; overflow: auto; padding: 24px 0 40px; background: var(--app-bg); border: 1px solid var(--app-border-weak); border-radius: 10px; }
.para { max-width: 900px; margin: 0 auto; padding: 0 24px; }
.para + .para { margin-top: 18px; padding-top: 18px; border-top: 1px dashed var(--app-border-weak); }
.para-head { display: flex; align-items: center; gap: 8px; color: var(--app-text-3); }
.para-no { font-size: 11px; }
.para-text { margin: 6px 0 0; font-size: 15px; line-height: 1.95; color: var(--app-text-1); white-space: pre-wrap; overflow-wrap: anywhere; }
.warn-line { margin: 0 8px 8px; font-size: 12.5px; color: #b45309; }
@media (max-width: 800px) {
  .reader { padding: 6px; }
  .reader-meta { gap: 5px; }
  .para { padding: 0 16px; }
}
@media (max-width: 480px) {
  .structured-md-content { padding: 14px; font-size: 14px; }
  .extraction-panel { padding: 10px; }
  .extraction-heading > div { flex: 1 1 100%; }
  .extraction-metrics { gap: 6px; }
}
@media (max-width: 540px) {
  .library-header-actions { width: 100%; }
  .upload-category, .library-header-actions .el-button { flex: 1; }
}
@container file-collection (max-width: 760px) {
  .fpage { padding: 12px; }
  .fpage :deep(.el-pagination) {
    --el-pagination-button-width: 28px;
    --el-pagination-item-gap: 0;
    width: 100%;
    flex-wrap: wrap;
    row-gap: 8px;
  }
  .fpage :deep(.el-pagination__total) { flex: 1 0 calc(100% - 128px); }
  .fpage :deep(.el-pager) { flex: 1; justify-content: center; }
  .fpage :deep(.el-pagination__jump) { flex: 1 1 100%; justify-content: center; }
}
</style>
<style scoped src="./explorerCompact.css"></style>
